package io.github.audiz.wave.microai

import io.github.audiz.player.PlaybackEndReason
import io.github.audiz.player.isValidTrackCompletion
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.WaveMoodPhase
import kotlin.math.exp
import kotlin.math.sqrt

internal data class MicroAiTrainingEvent(
    val artistKey: String,
    val artistSlot: Int,
    val artistAffinityBeforePlay: Float,
    val featuresBeforePlay: FloatArray?,
    val mode: OurWaveMode,
    val phaseAtStart: WaveMoodPhase,
    val isFocusedArtist: Boolean,
    val endReason: PlaybackEndReason,
    val listenedMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val liked: Boolean,
    val isForeground: Boolean,
    val seekBackCount: Int,
    val seekForwardCount: Int,
    val replayCount: Int,
    val timeContext: LocalTimeContext,
    val itemVector: FloatArray? = null,
    val vectorEpoch: Int = 0,
    val isLikedBeforePlay: Boolean = false,
    val isActiveAnchorArtist: Boolean = false,
    val updateFeatureWeights: Boolean = true,
    val skippedBeforeAudio: Boolean = false,
)

internal data class SessionFeatureHistoryEntry(
    val features: FloatArray,
    val isPositive: Boolean,
    val mode: OurWaveMode,
    val phase: WaveMoodPhase,
    val isFocusedArtist: Boolean,
    val sampleWeight: Float,
)

internal data class SoftTarget(
    val targetP: Float,
    val sampleWeight: Float,
    val isPositive: Boolean,
    val isSkip: Boolean,
)

internal data class MicroAiLearnResult(
    val updatedReplica: MicroAiDeviceReplica,
    val trainedWeights: Boolean,
    val enteredRepulsionRing: Boolean,
    val autoplayStreakAfter: Int,
    val target: SoftTarget?,
)

internal object MicroAiLearner {
    const val L2_LAMBDA: Float = 0.015f
    const val TASTE_VECTOR_L2_LAMBDA: Float = 0.03f
    const val PAIRWISE_WEIGHT_SCALE: Float = 0.45f
    const val AUTOPLAY_DECAY_START: Int = 10
    const val AUTOPLAY_HEAVY_DECAY_START: Int = 15

    fun learningRate(totalSteps: Long): Float {
        val t = totalSteps.coerceAtLeast(0L).toDouble()
        return maxOf(0.015, 0.08 / sqrt(1.0 + t / 50.0)).toFloat()
    }

    fun computeSoftTarget(
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
        liked: Boolean,
        isForeground: Boolean,
        seekBackCount: Int,
        seekForwardCount: Int,
        replayCount: Int,
        phase: WaveMoodPhase,
        userSkipRate: Float,
        autoplayStreak: Int,
        endReason: PlaybackEndReason = PlaybackEndReason.NATURAL_END,
    ): SoftTarget {
        val safeListened = listenedMs.coerceAtLeast(0L)
        val wPos = 0.55f + 1.35f * userSkipRate
        val gammaPhase = when (phase) {
            WaveMoodPhase.EXPLORING -> 0.5f
            WaveMoodPhase.SHIFTING -> 0.75f
            WaveMoodPhase.LOCKED -> 1.0f
        }
        val alphaSkip = (0.20f + 1.10f * (1f - userSkipRate)) * gammaPhase
        val isPassiveNaturalEnd = endReason == PlaybackEndReason.NATURAL_END
        val fgMult = if (!isPassiveNaturalEnd || isForeground) 1.0f else 0.70f
        val autoplayMult = when {
            !isPassiveNaturalEnd -> 1.0f
            autoplayStreak > AUTOPLAY_HEAVY_DECAY_START -> 0.15f
            autoplayStreak > AUTOPLAY_DECAY_START -> 0.50f
            else -> 1.0f
        }

        val validCompleted = isValidTrackCompletion(safeListened, durationMs, completed, seekForwardCount)
        val skipCutoffMs = if (durationMs > 0L) {
            minOf(65_000L, maxOf(15_000L, (durationMs * 0.40).toLong()))
        } else {
            60_000L
        }
        val ratio = if (durationMs > 0L) safeListened.toDouble() / durationMs.toDouble() else {
            if (validCompleted) 1.0 else if (safeListened >= 90_000L) 0.70 else 0.20
        }

        if (liked && safeListened >= 15_000L) {
            return SoftTarget(1.00f, 1.50f * wPos, isPositive = true, isSkip = false)
        }
        if (validCompleted || ratio >= 0.85) {
            val engageBoost = if (seekBackCount > 0 || replayCount > 0) 1.35f else 1.00f
            val weight = engageBoost * wPos * fgMult * autoplayMult
            return SoftTarget(1.00f, weight, isPositive = true, isSkip = false)
        }
        if (ratio >= 0.65) {
            return SoftTarget(0.85f, 0.80f * wPos * fgMult * autoplayMult, isPositive = true, isSkip = false)
        }
        if (safeListened >= skipCutoffMs) {
            return SoftTarget(0.60f, 0.35f * wPos * fgMult * autoplayMult, isPositive = false, isSkip = false)
        }
        if (safeListened >= 15_000L) {
            return SoftTarget(0.15f, 0.55f * alphaSkip, isPositive = false, isSkip = true)
        }
        return SoftTarget(0.00f, 1.00f * alphaSkip, isPositive = false, isSkip = true)
    }

    fun processOutcome(
        localReplica: MicroAiDeviceReplica,
        aggregated: AggregatedTasteModel,
        event: MicroAiTrainingEvent,
        repulsionRing: SessionRepulsionRing,
        autoplayStreakBefore: Int,
        rapidSkipBurstCount: Int = 0,
        recentSessionOutcomes: List<SessionFeatureHistoryEntry> = emptyList(),
    ): MicroAiLearnResult {
        val nextAutoplayStreak = when {
            event.endReason == PlaybackEndReason.NATURAL_END &&
                !event.liked &&
                event.seekBackCount == 0 &&
                event.seekForwardCount == 0 &&
                event.replayCount == 0 -> autoplayStreakBefore + 1
            event.endReason == PlaybackEndReason.USER_SKIP ||
                event.endReason == PlaybackEndReason.USER_PICKED_OTHER ||
                event.endReason == PlaybackEndReason.NOT_IN_MOOD ||
                event.liked ||
                event.seekBackCount > 0 ||
                event.seekForwardCount > 0 ||
                event.replayCount > 0 -> 0
            else -> autoplayStreakBefore
        }

        // Liked track skipped < 15s updates long-term taste, avoids SessionRepulsionRing and skips negative weight step.
        if (event.liked && event.listenedMs < 15_000L) {
            val updated = MicroAiCrdt.updateArtistDelta(
                localReplica = localReplica,
                artistKey = event.artistKey,
                addPosW = 1.0f,
                addAlpha = 1.0f,
                hourBucketIndex = event.timeContext.hourHistIndex,
                hourWeight = 0.5f,
            )
            return MicroAiLearnResult(
                updatedReplica = updated,
                trainedWeights = false,
                enteredRepulsionRing = false,
                autoplayStreakAfter = 0,
                target = null,
            )
        }

        if (event.endReason != PlaybackEndReason.USER_SKIP &&
            event.endReason != PlaybackEndReason.NATURAL_END
        ) {
            return MicroAiLearnResult(
                updatedReplica = localReplica,
                trainedWeights = false,
                enteredRepulsionRing = false,
                autoplayStreakAfter = nextAutoplayStreak,
                target = null,
            )
        }

        // Skips before audio starts usually reflect buffering or rapid queue navigation, not taste rejection.
        if (event.skippedBeforeAudio && !event.liked) {
            return MicroAiLearnResult(
                updatedReplica = localReplica,
                trainedWeights = false,
                enteredRepulsionRing = false,
                autoplayStreakAfter = nextAutoplayStreak,
                target = null,
            )
        }

        val soft = computeSoftTarget(
            listenedMs = event.listenedMs,
            durationMs = event.durationMs,
            completed = event.completed,
            liked = event.liked,
            isForeground = event.isForeground,
            seekBackCount = event.seekBackCount,
            seekForwardCount = event.seekForwardCount,
            replayCount = event.replayCount,
            phase = event.phaseAtStart,
            userSkipRate = aggregated.userSkipRate,
            autoplayStreak = autoplayStreakBefore,
            endReason = event.endReason,
        )

        val existingTaste = aggregated.artistTaste[event.artistKey]
        val existingPosW = existingTaste?.posW ?: 0f
        val existingNegW = existingTaste?.negW ?: 0f
        val isStrongPositiveArtist = event.isLikedBeforePlay ||
            event.artistAffinityBeforePlay >= 0.45f ||
            (existingPosW >= 2.0f && existingPosW >= existingNegW * 1.2f)
        val isModeratePositiveArtist = !isStrongPositiveArtist && (
            event.artistAffinityBeforePlay >= 0.20f ||
                (existingPosW >= 1.0f && existingPosW > existingNegW)
            )
        // Dampen artist-level skip penalty for established favorites so a couple of bad tracks
        // are handled at track level rather than poisoning the entire artist's affinity.
        val artistSkipScale = when {
            isStrongPositiveArtist -> 0.20f
            isModeratePositiveArtist -> 0.45f
            else -> 1.0f
        }

        // Dampen rapid consecutive skip bursts (e.g. skipping 5 tracks in 10s while changing mood)
        // so transient channel-surfing does not collapse artist preferences or global feature weights.
        val burstDampen = if (soft.isSkip && rapidSkipBurstCount > 0) {
            1.0f / (1.0f + 0.75f * rapidSkipBurstCount)
        } else {
            1.0f
        }
        val exploreSkipScale = when {
            !soft.isSkip || event.phaseAtStart != WaveMoodPhase.EXPLORING -> 1.0f
            event.listenedMs < 2_000L -> 0.20f
            else -> 0.35f
        }
        val isExploringChannelSurf = soft.isSkip &&
            event.phaseAtStart == WaveMoodPhase.EXPLORING &&
            (event.listenedMs < 2_000L || rapidSkipBurstCount >= 2)

        var replica = localReplica
        var enteredRing = false
        if (soft.isSkip) {
            if (!isExploringChannelSurf) {
                enteredRing = repulsionRing.recordSkip(
                    artistKey = event.artistKey,
                    artistSlot = event.artistSlot,
                    artistAffinity = event.artistAffinityBeforePlay,
                    explicitNotInMood = false,
                    isActiveAnchor = event.isActiveAnchorArtist,
                )
            }
            val baseNegW = if (event.listenedMs < 15_000L) 0.50f else 0.25f
            val baseBeta = if (event.listenedMs < 15_000L) 0.80f else 0.40f
            val negScale = artistSkipScale * burstDampen * exploreSkipScale
            replica = MicroAiCrdt.updateArtistDelta(
                localReplica = replica,
                artistKey = event.artistKey,
                addNegW = baseNegW * negScale,
                addBeta = baseBeta * negScale,
                addPlay = true,
                addSkip = true,
            )
        } else if (soft.isPositive) {
            repulsionRing.onSessionStep(positiveArtistKey = event.artistKey)
            val posGain = if (event.liked) 1.25f else 0.70f * soft.targetP
            replica = MicroAiCrdt.updateArtistDelta(
                localReplica = replica,
                artistKey = event.artistKey,
                addPosW = posGain,
                addAlpha = if (event.liked) 1.2f else 0.7f,
                hourBucketIndex = event.timeContext.hourHistIndex,
                hourWeight = posGain,
                addPlay = true,
                addSkip = false,
            )
        } else {
            repulsionRing.onSessionStep(positiveArtistKey = event.artistKey)
            replica = MicroAiCrdt.updateArtistDelta(
                localReplica = replica,
                artistKey = event.artistKey,
                addPosW = 0.15f,
                addAlpha = 0.20f,
                addPlay = true,
                addSkip = false,
            )
        }

        val eta = learningRate(aggregated.totalSteps)
        val effectiveWeight = soft.sampleWeight * burstDampen

        val itemVec = event.itemVector
        if (itemVec != null &&
            itemVec.size == ArtistVectorMap.DIM &&
            event.vectorEpoch > 0 &&
            event.phaseAtStart != WaveMoodPhase.EXPLORING &&
            effectiveWeight > 1e-5f &&
            !(soft.isSkip && isStrongPositiveArtist)
        ) {
            val curVec = if (
                aggregated.tasteVectorEpoch == event.vectorEpoch &&
                aggregated.tasteVector.size == ArtistVectorMap.DIM
            ) {
                aggregated.tasteVector
            } else {
                FloatArray(ArtistVectorMap.DIM)
            }
            var dot = 0f
            for (i in 0 until ArtistVectorMap.DIM) {
                dot += curVec[i] * itemVec[i]
            }
            val errV = sigmoid(dot) - soft.targetP
            val etaV = (eta * 1.15f).coerceIn(0.015f, 0.08f)
            val stepVec = FloatArray(ArtistVectorMap.DIM) { i ->
                -etaV * effectiveWeight * errV * itemVec[i] - etaV * TASTE_VECTOR_L2_LAMBDA * curVec[i]
            }
            replica = MicroAiCrdt.applyTasteVectorStep(
                localReplica = replica,
                aggregated = aggregated,
                vectorEpoch = event.vectorEpoch,
                stepVec = stepVec,
            )
        }

        val x = event.featuresBeforePlay
        if (!event.updateFeatureWeights ||
            x == null ||
            x.size != MicroAiWeightSpec.FEATURE_COUNT ||
            soft.sampleWeight <= 1e-5f
        ) {
            return MicroAiLearnResult(
                updatedReplica = replica,
                trainedWeights = false,
                enteredRepulsionRing = enteredRing,
                autoplayStreakAfter = nextAutoplayStreak,
                target = soft,
            )
        }

        val activeMask = BooleanArray(MicroAiWeightSpec.FEATURE_COUNT) { k ->
            MicroAiWeightSpec.isFeatureActive(k, event.mode, event.phaseAtStart, event.isFocusedArtist)
        }
        val effWeights = FloatArray(MicroAiWeightSpec.FEATURE_COUNT) { k ->
            if (!activeMask[k]) {
                0f
            } else {
                MicroAiWeightSpec.effectiveWeight(
                    index = k,
                    mode = event.mode,
                    phase = event.phaseAtStart,
                    isFocusedArtist = event.isFocusedArtist,
                    deltaW = aggregated.deltaWeights[k],
                    featureValue = x[k],
                )
            }
        }
        var z = MicroAiWeightSpec.PRIOR_BIAS + aggregated.bias
        for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
            if (activeMask[k]) z += effWeights[k] * x[k]
        }
        val predP = sigmoid(z)
        val err = predP - soft.targetP

        // Compare opposite outcomes within the same session to cancel out transient session mood shifts.
        val pairwiseRawStep = FloatArray(MicroAiWeightSpec.FEATURE_COUNT)
        if ((soft.isPositive || soft.isSkip) && recentSessionOutcomes.isNotEmpty()) {
            var matchedPairs = 0
            for (idx in recentSessionOutcomes.lastIndex downTo 0) {
                val opp = recentSessionOutcomes[idx]
                if (opp.mode != event.mode ||
                    opp.phase != event.phaseAtStart ||
                    opp.isFocusedArtist != event.isFocusedArtist ||
                    opp.features.size != MicroAiWeightSpec.FEATURE_COUNT
                ) continue
                if (opp.isPositive == soft.isPositive) continue
                val xPos = if (soft.isPositive) x else opp.features
                val xNeg = if (soft.isPositive) opp.features else x
                var deltaZ = 0f
                for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
                    if (activeMask[k]) deltaZ += effWeights[k] * (xPos[k] - xNeg[k])
                }
                val rankErr = sigmoid(deltaZ) - 1.0f
                val pairWeight = PAIRWISE_WEIGHT_SCALE * minOf(soft.sampleWeight, opp.sampleWeight) * burstDampen
                for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
                    if (!activeMask[k]) continue
                    if (k == MicroAiWeightSpec.IDX_SCRIPT_COMFORT && x[k] >= 0f) continue
                    pairwiseRawStep[k] += -eta * pairWeight * rankErr * (xPos[k] - xNeg[k])
                }
                matchedPairs++
                if (matchedPairs >= 2) break
            }
        }

        val isExploringSkip = event.phaseAtStart == WaveMoodPhase.EXPLORING && soft.isSkip
        val biasSkipScale = if (isExploringSkip) 0.25f else 1.0f
        val stepBias = -eta * effectiveWeight * err * biasSkipScale - eta * L2_LAMBDA * aggregated.bias
        val stepW = FloatArray(MicroAiWeightSpec.FEATURE_COUNT)
        for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
            if (!activeMask[k]) continue
            // Avoid letting a constant comfortable-script feature absorb the global skip-rate bias.
            if (k == MicroAiWeightSpec.IDX_SCRIPT_COMFORT && x[k] >= 0f) continue
            val l2Step = -eta * L2_LAMBDA * aggregated.deltaWeights[k]
            if (isExploringSkip) {
                stepW[k] = l2Step
                continue
            }
            // Project loss gradient at invariant clamp boundaries so dead-zone windup cannot accumulate,
            // while keeping the L2 spring gently pulling deltaW back toward prior.
            val rawLossStep = -eta * effectiveWeight * err * x[k] + pairwiseRawStep[k]
            val projectedLossStep = MicroAiWeightSpec.projectLossStep(
                index = k,
                mode = event.mode,
                phase = event.phaseAtStart,
                isFocusedArtist = event.isFocusedArtist,
                curDelta = aggregated.deltaWeights[k],
                lossStep = rawLossStep,
                featureValue = x[k],
            )
            stepW[k] = projectedLossStep + l2Step
        }

        replica = MicroAiCrdt.applyWeightStepWithAntiWindup(
            localReplica = replica,
            aggregated = aggregated,
            stepBias = stepBias,
            stepWeights = stepW,
            activeMask = activeMask,
        )
        return MicroAiLearnResult(
            updatedReplica = replica,
            trainedWeights = true,
            enteredRepulsionRing = enteredRing,
            autoplayStreakAfter = nextAutoplayStreak,
            target = soft,
        )
    }

    private fun sigmoid(z: Float): Float {
        val clamped = z.coerceIn(-20f, 20f).toDouble()
        return (1.0 / (1.0 + exp(-clamped))).toFloat()
    }
}

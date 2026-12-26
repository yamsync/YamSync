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
    const val L2_LAMBDA: Float = 0.02f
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

        var replica = localReplica
        var enteredRing = false
        if (soft.isSkip) {
            enteredRing = repulsionRing.recordSkip(
                artistKey = event.artistKey,
                artistSlot = event.artistSlot,
                artistAffinity = event.artistAffinityBeforePlay,
                explicitNotInMood = false,
            )
            replica = MicroAiCrdt.updateArtistDelta(
                localReplica = replica,
                artistKey = event.artistKey,
                addNegW = if (event.listenedMs < 15_000L) 0.50f else 0.25f,
                addBeta = if (event.listenedMs < 15_000L) 0.80f else 0.40f,
                addPlay = true,
                addSkip = true,
            )
        } else if (soft.isPositive) {
            repulsionRing.onSessionStep()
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
            repulsionRing.onSessionStep()
            replica = MicroAiCrdt.updateArtistDelta(
                localReplica = replica,
                artistKey = event.artistKey,
                addPosW = 0.15f,
                addAlpha = 0.20f,
                addPlay = true,
                addSkip = false,
            )
        }

        val x = event.featuresBeforePlay
        if (x == null || x.size != MicroAiWeightSpec.FEATURE_COUNT || soft.sampleWeight <= 1e-5f) {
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
        var z = MicroAiWeightSpec.PRIOR_BIAS + aggregated.bias
        for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
            if (!activeMask[k]) continue
            val wEff = MicroAiWeightSpec.effectiveWeight(
                index = k,
                mode = event.mode,
                phase = event.phaseAtStart,
                isFocusedArtist = event.isFocusedArtist,
                deltaW = aggregated.deltaWeights[k],
                featureValue = x[k],
            )
            z += wEff * x[k]
        }
        val predP = sigmoid(z)
        val err = predP - soft.targetP
        val eta = learningRate(aggregated.totalSteps)
        // Dampen rapid consecutive skip bursts (e.g. skipping 5 tracks in 10s while changing mood)
        // so transient channel-surfing does not collapse global feature weights.
        val burstDampen = if (soft.isSkip && rapidSkipBurstCount > 0) {
            1.0f / (1.0f + 0.75f * rapidSkipBurstCount)
        } else {
            1.0f
        }
        val effectiveWeight = soft.sampleWeight * burstDampen

        val biasSkipScale = if (event.phaseAtStart == WaveMoodPhase.EXPLORING && soft.isSkip) 0.25f else 1.0f
        val stepBias = -eta * effectiveWeight * err * biasSkipScale - eta * L2_LAMBDA * aggregated.bias
        val stepW = FloatArray(MicroAiWeightSpec.FEATURE_COUNT)
        for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
            if (!activeMask[k]) continue
            // Avoid letting a constant comfortable-script feature absorb the global skip-rate bias.
            if (k == MicroAiWeightSpec.IDX_SCRIPT_COMFORT && x[k] >= 0f) continue
            // Project loss gradient at invariant clamp boundaries so dead-zone windup cannot accumulate,
            // while keeping the L2 spring gently pulling deltaW back toward prior.
            val rawLossStep = -eta * effectiveWeight * err * x[k]
            val projectedLossStep = MicroAiWeightSpec.projectLossStep(
                index = k,
                mode = event.mode,
                phase = event.phaseAtStart,
                isFocusedArtist = event.isFocusedArtist,
                curDelta = aggregated.deltaWeights[k],
                lossStep = rawLossStep,
                featureValue = x[k],
            )
            val l2Step = -eta * L2_LAMBDA * aggregated.deltaWeights[k]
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

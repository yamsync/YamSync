package io.github.audiz.wave.microai

import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.UserCollectionTasteBundle
import kotlinx.serialization.Serializable
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

@Serializable
internal data class MicroAiArtistDelta(
    val posW: Float = 0f,
    val negW: Float = 0f,
    val alpha: Float = 0f,
    val beta: Float = 0f,
    val hourHist: List<Float> = emptyList(), // 8 floats: weekday[0..3] + weekend[4..7]
)

@Serializable
internal data class MicroAiDiversityCounter(
    val freshPos: Float = 0f,
    val freshSkip: Float = 0f,
    val repeatPos: Float = 0f,
    val repeatSkip: Float = 0f,
) {
    val totalTrials: Float get() = freshPos + freshSkip + repeatPos + repeatSkip
}

@Serializable
internal data class MicroAiDeviceReplica(
    val seq: Long = 0L,
    val stepCount: Long = 0L,
    val playCount: Long = 0L,
    val skipCount: Long = 0L,
    val deltaBias: Float = 0f,
    val deltaWeights: List<Float> = List(MicroAiWeightSpec.FEATURE_COUNT) { 0f },
    val artistDeltas: Map<String, MicroAiArtistDelta> = emptyMap(),
    val tasteVectorEpoch: Int = 0,
    val tasteVector: List<Float> = emptyList(),
    val familyDiversity: Map<Int, MicroAiDiversityCounter> = emptyMap(),
)

@Serializable
internal data class MicroAiTasteModelFile(
    val version: Int = 1,
    val weightsEpoch: Int = 1,
    val localDeviceId: String = "",
    val replicas: Map<String, MicroAiDeviceReplica> = emptyMap(),
)

internal data class AggregatedArtistTaste(
    val posW: Float,
    val negW: Float,
    val alpha: Float,
    val beta: Float,
    val hourHist: FloatArray, // length 8
)

internal data class AggregatedTasteModel(
    val bias: Float,
    val deltaWeights: FloatArray,
    val totalSteps: Long,
    val totalPlays: Long,
    val totalSkips: Long,
    val artistTaste: Map<String, AggregatedArtistTaste>,
    val tasteVectorEpoch: Int = 0,
    val tasteVector: FloatArray = FloatArray(0),
    val weightsEpoch: Int = 0,
    val familyDiversity: Map<Int, MicroAiDiversityCounter> = emptyMap(),
) {
    val userSkipRate: Float
        get() = ((totalSkips.toFloat() + 10f * 0.35f) / (totalPlays.toFloat() + 10f)).coerceIn(0.05f, 0.90f)

    fun resolvedDiversityPreference(familyId: Int): Float? {
        val globalCounter = familyDiversity[0]
        val globalPref = globalCounter?.takeIf { it.totalTrials >= 4f }?.let(::diversityPrefFromCounter)
        val famCounter = if (familyId > 0) familyDiversity[familyId] else null
        if (famCounter != null && famCounter.totalTrials >= 3f) {
            val famPref = diversityPrefFromCounter(famCounter)
            val base = globalPref ?: 0.50f
            val weight = (famCounter.totalTrials / (famCounter.totalTrials + 6f)).coerceIn(0f, 0.85f)
            return (base * (1f - weight) + famPref * weight).coerceIn(0.12f, 0.88f)
        }
        return globalPref
    }

    private fun diversityPrefFromCounter(c: MicroAiDiversityCounter): Float {
        val freshRate = (c.freshPos + 1.5f) / (c.freshPos + c.freshSkip + 3.0f)
        val repeatRate = (c.repeatPos + 2.0f) / (c.repeatPos + c.repeatSkip + 3.0f)
        return (0.50f + (freshRate - repeatRate) * 0.90f).coerceIn(0.12f, 0.88f)
    }
}

internal data class TasteCluster(
    val index: Int,
    val medoidSlot: Int,
    val anchorSlots: IntArray,
    val label: String,
    val weight: Float,
    val alpha: Float,
    val beta: Float,
    val hourHist: FloatArray, // normalized probability across 8 weekday/weekend x 4-part buckets
    val familyId: Int = 0,
    val likesCount: Int = 0,
) {
    val meanPreference: Float get() = alpha / (alpha + beta)
}

internal data class TasteClusterSnapshot(
    val basisEpoch: Int,
    val clusters: List<TasteCluster>,
    val dislikedSlots: IntArray,
    val scriptComfortByClass: Map<ScriptClass, Float>,
) {
    companion object {
        val EMPTY = TasteClusterSnapshot(
            basisEpoch = 0,
            clusters = emptyList(),
            dislikedSlots = IntArray(0),
            scriptComfortByClass = emptyMap(),
        )
    }
}

internal data class ThompsonClusterPick(
    val cluster: TasteCluster,
    val sampledValue: Float,
    val propensity: Float,
)

internal data class LikesWarmStartSlot(
    val slot: Int,
    val posW: Float,
    val alphaDelta: Float,
    val likeCount: Int = 0,
)

internal data class LikesWarmStartBase(
    val basisEpoch: Int,
    val mapVersion: Int,
    val likesVersion: Long,
    val collectionVersion: Long = 0L,
    val dayBucket: Long,
    val slots: List<LikesWarmStartSlot>,
    val scriptWeights: Map<ScriptClass, Float>,
)

internal object MicroAiCrdt {
    const val CURRENT_WEIGHTS_EPOCH: Int = 7
    const val HOUR_HIST_BUCKETS: Int = 8
    const val MAX_CLUSTERS: Int = 64
    const val CORE_CLUSTER_MIN_LIKES: Int = 2
    const val LEGACY_DUPLICATE_STORM_POS_THRESHOLD: Float = 15.0f
    internal const val MAX_SINGLE_ARTIST_POS_W: Float = 6.0f
    internal const val MAX_TASTE_VECTOR_NORM: Float = 2.5f
    private const val MAX_CLUSTER_SAMPLE_EVIDENCE: Float = 8.0f
    private const val MAX_SINGLE_ARTIST_TRIAL_DELTA: Float = 4.0f
    private const val MAX_TRACKED_ARTISTS_PER_REPLICA: Int = 1_500
    private const val MAX_DIVERSITY_TRIALS_PER_BUCKET: Float = 120.0f
    private const val DIVERSITY_DECAY_THRESHOLD: Float = 100.0f

    fun mergeReplicas(
        local: Map<String, MicroAiDeviceReplica>,
        incoming: Map<String, MicroAiDeviceReplica>,
    ): Pair<Map<String, MicroAiDeviceReplica>, Int> {
        val merged = LinkedHashMap<String, MicroAiDeviceReplica>(local.size + incoming.size)
        merged.putAll(local)
        var updatedCount = 0
        for ((deviceId, remoteReplica) in incoming) {
            if (deviceId.isBlank()) continue
            val current = merged[deviceId]
            if (current == null || remoteReplica.seq > current.seq) {
                merged[deviceId] = sanitizeReplica(remoteReplica)
                updatedCount++
            }
        }
        return merged to updatedCount
    }

    fun sanitizeReplica(replica: MicroAiDeviceReplica): MicroAiDeviceReplica {
        val fixedW = List(MicroAiWeightSpec.FEATURE_COUNT) { idx ->
            replica.deltaWeights.getOrNull(idx)?.takeIf { it.isFinite() } ?: 0f
        }
        val fixedBias = replica.deltaBias.takeIf { it.isFinite() } ?: 0f
        val trimmedArtists = if (replica.artistDeltas.size > MAX_TRACKED_ARTISTS_PER_REPLICA) {
            replica.artistDeltas.entries
                .sortedByDescending { it.value.posW + it.value.negW + it.value.alpha + it.value.beta }
                .take(MAX_TRACKED_ARTISTS_PER_REPLICA)
                .associate { it.key to sanitizeArtistDelta(it.value) }
        } else {
            replica.artistDeltas.mapValues { sanitizeArtistDelta(it.value) }
        }
        val fixedVecEpoch = replica.tasteVectorEpoch.coerceAtLeast(0)
        val fixedVec = if (fixedVecEpoch > 0 && replica.tasteVector.size == ArtistVectorMap.DIM) {
            val cleaned = FloatArray(ArtistVectorMap.DIM) { idx ->
                replica.tasteVector[idx].takeIf { it.isFinite() } ?: 0f
            }
            clampVectorNormInPlace(cleaned, MAX_TASTE_VECTOR_NORM)
            cleaned.toList()
        } else {
            emptyList()
        }
        val cleanedDiversity = LinkedHashMap<Int, MicroAiDiversityCounter>(replica.familyDiversity.size)
        for ((famId, counter) in replica.familyDiversity) {
            if (famId !in 0..32) continue
            val clean = sanitizeDiversityCounter(counter)
            if (clean.totalTrials > 0f) {
                cleanedDiversity[famId] = clean
            }
        }
        return replica.copy(
            seq = replica.seq.coerceAtLeast(0L),
            stepCount = replica.stepCount.coerceAtLeast(0L),
            playCount = replica.playCount.coerceAtLeast(0L),
            skipCount = replica.skipCount.coerceAtLeast(0L),
            deltaBias = fixedBias,
            deltaWeights = fixedW,
            artistDeltas = trimmedArtists,
            tasteVectorEpoch = if (fixedVec.isNotEmpty()) fixedVecEpoch else 0,
            tasteVector = fixedVec,
            familyDiversity = cleanedDiversity,
        )
    }

    private fun sanitizeDiversityCounter(c: MicroAiDiversityCounter): MicroAiDiversityCounter {
        val fp = (c.freshPos.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f)
        val fs = (c.freshSkip.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f)
        val rp = (c.repeatPos.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f)
        val rs = (c.repeatSkip.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f)
        val total = fp + fs + rp + rs
        return if (total > MAX_DIVERSITY_TRIALS_PER_BUCKET) {
            val scale = MAX_DIVERSITY_TRIALS_PER_BUCKET / total
            MicroAiDiversityCounter(fp * scale, fs * scale, rp * scale, rs * scale)
        } else {
            MicroAiDiversityCounter(fp, fs, rp, rs)
        }
    }

    fun updateFamilyDiversity(
        localReplica: MicroAiDeviceReplica,
        familyId: Int,
        isFreshArtist: Boolean,
        isRepeatCore: Boolean,
        isPositive: Boolean,
    ): MicroAiDeviceReplica {
        if (!isFreshArtist && !isRepeatCore) return localReplica
        val nextMap = LinkedHashMap<Int, MicroAiDiversityCounter>(localReplica.familyDiversity)
        fun bump(bucketKey: Int) {
            val prev = nextMap[bucketKey] ?: MicroAiDiversityCounter()
            val updated = MicroAiDiversityCounter(
                freshPos = prev.freshPos + if (isFreshArtist && isPositive) 1f else 0f,
                freshSkip = prev.freshSkip + if (isFreshArtist && !isPositive) 1f else 0f,
                repeatPos = prev.repeatPos + if (isRepeatCore && isPositive) 1f else 0f,
                repeatSkip = prev.repeatSkip + if (isRepeatCore && !isPositive) 1f else 0f,
            )
            // Keep recent listening habits responsive over time by gently decaying oversized buckets.
            nextMap[bucketKey] = if (updated.totalTrials > DIVERSITY_DECAY_THRESHOLD) {
                MicroAiDiversityCounter(
                    freshPos = updated.freshPos * 0.85f,
                    freshSkip = updated.freshSkip * 0.85f,
                    repeatPos = updated.repeatPos * 0.85f,
                    repeatSkip = updated.repeatSkip * 0.85f,
                )
            } else {
                updated
            }
        }
        bump(0)
        if (familyId in 1..32) {
            bump(familyId)
        }
        return localReplica.copy(
            seq = localReplica.seq + 1L,
            familyDiversity = nextMap,
        )
    }

    private fun sanitizeArtistDelta(d: MicroAiArtistDelta): MicroAiArtistDelta {
        val hist = if (d.hourHist.isEmpty()) emptyList() else List(HOUR_HIST_BUCKETS) { idx ->
            (d.hourHist.getOrNull(idx)?.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f)
        }
        return MicroAiArtistDelta(
            posW = (d.posW.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f),
            negW = (d.negW.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f),
            alpha = (d.alpha.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f),
            beta = (d.beta.takeIf { it.isFinite() } ?: 0f).coerceAtLeast(0f),
            hourHist = hist,
        )
    }

    fun aggregate(replicas: Map<String, MicroAiDeviceReplica>): AggregatedTasteModel {
        var sumBias = 0f
        val sumW = FloatArray(MicroAiWeightSpec.FEATURE_COUNT)
        var totalSteps = 0L
        var totalPlays = 0L
        var totalSkips = 0L
        val artistAcc = HashMap<String, AggregatedArtistTaste>()
        val diversityAcc = HashMap<Int, MicroAiDiversityCounter>()

        for (rep in replicas.values) {
            sumBias += rep.deltaBias
            for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
                sumW[k] += rep.deltaWeights.getOrNull(k) ?: 0f
            }
            totalSteps += rep.stepCount
            totalPlays += rep.playCount
            totalSkips += rep.skipCount
            for ((famId, counter) in rep.familyDiversity) {
                val prev = diversityAcc[famId]
                diversityAcc[famId] = if (prev == null) {
                    counter
                } else {
                    MicroAiDiversityCounter(
                        freshPos = prev.freshPos + counter.freshPos,
                        freshSkip = prev.freshSkip + counter.freshSkip,
                        repeatPos = prev.repeatPos + counter.repeatPos,
                        repeatSkip = prev.repeatSkip + counter.repeatSkip,
                    )
                }
            }
            for ((artistKey, delta) in rep.artistDeltas) {
                val prev = artistAcc[artistKey]
                if (prev == null) {
                    val hist = FloatArray(HOUR_HIST_BUCKETS) { idx -> delta.hourHist.getOrNull(idx) ?: 0f }
                    artistAcc[artistKey] = AggregatedArtistTaste(
                        posW = delta.posW,
                        negW = delta.negW,
                        alpha = 1f + delta.alpha,
                        beta = 1f + delta.beta,
                        hourHist = hist,
                    )
                } else {
                    val hist = prev.hourHist
                    for (b in 0 until HOUR_HIST_BUCKETS) {
                        hist[b] += delta.hourHist.getOrNull(b) ?: 0f
                    }
                    artistAcc[artistKey] = prev.copy(
                        posW = prev.posW + delta.posW,
                        negW = prev.negW + delta.negW,
                        alpha = prev.alpha + delta.alpha,
                        beta = prev.beta + delta.beta,
                    )
                }
            }
        }

        val clampedBias = sumBias.coerceIn(-MicroAiWeightSpec.MAX_BIAS, MicroAiWeightSpec.MAX_BIAS)
        for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
            sumW[k] = sumW[k].coerceIn(-MicroAiWeightSpec.MAX_DELTA_WEIGHT, MicroAiWeightSpec.MAX_DELTA_WEIGHT)
        }
        val latestVecEpoch = replicas.values.maxOfOrNull { rep ->
            if (rep.tasteVector.size == ArtistVectorMap.DIM) rep.tasteVectorEpoch else 0
        } ?: 0
        val aggTasteVec = if (latestVecEpoch > 0) {
            val acc = FloatArray(ArtistVectorMap.DIM)
            for (rep in replicas.values) {
                if (rep.tasteVectorEpoch == latestVecEpoch && rep.tasteVector.size == ArtistVectorMap.DIM) {
                    for (i in 0 until ArtistVectorMap.DIM) {
                        val v = rep.tasteVector[i]
                        if (v.isFinite()) acc[i] += v
                    }
                }
            }
            clampVectorNormInPlace(acc, MAX_TASTE_VECTOR_NORM)
            acc
        } else {
            FloatArray(0)
        }
        return AggregatedTasteModel(
            bias = clampedBias,
            deltaWeights = sumW,
            totalSteps = totalSteps,
            totalPlays = totalPlays,
            totalSkips = totalSkips,
            artistTaste = artistAcc,
            tasteVectorEpoch = latestVecEpoch,
            tasteVector = aggTasteVec,
            weightsEpoch = CURRENT_WEIGHTS_EPOCH,
            familyDiversity = diversityAcc,
        )
    }

    fun applyTasteVectorStep(
        localReplica: MicroAiDeviceReplica,
        aggregated: AggregatedTasteModel,
        vectorEpoch: Int,
        stepVec: FloatArray,
    ): MicroAiDeviceReplica {
        if (vectorEpoch <= 0 || stepVec.size != ArtistVectorMap.DIM) return localReplica
        val resetEpoch = localReplica.tasteVectorEpoch != vectorEpoch ||
            localReplica.tasteVector.size != ArtistVectorMap.DIM
        val curAgg = if (aggregated.tasteVectorEpoch == vectorEpoch && aggregated.tasteVector.size == ArtistVectorMap.DIM) {
            aggregated.tasteVector
        } else {
            FloatArray(ArtistVectorMap.DIM)
        }
        val targetAgg = FloatArray(ArtistVectorMap.DIM) { i ->
            curAgg[i] + (stepVec[i].takeIf { it.isFinite() } ?: 0f)
        }
        clampVectorNormInPlace(targetAgg, MAX_TASTE_VECTOR_NORM)
        val nextLocal = FloatArray(ArtistVectorMap.DIM) { i ->
            val curLocal = if (resetEpoch) 0f else localReplica.tasteVector[i]
            val applied = targetAgg[i] - curAgg[i]
            curLocal + applied
        }
        clampVectorNormInPlace(nextLocal, MAX_TASTE_VECTOR_NORM)
        return localReplica.copy(
            seq = localReplica.seq + 1L,
            tasteVectorEpoch = vectorEpoch,
            tasteVector = nextLocal.toList(),
        )
    }

    private fun clampVectorNormInPlace(vec: FloatArray, maxNorm: Float) {
        var sumSq = 0.0
        for (v in vec) sumSq += v.toDouble() * v.toDouble()
        val norm = sqrt(sumSq).toFloat()
        if (norm > maxNorm && norm > 1e-6f) {
            val scale = maxNorm / norm
            for (i in vec.indices) vec[i] *= scale
        }
    }

    /**
     * Anti-windup G-counter update: adds only the actually applied clamped delta to the local replica
     * so repeated saturated gradients never accumulate runaway windup.
     */
    fun applyWeightStepWithAntiWindup(
        localReplica: MicroAiDeviceReplica,
        aggregated: AggregatedTasteModel,
        stepBias: Float,
        stepWeights: FloatArray,
        activeMask: BooleanArray,
    ): MicroAiDeviceReplica {
        val appliedBias = (aggregated.bias + stepBias)
            .coerceIn(-MicroAiWeightSpec.MAX_BIAS, MicroAiWeightSpec.MAX_BIAS) - aggregated.bias
        val nextW = MutableList(MicroAiWeightSpec.FEATURE_COUNT) { k ->
            val curLocal = localReplica.deltaWeights.getOrNull(k) ?: 0f
            if (!activeMask[k]) {
                curLocal
            } else {
                val applied = (aggregated.deltaWeights[k] + stepWeights[k])
                    .coerceIn(-MicroAiWeightSpec.MAX_DELTA_WEIGHT, MicroAiWeightSpec.MAX_DELTA_WEIGHT) -
                    aggregated.deltaWeights[k]
                curLocal + applied
            }
        }
        return localReplica.copy(
            seq = localReplica.seq + 1L,
            stepCount = localReplica.stepCount + 1L,
            deltaBias = localReplica.deltaBias + appliedBias,
            deltaWeights = nextW,
        )
    }

    /**
     * Additively folds mutations recorded in memory before `taste_model.json` finished loading
     * onto the loaded local replica, avoiding phantom device IDs and max(seq) data loss.
     */
    fun mergeLocalPendingIntoLoaded(
        loaded: MicroAiDeviceReplica,
        pending: MicroAiDeviceReplica,
    ): MicroAiDeviceReplica {
        if (pending.seq <= 0L) return sanitizeReplica(loaded)
        val combinedWeights = List(MicroAiWeightSpec.FEATURE_COUNT) { k ->
            val a = loaded.deltaWeights.getOrNull(k) ?: 0f
            val b = pending.deltaWeights.getOrNull(k) ?: 0f
            (a + b).coerceIn(-MicroAiWeightSpec.MAX_DELTA_WEIGHT, MicroAiWeightSpec.MAX_DELTA_WEIGHT)
        }
        val combinedArtists = LinkedHashMap<String, MicroAiArtistDelta>(
            loaded.artistDeltas.size + pending.artistDeltas.size,
        )
        combinedArtists.putAll(loaded.artistDeltas)
        for ((artistKey, delta) in pending.artistDeltas) {
            val prev = combinedArtists[artistKey]
            if (prev == null) {
                combinedArtists[artistKey] = sanitizeArtistDelta(delta)
            } else {
                val hist = MutableList(HOUR_HIST_BUCKETS) { idx ->
                    (prev.hourHist.getOrNull(idx) ?: 0f) + (delta.hourHist.getOrNull(idx) ?: 0f)
                }
                combinedArtists[artistKey] = sanitizeArtistDelta(
                    MicroAiArtistDelta(
                        posW = prev.posW + delta.posW,
                        negW = prev.negW + delta.negW,
                        alpha = prev.alpha + delta.alpha,
                        beta = prev.beta + delta.beta,
                        hourHist = if (hist.any { it > 0f }) hist else emptyList(),
                    ),
                )
            }
        }
        val combinedVecEpoch: Int
        val combinedVec: List<Float>
        when {
            pending.tasteVectorEpoch > 0 && pending.tasteVector.size == ArtistVectorMap.DIM &&
                loaded.tasteVectorEpoch == pending.tasteVectorEpoch && loaded.tasteVector.size == ArtistVectorMap.DIM -> {
                combinedVecEpoch = loaded.tasteVectorEpoch
                val acc = FloatArray(ArtistVectorMap.DIM) { i -> loaded.tasteVector[i] + pending.tasteVector[i] }
                clampVectorNormInPlace(acc, MAX_TASTE_VECTOR_NORM)
                combinedVec = acc.toList()
            }
            pending.tasteVectorEpoch > 0 && pending.tasteVector.size == ArtistVectorMap.DIM -> {
                combinedVecEpoch = pending.tasteVectorEpoch
                combinedVec = pending.tasteVector
            }
            else -> {
                combinedVecEpoch = loaded.tasteVectorEpoch
                combinedVec = loaded.tasteVector
            }
        }
        return sanitizeReplica(
            MicroAiDeviceReplica(
                seq = loaded.seq.coerceAtLeast(0L) + pending.seq.coerceAtLeast(0L),
                stepCount = loaded.stepCount.coerceAtLeast(0L) + pending.stepCount.coerceAtLeast(0L),
                playCount = loaded.playCount.coerceAtLeast(0L) + pending.playCount.coerceAtLeast(0L),
                skipCount = loaded.skipCount.coerceAtLeast(0L) + pending.skipCount.coerceAtLeast(0L),
                deltaBias = (loaded.deltaBias + pending.deltaBias)
                    .coerceIn(-MicroAiWeightSpec.MAX_BIAS, MicroAiWeightSpec.MAX_BIAS),
                deltaWeights = combinedWeights,
                artistDeltas = combinedArtists,
                tasteVectorEpoch = combinedVecEpoch,
                tasteVector = combinedVec,
            ),
        )
    }

    fun updateArtistDelta(
        localReplica: MicroAiDeviceReplica,
        artistKey: String,
        addPosW: Float = 0f,
        addNegW: Float = 0f,
        addAlpha: Float = 0f,
        addBeta: Float = 0f,
        hourBucketIndex: Int = -1,
        hourWeight: Float = 0f,
        addPlay: Boolean = false,
        addSkip: Boolean = false,
    ): MicroAiDeviceReplica {
        val nextPlays = localReplica.playCount + if (addPlay) 1L else 0L
        val nextSkips = localReplica.skipCount + if (addSkip) 1L else 0L
        if (artistKey.isBlank()) {
            return localReplica.copy(seq = localReplica.seq + 1L, playCount = nextPlays, skipCount = nextSkips)
        }
        val map = LinkedHashMap(localReplica.artistDeltas)
        val prev = map[artistKey] ?: MicroAiArtistDelta()
        val nextHist = MutableList(HOUR_HIST_BUCKETS) { idx -> prev.hourHist.getOrNull(idx) ?: 0f }
        if (hourBucketIndex in 0 until HOUR_HIST_BUCKETS && hourWeight > 0f && hourWeight.isFinite()) {
            nextHist[hourBucketIndex] += hourWeight
        }
        val hasHist = nextHist.any { it > 0f }
        map[artistKey] = sanitizeArtistDelta(
            MicroAiArtistDelta(
                posW = prev.posW + addPosW,
                negW = prev.negW + addNegW,
                alpha = prev.alpha + addAlpha,
                beta = prev.beta + addBeta,
                hourHist = if (hasHist) nextHist else emptyList(),
            ),
        )
        val boundedMap = if (map.size > MAX_TRACKED_ARTISTS_PER_REPLICA) {
            map.entries
                .sortedByDescending { it.value.posW + it.value.negW + it.value.alpha + it.value.beta }
                .take(MAX_TRACKED_ARTISTS_PER_REPLICA)
                .associateTo(LinkedHashMap(MAX_TRACKED_ARTISTS_PER_REPLICA)) { it.key to it.value }
        } else {
            map
        }
        return localReplica.copy(
            seq = localReplica.seq + 1L,
            playCount = nextPlays,
            skipCount = nextSkips,
            artistDeltas = boundedMap,
        )
    }

    fun buildLikesWarmStart(
        map: ArtistVectorMap,
        likes: List<LikedTrackEntry>,
        nowMs: Long = 0L,
        likesVersion: Long = 0L,
        collectionSignals: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY,
        collectionVersion: Long = 0L,
    ): LikesWarmStartBase {
        class Acc(var posW: Float = 0f, var alphaDelta: Float = 0f, var likeCount: Int = 0)
        val bySlot = LinkedHashMap<Int, Acc>()
        val scriptWeights = HashMap<ScriptClass, Float>()
        val trackLikedSlots = HashSet<Int>(likes.size)
        for (entry in likes) {
            val ageDays = if (nowMs > 0L && entry.likedAt > 0L) {
                ((nowMs - entry.likedAt).coerceAtLeast(0L) / 86_400_000f)
            } else {
                0f
            }
            val freshness = if (entry.likedAt > 0L && nowMs > 0L) 0.7f + 1.3f / (1f + ageDays / 45f) else 1.0f
            val script = MicroAiTextClassifier.detectScript("${entry.artist} ${entry.title}")
            scriptWeights[script] = (scriptWeights[script] ?: 0f) + freshness

            val rawArtistField = entry.artist.trim()
            if (rawArtistField.isEmpty()) continue
            // Try matching the full string first so band/artist names containing commas
            // (e.g. "Tyler, The Creator", "Earth, Wind & Fire") do not get split into bogus tokens.
            val wholeSlot = map.findSlotByName(rawArtistField)
            if (wholeSlot >= 0) {
                val acc = bySlot.getOrPut(wholeSlot) { Acc() }
                acc.posW += freshness
                acc.alphaDelta += 0.5f
                acc.likeCount++
                trackLikedSlots.add(wholeSlot)
                continue
            }
            val artistNames = rawArtistField.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            for ((idx, rawName) in artistNames.withIndex()) {
                val slot = map.findSlotByName(rawName)
                if (slot < 0) continue
                val mult = if (idx == 0) 1.0f else 0.45f
                val acc = bySlot.getOrPut(slot) { Acc() }
                acc.posW += freshness * mult
                acc.alphaDelta += 0.5f * mult
                if (idx == 0) {
                    acc.likeCount++
                    trackLikedSlots.add(slot)
                }
            }
        }
        if (collectionSignals.artistSignals.isNotEmpty()) {
            val scriptScale = if (likes.size < 15) 1.0f else 0.4f
            for (sig in collectionSignals.artistSignals) {
                if (sig.weight <= 0f) continue
                val script = MicroAiTextClassifier.detectScript(sig.displayName)
                scriptWeights[script] = (scriptWeights[script] ?: 0f) + sig.weight * scriptScale
                val slot = if (sig.yandexArtistId > 0L) {
                    map.findSlotByYmId(sig.yandexArtistId).takeIf { it >= 0 } ?: map.findSlotByName(sig.displayName)
                } else {
                    map.findSlotByName(sig.displayName)
                }
                if (slot < 0) continue
                val acc = bySlot.getOrPut(slot) { Acc() }
                if (slot in trackLikedSlots) {
                    if (sig.isExplicitlyLiked) {
                        acc.posW = maxOf(acc.posW, sig.weight) + 0.5f
                        acc.alphaDelta += 0.3f
                    }
                } else {
                    acc.posW += sig.weight
                    acc.alphaDelta += if (sig.isExplicitlyLiked) 0.6f else 0.3f
                    if (sig.isExplicitlyLiked) acc.likeCount++
                }
            }
        }
        val slots = bySlot.entries.map { (slot, acc) ->
            LikesWarmStartSlot(slot = slot, posW = acc.posW, alphaDelta = acc.alphaDelta, likeCount = acc.likeCount)
        }
        return LikesWarmStartBase(
            basisEpoch = map.basisEpoch,
            mapVersion = map.version,
            likesVersion = likesVersion,
            collectionVersion = collectionVersion,
            dayBucket = if (nowMs > 0L) nowMs / 86_400_000L else 0L,
            slots = slots,
            scriptWeights = scriptWeights,
        )
    }

    fun rebuildClusters(
        map: ArtistVectorMap,
        aggregated: AggregatedTasteModel,
        likes: List<LikedTrackEntry>,
        hiddenArtistNames: Collection<String> = emptyList(),
        nowMs: Long = 0L,
        precomputedLikesBase: LikesWarmStartBase? = null,
        collectionSignals: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY,
    ): TasteClusterSnapshot {
        val likesBase = precomputedLikesBase?.takeIf {
            it.basisEpoch == map.basisEpoch && it.mapVersion == map.version
        } ?: buildLikesWarmStart(map, likes, nowMs, collectionSignals = collectionSignals)

        data class SlotSignal(
            val slot: Int,
            var posW: Float = 0f,
            var negW: Float = 0f,
            var alpha: Float = 1f,
            var beta: Float = 1f,
            var likeCount: Int = 0,
            val hourHist: FloatArray = FloatArray(HOUR_HIST_BUCKETS),
        )

        val bySlot = LinkedHashMap<Int, SlotSignal>(likesBase.slots.size + aggregated.artistTaste.size)
        val scriptWeights = HashMap<ScriptClass, Float>(likesBase.scriptWeights)

        for (item in likesBase.slots) {
            val sig = bySlot.getOrPut(item.slot) { SlotSignal(item.slot) }
            sig.posW += item.posW
            sig.alpha += item.alphaDelta
            sig.likeCount += item.likeCount
        }

        for ((artistKey, taste) in aggregated.artistTaste) {
            val slot = map.findSlotByName(artistKey)
            if (slot < 0) continue
            val sig = bySlot.getOrPut(slot) { SlotSignal(slot) }
            // Cap per-artist accumulated signal so binge or repeated sessions cannot starve other taste scenes.
            val cappedPos = taste.posW.coerceAtMost(MAX_SINGLE_ARTIST_POS_W)
            sig.posW += cappedPos
            sig.negW += taste.negW
            sig.alpha += (taste.alpha - 1f).coerceIn(0f, MAX_SINGLE_ARTIST_TRIAL_DELTA)
            sig.beta += (taste.beta - 1f).coerceIn(0f, MAX_SINGLE_ARTIST_TRIAL_DELTA)
            for (b in 0 until HOUR_HIST_BUCKETS) {
                sig.hourHist[b] += taste.hourHist[b]
            }
            if (cappedPos > taste.negW) {
                val script = MicroAiTextClassifier.detectScript(artistKey)
                scriptWeights[script] = (scriptWeights[script] ?: 0f) + (cappedPos - taste.negW)
            }
        }

        val dislikedSet = LinkedHashSet<Int>()
        for (name in hiddenArtistNames) {
            val slot = map.findSlotByName(name)
            if (slot >= 0) dislikedSet.add(slot)
        }
        for (sig in bySlot.values) {
            // Explicit likes protect an artist from automatic hard-ban; only explicit hide can ban them.
            if (sig.likeCount > 0) continue
            val strictlySkipped = sig.negW >= 1.5f && sig.posW <= 0.01f
            val stronglyDisliked = sig.negW >= 2.0f && sig.negW > sig.posW * 1.5f
            if (strictlySkipped || stronglyDisliked) {
                dislikedSet.add(sig.slot)
            }
        }

        val positivePool = bySlot.values
            .filter { it.posW > it.negW && it.slot !in dislikedSet }
            .sortedByDescending { it.posW - it.negW }
            .take(250)

        // Greedy medoid clustering using density-normalized localSimilarity (no cross-scene averaging).
        val medoids = ArrayList<SlotSignal>(MAX_CLUSTERS)
        for (cand in positivePool) {
            if (medoids.size >= MAX_CLUSTERS) break
            val tooCloseToExisting = medoids.any { existing ->
                map.localSimilarityToAnchor(cand.slot, existing.slot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD
            }
            if (!tooCloseToExisting) {
                medoids.add(cand)
            }
        }

        val membersByCluster = Array(medoids.size) { ArrayList<SlotSignal>() }
        for (cand in positivePool) {
            var bestIdx = -1
            var bestSim = -1f
            for (ci in medoids.indices) {
                val sim = if (medoids[ci].slot == cand.slot) 1f else map.localSimilarityToAnchor(cand.slot, medoids[ci].slot)
                if (sim > bestSim) {
                    bestSim = sim
                    bestIdx = ci
                }
            }
            if (bestIdx >= 0 && (bestSim >= 0.05f || medoids[bestIdx].slot == cand.slot)) {
                membersByCluster[bestIdx].add(cand)
            }
        }

        val clusters = medoids.mapIndexed { idx, medoid ->
            val members = membersByCluster[idx].ifEmpty { listOf(medoid) }
            val topAnchors = members.sortedByDescending { it.posW }.take(5).map { it.slot }.toIntArray()
            var totalW = 0f
            var sumAlpha = 1f
            var sumBeta = 1f
            var totalLikes = 0
            val hist = FloatArray(HOUR_HIST_BUCKETS)
            for (m in members) {
                val net = (m.posW - m.negW).coerceAtLeast(0.1f)
                totalW += net
                sumAlpha += (m.alpha - 1f).coerceAtLeast(0f)
                sumBeta += (m.beta - 1f).coerceAtLeast(0f)
                totalLikes += m.likeCount
                for (b in 0 until HOUR_HIST_BUCKETS) hist[b] += m.hourHist[b]
            }
            val histSum = hist.sum()
            if (histSum > 0f) {
                val priorPerBucket = 0.25f
                val denom = histSum + priorPerBucket * HOUR_HIST_BUCKETS
                for (b in 0 until HOUR_HIST_BUCKETS) {
                    hist[b] = (hist[b] + priorPerBucket) / denom
                }
            }
            TasteCluster(
                index = idx,
                medoidSlot = medoid.slot,
                anchorSlots = topAnchors,
                label = map.displayName(medoid.slot),
                weight = totalW,
                alpha = sumAlpha.coerceAtLeast(1f),
                beta = sumBeta.coerceAtLeast(1f),
                hourHist = hist,
                familyId = map.familyId(medoid.slot),
                likesCount = totalLikes,
            )
        }

        val totalScriptW = scriptWeights.values.sum()
        val scriptComfort = if (totalScriptW <= 0f) {
            emptyMap()
        } else {
            ScriptClass.entries.associateWith { cls ->
                val share = (scriptWeights[cls] ?: 0f) / totalScriptW
                when {
                    share >= 0.12f -> 1.0f
                    share >= 0.03f -> 0.35f
                    cls == ScriptClass.OTHER_NON_LATIN -> -1.0f
                    else -> 0.0f
                }
            }
        }

        return TasteClusterSnapshot(
            basisEpoch = map.basisEpoch,
            clusters = clusters,
            dislikedSlots = dislikedSet.toIntArray(),
            scriptComfortByClass = scriptComfort,
        )
    }

    fun sampleExploreCluster(
        clusters: List<TasteCluster>,
        excludedClusterIndices: Set<Int> = emptySet(),
        excludedMedoidSlots: Set<Int> = emptySet(),
        excludedFamilies: Set<Int> = emptySet(),
        coreOnly: Boolean = false,
        random: Random = Random.Default,
    ): ThompsonClusterPick? {
        val eligible = clusters.filter { cluster ->
            cluster.index !in excludedClusterIndices &&
                cluster.medoidSlot !in excludedMedoidSlots &&
                (cluster.familyId <= 0 || cluster.familyId !in excludedFamilies) &&
                (!coreOnly || cluster.likesCount >= CORE_CLUSTER_MIN_LIKES)
        }
        if (eligible.isEmpty()) return null
        if (eligible.size == 1) {
            return ThompsonClusterPick(eligible[0], eligible[0].meanPreference, 1.0f)
        }
        val draws = FloatArray(eligible.size) { i ->
            drawClusterValue(eligible[i], random)
        }
        var bestIdx = 0
        for (i in 1 until draws.size) {
            if (draws[i] > draws[bestIdx]) bestIdx = i
        }
        val mcTrials = 32
        var wins = 1
        for (t in 0 until mcTrials) {
            var mcBest = 0
            var mcBestVal = -1f
            for (i in eligible.indices) {
                val v = drawClusterValue(eligible[i], random)
                if (v > mcBestVal) {
                    mcBestVal = v
                    mcBest = i
                }
            }
            if (mcBest == bestIdx) wins++
        }
        val propensity = (wins.toFloat() / (mcTrials + 1).toFloat()).coerceIn(0.02f, 1.0f)
        return ThompsonClusterPick(
            cluster = eligible[bestIdx],
            sampledValue = draws[bestIdx],
            propensity = propensity,
        )
    }

    // Cap effective evidence while keeping the posterior mean so mature favorites do not lose variance to 1-like scenes.
    private fun drawClusterValue(cluster: TasteCluster, random: Random): Float {
        val total = cluster.alpha + cluster.beta
        val scale = if (total > MAX_CLUSTER_SAMPLE_EVIDENCE) MAX_CLUSTER_SAMPLE_EVIDENCE / total else 1f
        return sampleBeta(cluster.alpha * scale, cluster.beta * scale, random)
    }

    internal fun sampleBeta(alpha: Float, beta: Float, random: Random): Float {
        val a = alpha.coerceAtLeast(0.1f).toDouble()
        val b = beta.coerceAtLeast(0.1f).toDouble()
        val ga = sampleGamma(a, random)
        val gb = sampleGamma(b, random)
        val denom = ga + gb
        return if (denom <= 1e-12) 0.5f else (ga / denom).toFloat().coerceIn(0f, 1f)
    }

    private fun sampleGamma(shape: Double, random: Random): Double {
        if (shape < 1.0) {
            val u = random.nextDouble().coerceIn(1e-12, 1.0 - 1e-12)
            return sampleGamma(shape + 1.0, random) * exp(ln(u) / shape)
        }
        val d = shape - 1.0 / 3.0
        val c = 1.0 / sqrt(9.0 * d)
        while (true) {
            val z = nextGaussian(random)
            val v0 = 1.0 + c * z
            if (v0 <= 0.0) continue
            val v = v0 * v0 * v0
            val u = random.nextDouble().coerceIn(1e-12, 1.0 - 1e-12)
            if (u < 1.0 - 0.0331 * z * z * z * z) return d * v
            if (ln(u) < 0.5 * z * z + d * (1.0 - v + ln(v))) return d * v
        }
    }

    private fun nextGaussian(random: Random): Double {
        val u1 = random.nextDouble().coerceIn(1e-12, 1.0 - 1e-12)
        val u2 = random.nextDouble()
        return sqrt(-2.0 * ln(u1)) * kotlin.math.cos(2.0 * kotlin.math.PI * u2)
    }
}

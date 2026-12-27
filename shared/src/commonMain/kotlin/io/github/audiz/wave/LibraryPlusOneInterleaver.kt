package io.github.audiz.wave

import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import kotlin.math.roundToInt

internal object LibraryPlusOneInterleaver {
    const val DEFAULT_PLUS_ONE_RATIO: Float = 0.30f

    fun isTrackInUserLibrary(track: FullTrackInfo, snapshot: UserLibrarySnapshot): Boolean {
        val normId = normalizeCanonicalTrackId(track.id)
        if (normId.isNotEmpty() && normId in snapshot.allLibraryTrackIds) return true
        val realNorm = track.realId?.let(::normalizeCanonicalTrackId).orEmpty()
        if (realNorm.isNotEmpty() && realNorm in snapshot.allLibraryTrackIds) return true
        return OurWaveRanker.trackTasteKeys(track).any { it in snapshot.allLibraryTasteKeys }
    }

    fun computePlusOneTargetCount(
        batchSize: Int,
        ratio: Float = DEFAULT_PLUS_ONE_RATIO,
    ): Int {
        if (batchSize <= 1) return 0
        val clampedRatio = ratio.coerceIn(0f, 0.5f)
        val raw = (batchSize * clampedRatio).roundToInt()
        return raw.coerceIn(1, (batchSize / 2).coerceAtLeast(1))
    }

    fun interleave(
        coreTracks: List<FullTrackInfo>,
        plusOneCandidates: List<FullTrackInfo>,
        batchSize: Int,
        ratio: Float = DEFAULT_PLUS_ONE_RATIO,
        similarityBetween: (prevCore: FullTrackInfo, plusOne: FullTrackInfo) -> Float = { _, _ -> 0f },
    ): List<FullTrackInfo> {
        if (batchSize <= 0) return emptyList()
        if (coreTracks.isEmpty()) return plusOneCandidates.take(batchSize)
        if (plusOneCandidates.isEmpty()) return coreTracks.take(batchSize)

        val targetTotal = minOf(batchSize, coreTracks.size + plusOneCandidates.size)
        val desiredPlusOne = computePlusOneTargetCount(targetTotal, ratio)
        val actualPlusOne = minOf(desiredPlusOne, plusOneCandidates.size, (targetTotal - 1).coerceAtLeast(0))
        if (actualPlusOne <= 0) return coreTracks.take(targetTotal)

        val coreCount = minOf(coreTracks.size, targetTotal - actualPlusOne)
        val selectedCore = coreTracks.take(coreCount)
        val remainingPlusOne = plusOneCandidates.toMutableList()
        val result = ArrayList<FullTrackInfo>(targetTotal)

        // Distribute library runs evenly across (actualPlusOne + 1) segments so index 0 is always a library track
        // and no two +1 tracks appear back-to-back.
        var coreIdx = 0
        var plusUsed = 0
        val totalSegments = actualPlusOne + 1
        for (seg in 0 until totalSegments) {
            val remainingCore = coreCount - coreIdx
            val remainingSegments = totalSegments - seg
            val runLen = if (seg == 0 && remainingCore >= 2 && remainingCore >= remainingSegments) {
                maxOf(2, remainingCore / remainingSegments)
            } else {
                (remainingCore / remainingSegments).coerceAtLeast(if (seg < actualPlusOne && remainingCore > 0) 1 else 0)
            }
            val actualRun = minOf(runLen, coreCount - coreIdx)
            repeat(actualRun) {
                result.add(selectedCore[coreIdx++])
            }
            if (seg < actualPlusOne && remainingPlusOne.isNotEmpty() && result.size < targetTotal) {
                val prevTrack = result.lastOrNull()
                val bestIdx = pickBestContextualPlusOneIndex(
                    prevTrack = prevTrack,
                    pool = remainingPlusOne,
                    similarityBetween = similarityBetween,
                )
                result.add(remainingPlusOne.removeAt(bestIdx))
                plusUsed++
            }
        }

        while (coreIdx < coreCount && result.size < targetTotal) {
            result.add(selectedCore[coreIdx++])
        }
        while (plusUsed < actualPlusOne && remainingPlusOne.isNotEmpty() && result.size < targetTotal) {
            result.add(remainingPlusOne.removeAt(0))
            plusUsed++
        }
        return result
    }

    private fun pickBestContextualPlusOneIndex(
        prevTrack: FullTrackInfo?,
        pool: List<FullTrackInfo>,
        similarityBetween: (prevCore: FullTrackInfo, plusOne: FullTrackInfo) -> Float,
    ): Int {
        if (prevTrack == null || pool.size <= 1) return 0
        val prevArtist = normalizeTrackTastePart(prevTrack.artists.firstOrNull()?.name.orEmpty())
        var bestIdx = 0
        var bestScore = Float.NEGATIVE_INFINITY
        val maxRank = (pool.size - 1).coerceAtLeast(1).toFloat()
        for (i in pool.indices) {
            val cand = pool[i]
            val rankPrior = (1f - i / maxRank) * 0.45f
            val sim = similarityBetween(prevTrack, cand).coerceIn(0f, 1f)
            val candArtist = normalizeTrackTastePart(cand.artists.firstOrNull()?.name.orEmpty())
            val sameArtistBackToBackPenalty = if (prevArtist.isNotEmpty() && candArtist == prevArtist) -0.35f else 0f
            val score = sim * 1.25f + rankPrior + sameArtistBackToBackPenalty
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        return bestIdx
    }
}

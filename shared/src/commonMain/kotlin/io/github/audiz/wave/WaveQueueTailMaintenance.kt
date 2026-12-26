package io.github.audiz.wave

import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.microai.ArtistNameNormalizer
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.SessionRepulsionRing

internal object WaveQueueTailMaintenance {

    fun findRecommendedNextIndex(
        tracks: List<FullTrackInfo>,
        start: Int,
        currentId: String? = null,
        isRecentRepeat: (FullTrackInfo) -> Boolean,
        shouldSkipTrack: ((FullTrackInfo) -> Boolean)?,
    ): Int? {
        val firstEligible = (start until tracks.size).firstOrNull {
            val track = tracks[it]
            track.id != currentId && !isRecentRepeat(track)
        } ?: return null

        val shouldSkip = shouldSkipTrack ?: return firstEligible
        if (!shouldSkip(tracks[firstEligible])) return firstEligible
        return (firstEligible + 1 until minOf(firstEligible + 5, tracks.size)).firstOrNull {
            val track = tracks[it]
            track.id != currentId && !isRecentRepeat(track) && !shouldSkip(track)
        } ?: firstEligible
    }

    fun dropOriginSeedFromTail(
        tracks: MutableList<FullTrackInfo>,
        currentIndex: Int,
        originSeedId: String,
        originSeedFor: (String) -> String?,
    ): Int {
        val start = (currentIndex + 1).coerceAtMost(tracks.size)
        if (start >= tracks.size) return 0
        var removed = 0
        for (i in tracks.lastIndex downTo start) {
            if (originSeedFor(tracks[i].id) == originSeedId) {
                tracks.removeAt(i)
                removed++
            }
        }
        return removed
    }

    fun pruneRejectedTracksFromTail(
        tracks: MutableList<FullTrackInfo>,
        currentIndex: Int,
        cooledArtists: Set<String>,
        rejectedSeeds: Set<String>,
        originSeedFor: (String) -> String?,
    ): Int {
        val start = (currentIndex + 1).coerceAtMost(tracks.size)
        if (start >= tracks.size) return 0
        if (cooledArtists.isEmpty() && rejectedSeeds.isEmpty()) return 0
        var removed = 0
        for (i in tracks.lastIndex downTo start) {
            val candidate = tracks[i]
            val primaryArtist = candidate.artists.firstOrNull()?.name
                ?.let { normalizeTrackTastePart(it) }
                .orEmpty()
            val isCooledArtist = primaryArtist.isNotEmpty() && primaryArtist in cooledArtists
            val isRejectedSeed = rejectedSeeds.isNotEmpty() &&
                originSeedFor(candidate.id)?.let { it in rejectedSeeds } == true
            if (isCooledArtist || isRejectedSeed) {
                tracks.removeAt(i)
                removed++
            }
        }
        return removed
    }

    fun pruneSimilarTracksFromTail(
        tracks: MutableList<FullTrackInfo>,
        currentIndex: Int,
        skippedSlot: Int,
        skippedArtistKey: String,
        skippedTrackId: String?,
        positiveAnchors: List<FullTrackInfo>,
        artistMap: ArtistVectorMap?,
        repulsionRing: SessionRepulsionRing,
        resolveTrackVector: (String) -> FloatArray?,
        isTrackCurrentlyLiked: (FullTrackInfo) -> Boolean,
    ): Int {
        val skippedVec = skippedTrackId?.let(resolveTrackVector)
        if (artistMap == null && skippedArtistKey.isBlank() && skippedVec == null) return 0
        val start = (currentIndex + 1).coerceAtMost(tracks.size)
        if (start >= tracks.size) return 0
        val protectedSlots = HashSet<Int>()
        val protectedKeys = HashSet<String>()
        for (anc in positiveAnchors) {
            val ancRaw = anc.artists.firstOrNull()?.name.orEmpty()
            val ancKey = ArtistNameNormalizer.normalizeArtistMatchKey(ancRaw)
            if (ancKey.isNotEmpty()) protectedKeys.add(ancKey)
            artistMap?.resolveTrackSlots(anc.artists, ancRaw)?.primarySlot?.takeIf { it >= 0 }?.let { protectedSlots.add(it) }
        }
        val trackTwinThreshold = artistMap?.thresholds?.twin ?: 0.88f
        val normSkippedKey = ArtistNameNormalizer.normalizeArtistMatchKey(skippedArtistKey)
        var removed = 0
        for (i in tracks.lastIndex downTo start) {
            val cand = tracks[i]
            val rawName = cand.artists.firstOrNull()?.name.orEmpty()
            val allNames = if (cand.artists.size > 1) cand.artists.map { it.name } else emptyList()
            val candSlots = artistMap?.resolveTrackSlots(cand.artists, rawName)
            val candKey = ArtistNameNormalizer.normalizeArtistMatchKey(rawName)
            val isExactSkip = skippedArtistKey.isNotBlank() && (
                candKey == normSkippedKey ||
                    allNames.any { ArtistNameNormalizer.normalizeArtistMatchKey(it) == normSkippedKey }
                )
            if (!isExactSkip && isTrackCurrentlyLiked(cand)) continue
            val isProtected = (candSlots != null && candSlots.primarySlot in protectedSlots) ||
                (candKey.isNotEmpty() && candKey in protectedKeys)
            val isTrackVectorTwin = if (!isProtected && skippedVec != null) {
                val candVec = resolveTrackVector(cand.id)
                candVec != null && dotProduct(skippedVec, candVec) >= trackTwinThreshold
            } else {
                false
            }
            if (isTrackVectorTwin || repulsionRing.isImmediateTwinOf(
                    map = artistMap,
                    skippedSlot = skippedSlot,
                    skippedArtistKey = skippedArtistKey,
                    candidateSlots = candSlots,
                    candidateArtistKey = rawName,
                    candidateAllArtistKeys = allNames,
                    protectedSlots = protectedSlots,
                    protectedArtistKeys = protectedKeys,
                )
            ) {
                tracks.removeAt(i)
                removed++
            }
        }
        return removed
    }

    fun boostSimilarTracksInTail(
        tracks: MutableList<FullTrackInfo>,
        currentIndex: Int,
        likedTrack: FullTrackInfo,
        subgenreThreshold: Float,
        resolveTrackVector: (String) -> FloatArray?,
    ): Boolean {
        val likedVec = resolveTrackVector(likedTrack.id) ?: return false
        val start = (currentIndex + 2).coerceAtMost(tracks.size)
        if (start >= tracks.size) return false
        val scored = ArrayList<Pair<Int, Float>>()
        for (i in start until tracks.size) {
            val candVec = resolveTrackVector(tracks[i].id) ?: continue
            val sim = dotProduct(likedVec, candVec)
            if (sim >= subgenreThreshold) {
                scored.add(i to sim)
            }
        }
        if (scored.isEmpty()) return false
        val bestIndices = scored.sortedByDescending { it.second }.take(2).map { it.first }.sortedDescending()
        val promoted = ArrayList<FullTrackInfo>(bestIndices.size)
        for (idx in bestIndices) {
            promoted.add(tracks.removeAt(idx))
        }
        val insertAt = (currentIndex + 1).coerceAtMost(tracks.size)
        for (track in promoted) {
            tracks.add(insertAt, track)
        }
        return true
    }

    fun dotProduct(a: FloatArray, b: FloatArray): Float {
        val len = minOf(a.size, b.size)
        var acc = 0f
        for (i in 0 until len) {
            acc += a[i] * b[i]
        }
        return acc
    }
}

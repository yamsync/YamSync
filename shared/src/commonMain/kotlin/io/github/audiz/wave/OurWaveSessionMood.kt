package io.github.audiz.wave

import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo

enum class WaveMoodPhase {
    EXPLORING,
    LOCKED,
}

enum class TrackListenVerdict {
    SKIP_NOT_IN_MOOD,
    NEUTRAL,
    POSITIVE_VIBE,
}

data class SessionMoodAction(
    val shouldRebuildTail: Boolean = false,
    val dropOriginSeedId: String? = null,
    val reason: String? = null,
)

data class OurWaveSessionSnapshot(
    val phase: WaveMoodPhase = WaveMoodPhase.EXPLORING,
    val positiveAnchors: List<FullTrackInfo> = emptyList(),
    val softAttentionAnchors: List<FullTrackInfo> = emptyList(),
    val rejectedSeedIds: Set<String> = emptySet(),
    val cooledGenres: Set<String> = emptySet(),
    val lockedGenres: Set<String> = emptySet(),
    val lockedYears: List<Int> = emptyList(),
) {
    companion object {
        val EMPTY = OurWaveSessionSnapshot()
    }
}

fun classifyTrackListen(
    listenedMs: Long,
    durationMs: Long,
    completed: Boolean,
    liked: Boolean = false,
): TrackListenVerdict {
    if (liked || completed) return TrackListenVerdict.POSITIVE_VIBE
    val safeListened = listenedMs.coerceAtLeast(0L)
    if (durationMs > 0L) {
        val ratio = safeListened.toDouble() / durationMs.toDouble()
        if (ratio >= 0.65) return TrackListenVerdict.POSITIVE_VIBE
        val skipCutoffMs = minOf(65_000L, (durationMs * 0.40).toLong().coerceAtLeast(15_000L))
        if (safeListened < skipCutoffMs) return TrackListenVerdict.SKIP_NOT_IN_MOOD
        return TrackListenVerdict.NEUTRAL
    }
    return when {
        safeListened >= 90_000L -> TrackListenVerdict.POSITIVE_VIBE
        safeListened < 60_000L -> TrackListenVerdict.SKIP_NOT_IN_MOOD
        else -> TrackListenVerdict.NEUTRAL
    }
}

internal class OurWaveSessionMood {
    var phase: WaveMoodPhase = WaveMoodPhase.EXPLORING
        private set
    var consecutiveMoodSkips: Int = 0
        private set

    private val positiveAnchors = ArrayDeque<FullTrackInfo>()
    private val softAttentionAnchors = ArrayDeque<FullTrackInfo>()
    private val trackOriginSeeds = HashMap<String, String>()
    private val seedSkipCounts = HashMap<String, Int>()
    private val rejectedSeedIds = LinkedHashSet<String>()
    private val cooledGenres = LinkedHashSet<String>()
    private val lockedGenres = LinkedHashSet<String>()
    private val lockedYears = ArrayDeque<Int>()

    fun reset() {
        phase = WaveMoodPhase.EXPLORING
        consecutiveMoodSkips = 0
        positiveAnchors.clear()
        softAttentionAnchors.clear()
        trackOriginSeeds.clear()
        seedSkipCounts.clear()
        rejectedSeedIds.clear()
        cooledGenres.clear()
        lockedGenres.clear()
        lockedYears.clear()
    }

    fun registerBatchOrigins(origins: Map<String, String>) {
        if (origins.isEmpty()) return
        for ((trackId, seedId) in origins) {
            val normTrack = normalizeCanonicalTrackId(trackId)
            if (normTrack.isNotEmpty() && seedId.isNotBlank()) {
                trackOriginSeeds[normTrack] = seedId
            }
        }
        if (trackOriginSeeds.size > MAX_TRACKED_ORIGINS) {
            val toDrop = trackOriginSeeds.size - MAX_TRACKED_ORIGINS
            val iterator = trackOriginSeeds.keys.iterator()
            repeat(toDrop) {
                if (iterator.hasNext()) {
                    iterator.next()
                    iterator.remove()
                }
            }
        }
    }

    fun originSeedFor(trackId: String): String? =
        trackOriginSeeds[normalizeCanonicalTrackId(trackId)]

    fun onTrackLiked(track: FullTrackInfo): SessionMoodAction =
        applyPositiveVibe(track, reason = "лайк «${track.title}»")

    fun onTrackOutcome(
        track: FullTrackInfo,
        listenedMs: Long,
        durationMs: Long,
        completed: Boolean,
    ): SessionMoodAction {
        val verdict = classifyTrackListen(
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = completed,
        )
        return when (verdict) {
            TrackListenVerdict.POSITIVE_VIBE -> {
                applyPositiveVibe(track, reason = "дослушивание «${track.title}»")
            }
            TrackListenVerdict.NEUTRAL -> {
                consecutiveMoodSkips = 0
                recordSoftAttention(track)
                SessionMoodAction()
            }
            TrackListenVerdict.SKIP_NOT_IN_MOOD -> {
                consecutiveMoodSkips++
                val normId = normalizeCanonicalTrackId(track.id)
                val originSeed = trackOriginSeeds[normId]
                var seedSkips = 0
                if (originSeed != null) {
                    seedSkips = (seedSkipCounts[originSeed] ?: 0) + 1
                    seedSkipCounts[originSeed] = seedSkips
                    if (seedSkips >= 2) {
                        addRejectedSeed(originSeed)
                    }
                }
                val genre = track.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart).orEmpty()
                if (genre.isNotEmpty()) {
                    cooledGenres.add(genre)
                }

                if (consecutiveMoodSkips >= 2) {
                    for (anchor in positiveAnchors) {
                        val anchorId = normalizeCanonicalTrackId(anchor.id)
                        if (anchorId.isNotEmpty()) addRejectedSeed(anchorId)
                        trackOriginSeeds[anchorId]?.let(::addRejectedSeed)
                    }
                    if (originSeed != null) addRejectedSeed(originSeed)
                    positiveAnchors.clear()
                    softAttentionAnchors.clear()
                    lockedGenres.clear()
                    lockedYears.clear()
                    phase = WaveMoodPhase.EXPLORING
                    consecutiveMoodSkips = 0
                    SessionMoodAction(
                        shouldRebuildTail = true,
                        dropOriginSeedId = originSeed,
                        reason = "смена настроения после 2 скипов",
                    )
                } else if (originSeed != null && seedSkips >= 2) {
                    SessionMoodAction(
                        shouldRebuildTail = false,
                        dropOriginSeedId = originSeed,
                        reason = "убран кластер после 2 скипов",
                    )
                } else {
                    SessionMoodAction()
                }
            }
        }
    }

    fun snapshot(): OurWaveSessionSnapshot = OurWaveSessionSnapshot(
        phase = phase,
        positiveAnchors = positiveAnchors.toList(),
        softAttentionAnchors = softAttentionAnchors.toList(),
        rejectedSeedIds = rejectedSeedIds.toSet(),
        cooledGenres = cooledGenres.toSet(),
        lockedGenres = lockedGenres.toSet(),
        lockedYears = lockedYears.toList(),
    )

    private fun recordSoftAttention(track: FullTrackInfo) {
        val normId = normalizeCanonicalTrackId(track.id)
        if (normId.isNotEmpty()) {
            softAttentionAnchors.removeAll { normalizeCanonicalTrackId(it.id) == normId }
            softAttentionAnchors.addLast(track)
            while (softAttentionAnchors.size > MAX_SOFT_ANCHORS) {
                softAttentionAnchors.removeFirst()
            }
            rejectedSeedIds.remove(normId)
        }
        val genre = track.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart).orEmpty()
        if (genre.isNotEmpty()) {
            cooledGenres.remove(genre)
            lockedGenres.add(genre)
        }
        val year = track.albums.firstOrNull()?.year?.takeIf { it > 1900 }
        if (year != null) {
            lockedYears.addLast(year)
            while (lockedYears.size > MAX_POSITIVE_ANCHORS) {
                lockedYears.removeFirst()
            }
        }
    }

    private fun applyPositiveVibe(track: FullTrackInfo, reason: String): SessionMoodAction {
        consecutiveMoodSkips = 0
        val normId = normalizeCanonicalTrackId(track.id)
        if (normId.isNotEmpty()) {
            positiveAnchors.removeAll { normalizeCanonicalTrackId(it.id) == normId }
            positiveAnchors.addLast(track)
            while (positiveAnchors.size > MAX_POSITIVE_ANCHORS) {
                positiveAnchors.removeFirst()
            }
            rejectedSeedIds.remove(normId)
        }
        val genre = track.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart).orEmpty()
        if (genre.isNotEmpty()) {
            cooledGenres.remove(genre)
            lockedGenres.add(genre)
        }
        val year = track.albums.firstOrNull()?.year?.takeIf { it > 1900 }
        if (year != null) {
            lockedYears.addLast(year)
            while (lockedYears.size > MAX_POSITIVE_ANCHORS) {
                lockedYears.removeFirst()
            }
        }
        val newlyLocked = phase != WaveMoodPhase.LOCKED
        phase = WaveMoodPhase.LOCKED
        return SessionMoodAction(
            shouldRebuildTail = newlyLocked,
            reason = if (newlyLocked) "вайб пойман ($reason)" else null,
        )
    }

    private fun addRejectedSeed(seedId: String) {
        rejectedSeedIds.add(seedId)
        while (rejectedSeedIds.size > MAX_REJECTED_SEEDS) {
            val first = rejectedSeedIds.firstOrNull() ?: break
            rejectedSeedIds.remove(first)
        }
    }

    private companion object {
        const val MAX_POSITIVE_ANCHORS = 3
        const val MAX_SOFT_ANCHORS = 2
        const val MAX_REJECTED_SEEDS = 24
        const val MAX_TRACKED_ORIGINS = 300
    }
}

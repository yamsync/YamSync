package io.github.audiz.player

import io.github.audiz.currentTimeMillis
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.buildTrackTasteLookupKeys
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker
import io.github.audiz.wave.OurWaveSeeds
import io.github.audiz.wave.WaveManager
import io.github.audiz.wave.microai.ArtistNameNormalizer
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.TasteModelStore
import kotlin.math.round

internal class PlaybackAnalyticsRecorder(
    private val recentPlaybackHistory: RecentPlaybackHistory,
    private val trackPlayStatsStore: TrackPlayStatsStore,
    private val listeningDailyStore: ListeningDailyStore,
    private val deadTrackIdsStore: DeadTrackIdsStore,
    private val tasteModelStore: TasteModelStore,
    private val waveManager: WaveManager,
    private val getLikedTracksStore: () -> LikedTracksStore,
    private val findTrackInfo: (String) -> FullTrackInfo?,
    private val isPlayingUpNextTrack: () -> Boolean,
    private val isCoverAllowed: (String) -> Boolean,
    private val getPlayerTrackTitle: () -> String,
    private val getPlayerArtistName: () -> String,
    private val getPlayerCoverUri: () -> String?,
    private val getPlayerDurationMs: () -> Long,
    private val getLatestHistoryCoverUri: () -> String?,
    private val setLatestHistoryCoverUri: (String) -> Unit,
    private val onCoListenTransition: ((prevArtist: String, prevGenre: String?, targetArtist: String, targetGenre: String?, liked: Boolean) -> Unit)? = null,
    private val onCoListenSkip: ((prevArtist: String, skippedArtist: String) -> Unit)? = null,
) {
    private var lastPositiveArtist: String? = null
    private var lastPositiveGenre: String? = null
    private var lastPositiveAtMs: Long = 0L
    fun onPlaybackConfirmed(trackId: String) {
        val info = findTrackInfo(trackId)
        val playerTitle = getPlayerTrackTitle()
        val playerArtist = getPlayerArtistName()
        val playerDuration = getPlayerDurationMs()
        val resolvedCover = info?.coverUri?.takeIf { it.isNotBlank() }
            ?: getPlayerCoverUri()?.takeIf { it.isNotBlank() }
        val playbackOrigin = when {
            !waveManager.isWaveMode -> PlaybackHistoryOrigin.USER
            isLocalTrackId(trackId) ||
                OurWaveSeeds.modeForSeeds(waveManager.currentWaveSeeds) == OurWaveMode.OFFLINE ||
                OurWaveSeeds.modeForSeeds(waveManager.currentWaveSeeds) == OurWaveMode.LIBRARY ->
                PlaybackHistoryOrigin.OFFLINE_WAVE
            else -> PlaybackHistoryOrigin.ONLINE_WAVE
        }
        // Capture pre-play feature snapshot strictly BEFORE recordPlay so lastPlayedAt=now does not skew freshness.
        if (waveManager.isWaveMode && waveManager.isOurWaveActive) {
            val now = currentTimeMillis()
            val likedStore = getLikedTracksStore()
            val tasteKeys = if (info != null) {
                OurWaveRanker.trackTasteKeys(info)
            } else {
                buildTrackTasteLookupKeys(playerArtist, playerTitle)
            }
            val statsView = trackPlayStatsStore.snapshot()
            val freshBefore = statsView.freshnessAdjustment(
                tasteKeys = tasteKeys,
                nowMs = now,
                isOffline = playbackOrigin == PlaybackHistoryOrigin.OFFLINE_WAVE,
            )
            val isLikedBefore = if (info != null) {
                likedStore.isLiked(info)
            } else {
                likedStore.isLiked(
                    trackId = trackId,
                    title = playerTitle,
                    artist = playerArtist,
                )
            }
            val isSoftLikedBefore = !isLikedBefore && statsView.isSoftLiked(tasteKeys)
            val primaryArtistRaw = info?.artists?.firstOrNull()?.name ?: playerArtist.substringBefore(",")
            val primaryArtistNorm = normalizeTrackTastePart(primaryArtistRaw)
            val artistWeightBefore = if (primaryArtistNorm.isNotEmpty()) {
                val implicit = recentPlaybackHistory.artistImplicitScores(currentNowMs = now)[primaryArtistNorm] ?: 0f
                val likedCount = likedStore.allEntriesSortedNewestFirst().count { entry ->
                    entry.artist.split(",").any {
                        normalizeTrackTastePart(it) == primaryArtistNorm
                    }
                }
                round((implicit + likedCount) * 100f) / 100f
            } else {
                null
            }
            waveManager.captureWaveTrackStartSnapshot(
                trackId = trackId,
                freshBeforePlay = round(freshBefore * 100f) / 100f,
                artistWeightBeforePlay = artistWeightBefore,
                isLikedBeforePlay = isLikedBefore,
                isSoftLikedBeforePlay = isSoftLikedBefore,
            )
        }
        recentPlaybackHistory.record(
            trackId = trackId,
            track = info,
            title = playerTitle,
            artist = playerArtist,
            coverUri = resolvedCover,
            durationMs = playerDuration,
            origin = playbackOrigin,
        )
        trackPlayStatsStore.recordPlay(
            trackId = trackId,
            track = info,
            title = playerTitle,
            artist = playerArtist,
            coverUri = resolvedCover,
            durationMs = playerDuration,
        )
        if (getLatestHistoryCoverUri().isNullOrBlank() && !resolvedCover.isNullOrBlank()) {
            setLatestHistoryCoverUri(resolvedCover)
        }
    }

    fun onPlaybackOutcomeDetails(details: PlaybackOutcomeDetails) {
        if (details.endReason == PlaybackEndReason.STREAM_ERROR) {
            deadTrackIdsStore.markDead(details.trackId, reason = "stream_error")
        } else if (details.isValidCompletion) {
            deadTrackIdsStore.markAlive(details.trackId)
        }
        val skipIgnored = details.endReason != PlaybackEndReason.USER_SKIP &&
            details.endReason != PlaybackEndReason.NATURAL_END
        recentPlaybackHistory.recordOutcome(
            trackId = details.trackId,
            listenedMs = details.listenedMs,
            durationMs = details.durationMs,
            completed = details.isValidCompletion,
            skipIgnored = skipIgnored,
        )
        trackPlayStatsStore.recordOutcome(
            trackId = details.trackId,
            listenedMs = details.listenedMs,
            durationMs = details.durationMs,
            completed = details.completed,
            endReason = details.endReason,
            seekForwardCount = details.seekForwardCount,
        )
        val outcomeInfo = findTrackInfo(details.trackId)
        val dailyArtist = outcomeInfo?.artists?.firstOrNull()?.name?.trim().orEmpty()
            .ifBlank { getPlayerArtistName().substringBefore(",").trim() }
        if (dailyArtist.isNotEmpty()) {
            listeningDailyStore.recordListening(
                artist = dailyArtist,
                listenedMs = details.listenedMs,
            )
            val isNonOurWavePlay = !waveManager.isWaveMode ||
                !waveManager.isOurWaveActive ||
                isPlayingUpNextTrack()
            if (isNonOurWavePlay) {
                val isYandexWave = waveManager.isWaveMode && !waveManager.isOurWaveActive && !isPlayingUpNextTrack()
                val isOfflineWave = waveManager.isWaveMode && (
                    isLocalTrackId(details.trackId) ||
                        OurWaveSeeds.modeForSeeds(waveManager.currentWaveSeeds) == OurWaveMode.OFFLINE
                    )
                val ratioOk = details.durationMs > 0L && details.listenedMs >= (details.durationMs * 65L) / 100L
                val key = ArtistNameNormalizer.normalizeArtistMatchKey(dailyArtist)
                val now = currentTimeMillis()
                val currentGenre = outcomeInfo?.albums?.firstOrNull()?.genre?.trim()?.takeIf { it.isNotEmpty() }

                if (details.isValidCompletion || ratioOk) {
                    val baseWeight = when {
                        isYandexWave && details.isValidCompletion -> 0.75f
                        isYandexWave -> 0.40f
                        details.isValidCompletion -> 0.65f
                        else -> 0.35f
                    }
                    val fgMult = if (details.isForeground) 1.0f else 0.75f
                    tasteModelStore.recordAppWidePositiveListen(
                        artistKey = key,
                        weight = baseWeight * fgMult,
                    )
                    if (isOfflineWave) {
                        lastPositiveArtist = null
                        lastPositiveGenre = null
                        lastPositiveAtMs = 0L
                    } else {
                        val prevArt = lastPositiveArtist
                        val prevGen = lastPositiveGenre
                        val withinWindow = prevArt != null && (now - lastPositiveAtMs) in 0L..CO_LISTEN_WINDOW_MS
                        if (withinWindow && prevArt != null && !prevArt.equals(dailyArtist, ignoreCase = true)) {
                            val liked = outcomeInfo?.let { getLikedTracksStore().isLiked(it) } == true
                            onCoListenTransition?.invoke(prevArt, prevGen, dailyArtist, currentGenre, liked)
                        }
                        lastPositiveArtist = dailyArtist
                        lastPositiveGenre = currentGenre
                        lastPositiveAtMs = now
                    }
                } else if (isYandexWave && details.endReason == PlaybackEndReason.USER_SKIP) {
                    val quickSkip = (details.durationMs > 0L && details.listenedMs < (details.durationMs * 25L) / 100L && details.listenedMs < 30_000L) ||
                        (details.durationMs <= 0L && details.listenedMs in 1L..25_000L)
                    if (quickSkip) {
                        tasteModelStore.recordAppWideNegativeSkip(artistKey = key, weight = 0.35f)
                        val prevArt = lastPositiveArtist
                        if (prevArt != null && (now - lastPositiveAtMs) in 0L..CO_LISTEN_WINDOW_MS) {
                            onCoListenSkip?.invoke(prevArt, dailyArtist)
                        }
                    }
                }
            }
        }
        recentPlaybackHistory.latestCoverUri(
            onlyMeaningfulListens = true,
            isCoverAllowed = isCoverAllowed,
        )?.let(setLatestHistoryCoverUri)
    }

    private companion object {
        const val CO_LISTEN_WINDOW_MS = 20L * 60_000L
    }
}

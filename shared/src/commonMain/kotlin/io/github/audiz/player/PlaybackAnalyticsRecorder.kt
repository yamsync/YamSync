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
) {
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
                val ratioOk = details.durationMs > 0L && details.listenedMs >= (details.durationMs * 65L) / 100L
                if (details.isValidCompletion || ratioOk) {
                    val key = ArtistNameNormalizer.normalizeArtistMatchKey(dailyArtist)
                    val baseWeight = if (details.isValidCompletion) 0.5f else 0.25f
                    val fgMult = if (details.isForeground) 1.0f else 0.7f
                    tasteModelStore.recordAppWidePositiveListen(
                        artistKey = key,
                        weight = baseWeight * fgMult,
                    )
                }
            }
        }
        recentPlaybackHistory.latestCoverUri(
            onlyMeaningfulListens = true,
            isCoverAllowed = isCoverAllowed,
        )?.let(setLatestHistoryCoverUri)
    }
}

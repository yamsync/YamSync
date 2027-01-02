package io.github.audiz.player

import io.github.audiz.currentTimeMillis

internal data class ListenTickMilestones(
    val manualFocusListenedMs: Long? = null,
    val preLockListenedMs: Long? = null,
    val shouldSaveStreamAtThreshold: Boolean = false,
    val durationMs: Long = 0L,
)

internal data class FlushedListenOutcome(
    val trackId: String,
    val filePath: String?,
    val artist: String,
    val title: String,
    val details: PlaybackOutcomeDetails,
)

internal class PlaybackListenTracker(
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    var activeTrackId: String? = null
        private set
    private var activeFilePath: String? = null
    private var activeArtist: String = ""
    private var activeTitle: String = ""
    private var confirmedListenedMs: Long = 0L
    private var startedAtMs: Long = 0L
    private var lastListenTickMs: Long = 0L
    private var activeDurationMs: Long = 0L
    private var seekBackCount: Int = 0
    private var seekForwardCount: Int = 0
    private var replayCount: Int = 0
    private var completedRepeatCycles: Int = 0
    private var lastFlushedOutcome: PlaybackOutcomeDetails? = null
    private var savedAtListenedThresholdTrackId: String? = null
    private var wavePreLockNotifiedTrackId: String? = null
    private var waveManualFocusNotifiedTrackId: String? = null

    fun isSameActiveTrack(targetTrackId: String?): Boolean =
        activeTrackId != null && targetTrackId != null && PlaybackQueueManager.isSameTrackId(activeTrackId, targetTrackId)

    fun startConfirmedPlay(
        trackId: String,
        filePath: String?,
        artist: String,
        title: String,
        durationMs: Long,
    ) {
        val now = nowMs()
        activeTrackId = trackId
        activeFilePath = filePath
        activeArtist = artist
        activeTitle = title
        confirmedListenedMs = 0L
        seekBackCount = 0
        seekForwardCount = 0
        replayCount = 0
        completedRepeatCycles = 0
        savedAtListenedThresholdTrackId = null
        wavePreLockNotifiedTrackId = null
        waveManualFocusNotifiedTrackId = null
        startedAtMs = now
        lastListenTickMs = now
        activeDurationMs = durationMs
    }

    fun onPlaybackResumed(durationMs: Long) {
        lastListenTickMs = nowMs()
        if (durationMs > 0L && durationMs != activeDurationMs) {
            activeDurationMs = durationMs
        }
    }

    fun updateDurationIfExactActive(trackId: String, durationMs: Long) {
        if (activeTrackId == trackId) {
            activeDurationMs = durationMs
        }
    }

    fun recordReplayOnTrackRestart(fallbackPositionMs: Long, isPlaying: Boolean, isPaused: Boolean) {
        if (currentListenedMs(fallbackPositionMs, isPlaying, isPaused) >= RESTART_REPLAY_MIN_LISTENED_MS) {
            replayCount++
        }
    }

    fun recordRepeatCycleCompletion() {
        if (activeTrackId == null) return
        completedRepeatCycles++
        replayCount++
    }

    fun recordSeek(currentTrackId: String?, prevPosMs: Long, newPosMs: Long) {
        if (activeTrackId == null || activeTrackId != currentTrackId) return
        when {
            newPosMs < prevPosMs - SEEK_SIGNAL_MIN_DELTA_MS -> {
                seekBackCount++
                if (newPosMs <= REPLAY_SEEK_TARGET_MAX_MS && prevPosMs >= REPLAY_SEEK_MIN_ORIGIN_MS) {
                    replayCount++
                }
            }
            newPosMs > prevPosMs + SEEK_SIGNAL_MIN_DELTA_MS -> {
                seekForwardCount++
            }
        }
    }

    fun onProgressTick(
        currentTrackId: String?,
        totalDurationMs: Long,
        isPlaying: Boolean,
        isPaused: Boolean,
        isWaveEligible: Boolean,
        isRecordThresholdEligible: Boolean,
    ): ListenTickMilestones {
        if (currentTrackId == null || currentTrackId != activeTrackId) {
            return ListenTickMilestones()
        }
        val now = nowMs()
        if (isPlaying && !isPaused && lastListenTickMs > 0L) {
            confirmedListenedMs += (now - lastListenTickMs).coerceIn(0L, MAX_TICK_DELTA_MS)
        }
        lastListenTickMs = now
        if (totalDurationMs > 0L && totalDurationMs != activeDurationMs) {
            activeDurationMs = totalDurationMs
        }
        val manualFocusMs = if (
            waveManualFocusNotifiedTrackId != currentTrackId &&
            isWaveEligible &&
            confirmedListenedMs >= MANUAL_WAVE_FOCUS_MS
        ) {
            waveManualFocusNotifiedTrackId = currentTrackId
            confirmedListenedMs
        } else {
            null
        }
        val preLockMs = if (
            wavePreLockNotifiedTrackId != currentTrackId &&
            isWaveEligible &&
            activeDurationMs >= PRE_LOCK_MIN_DURATION_MS &&
            confirmedListenedMs >= (activeDurationMs * PRE_LOCK_LISTENED_RATIO).toLong()
        ) {
            wavePreLockNotifiedTrackId = currentTrackId
            confirmedListenedMs
        } else {
            null
        }
        val shouldSave = if (
            isRecordThresholdEligible &&
            savedAtListenedThresholdTrackId != currentTrackId &&
            activeDurationMs > 0L &&
            confirmedListenedMs >= (activeDurationMs * RECORD_SAVE_LISTENED_RATIO).toLong()
        ) {
            savedAtListenedThresholdTrackId = currentTrackId
            true
        } else {
            false
        }
        return ListenTickMilestones(
            manualFocusListenedMs = manualFocusMs,
            preLockListenedMs = preLockMs,
            shouldSaveStreamAtThreshold = shouldSave,
            durationMs = activeDurationMs,
        )
    }

    fun hasReachedSaveThreshold(trackId: String): Boolean =
        savedAtListenedThresholdTrackId == trackId ||
            (activeDurationMs > 0L && confirmedListenedMs >= (activeDurationMs * RECORD_SAVE_LISTENED_RATIO).toLong())

    fun currentListenedMs(fallbackPositionMs: Long, isPlaying: Boolean, isPaused: Boolean): Long {
        if (activeTrackId == null) return fallbackPositionMs
        return confirmedListenedMs + pendingActiveTickMs(isPlaying, isPaused)
    }

    fun interactionSnapshot(
        fallbackTrackId: String?,
        fallbackPositionMs: Long,
        fallbackDurationMs: Long,
        isPlaying: Boolean,
        isPaused: Boolean,
        isForeground: Boolean,
    ): PlaybackInteractionSnapshot = PlaybackInteractionSnapshot(
        trackId = activeTrackId ?: fallbackTrackId,
        listenedMs = currentListenedMs(fallbackPositionMs, isPlaying, isPaused),
        durationMs = if (activeDurationMs > 0L) activeDurationMs else fallbackDurationMs,
        seekBackCount = seekBackCount,
        seekForwardCount = seekForwardCount,
        replayCount = replayCount,
        isForeground = isForeground,
        playbackConfirmed = activeTrackId != null &&
            (fallbackTrackId == null || PlaybackQueueManager.isSameTrackId(activeTrackId, fallbackTrackId)),
    )

    fun lastFlushedOutcomeFor(targetTrackId: String?): PlaybackOutcomeDetails? {
        if (targetTrackId.isNullOrBlank()) return null
        val flushed = lastFlushedOutcome ?: return null
        return flushed.takeIf { PlaybackQueueManager.isSameTrackId(it.trackId, targetTrackId) }
    }

    fun flush(
        completed: Boolean,
        endReason: PlaybackEndReason,
        fallbackDurationMs: Long,
        isPlaying: Boolean,
        isPaused: Boolean,
        isForeground: Boolean,
    ): FlushedListenOutcome? {
        val finishedId = activeTrackId ?: return null
        activeTrackId = null
        val finishedFilePath = activeFilePath
        val finishedArtist = activeArtist
        val finishedTitle = activeTitle
        activeFilePath = null
        activeArtist = ""
        activeTitle = ""

        val effectiveCompleted = completed || completedRepeatCycles > 0
        val effectiveEndReason = if (completed || completedRepeatCycles == 0) endReason else PlaybackEndReason.NATURAL_END
        val accumulated = confirmedListenedMs + pendingActiveTickMs(isPlaying, isPaused)
        val listened = if (accumulated == 0L && !effectiveCompleted && startedAtMs > 0L) 1L else accumulated
        val total = if (activeDurationMs > 0L) activeDurationMs else fallbackDurationMs
        val details = PlaybackOutcomeDetails(
            trackId = finishedId,
            listenedMs = listened,
            durationMs = total,
            completed = effectiveCompleted,
            endReason = effectiveEndReason,
            seekBackCount = seekBackCount,
            seekForwardCount = seekForwardCount,
            replayCount = replayCount,
            isForeground = isForeground,
        )
        confirmedListenedMs = 0L
        startedAtMs = 0L
        lastListenTickMs = 0L
        activeDurationMs = 0L
        seekBackCount = 0
        seekForwardCount = 0
        replayCount = 0
        completedRepeatCycles = 0
        lastFlushedOutcome = details
        return FlushedListenOutcome(
            trackId = finishedId,
            filePath = finishedFilePath,
            artist = finishedArtist,
            title = finishedTitle,
            details = details,
        )
    }

    private fun pendingActiveTickMs(isPlaying: Boolean, isPaused: Boolean): Long =
        if (isPlaying && !isPaused && lastListenTickMs > 0L) {
            (nowMs() - lastListenTickMs).coerceIn(0L, MAX_TICK_DELTA_MS)
        } else {
            0L
        }

    companion object {
        private const val MAX_TICK_DELTA_MS = 2_000L
        private const val MANUAL_WAVE_FOCUS_MS = 10_000L
        private const val RESTART_REPLAY_MIN_LISTENED_MS = 15_000L
        private const val PRE_LOCK_MIN_DURATION_MS = 30_000L
        private const val PRE_LOCK_LISTENED_RATIO = 0.65
        private const val RECORD_SAVE_LISTENED_RATIO = 0.80
        private const val SEEK_SIGNAL_MIN_DELTA_MS = 2_000L
        private const val REPLAY_SEEK_TARGET_MAX_MS = 5_000L
        private const val REPLAY_SEEK_MIN_ORIGIN_MS = 30_000L
    }
}

package io.github.audiz.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackListenTrackerTest {

    @Test
    fun emitsManualFocusPreLockAndSaveMilestonesOncePerTrack() {
        var now = 1_000L
        val tracker = PlaybackListenTracker(nowMs = { now })
        tracker.startConfirmedPlay(
            trackId = "t1",
            filePath = null,
            artist = "Enigma",
            title = "Sadeness",
            durationMs = 100_000L,
        )

        var manualFocusCount = 0
        var preLockCount = 0
        var saveCount = 0

        // 100 ticks of 1_000 ms each (100 seconds total)
        for (i in 1..100) {
            now += 1_000L
            val m = tracker.onProgressTick(
                currentTrackId = "t1",
                totalDurationMs = 100_000L,
                isPlaying = true,
                isPaused = false,
                isWaveEligible = true,
                isRecordThresholdEligible = true,
            )
            if (m.manualFocusListenedMs != null) {
                manualFocusCount++
                assertEquals(10_000L, m.manualFocusListenedMs)
            }
            if (m.preLockListenedMs != null) {
                preLockCount++
                assertEquals(65_000L, m.preLockListenedMs)
            }
            if (m.shouldSaveStreamAtThreshold) {
                saveCount++
                assertEquals(80, i)
            }
        }

        assertEquals(1, manualFocusCount)
        assertEquals(1, preLockCount)
        assertEquals(1, saveCount)
        assertTrue(tracker.hasReachedSaveThreshold("t1"))
    }

    @Test
    fun ignoresPausedTimeAndTracksSeekAndReplayCounters() {
        var now = 5_000L
        val tracker = PlaybackListenTracker(nowMs = { now })
        tracker.startConfirmedPlay(
            trackId = "t2",
            filePath = "/music/song.mp3",
            artist = "Gregorian",
            title = "Moment of Peace",
            durationMs = 200_000L,
        )

        now += 1_500L
        tracker.onProgressTick("t2", 200_000L, isPlaying = true, isPaused = false, isWaveEligible = false, isRecordThresholdEligible = false)
        // Paused period must not advance listenedMs
        now += 1_500L
        tracker.onProgressTick("t2", 200_000L, isPlaying = true, isPaused = true, isWaveEligible = false, isRecordThresholdEligible = false)

        tracker.recordSeek("t2", prevPosMs = 5_000L, newPosMs = 40_000L)
        tracker.recordSeek("t2", prevPosMs = 40_000L, newPosMs = 2_000L)

        val snap = tracker.interactionSnapshot(
            fallbackTrackId = "t2",
            fallbackPositionMs = 2_000L,
            fallbackDurationMs = 200_000L,
            isPlaying = false,
            isPaused = true,
            isForeground = true,
        )
        assertEquals(1_500L, snap.listenedMs)
        assertEquals(1, snap.seekForwardCount)
        assertEquals(1, snap.seekBackCount)
        assertEquals(1, snap.replayCount)

        val flushed = tracker.flush(
            completed = false,
            endReason = PlaybackEndReason.USER_SKIP,
            fallbackDurationMs = 200_000L,
            isPlaying = false,
            isPaused = true,
            isForeground = true,
        )
        assertNotNull(flushed)
        assertEquals("t2", flushed.trackId)
        assertEquals(1_500L, flushed.details.listenedMs)
        assertEquals(PlaybackEndReason.USER_SKIP, flushed.details.endReason)
        assertNull(tracker.activeTrackId)
        assertEquals(flushed.details, tracker.lastFlushedOutcomeFor("t2"))
        assertFalse(tracker.hasReachedSaveThreshold("t2"))
    }

    @Test
    fun correctsDurationDownwardWhenPlayerUpdatesAfterStaleInitialValue() {
        var now = 10_000L
        val tracker = PlaybackListenTracker(nowMs = { now })
        tracker.startConfirmedPlay(
            trackId = "t3",
            filePath = null,
            artist = "Artist",
            title = "Track",
            durationMs = 327_588L,
        )

        now += 1_000L
        tracker.onProgressTick("t3", 245_000L, isPlaying = true, isPaused = false, isWaveEligible = true, isRecordThresholdEligible = true)

        val snap = tracker.interactionSnapshot(
            fallbackTrackId = "t3",
            fallbackPositionMs = 1_000L,
            fallbackDurationMs = 245_000L,
            isPlaying = true,
            isPaused = false,
            isForeground = true,
        )
        assertEquals(245_000L, snap.durationMs)

        assertTrue(
            PlaybackManager.isStalePolledDuration(
                audioDur = 327_588L,
                previousTrackDurationMs = 327_588L,
                authoritativeDurationMs = 245_000L,
                positionMs = 5_000L,
                inTransitionWindow = false,
            ),
        )
        assertTrue(
            PlaybackManager.isStalePolledDuration(
                audioDur = 327_588L,
                previousTrackDurationMs = 327_588L,
                authoritativeDurationMs = 0L,
                positionMs = 250L,
                inTransitionWindow = true,
            ),
        )
        assertFalse(
            PlaybackManager.isStalePolledDuration(
                audioDur = 180_000L,
                previousTrackDurationMs = 180_000L,
                authoritativeDurationMs = 0L,
                positionMs = 3_000L,
                inTransitionWindow = false,
            ),
        )
    }
}

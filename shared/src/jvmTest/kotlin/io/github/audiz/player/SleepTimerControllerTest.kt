package io.github.audiz.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SleepTimerControllerTest {

    private class Harness(
        initialSettings: Map<String, String> = emptyMap(),
        private val fadeOutDurationMs: Long = 10_000L,
        private val fadeRestoreDelayMs: Long = 20L,
    ) {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        var nowMs = 1_000_000L
        var playing = true
        var lastFadeMultiplier = 1f
        val fadeHistory = mutableListOf<Float>()
        var pauseCount = 0
        val messages = mutableListOf<String>()
        val settings = initialSettings.toMutableMap()

        val controller = SleepTimerController(
            scope = scope,
            isActivelyPlaying = { playing },
            onFadeMultiplierChange = { value ->
                lastFadeMultiplier = value
                fadeHistory.add(value)
            },
            onPausePlayback = {
                pauseCount++
                playing = false
            },
            onShowMessage = { messages.add(it) },
            clock = { nowMs },
            loadSetting = { settings[it] },
            saveSetting = { k, v -> settings[k] = v },
            fadeOutDurationMs = fadeOutDurationMs,
            fadeRestoreDelayMs = fadeRestoreDelayMs,
        )

        fun close() {
            controller.release()
            scope.cancel()
        }
    }

    @Test
    fun formatsSecondsAndMinutes() {
        assertEquals("0:00", formatSleepTimerSeconds(0))
        assertEquals("0:05", formatSleepTimerSeconds(5))
        assertEquals("14:32", formatSleepTimerSeconds(14 * 60 + 32))
        assertEquals("1:05:00", formatSleepTimerSeconds(3900))
        assertEquals("5 мин", formatSleepTimerMinutes(5))
        assertEquals("1 ч", formatSleepTimerMinutes(60))
        assertEquals("1 ч 15 мин", formatSleepTimerMinutes(75))
    }

    @Test
    fun fadesOutAndPausesThenRestoresGain() = runBlocking {
        val h = Harness(fadeOutDurationMs = 10_000L, fadeRestoreDelayMs = 20L)
        try {
            h.controller.startCountdown(1)
            assertEquals("1:00", h.controller.state.chipLabel)
            assertFalse(h.controller.state.isFadingOut)

            h.nowMs += 55_000L
            h.controller.onPlaybackTick()
            assertTrue(h.controller.state.isFadingOut)
            assertEquals(0.5f, h.lastFadeMultiplier, 0.01f)
            assertEquals("0:05", h.controller.state.chipLabel)

            h.nowMs += 5_000L
            h.controller.onPlaybackTick()
            assertEquals(1, h.pauseCount)
            assertFalse(h.controller.state.isActive)
            assertNull(h.controller.state.chipLabel)
            assertEquals(0f, h.lastFadeMultiplier, 0.001f)

            delay(40L)
            assertEquals(1f, h.lastFadeMultiplier, 0.001f)
        } finally {
            h.close()
        }
    }

    @Test
    fun earlyResumeRestoresFadeGainImmediately() = runBlocking {
        val h = Harness(fadeOutDurationMs = 10_000L, fadeRestoreDelayMs = 5_000L)
        try {
            h.controller.startCountdown(1)
            h.nowMs += 60_000L
            h.controller.onPlaybackTick()
            assertEquals(1, h.pauseCount)
            assertEquals(0f, h.lastFadeMultiplier, 0.001f)

            h.controller.onPlaybackResumedOrStarted()
            assertEquals(1f, h.lastFadeMultiplier, 0.001f)
        } finally {
            h.close()
        }
    }

    @Test
    fun expiredCountdownWhileAlreadyPausedResetsSilently() = runBlocking {
        val h = Harness()
        try {
            h.controller.startCountdown(5)
            h.playing = false
            h.nowMs += 5 * 60_000L
            h.controller.onPlaybackTick()

            assertEquals(0, h.pauseCount)
            assertFalse(h.controller.state.isActive)
            assertEquals(1f, h.lastFadeMultiplier, 0.001f)
        } finally {
            h.close()
        }
    }

    @Test
    fun extendCancelsActiveFadeOutAndResumesFullVolume() = runBlocking {
        val h = Harness(fadeOutDurationMs = 10_000L)
        try {
            h.controller.startCountdown(1)
            h.nowMs += 56_000L
            h.controller.onPlaybackTick()
            assertTrue(h.controller.state.isFadingOut)
            assertEquals(0.4f, h.lastFadeMultiplier, 0.01f)

            h.controller.extendBy(5)
            assertFalse(h.controller.state.isFadingOut)
            assertEquals(1f, h.lastFadeMultiplier, 0.001f)
            assertEquals("5:04", h.controller.state.chipLabel)
        } finally {
            h.close()
        }
    }

    @Test
    fun finishCurrentTrackWaitsForTrackCompletionWithoutFadingMidTrack() = runBlocking {
        val h = Harness(fadeOutDurationMs = 10_000L)
        try {
            h.controller.setFinishCurrentTrack(true)
            h.controller.startCountdown(1)

            h.nowMs += 55_000L
            h.controller.onPlaybackTick()
            assertFalse(h.controller.state.isFadingOut)
            assertEquals(1f, h.lastFadeMultiplier, 0.001f)

            h.nowMs += 5_000L
            h.controller.onPlaybackTick()
            assertEquals(0, h.pauseCount)
            assertTrue(h.controller.shouldStopAtTrackEnd())
            assertEquals("До конца", h.controller.state.chipLabel)

            assertTrue(h.controller.onTrackNaturallyCompleted())
            assertFalse(h.controller.state.isActive)
            assertFalse(h.controller.shouldStopAtTrackEnd())
            assertFalse(h.controller.onTrackNaturallyCompleted())
        } finally {
            h.close()
        }
    }

    @Test
    fun extendExitsWaitingForTrackEndBackToCountdown() = runBlocking {
        val h = Harness()
        try {
            h.controller.setFinishCurrentTrack(true)
            h.controller.startCountdown(1)
            h.nowMs += 60_000L
            h.controller.onPlaybackTick()
            assertTrue(h.controller.shouldStopAtTrackEnd())

            h.controller.extendBy(5)
            assertFalse(h.controller.shouldStopAtTrackEnd())
            assertEquals("5:00", h.controller.state.chipLabel)
        } finally {
            h.close()
        }
    }

    @Test
    fun endOfTrackModeStopsAtCompletion() = runBlocking {
        val h = Harness()
        try {
            h.controller.startEndOfTrack()
            assertTrue(h.controller.shouldStopAtTrackEnd())
            assertEquals("До конца", h.controller.state.chipLabel)

            assertTrue(h.controller.onTrackNaturallyCompleted())
            assertFalse(h.controller.state.isActive)
        } finally {
            h.close()
        }
    }

    @Test
    fun liveOptionTogglesUpdateActiveCountdownAndPersistSettings() = runBlocking {
        val h = Harness(fadeOutDurationMs = 10_000L, fadeRestoreDelayMs = 0L)
        try {
            h.controller.setCustomMinutes(250)
            assertEquals(SleepTimerController.MAX_CUSTOM_MINUTES, h.controller.state.customMinutes)
            h.controller.setCustomMinutes(35)
            assertEquals(35, h.controller.state.customMinutes)

            h.controller.startCountdown(1)
            h.nowMs += 55_000L
            h.controller.onPlaybackTick()
            assertTrue(h.controller.state.isFadingOut)

            h.controller.setFinishCurrentTrack(true)
            assertFalse(h.controller.state.isFadingOut)
            assertEquals(1f, h.lastFadeMultiplier, 0.001f)

            h.nowMs += 5_000L
            h.controller.onPlaybackTick()
            assertTrue(h.controller.shouldStopAtTrackEnd())

            h.controller.setFinishCurrentTrack(false)
            assertEquals(1, h.pauseCount)
            assertFalse(h.controller.state.isActive)

            val reloaded = Harness(initialSettings = h.settings)
            try {
                assertEquals(35, reloaded.controller.state.customMinutes)
                assertFalse(reloaded.controller.state.finishCurrentTrack)
                assertTrue(reloaded.controller.state.fadeOutEnabled)
            } finally {
                reloaded.close()
            }
        } finally {
            h.close()
        }
    }
}

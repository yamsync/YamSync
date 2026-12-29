package io.github.audiz.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.AppConfigKeys
import io.github.audiz.currentTimeMillis
import io.github.audiz.loadAppConfig
import io.github.audiz.saveAppConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

sealed interface SleepTimerMode {
    data object Off : SleepTimerMode

    data class Countdown(
        val deadlineMs: Long,
        val initialDurationMs: Long,
        val finishCurrentTrack: Boolean,
        val waitingForTrackEnd: Boolean = false,
    ) : SleepTimerMode

    data object EndOfTrack : SleepTimerMode
}

data class SleepTimerState(
    val mode: SleepTimerMode = SleepTimerMode.Off,
    val remainingSeconds: Long = 0L,
    val isFadingOut: Boolean = false,
    val finishCurrentTrack: Boolean = false,
    val fadeOutEnabled: Boolean = true,
    val customMinutes: Int = SleepTimerController.DEFAULT_CUSTOM_MINUTES,
) {
    val isActive: Boolean
        get() = mode !is SleepTimerMode.Off

    val isWaitingForTrackEnd: Boolean
        get() = mode is SleepTimerMode.EndOfTrack ||
            (mode is SleepTimerMode.Countdown && mode.waitingForTrackEnd)

    val chipLabel: String?
        get() = when {
            !isActive -> null
            isWaitingForTrackEnd -> "До конца"
            else -> formatSleepTimerSeconds(remainingSeconds)
        }
}

fun formatSleepTimerSeconds(totalSeconds: Long): String {
    val clamped = totalSeconds.coerceAtLeast(0L)
    val hours = clamped / 3600L
    val minutes = (clamped % 3600L) / 60L
    val seconds = clamped % 60L
    val secondsStr = seconds.toString().padStart(2, '0')
    return if (hours > 0L) {
        val minutesStr = minutes.toString().padStart(2, '0')
        "$hours:$minutesStr:$secondsStr"
    } else {
        "$minutes:$secondsStr"
    }
}

fun formatSleepTimerMinutes(minutes: Int): String {
    val clamped = minutes.coerceAtLeast(1)
    val hours = clamped / 60
    val remMinutes = clamped % 60
    return when {
        hours == 0 -> "$remMinutes мин"
        remMinutes == 0 -> "$hours ч"
        else -> "$hours ч $remMinutes мин"
    }
}

internal class SleepTimerController(
    private val scope: CoroutineScope,
    private val isActivelyPlaying: () -> Boolean,
    private val onFadeMultiplierChange: (Float) -> Unit,
    private val onPausePlayback: () -> Unit,
    private val onShowMessage: (String) -> Unit,
    private val clock: () -> Long = ::currentTimeMillis,
    private val loadSetting: (String) -> String? = ::loadAppConfig,
    private val saveSetting: (String, String) -> Unit = ::saveAppConfig,
    private val fadeOutDurationMs: Long = DEFAULT_FADE_OUT_DURATION_MS,
    private val fadeRestoreDelayMs: Long = DEFAULT_FADE_RESTORE_DELAY_MS,
) {
    var state by mutableStateOf(
        SleepTimerState(
            finishCurrentTrack = loadSetting(AppConfigKeys.SLEEP_TIMER_FINISH_TRACK)?.toBooleanStrictOrNull() ?: false,
            fadeOutEnabled = loadSetting(AppConfigKeys.SLEEP_TIMER_FADE_OUT)?.toBooleanStrictOrNull() ?: true,
            customMinutes = loadSetting(AppConfigKeys.SLEEP_TIMER_CUSTOM_MINUTES)?.toIntOrNull()
                ?.coerceIn(MIN_CUSTOM_MINUTES, MAX_CUSTOM_MINUTES)
                ?: DEFAULT_CUSTOM_MINUTES,
        ),
    )
        private set

    private var tickJob: Job? = null
    private var fadeRestoreJob: Job? = null

    fun startCountdown(minutes: Int) {
        val clampedMinutes = minutes.coerceIn(MIN_CUSTOM_MINUTES, MAX_CUSTOM_MINUTES)
        val durationMs = clampedMinutes * MILLIS_PER_MINUTE
        val deadlineMs = clock() + durationMs
        fadeRestoreJob?.cancel()
        fadeRestoreJob = null
        onFadeMultiplierChange(1f)
        state = state.copy(
            mode = SleepTimerMode.Countdown(
                deadlineMs = deadlineMs,
                initialDurationMs = durationMs,
                finishCurrentTrack = state.finishCurrentTrack,
                waitingForTrackEnd = false,
            ),
            remainingSeconds = clampedMinutes * 60L,
            isFadingOut = false,
        )
        startTickLoop()
        onShowMessage("Таймер сна: ${formatSleepTimerMinutes(clampedMinutes)}")
    }

    fun startEndOfTrack() {
        tickJob?.cancel()
        tickJob = null
        fadeRestoreJob?.cancel()
        fadeRestoreJob = null
        onFadeMultiplierChange(1f)
        state = state.copy(
            mode = SleepTimerMode.EndOfTrack,
            remainingSeconds = 0L,
            isFadingOut = false,
        )
        onShowMessage("Таймер сна: до конца трека")
    }

    fun extendBy(minutes: Int) {
        val activeMode = state.mode as? SleepTimerMode.Countdown ?: return
        val clampedMinutes = minutes.coerceIn(1, MAX_CUSTOM_MINUTES)
        val addedMs = clampedMinutes * MILLIS_PER_MINUTE
        val now = clock()
        val baseMs = if (activeMode.waitingForTrackEnd) now else maxOf(activeMode.deadlineMs, now)
        val newDeadlineMs = baseMs + addedMs
        val newRemainingMs = (newDeadlineMs - now).coerceAtLeast(0L)
        fadeRestoreJob?.cancel()
        fadeRestoreJob = null
        onFadeMultiplierChange(1f)
        state = state.copy(
            mode = activeMode.copy(
                deadlineMs = newDeadlineMs,
                initialDurationMs = maxOf(activeMode.initialDurationMs, newRemainingMs),
                waitingForTrackEnd = false,
            ),
            remainingSeconds = ceilSeconds(newRemainingMs),
            isFadingOut = false,
        )
        startTickLoop()
        onShowMessage("Таймер сна: +${formatSleepTimerMinutes(clampedMinutes)}")
    }

    fun cancel(silent: Boolean = false) {
        val wasActive = state.isActive
        tickJob?.cancel()
        tickJob = null
        fadeRestoreJob?.cancel()
        fadeRestoreJob = null
        onFadeMultiplierChange(1f)
        state = state.copy(
            mode = SleepTimerMode.Off,
            remainingSeconds = 0L,
            isFadingOut = false,
        )
        if (wasActive && !silent) {
            onShowMessage("Таймер сна выключен")
        }
    }

    fun setFinishCurrentTrack(enabled: Boolean) {
        saveSetting(AppConfigKeys.SLEEP_TIMER_FINISH_TRACK, enabled.toString())
        val currentMode = state.mode
        if (currentMode is SleepTimerMode.Countdown) {
            if (currentMode.waitingForTrackEnd && !enabled) {
                state = state.copy(finishCurrentTrack = false)
                pauseForExpiredCountdown(withFade = false)
                return
            }
            if (enabled && state.isFadingOut) {
                onFadeMultiplierChange(1f)
            }
            state = state.copy(
                mode = currentMode.copy(finishCurrentTrack = enabled),
                finishCurrentTrack = enabled,
                isFadingOut = if (enabled) false else state.isFadingOut,
            )
            if (!currentMode.waitingForTrackEnd) {
                evaluateCountdown()
                startTickLoop()
            }
        } else {
            state = state.copy(finishCurrentTrack = enabled)
        }
    }

    fun setFadeOutEnabled(enabled: Boolean) {
        saveSetting(AppConfigKeys.SLEEP_TIMER_FADE_OUT, enabled.toString())
        if (!enabled && state.isFadingOut) {
            onFadeMultiplierChange(1f)
        }
        state = state.copy(
            fadeOutEnabled = enabled,
            isFadingOut = if (enabled) state.isFadingOut else false,
        )
        if (state.mode is SleepTimerMode.Countdown && !state.isWaitingForTrackEnd) {
            evaluateCountdown()
            startTickLoop()
        }
    }

    fun setCustomMinutes(minutes: Int) {
        val clamped = minutes.coerceIn(MIN_CUSTOM_MINUTES, MAX_CUSTOM_MINUTES)
        if (state.customMinutes == clamped) return
        state = state.copy(customMinutes = clamped)
        saveSetting(AppConfigKeys.SLEEP_TIMER_CUSTOM_MINUTES, clamped.toString())
    }

    fun shouldStopAtTrackEnd(): Boolean = state.isWaitingForTrackEnd

    fun onTrackNaturallyCompleted(): Boolean {
        if (!state.isWaitingForTrackEnd) return false
        tickJob?.cancel()
        tickJob = null
        fadeRestoreJob?.cancel()
        fadeRestoreJob = null
        onFadeMultiplierChange(1f)
        state = state.copy(
            mode = SleepTimerMode.Off,
            remainingSeconds = 0L,
            isFadingOut = false,
        )
        onShowMessage("Таймер сна: воспроизведение остановлено после трека")
        return true
    }

    fun onPlaybackTick() {
        val currentMode = state.mode as? SleepTimerMode.Countdown ?: return
        if (!currentMode.waitingForTrackEnd) {
            evaluateCountdown()
        }
    }

    fun onPlaybackResumedOrStarted() {
        if (!state.isFadingOut) {
            fadeRestoreJob?.cancel()
            fadeRestoreJob = null
            onFadeMultiplierChange(1f)
        }
    }

    fun release() {
        tickJob?.cancel()
        tickJob = null
        fadeRestoreJob?.cancel()
        fadeRestoreJob = null
        onFadeMultiplierChange(1f)
    }

    private fun startTickLoop() {
        tickJob?.cancel()
        tickJob = scope.launch {
            while (true) {
                val activeMode = state.mode as? SleepTimerMode.Countdown ?: break
                if (activeMode.waitingForTrackEnd) break

                val isFading = evaluateCountdown()
                val currentMode = state.mode as? SleepTimerMode.Countdown ?: break
                if (currentMode.waitingForTrackEnd) break

                val remainingMs = (currentMode.deadlineMs - clock()).coerceAtLeast(0L)
                if (remainingMs <= 0L) continue

                val delayMs = if (isFading) {
                    FADE_TICK_INTERVAL_MS
                } else {
                    val fadeWindowMs = resolveFadeWindowMs(currentMode)
                    val toFadeBoundary = if (fadeWindowMs > 0L && remainingMs > fadeWindowMs) {
                        remainingMs - fadeWindowMs
                    } else {
                        Long.MAX_VALUE
                    }
                    val toSecondBoundary = (remainingMs % 1000L).let { if (it == 0L) 1000L else it }
                    minOf(toSecondBoundary, toFadeBoundary, NORMAL_TICK_MAX_INTERVAL_MS)
                        .coerceAtLeast(MIN_TICK_INTERVAL_MS)
                }
                delay(delayMs)
            }
        }
    }

    private fun evaluateCountdown(): Boolean {
        val activeMode = state.mode as? SleepTimerMode.Countdown ?: return false
        if (activeMode.waitingForTrackEnd) return false

        val remainingMs = (activeMode.deadlineMs - clock()).coerceAtLeast(0L)
        if (remainingMs <= 0L) {
            handleCountdownExpired(activeMode)
            return false
        }

        val displaySeconds = ceilSeconds(remainingMs)
        val fadeWindowMs = resolveFadeWindowMs(activeMode)
        val shouldFade = fadeWindowMs > 0L && remainingMs <= fadeWindowMs && isActivelyPlaying()
        if (shouldFade) {
            val factor = (remainingMs.toFloat() / fadeWindowMs.toFloat()).coerceIn(0f, 1f)
            onFadeMultiplierChange(factor)
        } else if (state.isFadingOut) {
            onFadeMultiplierChange(1f)
        }

        if (state.remainingSeconds != displaySeconds || state.isFadingOut != shouldFade) {
            state = state.copy(
                remainingSeconds = displaySeconds,
                isFadingOut = shouldFade,
            )
        }
        return shouldFade
    }

    private fun handleCountdownExpired(activeMode: SleepTimerMode.Countdown) {
        tickJob?.cancel()
        tickJob = null
        if (!isActivelyPlaying()) {
            onFadeMultiplierChange(1f)
            state = state.copy(
                mode = SleepTimerMode.Off,
                remainingSeconds = 0L,
                isFadingOut = false,
            )
            return
        }
        if (activeMode.finishCurrentTrack) {
            onFadeMultiplierChange(1f)
            state = state.copy(
                mode = activeMode.copy(waitingForTrackEnd = true),
                remainingSeconds = 0L,
                isFadingOut = false,
            )
            return
        }
        pauseForExpiredCountdown(withFade = state.fadeOutEnabled)
    }

    private fun pauseForExpiredCountdown(withFade: Boolean) {
        if (!isActivelyPlaying()) {
            onFadeMultiplierChange(1f)
            state = state.copy(
                mode = SleepTimerMode.Off,
                remainingSeconds = 0L,
                isFadingOut = false,
            )
            return
        }
        if (withFade) {
            onFadeMultiplierChange(0f)
        }
        onPausePlayback()
        state = state.copy(
            mode = SleepTimerMode.Off,
            remainingSeconds = 0L,
            isFadingOut = false,
        )
        if (withFade && fadeRestoreDelayMs > 0L) {
            // Задержка даёт аудиовыходу замолкнуть после pause(), прежде чем вернуть усиление к 1.0.
            fadeRestoreJob?.cancel()
            fadeRestoreJob = scope.launch {
                delay(fadeRestoreDelayMs)
                if (!state.isFadingOut) {
                    onFadeMultiplierChange(1f)
                }
            }
        } else {
            onFadeMultiplierChange(1f)
        }
        onShowMessage("Таймер сна: воспроизведение приостановлено")
    }

    private fun resolveFadeWindowMs(mode: SleepTimerMode.Countdown): Long {
        if (mode.finishCurrentTrack || !state.fadeOutEnabled || fadeOutDurationMs <= 0L) return 0L
        return minOf(fadeOutDurationMs, (mode.initialDurationMs / 2L).coerceAtLeast(1_000L))
    }

    private fun ceilSeconds(remainingMs: Long): Long =
        if (remainingMs <= 0L) 0L else (remainingMs + 999L) / 1000L

    companion object {
        val PRESET_MINUTES = listOf(5, 10, 15, 30, 45, 60)
        const val MIN_CUSTOM_MINUTES = 1
        const val MAX_CUSTOM_MINUTES = 180
        const val DEFAULT_CUSTOM_MINUTES = 20
        const val DEFAULT_FADE_OUT_DURATION_MS = 10_000L
        const val DEFAULT_FADE_RESTORE_DELAY_MS = 150L
        private const val MILLIS_PER_MINUTE = 60_000L
        private const val FADE_TICK_INTERVAL_MS = 80L
        private const val NORMAL_TICK_MAX_INTERVAL_MS = 500L
        private const val MIN_TICK_INTERVAL_MS = 50L
    }
}

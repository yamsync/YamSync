package io.github.audiz

import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import io.github.audiz.util.AppLogger

object MediaSessionHost {
    private const val STANDALONE_UP_DEDUP_MS = 1_000L
    private const val CROSS_CHANNEL_DOWN_DEDUP_MS = 120L

    private val keyDedupLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var lastHandledKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN
    private var lastHandledDownTime: Long = -1L
    private var lastHandledEventTime: Long = -1L
    private var lastHandledWallUptimeMs: Long = 0L

    fun isMediaKeyCode(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK,
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
        KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
        KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        KeyEvent.KEYCODE_MEDIA_REWIND -> true
        else -> false
    }

    fun handleKeyEvent(keyEvent: KeyEvent, source: String): Boolean {
        val keyCode = keyEvent.keyCode
        val actionName = when (keyEvent.action) {
            KeyEvent.ACTION_DOWN -> "DOWN"
            KeyEvent.ACTION_UP -> "UP"
            else -> keyEvent.action.toString()
        }
        AppLogger.d(
            "MediaSessionHost",
            "KeyEvent[$source]: action=$actionName code=$keyCode(${KeyEvent.keyCodeToString(keyCode)}) " +
                "downTime=${keyEvent.downTime} eventTime=${keyEvent.eventTime} repeat=${keyEvent.repeatCount} scan=${keyEvent.scanCode}",
        )

        if (!isMediaKeyCode(keyCode)) return false
        if (keyEvent.repeatCount > 0) return true

        val shouldDispatch = synchronized(keyDedupLock) {
            val now = SystemClock.uptimeMillis()
            val sameKey = keyCode == lastHandledKeyCode
            val sameDownTime = sameKey && keyEvent.downTime > 0L && keyEvent.downTime == lastHandledDownTime
            val sameEventTime = sameKey && keyEvent.eventTime > 0L && keyEvent.eventTime == lastHandledEventTime
            val elapsedMs = now - lastHandledWallUptimeMs

            when (keyEvent.action) {
                KeyEvent.ACTION_DOWN -> {
                    // Защита от двойного срабатывания, если один и тот же KeyEvent пришёл сразу в несколько каналов
                    // (Activity, динамический ACTION_MEDIA_BUTTON receiver, Media3 MediaSession).
                    if (sameDownTime || sameEventTime || (sameKey && elapsedMs in 0..CROSS_CHANNEL_DOWN_DEDUP_MS)) {
                        AppLogger.d("MediaSessionHost", "KeyEvent[$source]: дубль DOWN отброшен (elapsed=${elapsedMs}ms)")
                        false
                    } else {
                        lastHandledKeyCode = keyCode
                        lastHandledDownTime = keyEvent.downTime
                        lastHandledEventTime = keyEvent.eventTime
                        lastHandledWallUptimeMs = now
                        true
                    }
                }
                KeyEvent.ACTION_UP -> {
                    if (sameDownTime || sameEventTime || (sameKey && elapsedMs in 0..STANDALONE_UP_DEDUP_MS)) {
                        false
                    } else {
                        // Часть виджетов и CAN-адаптеров на Android-магнитолах шлёт одиночный ACTION_UP без ACTION_DOWN.
                        lastHandledKeyCode = keyCode
                        lastHandledDownTime = keyEvent.downTime
                        lastHandledEventTime = keyEvent.eventTime
                        lastHandledWallUptimeMs = now
                        true
                    }
                }
                else -> false
            }
        }

        if (!shouldDispatch) return true

        val dispatch = { dispatchMediaKeyCode(keyCode, source) }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch()
        } else {
            mainHandler.post { dispatch() }
        }
        return true
    }

    internal fun extractKeyEvent(intent: Intent?): KeyEvent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }
    }

    private fun dispatchMediaKeyCode(keyCode: Int, source: String): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY -> {
            dispatchPlay("$source/KEYCODE_MEDIA_PLAY")
            true
        }
        KeyEvent.KEYCODE_MEDIA_PAUSE -> {
            dispatchPause("$source/KEYCODE_MEDIA_PAUSE")
            true
        }
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
            dispatchTogglePlayPause("$source/KEYCODE_MEDIA_PLAY_PAUSE")
            true
        }
        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> {
            dispatchNext("$source/${KeyEvent.keyCodeToString(keyCode)}")
            true
        }
        KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> {
            dispatchPrev("$source/${KeyEvent.keyCodeToString(keyCode)}")
            true
        }
        KeyEvent.KEYCODE_MEDIA_STOP -> {
            dispatchPause("$source/KEYCODE_MEDIA_STOP")
            true
        }
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
            dispatchFastForward("$source/KEYCODE_MEDIA_FAST_FORWARD")
            true
        }
        KeyEvent.KEYCODE_MEDIA_REWIND -> {
            dispatchRewind("$source/KEYCODE_MEDIA_REWIND")
            true
        }
        else -> false
    }

    private fun ensureControllerReady() {
        try {
            MediaPlaybackBridge.ensureControllerInitialized?.invoke()
        } catch (e: Throwable) {
            AppLogger.e("MediaSessionHost", "Ошибка инициализации контроллера плеера: ${e.message}", e)
        }
    }

    private fun dispatchPlay(source: String) {
        AppLogger.d("MediaSessionHost", "Команда PLAY ($source)")
        ensureControllerReady()
        MediaPlaybackBridge.onPlay?.invoke()
    }

    private fun dispatchPause(source: String) {
        AppLogger.d("MediaSessionHost", "Команда PAUSE ($source)")
        MediaPlaybackBridge.onPause?.invoke()
    }

    private fun dispatchTogglePlayPause(source: String) {
        AppLogger.d("MediaSessionHost", "Команда TOGGLE ($source)")
        ensureControllerReady()
        MediaPlaybackBridge.onTogglePlayPause?.invoke()
    }

    private fun dispatchNext(source: String) {
        AppLogger.d("MediaSessionHost", "Команда NEXT ($source)")
        ensureControllerReady()
        MediaPlaybackBridge.onNext?.invoke()
    }

    private fun dispatchPrev(source: String) {
        AppLogger.d("MediaSessionHost", "Команда PREV ($source)")
        ensureControllerReady()
        MediaPlaybackBridge.onPrev?.invoke()
    }

    private fun dispatchFastForward(source: String) {
        AppLogger.d("MediaSessionHost", "Команда FAST_FORWARD ($source)")
        ensureControllerReady()
        val target = MediaPlaybackBridge.currentPositionMs + 15_000L
        MediaPlaybackBridge.onSeek?.invoke(target)
    }

    private fun dispatchRewind(source: String) {
        AppLogger.d("MediaSessionHost", "Команда REWIND ($source)")
        ensureControllerReady()
        val target = (MediaPlaybackBridge.currentPositionMs - 15_000L).coerceAtLeast(0L)
        MediaPlaybackBridge.onSeek?.invoke(target)
    }
}

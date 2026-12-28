package io.github.audiz

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.RatingCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.media.session.MediaButtonReceiver
import io.github.audiz.util.AppLogger

object MediaSessionHost {
    private const val SESSION_TAG = "YamSyncMediaSession"
    private const val STANDALONE_UP_DEDUP_MS = 1_000L
    private const val CROSS_CHANNEL_DOWN_DEDUP_MS = 120L

    internal const val SUPPORTED_ACTIONS: Long =
        PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_FAST_FORWARD or
            PlaybackStateCompat.ACTION_REWIND or
            PlaybackStateCompat.ACTION_SET_RATING or
            PlaybackStateCompat.ACTION_PREPARE or
            PlaybackStateCompat.ACTION_PREPARE_FROM_MEDIA_ID or
            PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or
            PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH

    private val lock = Any()
    private val keyDedupLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var session: MediaSessionCompat? = null
    private var lastHandledKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN
    private var lastHandledDownTime: Long = -1L
    private var lastHandledEventTime: Long = -1L
    private var lastHandledWallUptimeMs: Long = 0L

    private val sessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPrepare() {
            AppLogger.d("MediaSessionHost", "Callback: onPrepare")
            ensureControllerReady()
        }

        override fun onPrepareFromMediaId(mediaId: String?, extras: Bundle?) {
            AppLogger.d("MediaSessionHost", "Callback: onPrepareFromMediaId($mediaId)")
            ensureControllerReady()
        }

        override fun onPlay() {
            dispatchPlay("MediaSession.onPlay")
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            dispatchPlay("MediaSession.onPlayFromMediaId($mediaId)")
        }

        override fun onPlayFromSearch(query: String?, extras: Bundle?) {
            dispatchPlay("MediaSession.onPlayFromSearch($query)")
        }

        override fun onPause() {
            dispatchPause("MediaSession.onPause")
        }

        override fun onStop() {
            // Автомагнитолы часто шлют STOP вместо PAUSE при переключении источника или сворачивании;
            // переводим на паузу, не сбрасывая очередь и текущую позицию.
            dispatchPause("MediaSession.onStop")
        }

        override fun onSkipToNext() {
            dispatchNext("MediaSession.onSkipToNext")
        }

        override fun onSkipToPrevious() {
            dispatchPrev("MediaSession.onSkipToPrevious")
        }

        override fun onSeekTo(pos: Long) {
            AppLogger.d("MediaSessionHost", "Callback: onSeekTo($pos)")
            ensureControllerReady()
            MediaPlaybackBridge.onSeek?.invoke(pos)
        }

        override fun onFastForward() {
            dispatchFastForward("MediaSession.onFastForward")
        }

        override fun onRewind() {
            dispatchRewind("MediaSession.onRewind")
        }

        override fun onSetRating(rating: RatingCompat?) {
            ensureControllerReady()
            MediaPlaybackBridge.onToggleLike?.invoke()
        }

        override fun onSetRating(rating: RatingCompat?, extras: Bundle?) {
            ensureControllerReady()
            MediaPlaybackBridge.onToggleLike?.invoke()
        }

        override fun onCustomAction(action: String?, extras: Bundle?) {
            AppLogger.d("MediaSessionHost", "Callback: onCustomAction($action)")
            ensureControllerReady()
            when (action) {
                MediaPlaybackService.ACTION_TOGGLE_LIKE -> MediaPlaybackBridge.onToggleLike?.invoke()
                MediaPlaybackService.ACTION_CLOSE_APP -> MediaPlaybackBridge.onCloseApp?.invoke()
                MediaPlaybackService.ACTION_DISLIKE -> MediaPlaybackBridge.onDislike?.invoke()
            }
        }

        override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
            val keyEvent = extractKeyEvent(mediaButtonEvent)
            if (keyEvent == null) {
                AppLogger.d("MediaSessionHost", "onMediaButtonEvent без KeyEvent: action=${mediaButtonEvent.action}")
                return super.onMediaButtonEvent(mediaButtonEvent)
            }
            return handleKeyEvent(keyEvent, "MediaSession.onMediaButtonEvent") ||
                super.onMediaButtonEvent(mediaButtonEvent)
        }
    }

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
                "downTime=${keyEvent.downTime} eventTime=${keyEvent.eventTime} repeat=${keyEvent.repeatCount} scan=${keyEvent.scanCode}"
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
                    // (Activity, динамический ACTION_MEDIA_BUTTON receiver, MediaSession).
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

    internal fun getOrCreate(context: Context): MediaSessionCompat {
        session?.let { return it }
        return synchronized(lock) {
            session?.let { return@synchronized it }
            val appContext = context.applicationContext
            // mbrIntent = null: MediaSessionCompat 1.7 сам создаст FLAG_MUTABLE PendingIntent на API 31+.
            val mbrComponent = ComponentName(appContext, MediaButtonReceiver::class.java)
            val created = MediaSessionCompat(appContext, SESSION_TAG, mbrComponent, null).apply {
                appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)?.let { launch ->
                    launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    val pi = PendingIntent.getActivity(
                        appContext,
                        0,
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    setSessionActivity(pi)
                }
                setPlaybackToLocal(AudioManager.STREAM_MUSIC)
                setRatingType(RatingCompat.RATING_HEART)
                setCallback(sessionCallback, mainHandler)
                setPlaybackState(
                    PlaybackStateCompat.Builder()
                        .setActions(SUPPORTED_ACTIONS)
                        .setState(PlaybackStateCompat.STATE_PAUSED, 0L, 0f, SystemClock.elapsedRealtime())
                        .build()
                )
                isActive = true
            }
            session = created
            created
        }
    }

    internal fun ensureActive(context: Context) {
        val current = getOrCreate(context)
        if (!current.isActive) {
            current.isActive = true
        }
    }

    internal fun updateMetadata(context: Context, metadata: MediaMetadataCompat) {
        getOrCreate(context).setMetadata(metadata)
    }

    internal fun updatePlaybackState(context: Context, state: PlaybackStateCompat) {
        getOrCreate(context).setPlaybackState(state)
    }

    internal fun handleMediaButtonIntent(context: Context, intent: Intent): KeyEvent? {
        return MediaButtonReceiver.handleIntent(getOrCreate(context), intent)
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

    internal fun release() {
        synchronized(lock) {
            val current = session ?: return
            session = null
            try {
                current.isActive = false
                current.release()
            } catch (e: Exception) {
                AppLogger.e("MediaSessionHost", "Ошибка освобождения MediaSessionCompat: ${e.message}", e)
            }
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

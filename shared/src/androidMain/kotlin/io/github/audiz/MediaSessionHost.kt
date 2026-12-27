package io.github.audiz

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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

internal object MediaSessionHost {
    private const val SESSION_TAG = "YamSyncMediaSession"
    private const val STANDALONE_UP_DEDUP_MS = 1_000L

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
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var session: MediaSessionCompat? = null
    private var lastHandledDownKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN
    private var lastHandledDownUptimeMs: Long = 0L

    private val sessionCallback = object : MediaSessionCompat.Callback() {
        override fun onPrepare() {
            AppLogger.d("MediaSessionHost", "onPrepare")
            ensureControllerReady()
        }

        override fun onPrepareFromMediaId(mediaId: String?, extras: Bundle?) {
            AppLogger.d("MediaSessionHost", "onPrepareFromMediaId($mediaId)")
            ensureControllerReady()
        }

        override fun onPlay() {
            dispatchPlay("onPlay")
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            dispatchPlay("onPlayFromMediaId($mediaId)")
        }

        override fun onPlayFromSearch(query: String?, extras: Bundle?) {
            dispatchPlay("onPlayFromSearch($query)")
        }

        override fun onPause() {
            dispatchPause("onPause")
        }

        override fun onStop() {
            // Автомагнитолы часто шлют STOP вместо PAUSE при переключении источника или сворачивании;
            // переводим на паузу, не сбрасывая очередь и текущую позицию.
            dispatchPause("onStop")
        }

        override fun onSkipToNext() {
            dispatchNext("onSkipToNext")
        }

        override fun onSkipToPrevious() {
            dispatchPrev("onSkipToPrevious")
        }

        override fun onSeekTo(pos: Long) {
            ensureControllerReady()
            MediaPlaybackBridge.onSeek?.invoke(pos)
        }

        override fun onFastForward() {
            dispatchFastForward()
        }

        override fun onRewind() {
            dispatchRewind()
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
            ensureControllerReady()
            when (action) {
                MediaPlaybackService.ACTION_TOGGLE_LIKE -> MediaPlaybackBridge.onToggleLike?.invoke()
                MediaPlaybackService.ACTION_CLOSE_APP -> MediaPlaybackBridge.onCloseApp?.invoke()
                MediaPlaybackService.ACTION_DISLIKE -> MediaPlaybackBridge.onDislike?.invoke()
            }
        }

        override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
            val keyEvent = extractKeyEvent(mediaButtonEvent) ?: return super.onMediaButtonEvent(mediaButtonEvent)
            val now = SystemClock.uptimeMillis()
            return when (keyEvent.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (keyEvent.repeatCount > 0) return true
                    lastHandledDownKeyCode = keyEvent.keyCode
                    lastHandledDownUptimeMs = now
                    dispatchMediaKeyCode(keyEvent.keyCode) || super.onMediaButtonEvent(mediaButtonEvent)
                }
                KeyEvent.ACTION_UP -> {
                    val matchesHandledDown = keyEvent.keyCode == lastHandledDownKeyCode &&
                        (now - lastHandledDownUptimeMs) <= STANDALONE_UP_DEDUP_MS
                    if (matchesHandledDown) {
                        lastHandledDownKeyCode = KeyEvent.KEYCODE_UNKNOWN
                        true
                    } else {
                        // Часть виджетов на Android-магнитолах шлёт одиночный ACTION_UP без ACTION_DOWN.
                        dispatchMediaKeyCode(keyEvent.keyCode) || super.onMediaButtonEvent(mediaButtonEvent)
                    }
                }
                else -> super.onMediaButtonEvent(mediaButtonEvent)
            }
        }
    }

    fun getOrCreate(context: Context): MediaSessionCompat {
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

    fun ensureActive(context: Context) {
        val current = getOrCreate(context)
        if (!current.isActive) {
            current.isActive = true
        }
    }

    fun updateMetadata(context: Context, metadata: MediaMetadataCompat) {
        getOrCreate(context).setMetadata(metadata)
    }

    fun updatePlaybackState(context: Context, state: PlaybackStateCompat) {
        getOrCreate(context).setPlaybackState(state)
    }

    fun handleMediaButtonIntent(context: Context, intent: Intent): KeyEvent? {
        return MediaButtonReceiver.handleIntent(getOrCreate(context), intent)
    }

    fun release() {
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

    private fun extractKeyEvent(intent: Intent): KeyEvent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
        }
    }

    private fun dispatchMediaKeyCode(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY -> {
            dispatchPlay("KEYCODE_MEDIA_PLAY")
            true
        }
        KeyEvent.KEYCODE_MEDIA_PAUSE -> {
            dispatchPause("KEYCODE_MEDIA_PAUSE")
            true
        }
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
            dispatchTogglePlayPause("KEYCODE_MEDIA_PLAY_PAUSE")
            true
        }
        KeyEvent.KEYCODE_MEDIA_NEXT -> {
            dispatchNext("KEYCODE_MEDIA_NEXT")
            true
        }
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
            dispatchPrev("KEYCODE_MEDIA_PREVIOUS")
            true
        }
        KeyEvent.KEYCODE_MEDIA_STOP -> {
            dispatchPause("KEYCODE_MEDIA_STOP")
            true
        }
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
            dispatchFastForward()
            true
        }
        KeyEvent.KEYCODE_MEDIA_REWIND -> {
            dispatchRewind()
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

    private fun dispatchFastForward() {
        ensureControllerReady()
        val target = MediaPlaybackBridge.currentPositionMs + 15_000L
        MediaPlaybackBridge.onSeek?.invoke(target)
    }

    private fun dispatchRewind() {
        ensureControllerReady()
        val target = (MediaPlaybackBridge.currentPositionMs - 15_000L).coerceAtLeast(0L)
        MediaPlaybackBridge.onSeek?.invoke(target)
    }
}

package io.github.audiz

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.MediaBrowserServiceCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import io.github.audiz.util.AppLogger

object MediaPlaybackBridge {
    var onPlay: (() -> Unit)? = null
    var onPause: (() -> Unit)? = null
    var onTogglePlayPause: (() -> Unit)? = null
    var onNext: (() -> Unit)? = null
    var onPrev: (() -> Unit)? = null
    var onSeek: ((Long) -> Unit)? = null
    var onToggleLike: (() -> Unit)? = null
    var onDislike: (() -> Unit)? = null
    var onCloseApp: (() -> Unit)? = null
    var closeAppHandler: (() -> Unit)? = null
    var ensureControllerInitialized: (() -> Unit)? = null
    var releaseControllerHandler: (() -> Unit)? = null

    var currentTrackId: String? = null
    var currentTitle: String = ""
    var currentArtist: String = ""
    var currentCoverUri: String? = null
    @Volatile var currentArtworkBitmap: android.graphics.Bitmap? = null
    @Volatile var currentPositionMs: Long = 0L
    @Volatile var durationMs: Long = 0L
    @Volatile var isPlaying: Boolean = false
    @Volatile var isLiked: Boolean = false
    @Volatile var hasLostAudioFocusPermanently: Boolean = false

    fun clearPlaybackCallbacks() {
        onPlay = null
        onPause = null
        onTogglePlayPause = null
        onNext = null
        onPrev = null
        onSeek = null
        onToggleLike = null
        onDislike = null
        onCloseApp = null
    }
}

class MediaPlaybackService : MediaBrowserServiceCompat() {

    companion object {
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "media_playback_channel"
        const val MEDIA_ROOT_ID = "yamsync_root"
        internal const val CURRENT_TRACK_MEDIA_ID = "yamsync_current"

        const val ACTION_PLAY = "io.github.audiz.ACTION_PLAY"
        const val ACTION_PAUSE = "io.github.audiz.ACTION_PAUSE"
        const val ACTION_TOGGLE = "io.github.audiz.ACTION_TOGGLE"
        const val ACTION_NEXT = "io.github.audiz.ACTION_NEXT"
        const val ACTION_PREV = "io.github.audiz.ACTION_PREV"
        const val ACTION_REWIND = "io.github.audiz.ACTION_REWIND"
        const val ACTION_FAST_FORWARD = "io.github.audiz.ACTION_FAST_FORWARD"
        const val ACTION_TOGGLE_LIKE = "io.github.audiz.ACTION_TOGGLE_LIKE"
        const val ACTION_CLOSE_APP = "io.github.audiz.ACTION_CLOSE_APP"
        const val ACTION_DISLIKE = "io.github.audiz.ACTION_DISLIKE"
        const val ACTION_STOP = "io.github.audiz.ACTION_STOP"
        const val ACTION_UPDATE = "io.github.audiz.ACTION_UPDATE"

        @Volatile internal var activeInstance: MediaPlaybackService? = null
        @Volatile internal var isInForeground: Boolean = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isMediaButtonReceiverRegistered = false

    // Динамический ресивер ловит неявные broadcast'ы ACTION_MEDIA_BUTTON от сервисов автомагнитол
    // (например, FYT/DuduOS com.syu.ms), которые на Android 8+ не доходят до манифестного MediaButtonReceiver.
    private val dynamicMediaButtonReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_MEDIA_BUTTON) return
            val keyEvent = MediaSessionHost.extractKeyEvent(intent)
            val otherAudioActive = !MediaPlaybackBridge.isPlaying && isSystemMusicActive()
            val lostFocus = MediaPlaybackBridge.hasLostAudioFocusPermanently
            AppLogger.d(
                "MediaPlaybackService",
                "Dynamic ACTION_MEDIA_BUTTON: ordered=$isOrderedBroadcast, isPlaying=${MediaPlaybackBridge.isPlaying}, " +
                    "otherAudioActive=$otherAudioActive, lostFocus=$lostFocus, code=${keyEvent?.keyCode}"
            )
            // Если YamSync на паузе и фокус постоянно забрал другой источник (например, FM-радио или другой плеер),
            // не перехватываем и не глушим broadcast, чтобы не мешать штатным источникам магнитолы.
            if (keyEvent == null || (!MediaPlaybackBridge.isPlaying && (otherAudioActive || lostFocus))) return
            ensureControllerReady()
            val handled = MediaSessionHost.handleKeyEvent(keyEvent, "DynamicMediaButtonReceiver")
            if (handled && isOrderedBroadcast) {
                try {
                    abortBroadcast()
                } catch (_: Throwable) {}
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppContextHolder.appContext = applicationContext
        activeInstance = this
        // Регистрируем sessionToken сразу в onCreate, чтобы лаунчеры магнитол и MediaBrowser-клиенты
        // могли подключаться даже при холодном старте сервиса без открытой Activity.
        sessionToken = MediaSessionHost.getOrCreate(applicationContext).sessionToken
        registerDynamicMediaButtonReceiver()
    }

    override fun onGetRoot(
        clientPackageName: String,
        clientUid: Int,
        rootHints: Bundle?
    ): BrowserRoot {
        AppLogger.d("MediaPlaybackService", "MediaBrowser onGetRoot: $clientPackageName")
        if (MediaPlaybackBridge.onPlay == null) {
            mainHandler.post { ensureControllerReady() }
        }
        return BrowserRoot(MEDIA_ROOT_ID, Bundle())
    }

    override fun onLoadChildren(
        parentId: String,
        result: Result<MutableList<MediaBrowserCompat.MediaItem>>
    ) {
        val items = mutableListOf<MediaBrowserCompat.MediaItem>()
        if (parentId == MEDIA_ROOT_ID && MediaPlaybackBridge.currentTitle.isNotBlank()) {
            val descBuilder = MediaDescriptionCompat.Builder()
                .setMediaId(CURRENT_TRACK_MEDIA_ID)
                .setTitle(MediaPlaybackBridge.currentTitle)
                .setSubtitle(MediaPlaybackBridge.currentArtist.ifBlank { "YamSync" })
            val art = MediaPlaybackBridge.currentArtworkBitmap
            if (art != null && !art.isRecycled) {
                descBuilder.setIconBitmap(art)
            }
            items.add(
                MediaBrowserCompat.MediaItem(
                    descBuilder.build(),
                    MediaBrowserCompat.MediaItem.FLAG_PLAYABLE
                )
            )
        }
        result.sendResult(items)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_STOP -> {
                stopForegroundServiceOnly()
                return START_NOT_STICKY
            }
            ACTION_CLOSE_APP -> {
                // Вызов startInForeground страхует от ForegroundServiceDidNotStartInTimeException,
                // если сервис подняли через startForegroundService перед закрытием.
                if (!isInForeground) {
                    startInForeground()
                }
                closeApplication(applicationContext)
                return START_NOT_STICKY
            }
        }

        startInForeground()

        when (action) {
            Intent.ACTION_MEDIA_BUTTON -> {
                val keyEvent = MediaSessionHost.extractKeyEvent(intent)
                AppLogger.d("MediaPlaybackService", "onStartCommand: ACTION_MEDIA_BUTTON code=${keyEvent?.keyCode}")
                ensureControllerReady()
                MediaSessionHost.handleMediaButtonIntent(applicationContext, intent)
            }
            ACTION_PLAY -> {
                AppLogger.d("MediaPlaybackService", "onStartCommand: ACTION_PLAY")
                ensureControllerReady()
                MediaPlaybackBridge.onPlay?.invoke()
            }
            ACTION_PAUSE -> {
                AppLogger.d("MediaPlaybackService", "onStartCommand: ACTION_PAUSE")
                MediaPlaybackBridge.onPause?.invoke()
            }
            ACTION_TOGGLE -> {
                AppLogger.d("MediaPlaybackService", "onStartCommand: ACTION_TOGGLE")
                ensureControllerReady()
                MediaPlaybackBridge.onTogglePlayPause?.invoke()
            }
            ACTION_NEXT -> {
                AppLogger.d("MediaPlaybackService", "onStartCommand: ACTION_NEXT")
                ensureControllerReady()
                MediaPlaybackBridge.onNext?.invoke()
            }
            ACTION_PREV -> {
                AppLogger.d("MediaPlaybackService", "onStartCommand: ACTION_PREV")
                ensureControllerReady()
                MediaPlaybackBridge.onPrev?.invoke()
            }
            ACTION_REWIND -> {
                ensureControllerReady()
                val target = (MediaPlaybackBridge.currentPositionMs - 15_000L).coerceAtLeast(0L)
                MediaPlaybackBridge.onSeek?.invoke(target)
            }
            ACTION_FAST_FORWARD -> {
                ensureControllerReady()
                val target = MediaPlaybackBridge.currentPositionMs + 15_000L
                MediaPlaybackBridge.onSeek?.invoke(target)
            }
            ACTION_TOGGLE_LIKE -> {
                ensureControllerReady()
                MediaPlaybackBridge.onToggleLike?.invoke()
            }
            ACTION_DISLIKE -> {
                ensureControllerReady()
                MediaPlaybackBridge.onDislike?.invoke()
            }
        }

        refreshForegroundNotification()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Не останавливаем воспроизведение при очистке недавних задач на телефоне или автомагнитоле.
        AppLogger.d("MediaPlaybackService", "onTaskRemoved: сохраняем фоновый сервис активным")
    }

    override fun onDestroy() {
        unregisterDynamicMediaButtonReceiver()
        if (activeInstance === this) {
            activeInstance = null
        }
        isInForeground = false
        super.onDestroy()
    }

    private fun isSystemMusicActive(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return try { am.isMusicActive } catch (_: Throwable) { false }
    }

    private fun registerDynamicMediaButtonReceiver() {
        if (isMediaButtonReceiverRegistered) return
        try {
            val filter = IntentFilter(Intent.ACTION_MEDIA_BUTTON).apply {
                priority = IntentFilter.SYSTEM_HIGH_PRIORITY - 1
            }
            ContextCompat.registerReceiver(
                this,
                dynamicMediaButtonReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
            isMediaButtonReceiverRegistered = true
        } catch (e: Throwable) {
            AppLogger.e("MediaPlaybackService", "Ошибка регистрации dynamicMediaButtonReceiver: ${e.message}", e)
        }
    }

    private fun unregisterDynamicMediaButtonReceiver() {
        if (!isMediaButtonReceiverRegistered) return
        try {
            unregisterReceiver(dynamicMediaButtonReceiver)
        } catch (_: Throwable) {
        } finally {
            isMediaButtonReceiverRegistered = false
        }
    }

    internal fun stopForegroundServiceOnly() {
        isInForeground = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
        } catch (_: Throwable) {}
    }

    internal fun refreshForegroundNotification() {
        val runUpdate = {
            if (isInForeground) {
                try {
                    createNotificationChannel()
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.notify(NOTIFICATION_ID, buildNotification())
                } catch (e: Exception) {
                    AppLogger.e("MediaPlaybackService", "Ошибка обновления уведомления: ${e.message}")
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runUpdate()
        } else {
            mainHandler.post(runUpdate)
        }
    }

    private fun ensureControllerReady() {
        try {
            MediaPlaybackBridge.ensureControllerInitialized?.invoke()
        } catch (e: Throwable) {
            AppLogger.e("MediaPlaybackService", "Ошибка инициализации контроллера: ${e.message}", e)
        }
    }

    private fun getDrawableResId(name: String, fallback: Int): Int {
        val id = resources.getIdentifier(name, "drawable", packageName)
        return if (id != 0) id else fallback
    }

    private fun startInForeground() {
        createNotificationChannel()
        val notification = buildNotification()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isInForeground = true
        } catch (e: Exception) {
            isInForeground = false
            AppLogger.e("MediaPlaybackService", "Ошибка запуска startForeground: ${e.message}", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm?.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Фоновое воспроизведение музыки",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Управление воспроизведением и медиа-уведомление"
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setSound(null, null)
                }
                nm?.createNotificationChannel(channel)
            }
        }
    }

    private fun buildServicePendingIntent(requestCode: Int, action: String): PendingIntent {
        val intent = Intent(this, MediaPlaybackService::class.java).apply { this.action = action }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    private fun buildNotification(): Notification {
        val title = MediaPlaybackBridge.currentTitle.ifBlank { "Яндекс Музыка" }
        val artist = MediaPlaybackBridge.currentArtist.ifBlank { "YamSync" }
        val isPlaying = MediaPlaybackBridge.isPlaying

        // Кнопки транспорта идут через MediaButtonReceiver, чтобы нажатия из шторки и виджетов
        // автомагнитол не блокировались ограничениями фонового запуска сервисов на Android 8+.
        val prevIntent = MediaButtonReceiver.buildMediaButtonPendingIntent(
            this,
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
        ) ?: buildServicePendingIntent(3, ACTION_PREV)
        val playPauseIntent = MediaButtonReceiver.buildMediaButtonPendingIntent(
            this,
            PlaybackStateCompat.ACTION_PLAY_PAUSE
        ) ?: buildServicePendingIntent(1, ACTION_TOGGLE)
        val nextIntent = MediaButtonReceiver.buildMediaButtonPendingIntent(
            this,
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT
        ) ?: buildServicePendingIntent(2, ACTION_NEXT)

        val likeIntent = buildServicePendingIntent(6, ACTION_TOGGLE_LIKE)
        val closeIntent = PendingIntent.getBroadcast(
            this,
            7,
            Intent(this, MediaNotificationActionReceiver::class.java).apply {
                action = ACTION_CLOSE_APP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        val stopIntent = MediaButtonReceiver.buildMediaButtonPendingIntent(
            this,
            PlaybackStateCompat.ACTION_STOP
        )
        val session = MediaSessionHost.getOrCreate(applicationContext)
        val mediaStyle = MediaStyle()
            .setMediaSession(session.sessionToken)
            .setShowActionsInCompactView(1, 2, 3)
        if (stopIntent != null) {
            mediaStyle.setShowCancelButton(true)
            mediaStyle.setCancelButtonIntent(stopIntent)
        }

        val playPauseIcon = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playPauseTitle = if (isPlaying) "Пауза" else "Играть"
        val appIcon = applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.sym_def_app_icon

        val likeResName = if (MediaPlaybackBridge.isLiked) "ic_notification_heart_filled" else "ic_notification_heart_outline"
        val likeFallback = if (MediaPlaybackBridge.isLiked) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off
        val likeResId = getDrawableResId(likeResName, likeFallback)
        val likeTitle = if (MediaPlaybackBridge.isLiked) "В избранном" else "В избранное"

        val closeResId = getDrawableResId("ic_notification_close", android.R.drawable.ic_menu_close_clear_cancel)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(artist)
            .setSubText("YamSync")
            .setColor(0xFFFFCC00.toInt())
            .setColorized(true)
            .setSmallIcon(appIcon)
            .setContentIntent(launchIntent)
            .setStyle(mediaStyle)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setOngoing(isPlaying)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(NotificationCompat.Action.Builder(likeResId, likeTitle, likeIntent).build())
            .addAction(NotificationCompat.Action.Builder(android.R.drawable.ic_media_previous, "Назад", prevIntent).build())
            .addAction(NotificationCompat.Action.Builder(playPauseIcon, playPauseTitle, playPauseIntent).build())
            .addAction(NotificationCompat.Action.Builder(android.R.drawable.ic_media_next, "Вперед", nextIntent).build())
            .addAction(NotificationCompat.Action.Builder(closeResId, "Закрыть", closeIntent).build())

        val artwork = MediaPlaybackBridge.currentArtworkBitmap
        if (artwork != null && !artwork.isRecycled) {
            builder.setLargeIcon(artwork)
        }

        return builder.build()
    }
}

class MediaNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == MediaPlaybackService.ACTION_CLOSE_APP) {
            closeApplication(context.applicationContext)
        }
    }
}

private fun closeApplication(context: Context) {
    try {
        MediaPlaybackBridge.onPause?.invoke()
    } catch (_: Throwable) {}
    try {
        MediaPlaybackBridge.closeAppHandler?.invoke()
    } catch (_: Throwable) {}
    try {
        MediaPlaybackService.activeInstance?.stopForegroundServiceOnly()
            ?: context.stopService(Intent(context, MediaPlaybackService::class.java))
    } catch (_: Throwable) {}
    try {
        MediaPlaybackBridge.releaseControllerHandler?.invoke()
    } catch (_: Throwable) {}
    try {
        android.os.Process.killProcess(android.os.Process.myPid())
        kotlin.system.exitProcess(0)
    } catch (_: Throwable) {}
}

object MediaPlaybackServiceManager {
    fun startOrUpdate(context: Context, title: String, artist: String, isPlaying: Boolean) {
        MediaPlaybackBridge.currentTitle = title
        MediaPlaybackBridge.currentArtist = artist
        MediaPlaybackBridge.isPlaying = isPlaying

        val running = MediaPlaybackService.activeInstance
        if (running != null && MediaPlaybackService.isInForeground) {
            running.refreshForegroundNotification()
            return
        }

        val intent = Intent(context, MediaPlaybackService::class.java).apply {
            action = MediaPlaybackService.ACTION_UPDATE
        }
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (e: Exception) {
            AppLogger.e("MediaPlaybackService", "Ошибка запуска foreground service: ${e.message}", e)
        }
    }

    fun updateNotification(context: Context) {
        val running = MediaPlaybackService.activeInstance
        if (running != null && MediaPlaybackService.isInForeground) {
            running.refreshForegroundNotification()
        }
    }

    fun updateLikedState(context: Context, isLiked: Boolean) {
        MediaPlaybackBridge.isLiked = isLiked
        updateNotification(context)
    }

    fun stop(context: Context) {
        try {
            val running = MediaPlaybackService.activeInstance
            if (running != null) {
                running.stopForegroundServiceOnly()
            } else {
                context.stopService(Intent(context, MediaPlaybackService::class.java))
            }
        } catch (e: Exception) {
            AppLogger.e("MediaPlaybackService", "Ошибка остановки foreground service: ${e.message}", e)
        }
    }
}

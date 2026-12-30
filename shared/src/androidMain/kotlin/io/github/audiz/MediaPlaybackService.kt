package io.github.audiz

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import io.github.audiz.auto.AutoBitmapLoader
import io.github.audiz.auto.AutoCustomCommands
import io.github.audiz.auto.AutoMediaId
import io.github.audiz.auto.AutoMediaLibraryCallback
import io.github.audiz.auto.AutoMediaLibraryRepository
import io.github.audiz.auto.AutoPlaybackController
import io.github.audiz.auto.YamSyncMediaPlayer
import io.github.audiz.auto.YamSyncNotificationProvider
import io.github.audiz.player.PlaybackRepeatMode
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

object MediaPlaybackBridge {
    var onPlay: (() -> Unit)? = null
    var onPause: (() -> Unit)? = null
    var onTogglePlayPause: (() -> Unit)? = null
    var onNext: (() -> Unit)? = null
    var onPrev: (() -> Unit)? = null
    var onSeek: ((Long) -> Unit)? = null
    var onRepeatModeChanged: ((PlaybackRepeatMode) -> Unit)? = null
    var onShuffleChanged: ((Boolean) -> Unit)? = null
    var onToggleLike: (() -> Unit)? = null
    var onDislike: (() -> Unit)? = null
    var onCloseApp: (() -> Unit)? = null
    var closeAppHandler: (() -> Unit)? = null
    var ensureControllerInitialized: (() -> Unit)? = null
    var releaseControllerHandler: (() -> Unit)? = null
    var getViewModel: (() -> SearchViewModel?)? = null
    var ensureViewModel: (() -> SearchViewModel?)? = null

    var currentTrackId: String? = null
    var currentTitle: String = ""
    var currentArtist: String = ""
    var currentCoverUri: String? = null
    @Volatile var currentArtworkBitmap: android.graphics.Bitmap? = null
    @Volatile var currentPositionMs: Long = 0L
    @Volatile var durationMs: Long = 0L
    @Volatile var isPlaying: Boolean = false
    @Volatile var isLiked: Boolean = false
    @Volatile var isShuffleEnabled: Boolean = false
    @Volatile var repeatMode: PlaybackRepeatMode = PlaybackRepeatMode.DEFAULT
    @Volatile var hasLostAudioFocusPermanently: Boolean = false

    fun clearPlaybackCallbacks() {
        onPlay = null
        onPause = null
        onTogglePlayPause = null
        onNext = null
        onPrev = null
        onSeek = null
        onRepeatModeChanged = null
        onShuffleChanged = null
        onToggleLike = null
        onDislike = null
        onCloseApp = null
    }
}

@OptIn(UnstableApi::class)
class MediaPlaybackService : MediaLibraryService() {

    companion object {
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "media_playback_channel"
        const val MEDIA_ROOT_ID = AutoMediaId.ROOT_ID
        internal const val CURRENT_TRACK_MEDIA_ID = AutoMediaId.LEGACY_CURRENT_TRACK_ID

        const val ACTION_PLAY = "io.github.audiz.ACTION_PLAY"
        const val ACTION_PAUSE = "io.github.audiz.ACTION_PAUSE"
        const val ACTION_TOGGLE = "io.github.audiz.ACTION_TOGGLE"
        const val ACTION_NEXT = "io.github.audiz.ACTION_NEXT"
        const val ACTION_PREV = "io.github.audiz.ACTION_PREV"
        const val ACTION_REWIND = "io.github.audiz.ACTION_REWIND"
        const val ACTION_FAST_FORWARD = "io.github.audiz.ACTION_FAST_FORWARD"
        const val ACTION_TOGGLE_LIKE = "io.github.audiz.ACTION_TOGGLE_LIKE"
        const val ACTION_TOGGLE_SHUFFLE = "io.github.audiz.ACTION_TOGGLE_SHUFFLE"
        const val ACTION_CYCLE_REPEAT = "io.github.audiz.ACTION_CYCLE_REPEAT"
        const val ACTION_CLOSE_APP = "io.github.audiz.ACTION_CLOSE_APP"
        const val ACTION_DISLIKE = "io.github.audiz.ACTION_DISLIKE"
        const val ACTION_STOP = "io.github.audiz.ACTION_STOP"
        const val ACTION_UPDATE = "io.github.audiz.ACTION_UPDATE"

        @Volatile internal var activeInstance: MediaPlaybackService? = null
        @Volatile internal var isInForeground: Boolean = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var notificationProvider: YamSyncNotificationProvider
    private lateinit var bitmapLoader: AutoBitmapLoader
    private lateinit var libraryRepository: AutoMediaLibraryRepository
    private lateinit var playbackController: AutoPlaybackController
    private lateinit var mediaPlayer: YamSyncMediaPlayer
    private lateinit var libraryCallback: AutoMediaLibraryCallback
    private var mediaLibrarySession: MediaLibrarySession? = null

    private var viewModelObserverJob: Job? = null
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
                    "otherAudioActive=$otherAudioActive, lostFocus=$lostFocus, code=${keyEvent?.keyCode}",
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

        notificationProvider = YamSyncNotificationProvider(applicationContext)
        setMediaNotificationProvider(notificationProvider)

        bitmapLoader = AutoBitmapLoader(applicationContext)
        libraryRepository = AutoMediaLibraryRepository(
            context = applicationContext,
            getViewModel = { MediaPlaybackBridge.getViewModel?.invoke() },
        )
        playbackController = AutoPlaybackController(
            context = applicationContext,
            scope = serviceScope,
            ensureViewModel = { ensureViewModelAndObserve() },
            libraryRepository = libraryRepository,
            onStateHintChanged = { onBridgeStateChanged(refreshNotification = false) },
        )
        mediaPlayer = YamSyncMediaPlayer(
            context = applicationContext,
            getViewModel = { MediaPlaybackBridge.getViewModel?.invoke() },
            ensureControllerReady = { ensureViewModelAndObserve() },
            onPlayMediaItem = { item -> playbackController.playMediaItem(item) },
            onResumeOrStart = { playbackController.resumeOrStartPlayback() },
        )
        libraryCallback = AutoMediaLibraryCallback(
            scope = serviceScope,
            ensureViewModel = { ensureViewModelAndObserve() },
            getViewModel = { MediaPlaybackBridge.getViewModel?.invoke() },
            libraryRepository = libraryRepository,
            playbackController = playbackController,
            onCustomButtonsChanged = { refreshCustomLayouts() },
            onClientConnected = { startObservingViewModelIfReady() },
        )

        val sessionExtras = Bundle().apply {
            putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT, true)
            putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true)
        }
        val initialButtons = AutoCustomCommands.buildPhoneButtons(MediaPlaybackBridge.isLiked)
        val sessionBuilder = MediaLibrarySession.Builder(this, mediaPlayer, libraryCallback)
            .setId("YamSyncMediaLibrarySession")
            .setBitmapLoader(bitmapLoader)
            .setCustomLayout(initialButtons)
            .setMediaButtonPreferences(initialButtons)
            .setSessionExtras(sessionExtras)

        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pi = PendingIntent.getActivity(
                this,
                0,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            sessionBuilder.setSessionActivity(pi)
        }

        val createdSession = sessionBuilder.build()
        mediaLibrarySession = createdSession
        addSession(createdSession)
        registerDynamicMediaButtonReceiver()
        startObservingViewModelIfReady()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaLibrarySession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_STOP -> {
                stopForegroundServiceOnly()
                return START_NOT_STICKY
            }
            ACTION_CLOSE_APP -> {
                if (!isInForeground) {
                    promoteToForegroundFallback()
                }
                closeApplication(applicationContext)
                return START_NOT_STICKY
            }
            ACTION_UPDATE,
            ACTION_PLAY,
            ACTION_PAUSE,
            ACTION_TOGGLE,
            ACTION_NEXT,
            ACTION_PREV,
            ACTION_REWIND,
            ACTION_FAST_FORWARD,
            ACTION_TOGGLE_LIKE,
            ACTION_TOGGLE_SHUFFLE,
            ACTION_CYCLE_REPEAT,
            ACTION_DISLIKE -> {
                promoteToForegroundFallback()
                dispatchCustomServiceAction(action)
                onBridgeStateChanged(refreshNotification = true)
                return START_STICKY
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Не останавливаем воспроизведение при очистке недавних задач на телефоне или автомагнитоле.
        AppLogger.d("MediaPlaybackService", "onTaskRemoved: сохраняем фоновый сервис активным")
    }

    override fun onDestroy() {
        unregisterDynamicMediaButtonReceiver()
        viewModelObserverJob?.cancel()
        viewModelObserverJob = null
        serviceScope.cancel()
        mediaLibrarySession?.release()
        mediaLibrarySession = null
        if (::mediaPlayer.isInitialized) {
            mediaPlayer.release()
        }
        if (::bitmapLoader.isInitialized) {
            bitmapLoader.release()
        }
        if (activeInstance === this) {
            activeInstance = null
        }
        isInForeground = false
        super.onDestroy()
    }

    internal fun onBridgeStateChanged(refreshNotification: Boolean) {
        val runUpdate = {
            startObservingViewModelIfReady()
            if (::mediaPlayer.isInitialized) {
                mediaPlayer.notifyStateChanged()
            }
            refreshCustomLayouts()
            if (refreshNotification && isInForeground) {
                refreshForegroundNotificationNow()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runUpdate()
        } else {
            mainHandler.post(runUpdate)
        }
    }

    internal fun notifyBrowseRootsChanged() {
        val runNotify = {
            val session = mediaLibrarySession
            if (session != null) {
                try {
                    session.notifyChildrenChanged(AutoMediaId.ROOT_ID, 4, null)
                    session.notifyChildrenChanged(AutoMediaId.RECENT_ROOT_ID, 1, null)
                    session.notifyChildrenChanged(AutoMediaId.SUGGESTED_ROOT_ID, Int.MAX_VALUE, null)
                    session.notifyChildrenChanged(AutoMediaId.TabHome.encode(), Int.MAX_VALUE, null)
                    session.notifyChildrenChanged(AutoMediaId.TabWaves.encode(), Int.MAX_VALUE, null)
                    session.notifyChildrenChanged(AutoMediaId.TabLibrary.encode(), Int.MAX_VALUE, null)
                    session.notifyChildrenChanged(AutoMediaId.TabExplore.encode(), Int.MAX_VALUE, null)
                    session.notifyChildrenChanged(AutoMediaId.ActiveQueue.encode(), Int.MAX_VALUE, null)
                } catch (t: Throwable) {
                    AppLogger.w("MediaPlaybackService", "Ошибка notifyChildrenChanged: ${t.message}")
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runNotify()
        } else {
            mainHandler.post(runNotify)
        }
    }

    private fun dispatchCustomServiceAction(action: String) {
        when (action) {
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
            ACTION_TOGGLE_SHUFFLE -> {
                ensureViewModelAndObserve()?.toggleShuffle()
            }
            ACTION_CYCLE_REPEAT -> {
                ensureViewModelAndObserve()?.cycleRepeatMode()
            }
            ACTION_DISLIKE -> {
                ensureControllerReady()
                MediaPlaybackBridge.onDislike?.invoke()
            }
        }
    }

    private fun ensureControllerReady() {
        try {
            MediaPlaybackBridge.ensureControllerInitialized?.invoke()
            startObservingViewModelIfReady()
        } catch (e: Throwable) {
            AppLogger.e("MediaPlaybackService", "Ошибка инициализации контроллера: ${e.message}", e)
        }
    }

    private fun ensureViewModelAndObserve(): SearchViewModel? {
        val vm = try {
            MediaPlaybackBridge.ensureViewModel?.invoke()
                ?: MediaPlaybackBridge.getViewModel?.invoke()
        } catch (e: Throwable) {
            AppLogger.e("MediaPlaybackService", "Ошибка получения SearchViewModel: ${e.message}", e)
            null
        }
        if (vm != null) {
            startObservingViewModel(vm)
        }
        return vm
    }

    private fun startObservingViewModelIfReady() {
        if (viewModelObserverJob?.isActive == true) return
        val vm = MediaPlaybackBridge.getViewModel?.invoke() ?: return
        startObservingViewModel(vm)
    }

    private fun startObservingViewModel(vm: SearchViewModel) {
        if (viewModelObserverJob?.isActive == true) return
        viewModelObserverJob = serviceScope.launch {
            launch {
                try {
                    snapshotFlow {
                        PlayerSyncKey(
                            trackId = vm.playerTrackId,
                            title = vm.playerTrackTitle,
                            artist = vm.playerArtistName,
                            isPlaying = vm.playerIsPlaying,
                            isPaused = vm.playerIsPaused,
                            isLoading = vm.isPlayTrackLoading || vm.isNextTrackLoading || vm.isPrevTrackLoading || vm.isWaveLoading,
                            isLiked = vm.isCurrentTrackLiked,
                            isShuffle = vm.isShuffleEnabled,
                            repeatMode = vm.repeatMode,
                            isWave = vm.isWaveMode,
                            waveIndex = vm.waveCurrentIndex,
                            waveSize = vm.waveTracks.size,
                            queueSize = vm.loadedTracks.size,
                            upNextSize = vm.upNextState.pending.size,
                        )
                    }.distinctUntilChanged().collect {
                        mediaPlayer.notifyStateChanged()
                        refreshCustomLayouts()
                        mediaLibrarySession?.notifyChildrenChanged(AutoMediaId.ActiveQueue.encode(), Int.MAX_VALUE, null)
                        mediaLibrarySession?.notifyChildrenChanged(AutoMediaId.RECENT_ROOT_ID, 1, null)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    AppLogger.e("MediaPlaybackService", "Ошибка наблюдателя плеера: ${t.message}", t)
                }
            }

            launch {
                try {
                    snapshotFlow {
                        LibrarySyncKey(
                            playlistsVersion = vm.playlistsVersion,
                            likesRevision = vm.likesRevision,
                            downloadVersion = vm.downloadVersion,
                            personalCount = vm.personalPlaylists.size,
                            userCount = vm.userPlaylists.size,
                            localCount = vm.localPlaylists.size,
                            sourcesCount = vm.customMediaSources.size,
                            chartsCount = vm.editorialCharts.size,
                            releasesCount = vm.combinedNewReleases.size,
                            editorialPlaylistsCount = vm.editorialPlaylists.size,
                            scenesCount = vm.dailyTasteScenes.size,
                            freshCount = vm.homeFreshTracks.size,
                            waveCategoriesCount = vm.waveCategories.size,
                            recentWavesCount = vm.recentThematicWaves.size,
                            personalStationsCount = vm.personalWaveStations.size,
                            hasToken = vm.currentAccessToken.isNotBlank(),
                        )
                    }.distinctUntilChanged().collect {
                        libraryRepository.invalidateCollectionCache()
                        notifyBrowseRootsChanged()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    AppLogger.e("MediaPlaybackService", "Ошибка наблюдателя библиотеки: ${t.message}", t)
                }
            }
        }
    }

    private fun refreshCustomLayouts() {
        val session = mediaLibrarySession ?: return
        val vm = MediaPlaybackBridge.getViewModel?.invoke()
        val isLiked = vm?.isCurrentTrackLiked ?: MediaPlaybackBridge.isLiked
        val isShuffle = vm?.isShuffleEnabled ?: MediaPlaybackBridge.isShuffleEnabled
        val repeatMode = vm?.repeatMode ?: MediaPlaybackBridge.repeatMode
        val isWave = vm?.isWaveMode == true

        val phoneButtons = AutoCustomCommands.buildPhoneButtons(isLiked)
        val autoButtons = AutoCustomCommands.buildAutomotiveButtons(isLiked, isShuffle, repeatMode, isWave)
        try {
            session.setCustomLayout(phoneButtons)
            session.setMediaButtonPreferences(phoneButtons)
            for (controller in session.connectedControllers) {
                val targetButtons = if (libraryCallback.isAutomotiveLike(session, controller)) {
                    autoButtons
                } else {
                    phoneButtons
                }
                session.setCustomLayout(controller, targetButtons)
                session.setMediaButtonPreferences(controller, targetButtons)
            }
        } catch (t: Throwable) {
            AppLogger.w("MediaPlaybackService", "Ошибка обновления customLayout: ${t.message}")
        }
    }

    private fun promoteToForegroundFallback() {
        val session = mediaLibrarySession ?: return
        try {
            val notification = notificationProvider.buildFallbackNotification(session)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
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

    internal fun refreshForegroundNotification() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refreshForegroundNotificationNow()
        } else {
            mainHandler.post { refreshForegroundNotificationNow() }
        }
    }

    private fun refreshForegroundNotificationNow() {
        if (!isInForeground) return
        val session = mediaLibrarySession ?: return
        try {
            onUpdateNotification(session, MediaPlaybackBridge.isPlaying)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(NOTIFICATION_ID, notificationProvider.buildFallbackNotification(session))
        } catch (e: Exception) {
            AppLogger.e("MediaPlaybackService", "Ошибка обновления уведомления: ${e.message}")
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
                ContextCompat.RECEIVER_EXPORTED,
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

    private data class PlayerSyncKey(
        val trackId: String?,
        val title: String,
        val artist: String,
        val isPlaying: Boolean,
        val isPaused: Boolean,
        val isLoading: Boolean,
        val isLiked: Boolean,
        val isShuffle: Boolean,
        val repeatMode: PlaybackRepeatMode,
        val isWave: Boolean,
        val waveIndex: Int,
        val waveSize: Int,
        val queueSize: Int,
        val upNextSize: Int,
    )

    private data class LibrarySyncKey(
        val playlistsVersion: Long,
        val likesRevision: Long,
        val downloadVersion: Int,
        val personalCount: Int,
        val userCount: Int,
        val localCount: Int,
        val sourcesCount: Int,
        val chartsCount: Int,
        val releasesCount: Int,
        val editorialPlaylistsCount: Int,
        val scenesCount: Int,
        val freshCount: Int,
        val waveCategoriesCount: Int,
        val recentWavesCount: Int,
        val personalStationsCount: Int,
        val hasToken: Boolean,
    )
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
        MediaPlaybackServiceManager.unbind(context)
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
    private val bindLock = Any()
    @Volatile private var isBound = false
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(bindLock) { isBound = false }
        }
    }

    fun ensureBound(context: Context) {
        synchronized(bindLock) {
            if (isBound || MediaPlaybackService.activeInstance != null) return
            val appCtx = context.applicationContext
            try {
                val intent = Intent(appCtx, MediaPlaybackService::class.java).apply {
                    action = MediaLibraryService.SERVICE_INTERFACE
                }
                isBound = appCtx.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
            } catch (e: Throwable) {
                AppLogger.w("MediaPlaybackService", "Не удалось привязать MediaPlaybackService: ${e.message}")
            }
        }
    }

    fun unbind(context: Context) {
        synchronized(bindLock) {
            if (!isBound) return
            isBound = false
            try {
                context.applicationContext.unbindService(serviceConnection)
            } catch (_: Throwable) {}
        }
    }

    fun startOrUpdate(context: Context, title: String, artist: String, isPlaying: Boolean) {
        MediaPlaybackBridge.currentTitle = title
        MediaPlaybackBridge.currentArtist = artist
        MediaPlaybackBridge.isPlaying = isPlaying

        val running = MediaPlaybackService.activeInstance
        if (running != null && MediaPlaybackService.isInForeground) {
            running.onBridgeStateChanged(refreshNotification = true)
            return
        }

        val intent = Intent(context, MediaPlaybackService::class.java).apply {
            action = MediaPlaybackService.ACTION_UPDATE
        }
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (e: Exception) {
            AppLogger.e("MediaPlaybackService", "Ошибка запуска foreground service: ${e.message}", e)
            running?.onBridgeStateChanged(refreshNotification = false)
        }
    }

    fun updateNotification(context: Context) {
        val running = MediaPlaybackService.activeInstance
        if (running != null) {
            running.onBridgeStateChanged(refreshNotification = MediaPlaybackService.isInForeground)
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
                running.onBridgeStateChanged(refreshNotification = false)
                running.stopForegroundServiceOnly()
            } else {
                context.stopService(Intent(context, MediaPlaybackService::class.java))
            }
        } catch (e: Exception) {
            AppLogger.e("MediaPlaybackService", "Ошибка остановки foreground service: ${e.message}", e)
        }
    }
}

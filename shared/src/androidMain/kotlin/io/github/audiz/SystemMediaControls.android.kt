package io.github.audiz

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import io.github.audiz.auto.AutoArtworkRegistry
import io.github.audiz.player.PlaybackRepeatMode
import io.github.audiz.ui.CoverImageLoader
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

actual class SystemMediaControls {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var currentCoverJob: Job? = null

    actual fun setCustomActions(
        onToggleLike: (() -> Unit)?,
        onDislike: (() -> Unit)?,
    ) {
        MediaPlaybackBridge.onToggleLike = onToggleLike
        MediaPlaybackBridge.onDislike = onDislike
    }

    actual fun initialize(
        onPlay: () -> Unit,
        onPause: () -> Unit,
        onTogglePlayPause: () -> Unit,
        onNext: () -> Unit,
        onPrev: () -> Unit,
        onSeek: (Long) -> Unit,
        onRepeatModeChanged: ((PlaybackRepeatMode) -> Unit)?,
        onShuffleChanged: ((Boolean) -> Unit)?,
    ) {
        try {
            val context = AppContextHolder.appContext
            MediaPlaybackBridge.onPlay = onPlay
            MediaPlaybackBridge.onPause = onPause
            MediaPlaybackBridge.onTogglePlayPause = onTogglePlayPause
            MediaPlaybackBridge.onNext = onNext
            MediaPlaybackBridge.onPrev = onPrev
            MediaPlaybackBridge.onSeek = onSeek
            MediaPlaybackBridge.onRepeatModeChanged = onRepeatModeChanged
            MediaPlaybackBridge.onShuffleChanged = onShuffleChanged
            MediaPlaybackBridge.onCloseApp = {
                try {
                    val intent = Intent(context, MediaNotificationActionReceiver::class.java).apply {
                        action = MediaPlaybackService.ACTION_CLOSE_APP
                    }
                    context.sendBroadcast(intent)
                } catch (e: Throwable) {
                    AppLogger.e("SystemMediaControls", "Ошибка вызова ACTION_CLOSE_APP: ${e.message}", e)
                }
            }
            MediaPlaybackServiceManager.ensureBound(context)
        } catch (e: Exception) {
            AppLogger.e("SystemMediaControls", "Android MediaSession init error: ${e.message}", e)
        }
    }

    actual fun updateMetadata(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        trackId: String?,
        coverUri: String?,
        isLiked: Boolean,
    ) {
        try {
            val coverChanged = MediaPlaybackBridge.currentCoverUri != coverUri
            MediaPlaybackBridge.currentTrackId = trackId
            MediaPlaybackBridge.currentTitle = title
            MediaPlaybackBridge.currentArtist = artist
            MediaPlaybackBridge.currentCoverUri = coverUri
            MediaPlaybackBridge.durationMs = durationMs
            MediaPlaybackBridge.isLiked = isLiked
            if (coverChanged) {
                MediaPlaybackBridge.currentArtworkBitmap = null
                AutoArtworkRegistry.bumpCurrentArtworkGeneration()
            }

            val context = AppContextHolder.appContext
            if (MediaPlaybackBridge.isPlaying) {
                MediaPlaybackServiceManager.startOrUpdate(
                    context,
                    title,
                    artist,
                    isPlaying = true,
                )
            } else {
                MediaPlaybackServiceManager.updateNotification(context)
            }
            MediaPlaybackService.activeInstance?.notifyBrowseRootsChanged()

            currentCoverJob?.cancel()
            currentCoverJob = scope.launch {
                val bitmap: Bitmap? = loadArtworkBitmap(coverUri, trackId)
                if (bitmap != null && MediaPlaybackBridge.currentCoverUri == coverUri) {
                    MediaPlaybackBridge.currentArtworkBitmap = bitmap
                    AutoArtworkRegistry.bumpCurrentArtworkGeneration()
                    try {
                        MediaPlaybackServiceManager.updateNotification(context)
                        MediaPlaybackService.activeInstance?.notifyBrowseRootsChanged()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.e("SystemMediaControls", "Ошибка updateMetadata: ${e.message}", e)
        }
    }

    private suspend fun loadArtworkBitmap(coverUri: String?, trackId: String?): Bitmap? = withContext(Dispatchers.IO) {
        try {
            if (trackId?.startsWith("local:") == true) {
                val filePath = trackId.removePrefix("local:")
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(filePath)
                    val art = retriever.embeddedPicture
                    if (art != null) {
                        return@withContext BitmapFactory.decodeByteArray(art, 0, art.size)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                } finally {
                    try { retriever.release() } catch (_: Exception) {}
                }
            }

            val formattedUrl = CoverImageLoader.formatCoverUrl(coverUri, 600)
            if (!formattedUrl.isNullOrBlank()) {
                if (formattedUrl.startsWith("file://")) {
                    val localPath = formattedUrl.removePrefix("file://")
                    return@withContext BitmapFactory.decodeFile(localPath)
                }
                val bytes = CoverImageLoader.repository?.fetchImageBytes(formattedUrl)
                if (bytes != null && bytes.isNotEmpty()) {
                    return@withContext BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppLogger.e("SystemMediaControls", "Ошибка загрузки обложки: ${e.message}", e)
        }
        null
    }

    actual fun updateLikedState(isLiked: Boolean) {
        try {
            MediaPlaybackBridge.isLiked = isLiked
            val context = AppContextHolder.appContext
            MediaPlaybackServiceManager.updateLikedState(context, isLiked)
        } catch (_: Exception) {}
    }

    actual fun updateRepeatMode(mode: PlaybackRepeatMode) {
        try {
            MediaPlaybackBridge.repeatMode = mode
            MediaPlaybackService.activeInstance?.onBridgeStateChanged(refreshNotification = false)
        } catch (_: Exception) {}
    }

    actual fun updateShuffleState(enabled: Boolean) {
        try {
            MediaPlaybackBridge.isShuffleEnabled = enabled
            MediaPlaybackService.activeInstance?.onBridgeStateChanged(refreshNotification = false)
        } catch (_: Exception) {}
    }

    actual fun updatePlaybackState(
        isPlaying: Boolean,
        isPaused: Boolean,
        positionMs: Long,
    ) {
        try {
            val context = AppContextHolder.appContext
            val active = isPlaying && !isPaused
            val wasActive = MediaPlaybackBridge.isPlaying
            val prevPos = MediaPlaybackBridge.currentPositionMs
            MediaPlaybackBridge.isPlaying = active
            MediaPlaybackBridge.currentPositionMs = positionMs

            if (isPlaying || isPaused) {
                val significantSeek = kotlin.math.abs(positionMs - prevPos) > 1_500L
                if (wasActive != active || (active && !MediaPlaybackService.isInForeground)) {
                    MediaPlaybackServiceManager.startOrUpdate(
                        context,
                        MediaPlaybackBridge.currentTitle,
                        MediaPlaybackBridge.currentArtist,
                        isPlaying = active,
                    )
                } else if (significantSeek) {
                    MediaPlaybackService.activeInstance?.onBridgeStateChanged(refreshNotification = false)
                }
            } else {
                MediaPlaybackServiceManager.stop(context)
            }
        } catch (e: Exception) {
            AppLogger.e("SystemMediaControls", "Ошибка updatePlaybackState: ${e.message}", e)
        }
    }

    actual fun clear() {
        try {
            val context = AppContextHolder.appContext
            MediaPlaybackBridge.isPlaying = false
            MediaPlaybackBridge.currentArtworkBitmap = null
            MediaPlaybackBridge.currentPositionMs = 0L
            AutoArtworkRegistry.bumpCurrentArtworkGeneration()
            MediaPlaybackServiceManager.stop(context)
        } catch (_: Exception) {}
    }

    actual fun release() {
        try {
            currentCoverJob?.cancel()
            MediaPlaybackBridge.clearPlaybackCallbacks()
            MediaPlaybackBridge.isPlaying = false
            MediaPlaybackBridge.currentArtworkBitmap = null
            MediaPlaybackBridge.currentPositionMs = 0L
            val context = AppContextHolder.appContext
            MediaPlaybackServiceManager.unbind(context)
            MediaPlaybackServiceManager.stop(context)
        } catch (_: Exception) {}
    }
}

package io.github.audiz

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.RatingCompat
import android.support.v4.media.session.PlaybackStateCompat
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
        onDislike: (() -> Unit)?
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
        onSeek: (Long) -> Unit
    ) {
        try {
            val context = AppContextHolder.appContext
            MediaPlaybackBridge.onPlay = onPlay
            MediaPlaybackBridge.onPause = onPause
            MediaPlaybackBridge.onTogglePlayPause = onTogglePlayPause
            MediaPlaybackBridge.onNext = onNext
            MediaPlaybackBridge.onPrev = onPrev
            MediaPlaybackBridge.onSeek = onSeek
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
            MediaSessionHost.getOrCreate(context)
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
        isLiked: Boolean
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
            }

            val context = AppContextHolder.appContext
            val metaBuilder = buildMetadataBuilder(
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
                isLiked = isLiked,
                artwork = MediaPlaybackBridge.currentArtworkBitmap
            )
            MediaSessionHost.updateMetadata(context, metaBuilder.build())
            MediaPlaybackService.activeInstance?.notifyChildrenChanged(MediaPlaybackService.MEDIA_ROOT_ID)

            if (MediaPlaybackBridge.isPlaying) {
                MediaPlaybackServiceManager.startOrUpdate(
                    context,
                    title,
                    artist,
                    isPlaying = true
                )
            } else {
                MediaPlaybackServiceManager.updateNotification(context)
            }

            currentCoverJob?.cancel()
            currentCoverJob = scope.launch {
                val bitmap: Bitmap? = loadArtworkBitmap(coverUri, trackId)
                if (bitmap != null && MediaPlaybackBridge.currentCoverUri == coverUri) {
                    MediaPlaybackBridge.currentArtworkBitmap = bitmap
                    try {
                        val updatedMeta = buildMetadataBuilder(
                            title = MediaPlaybackBridge.currentTitle,
                            artist = MediaPlaybackBridge.currentArtist,
                            album = album,
                            durationMs = MediaPlaybackBridge.durationMs,
                            isLiked = MediaPlaybackBridge.isLiked,
                            artwork = bitmap
                        ).build()
                        MediaSessionHost.updateMetadata(context, updatedMeta)
                        MediaPlaybackServiceManager.updateNotification(context)
                        MediaPlaybackService.activeInstance?.notifyChildrenChanged(MediaPlaybackService.MEDIA_ROOT_ID)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.e("SystemMediaControls", "Ошибка updateMetadata: ${e.message}", e)
        }
    }

    private fun buildMetadataBuilder(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        isLiked: Boolean,
        artwork: Bitmap?
    ): MediaMetadataCompat.Builder {
        val builder = MediaMetadataCompat.Builder()
            .putString(
                MediaMetadataCompat.METADATA_KEY_MEDIA_ID,
                MediaPlaybackBridge.currentTrackId?.takeIf { it.isNotBlank() } ?: MediaPlaybackService.CURRENT_TRACK_MEDIA_ID
            )
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album.ifBlank { "YamSync" })
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ARTIST, artist)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
            .putRating(MediaMetadataCompat.METADATA_KEY_USER_RATING, RatingCompat.newHeartRating(isLiked))
            .putRating(MediaMetadataCompat.METADATA_KEY_RATING, RatingCompat.newHeartRating(isLiked))

        if (artwork != null && !artwork.isRecycled) {
            // Заполняем все три ключа: разные лаунчеры автомагнитол и Bluetooth AVRCP читают разные поля.
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artwork)
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, artwork)
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, artwork)
        }
        return builder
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

            val meta = buildMetadataBuilder(
                title = MediaPlaybackBridge.currentTitle,
                artist = MediaPlaybackBridge.currentArtist,
                album = "YamSync",
                durationMs = MediaPlaybackBridge.durationMs,
                isLiked = isLiked,
                artwork = MediaPlaybackBridge.currentArtworkBitmap
            ).build()
            MediaSessionHost.updateMetadata(context, meta)

            updatePlaybackState(
                isPlaying = MediaPlaybackBridge.isPlaying,
                isPaused = !MediaPlaybackBridge.isPlaying && MediaPlaybackBridge.currentPositionMs > 0,
                positionMs = MediaPlaybackBridge.currentPositionMs
            )
        } catch (_: Exception) {}
    }

    actual fun updatePlaybackState(
        isPlaying: Boolean,
        isPaused: Boolean,
        positionMs: Long
    ) {
        try {
            val state = when {
                isPlaying && !isPaused -> PlaybackStateCompat.STATE_PLAYING
                isPaused -> PlaybackStateCompat.STATE_PAUSED
                else -> PlaybackStateCompat.STATE_STOPPED
            }
            val context = AppContextHolder.appContext
            if (isPlaying || isPaused) {
                MediaSessionHost.ensureActive(context)
            }

            val likeResName = if (MediaPlaybackBridge.isLiked) "ic_notification_heart_filled" else "ic_notification_heart_outline"
            val likeFallback = if (MediaPlaybackBridge.isLiked) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off
            val likeResId = context.resources.getIdentifier(likeResName, "drawable", context.packageName)
                .takeIf { it != 0 } ?: likeFallback

            val closeResId = context.resources.getIdentifier("ic_notification_close", "drawable", context.packageName)
                .takeIf { it != 0 } ?: android.R.drawable.ic_menu_close_clear_cancel

            val likeCustomAction = PlaybackStateCompat.CustomAction.Builder(
                MediaPlaybackService.ACTION_TOGGLE_LIKE,
                if (MediaPlaybackBridge.isLiked) "В избранном" else "В избранное",
                likeResId
            ).build()

            val closeCustomAction = PlaybackStateCompat.CustomAction.Builder(
                MediaPlaybackService.ACTION_CLOSE_APP,
                "Закрыть приложение",
                closeResId
            ).build()

            val playbackState = PlaybackStateCompat.Builder()
                .setActions(MediaSessionHost.SUPPORTED_ACTIONS)
                .addCustomAction(likeCustomAction)
                .addCustomAction(closeCustomAction)
                .setState(
                    state,
                    positionMs,
                    if (isPlaying && !isPaused) 1.0f else 0.0f,
                    SystemClock.elapsedRealtime()
                )
                .build()
            MediaSessionHost.updatePlaybackState(context, playbackState)

            val active = isPlaying && !isPaused
            val wasActive = MediaPlaybackBridge.isPlaying
            MediaPlaybackBridge.isPlaying = active
            MediaPlaybackBridge.currentPositionMs = positionMs

            if (isPlaying || isPaused) {
                // Обновляем foreground service только при смене play/pause (или если сервис ещё не поднят),
                // чтобы тики таймера (250 мс) не сбивали перемотку в шторке и виджетах.
                if (wasActive != active || (active && !MediaPlaybackService.isInForeground)) {
                    MediaPlaybackServiceManager.startOrUpdate(
                        context,
                        MediaPlaybackBridge.currentTitle,
                        MediaPlaybackBridge.currentArtist,
                        isPlaying = active
                    )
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
            val playbackState = PlaybackStateCompat.Builder()
                .setActions(MediaSessionHost.SUPPORTED_ACTIONS)
                .setState(PlaybackStateCompat.STATE_STOPPED, 0L, 0f, SystemClock.elapsedRealtime())
                .build()
            MediaSessionHost.updatePlaybackState(context, playbackState)

            MediaPlaybackBridge.isPlaying = false
            MediaPlaybackBridge.currentArtworkBitmap = null
            MediaPlaybackBridge.currentPositionMs = 0L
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
            MediaSessionHost.release()
            val context = AppContextHolder.appContext
            MediaPlaybackServiceManager.stop(context)
        } catch (_: Exception) {}
    }
}

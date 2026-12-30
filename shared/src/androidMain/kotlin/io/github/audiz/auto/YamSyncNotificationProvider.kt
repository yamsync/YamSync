package io.github.audiz.auto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import com.google.common.collect.ImmutableList
import io.github.audiz.MediaNotificationActionReceiver
import io.github.audiz.MediaPlaybackBridge
import io.github.audiz.MediaPlaybackService
import io.github.audiz.shared.R

@OptIn(UnstableApi::class)
internal class YamSyncNotificationProvider(
    private val context: Context,
) : MediaNotification.Provider {

    @Volatile private var lastActionFactory: MediaNotification.ActionFactory? = null

    override fun createNotification(
        mediaSession: MediaSession,
        customLayout: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        onNotificationChangedCallback: MediaNotification.Provider.Callback,
    ): MediaNotification {
        lastActionFactory = actionFactory
        ensureNotificationChannel()
        val notification = buildNotification(mediaSession, actionFactory)
        return MediaNotification(MediaPlaybackService.NOTIFICATION_ID, notification)
    }

    override fun handleCustomCommand(
        session: MediaSession,
        action: String,
        extras: Bundle,
    ): Boolean {
        when (action) {
            MediaPlaybackService.ACTION_TOGGLE_LIKE -> {
                MediaPlaybackBridge.ensureControllerInitialized?.invoke()
                MediaPlaybackBridge.onToggleLike?.invoke()
                return true
            }
            MediaPlaybackService.ACTION_DISLIKE -> {
                MediaPlaybackBridge.ensureControllerInitialized?.invoke()
                MediaPlaybackBridge.onDislike?.invoke()
                return true
            }
            MediaPlaybackService.ACTION_CLOSE_APP -> {
                MediaPlaybackBridge.onCloseApp?.invoke()
                return true
            }
        }
        return false
    }

    internal fun buildFallbackNotification(mediaSession: MediaSession): Notification {
        ensureNotificationChannel()
        return buildNotification(mediaSession, actionFactory = lastActionFactory)
    }

    private fun buildNotification(
        mediaSession: MediaSession,
        actionFactory: MediaNotification.ActionFactory?,
    ): Notification {
        val player = mediaSession.player
        val metadata = player.mediaMetadata
        val title = metadata.title?.toString()?.takeIf { it.isNotBlank() }
            ?: MediaPlaybackBridge.currentTitle.ifBlank { "Яндекс Музыка" }
        val artist = metadata.artist?.toString()?.takeIf { it.isNotBlank() }
            ?: MediaPlaybackBridge.currentArtist.ifBlank { "YamSync" }
        val isPlaying = player.playWhenReady && player.playbackState != Player.STATE_IDLE && player.playbackState != Player.STATE_ENDED
        val isLiked = MediaPlaybackBridge.isLiked

        val likeIconRes = if (isLiked) R.drawable.ic_notification_heart_filled else R.drawable.ic_notification_heart_outline
        val likeTitle = if (isLiked) "В избранном" else "В избранное"
        val playPauseIconRes = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playPauseTitle = if (isPlaying) "Пауза" else "Играть"

        val likeAction = actionFactory?.createCustomAction(
            mediaSession,
            IconCompat.createWithResource(context, likeIconRes),
            likeTitle,
            MediaPlaybackService.ACTION_TOGGLE_LIKE,
            Bundle.EMPTY,
        ) ?: NotificationCompat.Action.Builder(
            likeIconRes,
            likeTitle,
            buildServicePendingIntent(6, MediaPlaybackService.ACTION_TOGGLE_LIKE),
        ).build()

        val prevAction = actionFactory?.createMediaAction(
            mediaSession,
            IconCompat.createWithResource(context, android.R.drawable.ic_media_previous),
            "Назад",
            Player.COMMAND_SEEK_TO_PREVIOUS,
        ) ?: NotificationCompat.Action.Builder(
            android.R.drawable.ic_media_previous,
            "Назад",
            buildServicePendingIntent(3, MediaPlaybackService.ACTION_PREV),
        ).build()

        val playPauseAction = actionFactory?.createMediaAction(
            mediaSession,
            IconCompat.createWithResource(context, playPauseIconRes),
            playPauseTitle,
            Player.COMMAND_PLAY_PAUSE,
        ) ?: NotificationCompat.Action.Builder(
            playPauseIconRes,
            playPauseTitle,
            buildServicePendingIntent(1, MediaPlaybackService.ACTION_TOGGLE),
        ).build()

        val nextAction = actionFactory?.createMediaAction(
            mediaSession,
            IconCompat.createWithResource(context, android.R.drawable.ic_media_next),
            "Вперед",
            Player.COMMAND_SEEK_TO_NEXT,
        ) ?: NotificationCompat.Action.Builder(
            android.R.drawable.ic_media_next,
            "Вперед",
            buildServicePendingIntent(2, MediaPlaybackService.ACTION_NEXT),
        ).build()

        val closePendingIntent = PendingIntent.getBroadcast(
            context,
            7,
            Intent(context, MediaNotificationActionReceiver::class.java).apply {
                action = MediaPlaybackService.ACTION_CLOSE_APP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val closeAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notification_close,
            "Закрыть",
            closePendingIntent,
        ).build()

        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            PendingIntent.getActivity(
                context,
                0,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val mediaStyle = MediaStyleNotificationHelper.MediaStyle(mediaSession)
            .setShowActionsInCompactView(1, 2, 3)

        val smallIcon = R.drawable.ic_auto_notification

        val builder = NotificationCompat.Builder(context, MediaPlaybackService.CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(artist)
            .setSubText("YamSync")
            .setColor(0xFFFFCC00.toInt())
            .setColorized(true)
            .setSmallIcon(smallIcon)
            .setContentIntent(launchIntent)
            .setStyle(mediaStyle)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setOngoing(isPlaying)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(likeAction)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .addAction(closeAction)

        val artwork = MediaPlaybackBridge.currentArtworkBitmap
        if (artwork != null && !artwork.isRecycled) {
            builder.setLargeIcon(artwork)
        }
        return builder.build()
    }

    private fun buildServicePendingIntent(requestCode: Int, action: String): PendingIntent {
        val intent = Intent(context, MediaPlaybackService::class.java).apply { this.action = action }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(context, requestCode, intent, flags)
        } else {
            PendingIntent.getService(context, requestCode, intent, flags)
        }
    }

    internal fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm?.getNotificationChannel(MediaPlaybackService.CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    MediaPlaybackService.CHANNEL_ID,
                    "Фоновое воспроизведение музыки",
                    NotificationManager.IMPORTANCE_DEFAULT,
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
}

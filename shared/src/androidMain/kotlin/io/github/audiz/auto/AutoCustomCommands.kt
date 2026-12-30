package io.github.audiz.auto

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import io.github.audiz.MediaPlaybackService
import io.github.audiz.player.PlaybackRepeatMode
import io.github.audiz.shared.R

@OptIn(UnstableApi::class)
internal object AutoCustomCommands {
    val CMD_TOGGLE_LIKE = SessionCommand(MediaPlaybackService.ACTION_TOGGLE_LIKE, Bundle.EMPTY)
    val CMD_DISLIKE = SessionCommand(MediaPlaybackService.ACTION_DISLIKE, Bundle.EMPTY)
    val CMD_TOGGLE_SHUFFLE = SessionCommand(MediaPlaybackService.ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY)
    val CMD_CYCLE_REPEAT = SessionCommand(MediaPlaybackService.ACTION_CYCLE_REPEAT, Bundle.EMPTY)
    val CMD_CLOSE_APP = SessionCommand(MediaPlaybackService.ACTION_CLOSE_APP, Bundle.EMPTY)

    fun buildAutomotiveButtons(
        isLiked: Boolean,
        isShuffleEnabled: Boolean,
        repeatMode: PlaybackRepeatMode,
        isWaveMode: Boolean,
    ): List<CommandButton> {
        val buttons = mutableListOf(
            CommandButton.Builder(
                if (isLiked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
            )
                .setDisplayName(if (isLiked) "В избранном" else "В избранное")
                .setCustomIconResId(
                    if (isLiked) R.drawable.ic_notification_heart_filled else R.drawable.ic_notification_heart_outline
                )
                .setSessionCommand(CMD_TOGGLE_LIKE)
                .setSlots(CommandButton.SLOT_BACK_SECONDARY)
                .build(),
            CommandButton.Builder(CommandButton.ICON_THUMB_DOWN_UNFILLED)
                .setDisplayName("Не нравится")
                .setCustomIconResId(R.drawable.ic_notification_dislike)
                .setSessionCommand(CMD_DISLIKE)
                .setSlots(CommandButton.SLOT_FORWARD_SECONDARY)
                .build(),
        )
        if (!isWaveMode) {
            buttons.add(
                CommandButton.Builder(
                    if (isShuffleEnabled) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF
                )
                    .setDisplayName(if (isShuffleEnabled) "Перемешивание вкл" else "Перемешать")
                    .setCustomIconResId(R.drawable.ic_auto_shuffle)
                    .setSessionCommand(CMD_TOGGLE_SHUFFLE)
                    .setSlots(CommandButton.SLOT_OVERFLOW)
                    .build()
            )
        }
        buttons.add(
            CommandButton.Builder(
                when (repeatMode) {
                    PlaybackRepeatMode.OFF -> CommandButton.ICON_REPEAT_OFF
                    PlaybackRepeatMode.ALL -> CommandButton.ICON_REPEAT_ALL
                    PlaybackRepeatMode.ONE -> CommandButton.ICON_REPEAT_ONE
                }
            )
                .setDisplayName(
                    when (repeatMode) {
                        PlaybackRepeatMode.OFF -> "Повтор выкл"
                        PlaybackRepeatMode.ALL -> "Повтор плейлиста"
                        PlaybackRepeatMode.ONE -> "Повтор трека"
                    }
                )
                .setCustomIconResId(
                    if (repeatMode == PlaybackRepeatMode.ONE) R.drawable.ic_auto_repeat_one else R.drawable.ic_auto_repeat
                )
                .setSessionCommand(CMD_CYCLE_REPEAT)
                .setSlots(CommandButton.SLOT_OVERFLOW)
                .build()
        )
        return buttons
    }

    fun buildPhoneButtons(isLiked: Boolean): List<CommandButton> = listOf(
        CommandButton.Builder(
            if (isLiked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED
        )
            .setDisplayName(if (isLiked) "В избранном" else "В избранное")
            .setCustomIconResId(
                if (isLiked) R.drawable.ic_notification_heart_filled else R.drawable.ic_notification_heart_outline
            )
            .setSessionCommand(CMD_TOGGLE_LIKE)
            .setSlots(CommandButton.SLOT_BACK_SECONDARY)
            .build(),
        CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setDisplayName("Закрыть")
            .setCustomIconResId(R.drawable.ic_notification_close)
            .setSessionCommand(CMD_CLOSE_APP)
            .setSlots(CommandButton.SLOT_FORWARD_SECONDARY)
            .build(),
    )
}

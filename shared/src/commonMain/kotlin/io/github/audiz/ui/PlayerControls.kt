package io.github.audiz.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistAddCheck
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.audiz.player.PlaybackRepeatMode
import io.github.audiz.player.PlayerActions
import io.github.audiz.player.PlayerUiState
import kotlinx.coroutines.delay

@Composable
internal fun PlayerTransportControls(
    state: PlayerUiState,
    actions: PlayerActions,
    skipSize: Dp,
    playSize: Dp,
    spacing: Dp,
    controlModifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        OutlineIconButton(
            icon = Icons.Filled.SkipPrevious,
            contentDescription = "Предыдущий трек",
            modifier = controlModifier,
            size = skipSize,
            isLoading = state.isPrevLoading,
            onClick = { actions.onPrev?.invoke() },
        )
        FilledIconButton(
            icon = if (state.isActivelyPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            contentDescription = if (state.isActivelyPlaying) "Пауза" else "Воспроизвести",
            modifier = controlModifier,
            size = playSize,
            isLoading = state.isPlayLoading && !state.isActivelyPlaying,
            onClick = actions.onPlayPause,
        )
        OutlineIconButton(
            icon = Icons.Filled.SkipNext,
            contentDescription = "Следующий трек",
            modifier = controlModifier,
            size = skipSize,
            isLoading = state.isNextLoading,
            onClick = { actions.onNext?.invoke() },
        )
    }
}

@Composable
internal fun PlayerShuffleButton(
    state: PlayerUiState,
    onToggle: (() -> Unit)?,
    size: Dp,
    iconSize: Dp,
    modifier: Modifier = Modifier,
) {
    GhostIconButton(
        icon = Icons.Filled.Shuffle,
        contentDescription = "Случайный порядок",
        modifier = modifier,
        size = size,
        iconSize = iconSize,
        contentColor = if (state.isShuffle) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
        onClick = { onToggle?.invoke() },
    )
}

internal fun repeatModeIcon(mode: PlaybackRepeatMode) =
    if (mode == PlaybackRepeatMode.ONE) Icons.Filled.RepeatOne else Icons.Filled.Repeat

internal fun repeatModeDescription(mode: PlaybackRepeatMode): String = when (mode) {
    PlaybackRepeatMode.OFF -> "Повтор выключен"
    PlaybackRepeatMode.ALL -> "Повтор плейлиста"
    PlaybackRepeatMode.ONE -> "Повтор трека"
}

@Composable
internal fun PlayerRepeatButton(
    state: PlayerUiState,
    onCycle: (() -> Unit)?,
    size: Dp,
    iconSize: Dp,
    modifier: Modifier = Modifier,
    inactiveColor: Color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
) {
    GhostIconButton(
        icon = repeatModeIcon(state.repeatMode),
        contentDescription = repeatModeDescription(state.repeatMode),
        modifier = modifier,
        size = size,
        iconSize = iconSize,
        contentColor = if (state.repeatMode != PlaybackRepeatMode.OFF) {
            MaterialTheme.colorScheme.primary
        } else {
            inactiveColor
        },
        onClick = { onCycle?.invoke() },
    )
}

@Composable
internal fun PlayingPlaylistButton(
    onOpen: () -> Unit,
    size: Dp = 44.dp,
) {
    GhostIconButton(
        icon = Icons.AutoMirrored.Filled.PlaylistPlay,
        contentDescription = "Текущий плейлист",
        size = size,
        iconSize = 22.dp,
        onClick = onOpen,
    )
}

@Composable
internal fun PlayerSeekBar(
    state: PlayerUiState,
    preview: Float?,
    onPreviewChange: (Float?) -> Unit,
    onSeek: (Long) -> Unit,
    barHeight: Dp,
    touchTargetHeight: Dp,
    thumbSize: Dp = 0.dp,
    interactive: Boolean = true,
) {
    val progressProvider = rememberSmoothProgress(
        positionMs = state.currentPositionMs,
        durationMs = state.durationMs,
        isPlaying = state.isActivelyPlaying && !state.isPlayLoading,
        trackKey = state.trackId,
        overrideFraction = preview,
    )
    ThinSlider(
        valueProvider = progressProvider,
        onValueChange = { if (state.durationMs > 0) onPreviewChange(it) },
        onValueChangeFinished = { fraction ->
            if (state.durationMs > 0) onSeek(state.positionAt(fraction))
            onPreviewChange(null)
        },
        modifier = Modifier.fillMaxWidth(),
        barHeight = barHeight,
        touchTargetHeight = touchTargetHeight,
        thumbSize = thumbSize,
        enabled = interactive,
    )
}

@Composable
internal fun PlayerRemovalButton(
    state: PlayerUiState,
    onRemove: (() -> Unit)?,
    size: Dp,
    iconSize: Dp,
    modifier: Modifier = Modifier,
) {
    GhostIconButton(
        icon = Icons.Filled.Delete,
        contentDescription = "Удалить трек",
        size = size,
        iconSize = iconSize,
        modifier = modifier,
        enabled = state.hasTrackCandidate && onRemove != null,
        contentColor = if (state.isDisliked || state.isLocalTrack || state.isSavedToDisk) {
            MaterialTheme.colorScheme.error
        } else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
        onClick = { onRemove?.invoke() },
    )
}

@Composable
internal fun PlayerSaveButton(
    state: PlayerUiState,
    onSave: (() -> Unit)?,
    size: Dp,
    iconSize: Dp,
    modifier: Modifier = Modifier,
) {
    if (state.isSavingToDisk) {
        Box(modifier.size(size), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(modifier = Modifier.size(iconSize), strokeWidth = 1.8.dp)
        }
    } else {
        GhostIconButton(
            icon = Icons.Filled.Save,
            contentDescription = if (state.isSavedToDisk) "Управлять сохранённым треком" else "Сохранить на диск",
            size = size,
            iconSize = iconSize,
            modifier = modifier,
            enabled = state.canSaveTrack && onSave != null,
            contentColor = if (state.isSavedToDisk) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
            onClick = { onSave?.invoke() },
        )
    }
}

@Composable
internal fun PlayerPlaylistButton(
    state: PlayerUiState,
    onAdd: (() -> Unit)?,
    size: Dp,
    iconSize: Dp,
    modifier: Modifier = Modifier,
) {
    GhostIconButton(
        icon = if (state.isInPlaylist) Icons.AutoMirrored.Filled.PlaylistAddCheck else Icons.AutoMirrored.Filled.PlaylistAdd,
        contentDescription = when (state.playlistCount) {
            0 -> "Добавить в плейлист"
            1 -> "В плейлисте"
            else -> "В плейлистах (${state.playlistCount})"
        },
        size = size,
        iconSize = iconSize,
        modifier = modifier,
        enabled = state.hasTrackCandidate && onAdd != null,
        contentColor = if (state.isInPlaylist) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
        onClick = { onAdd?.invoke() },
    )
}

@Composable
internal fun FullPlayerAuxiliaryControls(
    state: PlayerUiState,
    actions: PlayerActions,
    isNarrow: Boolean,
    controlModifier: Modifier = Modifier,
    onQueueOpened: () -> Unit = {},
) {
    var justCopiedShare by remember { mutableStateOf(false) }

    LaunchedEffect(justCopiedShare) {
        if (justCopiedShare) {
            delay(1500)
            justCopiedShare = false
        }
    }

    val actionButtonSize = if (isNarrow) 34.dp else 40.dp
    val actionIconSize = if (isNarrow) 20.dp else 22.dp
    val defaultActionTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center
        ) {
            PlayerRemovalButton(state, actions.onManageTrackRemoval, actionButtonSize, actionIconSize, controlModifier)
        }

        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center
        ) {
            BadgedBox(badge = {
                if (state.upNextCount > 0) Badge { Text(state.upNextCount.toString()) }
            }) {
                GhostIconButton(
                    icon = Icons.AutoMirrored.Filled.FormatListBulleted,
                    contentDescription = "Очередь воспроизведения",
                    modifier = controlModifier,
                    size = actionButtonSize,
                    iconSize = actionIconSize,
                    contentColor = if (state.isQueueOpen) MaterialTheme.colorScheme.primary else defaultActionTint,
                    onClick = {
                        actions.onOpenQueue?.invoke()
                        onQueueOpened()
                    }
                )
            }
        }

        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center
        ) {
            PlayerRepeatButton(
                state = state,
                onCycle = actions.onCycleRepeat,
                size = actionButtonSize,
                iconSize = actionIconSize,
                modifier = controlModifier,
                inactiveColor = defaultActionTint,
            )
        }

        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center
        ) {
            PlayerSaveButton(state, actions.onSaveOrManageTrack, actionButtonSize, actionIconSize, controlModifier)
        }

        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center
        ) {
            PlayerPlaylistButton(state, actions.onAddToPlaylist, actionButtonSize, actionIconSize, controlModifier)
        }

        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center
        ) {
            PlayerMoreMenuButton(
                isSharing = state.isSharing,
                justCopiedShare = justCopiedShare,
                hasTrack = state.hasTrackCandidate || state.trackId != null,
                onOpenLyrics = actions.onOpenLyrics,
                onOpenTrackInfo = actions.onOpenTrackInfo,
                onShareTrack = actions.onShareTrack?.let { share ->
                    {
                        justCopiedShare = true
                        share()
                    }
                },
                isEqualizerActive = state.isEqualizerActive,
                onOpenEqualizer = actions.onOpenEqualizer,
                sleepTimerLabel = state.sleepTimerLabel,
                onOpenSleepTimer = actions.onOpenSleepTimer,
                size = actionButtonSize,
                iconSize = actionIconSize,
                defaultTint = defaultActionTint,
                modifier = controlModifier,
            )
        }
    }
}

@Composable
internal fun SleepTimerChip(
    label: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val primary = MaterialTheme.colorScheme.primary
    val container = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
    val border = primary.copy(alpha = 0.45f)
    val clickModifier = if (onClick != null) {
        Modifier
            .clickable(onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand)
    } else {
        Modifier
    }

    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(container, CircleShape)
            .border(0.5.dp, border, CircleShape)
            .then(clickModifier)
            .padding(horizontal = if (compact) 6.dp else 8.dp, vertical = if (compact) 2.dp else 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Bedtime,
            contentDescription = "Таймер сна: $label",
            tint = primary,
            modifier = Modifier.size(if (compact) 11.dp else 13.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = if (compact) 10.sp else 11.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = primary,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun PlayerMoreMenuButton(
    isSharing: Boolean,
    justCopiedShare: Boolean,
    hasTrack: Boolean,
    onOpenLyrics: (() -> Unit)?,
    onOpenTrackInfo: (() -> Unit)? = null,
    onShareTrack: (() -> Unit)?,
    isEqualizerActive: Boolean = false,
    onOpenEqualizer: (() -> Unit)? = null,
    sleepTimerLabel: String? = null,
    onOpenSleepTimer: (() -> Unit)? = null,
    size: Dp,
    iconSize: Dp,
    defaultTint: Color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Box(contentAlignment = Alignment.Center) {
        if (isSharing) {
            Box(
                modifier = Modifier.size(size).then(modifier),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(iconSize),
                    strokeWidth = 1.8.dp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        } else {
            val icon = if (justCopiedShare) Icons.Filled.Check else Icons.Filled.MoreVert
            val tint = when {
                justCopiedShare -> Color(0xFF1D9E75)
                sleepTimerLabel != null || isEqualizerActive -> MaterialTheme.colorScheme.primary
                else -> defaultTint
            }
            GhostIconButton(
                icon = icon,
                contentDescription = if (justCopiedShare) "Ссылка скопирована" else "Ещё действия",
                modifier = modifier,
                size = size,
                iconSize = iconSize,
                contentColor = tint,
                onClick = { menuExpanded = true }
            )
        }

        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
        ) {
            if (onOpenLyrics != null) {
                DropdownMenuItem(
                    text = { Text("Текст песни", maxLines = 1) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Lyrics,
                            contentDescription = null,
                        )
                    },
                    enabled = hasTrack,
                    onClick = {
                        menuExpanded = false
                        onOpenLyrics()
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                )
            }
            if (onOpenTrackInfo != null) {
                DropdownMenuItem(
                    text = { Text("О треке", maxLines = 1) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = null,
                        )
                    },
                    enabled = hasTrack,
                    onClick = {
                        menuExpanded = false
                        onOpenTrackInfo()
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                )
            }
            if (onShareTrack != null) {
                DropdownMenuItem(
                    text = {
                        Text(
                            if (justCopiedShare) "Ссылка скопирована" else "Поделиться",
                            maxLines = 1,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (justCopiedShare) Icons.Filled.Check else Icons.Filled.Share,
                            contentDescription = null,
                            tint = if (justCopiedShare) Color(0xFF1D9E75) else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    enabled = hasTrack && !isSharing,
                    onClick = {
                        menuExpanded = false
                        onShareTrack()
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                )
            }
            if (onOpenEqualizer != null) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = if (isEqualizerActive) "Эквалайзер · вкл" else "Эквалайзер",
                            color = if (isEqualizerActive) MaterialTheme.colorScheme.primary else Color.Unspecified,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Tune,
                            contentDescription = null,
                            tint = if (isEqualizerActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onOpenEqualizer()
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                )
            }
            if (onOpenSleepTimer != null) {
                val isTimerActive = sleepTimerLabel != null
                DropdownMenuItem(
                    text = {
                        Text(
                            text = if (isTimerActive) "Таймер сна · $sleepTimerLabel" else "Таймер сна",
                            color = if (isTimerActive) MaterialTheme.colorScheme.primary else Color.Unspecified,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Bedtime,
                            contentDescription = null,
                            tint = if (isTimerActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onOpenSleepTimer()
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                )
            }
        }
    }
}

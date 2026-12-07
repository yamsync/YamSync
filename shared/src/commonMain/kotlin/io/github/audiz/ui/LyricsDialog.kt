package io.github.audiz.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.audiz.models.LrcParser
import io.github.audiz.models.TrackLyrics
import io.github.audiz.player.PlayerUiState
import kotlinx.coroutines.delay

@Composable
internal fun LyricsDialog(
    state: PlayerUiState,
    positionProvider: () -> Long,
    loadLyrics: suspend (trackId: String?, title: String, artist: String, durationMs: Long, forceRefresh: Boolean) -> TrackLyrics?,
    onSeek: (Long) -> Unit,
    onPlayPause: () -> Unit,
    onDismiss: () -> Unit,
) {
    val currentPositionMs = positionProvider()
    val progress = if (state.durationMs > 0L) {
        (currentPositionMs.toDouble() / state.durationMs).coerceIn(0.0, 1.0).toFloat()
    } else 0f

    var lyrics by remember { mutableStateOf<TrackLyrics?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    val trackKey = "${state.trackId.orEmpty()}|${state.trackTitle}|${state.artistName}"

    LaunchedEffect(trackKey, reloadNonce) {
        isLoading = true
        lyrics = loadLyrics(
            state.trackId,
            state.trackTitle,
            state.artistName,
            state.durationMs,
            reloadNonce > 0,
        )
        isLoading = false
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            val isCompact = maxWidth < 460.dp
            val dialogWidth = minOf(maxWidth, 560.dp)
            val dialogHeight = minOf(maxHeight, 720.dp)

            Surface(
                modifier = Modifier
                    .width(dialogWidth)
                    .height(dialogHeight),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Заголовок
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 8.dp, top = 14.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Lyrics,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = state.trackTitle.ifBlank { "Текст песни" },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val subtitleParts = buildList {
                                if (state.artistName.isNotBlank()) add(state.artistName)
                                lyrics?.let { add(it.source.displayName) }
                                if (lyrics?.isSynced == true) add("Синхр.")
                            }
                            if (subtitleParts.isNotEmpty()) {
                                Text(
                                    text = subtitleParts.joinToString(" • "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        IconButton(
                            onClick = { reloadNonce++ },
                            enabled = !isLoading,
                            modifier = Modifier.size(36.dp).pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = "Обновить текст",
                                modifier = Modifier.size(19.dp),
                            )
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.size(36.dp).pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Закрыть",
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    // Контент текста песни
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        val currentLyrics = lyrics
                        when {
                            isLoading -> {
                                Column(
                                    modifier = Modifier.align(Alignment.Center),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(30.dp), strokeWidth = 2.6.dp)
                                    Text(
                                        text = "Ищем текст песни…",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            currentLyrics == null -> {
                                Column(
                                    modifier = Modifier
                                        .align(Alignment.Center)
                                        .padding(horizontal = 24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Lyrics,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                        modifier = Modifier.size(44.dp),
                                    )
                                    Text(
                                        text = "Текст песни не найден",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        textAlign = TextAlign.Center,
                                    )
                                    Text(
                                        text = "Проверили локальный .lrc, LRCLIB и Яндекс Музыку",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                    )
                                    FilledTonalButton(
                                        onClick = { reloadNonce++ },
                                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                    ) {
                                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Повторить")
                                    }
                                }
                            }
                            currentLyrics.isSynced -> {
                                SyncedLyricsContent(
                                    lyrics = currentLyrics,
                                    positionMs = currentPositionMs,
                                    isCompact = isCompact,
                                    onSeek = onSeek,
                                )
                            }
                            else -> {
                                PlainLyricsContent(
                                    text = currentLyrics.plainText,
                                    isCompact = isCompact,
                                )
                            }
                        }
                    }

                    // Нижняя мини-панель управления воспроизведением
                    if (state.durationMs > 0L || state.isPlaying || state.isPaused) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            IconButton(
                                onClick = onPlayPause,
                                modifier = Modifier.size(36.dp).pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                Icon(
                                    imageVector = if (state.isActivelyPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                    contentDescription = if (state.isActivelyPlaying) "Пауза" else "Воспроизвести",
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text(
                                text = formatTime(currentPositionMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(2.dp)),
                            )
                            Text(
                                text = formatTime(state.durationMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncedLyricsContent(
    lyrics: TrackLyrics,
    positionMs: Long,
    isCompact: Boolean,
    onSeek: (Long) -> Unit,
) {
    val listState = rememberLazyListState()
    val activeIndex = remember(lyrics.lines, positionMs) {
        LrcParser.findActiveLineIndex(lyrics.lines, positionMs)
    }

    // Различаем ручную прокрутку пользователя и нашу программную автопрокрутку
    var isProgrammaticScroll by remember { mutableStateOf(false) }
    var userScrollPaused by remember { mutableStateOf(false) }
    LaunchedEffect(listState.isScrollInProgress, isProgrammaticScroll) {
        if (listState.isScrollInProgress && !isProgrammaticScroll) {
            userScrollPaused = true
        } else if (!listState.isScrollInProgress && userScrollPaused) {
            delay(4_000L)
            userScrollPaused = false
        }
    }

    LaunchedEffect(activeIndex, userScrollPaused) {
        if (activeIndex < 0 || userScrollPaused) return@LaunchedEffect
        isProgrammaticScroll = true
        try {
            val layoutInfo = listState.layoutInfo
            val visibleItem = layoutInfo.visibleItemsInfo.firstOrNull { it.index == activeIndex }
            if (visibleItem != null) {
                val viewportCenter = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2
                val itemCenter = visibleItem.offset + visibleItem.size / 2
                val delta = (itemCenter - viewportCenter).toFloat()
                if (kotlin.math.abs(delta) > 2f) {
                    listState.animateScrollBy(
                        value = delta,
                        animationSpec = tween(durationMillis = 480, easing = FastOutSlowInEasing),
                    )
                }
            } else {
                listState.animateScrollToItem(index = activeIndex, scrollOffset = 0)
            }
        } finally {
            isProgrammaticScroll = false
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        // Отступы сверху и снизу равны половине высоты окна, чтобы даже первая и последняя
        // строки могли плавно вставать ровно по центру вертикали.
        val verticalCenterPad = (maxHeight / 2f - 24.dp).coerceAtLeast(24.dp)

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = if (isCompact) 14.dp else 22.dp,
                end = if (isCompact) 14.dp else 22.dp,
                top = verticalCenterPad,
                bottom = verticalCenterPad,
            ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(lyrics.lines, key = { idx, line -> "${idx}_${line.timeMs}" }) { index, line ->
                val isActive = index == activeIndex
                val isPast = activeIndex >= 0 && index < activeIndex
                val targetColor = when {
                    isActive -> MaterialTheme.colorScheme.primary
                    isPast -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                    else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
                }
                val textColor by animateColorAsState(
                    targetValue = targetColor,
                    animationSpec = tween(durationMillis = 220),
                    label = "lyricLineColor",
                )
                val bgColor by animateColorAsState(
                    targetValue = if (isActive) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                    } else {
                        Color.Transparent
                    },
                    animationSpec = tween(durationMillis = 220),
                    label = "lyricLineBg",
                )

                val displayText = line.text.ifBlank { "• • •" }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(bgColor)
                        .clickable {
                            userScrollPaused = false
                            onSeek(line.timeMs)
                        }
                        .pointerHoverIcon(PointerIcon.Hand)
                        .padding(horizontal = 12.dp, vertical = if (isActive) 10.dp else 7.dp),
                ) {
                    Text(
                        text = displayText,
                        style = if (isActive) {
                            MaterialTheme.typography.titleMedium.copy(
                                fontSize = if (isCompact) 17.sp else 19.sp,
                                lineHeight = if (isCompact) 24.sp else 26.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        } else {
                            MaterialTheme.typography.bodyLarge.copy(
                                fontSize = if (isCompact) 15.sp else 16.sp,
                                lineHeight = if (isCompact) 22.sp else 24.sp,
                                fontWeight = FontWeight.Normal,
                            )
                        },
                        color = textColor,
                    )
                }
            }
        }

        PlatformScrollbar(
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
            state = listState,
        )
    }
}

@Composable
private fun PlainLyricsContent(
    text: String,
    isCompact: Boolean,
) {
    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = if (isCompact) 18.dp else 26.dp, vertical = 20.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontSize = if (isCompact) 15.sp else 16.sp,
                lineHeight = if (isCompact) 24.sp else 26.sp,
            ),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.90f),
        )
    }
}

package io.github.audiz.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Translate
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
import kotlinx.coroutines.launch

@Composable
internal fun LyricsDialog(
    state: PlayerUiState,
    positionProvider: () -> Long,
    isTranslationEnabled: Boolean = true,
    loadLyricsVariants: suspend (trackId: String?, title: String, artist: String, durationMs: Long, forceRefresh: Boolean) -> List<TrackLyrics>,
    translateLyrics: suspend (lyrics: TrackLyrics, trackKey: String, variantIndex: Int, artist: String, title: String) -> TrackLyrics?,
    getSavedOffsetMs: (trackKey: String) -> Long = { 0L },
    onOffsetChange: (trackKey: String, offsetMs: Long) -> Unit = { _, _ -> },
    getSavedVariantIndex: (trackKey: String) -> Int = { 0 },
    onVariantIndexChange: (trackKey: String, index: Int) -> Unit = { _, _ -> },
    onSeek: (Long) -> Unit,
    onPlayPause: () -> Unit,
    onDismiss: () -> Unit,
) {
    val currentPositionMs = positionProvider()
    val livePlayerState = state.copy(currentPositionMs = currentPositionMs)

    val scope = rememberCoroutineScope()
    var variants by remember { mutableStateOf<List<TrackLyrics>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    val trackKey = "${state.trackId.orEmpty()}|${state.trackTitle.trim()}|${state.artistName}"
    var seekPreview by remember(trackKey) { mutableStateOf<Float?>(null) }
    val displayPositionMs = seekPreview?.let(livePlayerState::positionAt) ?: currentPositionMs
    var selectedVariantIndex by remember(trackKey) { mutableIntStateOf(getSavedVariantIndex(trackKey)) }
    var showTranslation by remember(trackKey) { mutableStateOf(false) }
    var isTranslating by remember(trackKey) { mutableStateOf(false) }
    var translationFailed by remember(trackKey) { mutableStateOf(false) }
    var syncOffsetMs by remember(trackKey) { mutableLongStateOf(getSavedOffsetMs(trackKey)) }

    val safeIndex = selectedVariantIndex.coerceIn(0, (variants.size - 1).coerceAtLeast(0))
    val lyrics = variants.getOrNull(safeIndex)

    fun updateSyncOffset(newOffsetMs: Long) {
        val clamped = newOffsetMs.coerceIn(SYNC_OFFSET_MIN_MS, SYNC_OFFSET_MAX_MS)
        syncOffsetMs = clamped
        onOffsetChange(trackKey, clamped)
    }

    fun selectVariant(newIndex: Int) {
        if (variants.isEmpty()) return
        val wrapped = ((newIndex % variants.size) + variants.size) % variants.size
        selectedVariantIndex = wrapped
        onVariantIndexChange(trackKey, wrapped)
        updateSyncOffset(0L)
        translationFailed = false
        showTranslation = isTranslationEnabled && variants[wrapped].hasTranslation
    }

    LaunchedEffect(trackKey, reloadNonce) {
        isLoading = true
        translationFailed = false
        val loaded = loadLyricsVariants(
            state.trackId,
            state.trackTitle,
            state.artistName,
            state.durationMs,
            reloadNonce > 0,
        )
        variants = loaded
        val clampedIdx = getSavedVariantIndex(trackKey).coerceIn(0, (loaded.size - 1).coerceAtLeast(0))
        selectedVariantIndex = clampedIdx
        showTranslation = isTranslationEnabled && loaded.getOrNull(clampedIdx)?.hasTranslation == true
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
                                if (lyrics?.isSynced == true) {
                                    val vLabel = lyrics.variantLabel
                                    add(if (variants.size > 1 && !vLabel.isNullOrBlank()) vLabel else "Синхр.")
                                }
                                if (showTranslation && lyrics?.hasTranslation == true) {
                                    val trSrc = lyrics.translationSource
                                    add(if (!trSrc.isNullOrBlank()) "Перевод: $trSrc" else "Перевод")
                                }
                                if (translationFailed) add("Перевод недоступен")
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
                        val loadedLyrics = lyrics
                        val canOfferTranslation = isTranslationEnabled &&
                            loadedLyrics != null &&
                            !isLoading &&
                            (loadedLyrics.hasTranslation || !LrcParser.isMostlyRussian(loadedLyrics.plainText))
                        if (canOfferTranslation && loadedLyrics != null) {
                            IconButton(
                                onClick = {
                                    if (loadedLyrics.hasTranslation) {
                                        showTranslation = !showTranslation
                                    } else if (!isTranslating) {
                                        isTranslating = true
                                        translationFailed = false
                                        scope.launch {
                                            val translated = translateLyrics(
                                                loadedLyrics,
                                                trackKey,
                                                safeIndex,
                                                state.artistName,
                                                state.trackTitle,
                                            )
                                            if (translated != null && translated.hasTranslation) {
                                                if (safeIndex in variants.indices) {
                                                    val updated = variants.toMutableList()
                                                    updated[safeIndex] = translated
                                                    variants = updated
                                                }
                                                showTranslation = true
                                            } else {
                                                translationFailed = true
                                            }
                                            isTranslating = false
                                        }
                                    }
                                },
                                enabled = !isTranslating,
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (showTranslation && loadedLyrics.hasTranslation) {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                        } else Color.Transparent
                                    )
                                    .pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                if (isTranslating) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.Translate,
                                        contentDescription = if (showTranslation) "Скрыть перевод" else "Перевести текст",
                                        tint = if (showTranslation && loadedLyrics.hasTranslation) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(19.dp),
                                    )
                                }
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
                                        text = "Проверили локальный .lrc, LRCLIB, Яндекс Музыку, Amalgama и lyrics.ovh",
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
                                    positionMs = (currentPositionMs + syncOffsetMs).coerceAtLeast(0L),
                                    showTranslation = showTranslation,
                                    isCompact = isCompact,
                                    onSeek = { targetLineMs ->
                                        onSeek((targetLineMs - syncOffsetMs).coerceAtLeast(0L))
                                    },
                                    onSnapLineToNow = { targetLineMs ->
                                        updateSyncOffset(targetLineMs - currentPositionMs)
                                    },
                                )
                            }
                            else -> {
                                PlainLyricsContent(
                                    text = currentLyrics.plainText,
                                    translatedText = if (showTranslation) currentLyrics.translatedPlainText else null,
                                    isCompact = isCompact,
                                )
                            }
                        }
                    }

                    // Тонкая подстройка синхронизации и переключение версий (для синхронизированного LRC)
                    if (!isLoading && (lyrics?.isSynced == true || variants.size > 1)) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.30f))
                        LyricsSyncOffsetBar(
                            isSynced = lyrics?.isSynced == true,
                            offsetMs = syncOffsetMs,
                            variantIndex = safeIndex,
                            variantCount = variants.size,
                            isCompact = isCompact,
                            onPrevVariant = { selectVariant(safeIndex - 1) },
                            onNextVariant = { selectVariant(safeIndex + 1) },
                            onStepMinus = { updateSyncOffset(syncOffsetMs - SYNC_OFFSET_STEP_MS) },
                            onStepPlus = { updateSyncOffset(syncOffsetMs + SYNC_OFFSET_STEP_MS) },
                            onReset = { updateSyncOffset(0L) },
                        )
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
                                text = formatTime(displayPositionMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                            Box(modifier = Modifier.weight(1f)) {
                                PlayerSeekBar(
                                    state = livePlayerState,
                                    preview = seekPreview,
                                    onPreviewChange = { seekPreview = it },
                                    onSeek = onSeek,
                                    barHeight = 5.dp,
                                    touchTargetHeight = 20.dp,
                                    thumbSize = 12.dp,
                                )
                            }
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SyncedLyricsContent(
    lyrics: TrackLyrics,
    positionMs: Long,
    showTranslation: Boolean,
    isCompact: Boolean,
    onSeek: (Long) -> Unit,
    onSnapLineToNow: (Long) -> Unit,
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
                val translationText = if (showTranslation) line.translation?.takeIf { it.isNotBlank() } else null
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(bgColor)
                        .combinedClickable(
                            onClick = {
                                userScrollPaused = false
                                onSeek(line.timeMs)
                            },
                            onLongClick = {
                                userScrollPaused = false
                                onSnapLineToNow(line.timeMs)
                            },
                        )
                        .pointerHoverIcon(PointerIcon.Hand)
                        .padding(horizontal = 12.dp, vertical = if (isActive) 10.dp else 7.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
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
                    if (translationText != null) {
                        Text(
                            text = translationText,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = if (isCompact) 13.sp else 14.sp,
                                lineHeight = if (isCompact) 18.sp else 20.sp,
                                fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                            ),
                            color = if (isActive) {
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
                            } else {
                                textColor.copy(alpha = (textColor.alpha * 0.78f).coerceIn(0.25f, 0.75f))
                            },
                        )
                    }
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
    translatedText: String?,
    isCompact: Boolean,
) {
    val scrollState = rememberScrollState()
    val originalLines = remember(text) { text.lines() }
    val translatedLines = remember(translatedText) { translatedText?.lines() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = if (isCompact) 18.dp else 26.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(if (translatedLines != null) 8.dp else 0.dp),
    ) {
        if (translatedLines != null && translatedLines.size == originalLines.size) {
            for (i in originalLines.indices) {
                val orig = originalLines[i]
                val tr = translatedLines[i]
                if (orig.isBlank()) {
                    Spacer(Modifier.height(8.dp))
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = orig,
                            style = MaterialTheme.typography.bodyLarge.copy(
                                fontSize = if (isCompact) 15.sp else 16.sp,
                                lineHeight = if (isCompact) 22.sp else 24.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f),
                        )
                        if (tr.isNotBlank() && !tr.equals(orig, ignoreCase = true)) {
                            Text(
                                text = tr,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontSize = if (isCompact) 13.sp else 14.sp,
                                    lineHeight = if (isCompact) 18.sp else 20.sp,
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.82f),
                            )
                        }
                    }
                }
            }
        } else {
            Text(
                text = translatedText ?: text,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontSize = if (isCompact) 15.sp else 16.sp,
                    lineHeight = if (isCompact) 24.sp else 26.sp,
                ),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.90f),
            )
        }
    }
}

private const val SYNC_OFFSET_STEP_MS = 250L
private const val SYNC_OFFSET_MIN_MS = -180_000L
private const val SYNC_OFFSET_MAX_MS = 180_000L

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LyricsSyncOffsetBar(
    isSynced: Boolean,
    offsetMs: Long,
    variantIndex: Int,
    variantCount: Int,
    isCompact: Boolean,
    onPrevVariant: () -> Unit,
    onNextVariant: () -> Unit,
    onStepMinus: () -> Unit,
    onStepPlus: () -> Unit,
    onReset: () -> Unit,
) {
    val isModified = offsetMs != 0L
    val labelColor = if (isModified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
        ) {
            if (variantCount > 1) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        IconButton(
                            onClick = onPrevVariant,
                            modifier = Modifier.size(26.dp).pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ChevronLeft,
                                contentDescription = "Предыдущий вариант текста",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Text(
                            text = "${variantIndex + 1}/$variantCount",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                        IconButton(
                            onClick = onNextVariant,
                            modifier = Modifier.size(26.dp).pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ChevronRight,
                                contentDescription = "Следующий вариант текста",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            if (isSynced) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!isCompact && variantCount <= 1) {
                        Text(
                            text = "Синхронизация",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                            maxLines = 1,
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                        ) {
                            IconButton(
                                onClick = onStepMinus,
                                enabled = offsetMs > SYNC_OFFSET_MIN_MS,
                                modifier = Modifier.size(26.dp).pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Remove,
                                    contentDescription = "Сдвинуть текст позже (-0.25 с)",
                                    modifier = Modifier.size(16.dp),
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .then(
                                        if (isModified) {
                                            Modifier
                                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                                                .clickable(onClick = onReset)
                                                .pointerHoverIcon(PointerIcon.Hand)
                                        } else Modifier
                                    )
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = formatSyncOffsetSeconds(offsetMs),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (isModified) FontWeight.SemiBold else FontWeight.Medium,
                                    color = labelColor,
                                    maxLines = 1,
                                )
                            }

                            IconButton(
                                onClick = onStepPlus,
                                enabled = offsetMs < SYNC_OFFSET_MAX_MS,
                                modifier = Modifier.size(26.dp).pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Add,
                                    contentDescription = "Сдвинуть текст раньше (+0.25 с)",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        if (isSynced) {
            Text(
                text = "Удерживайте строку, чтобы синхронизировать с текущим моментом",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.58f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun formatSyncOffsetSeconds(offsetMs: Long): String {
    if (offsetMs == 0L) return "0.0 с"
    val sign = if (offsetMs > 0L) "+" else "-"
    val absMs = kotlin.math.abs(offsetMs)
    val whole = absMs / 1000L
    val remHundredths = (absMs % 1000L) / 10L
    val frac = when {
        remHundredths == 0L -> "0"
        remHundredths % 10L == 0L -> (remHundredths / 10L).toString()
        else -> remHundredths.toString().padStart(2, '0')
    }
    return "$sign$whole.$frac с"
}

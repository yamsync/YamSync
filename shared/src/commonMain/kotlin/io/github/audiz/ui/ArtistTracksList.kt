package io.github.audiz.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import io.github.audiz.models.ChartPositionInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.playlist.PlaylistDownloadProgress
import io.github.audiz.tracklist.TrackListScrollRequest
import io.github.audiz.tracklist.TrackListSort
import io.github.audiz.tracklist.TrackListSortField

@Composable
private fun LazyListState.OnBottomReached(buffer: Int = 2, onLoadMore: () -> Unit) {
    val shouldLoadMore = remember {
        derivedStateOf {
            val layoutInfo = layoutInfo
            val totalItemsNumber = layoutInfo.totalItemsCount
            val lastVisibleItemIndex = (layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) + 1
            totalItemsNumber > 1 && lastVisibleItemIndex >= (totalItemsNumber - buffer)
        }
    }
    LaunchedEffect(shouldLoadMore.value) {
        if (shouldLoadMore.value) onLoadMore()
    }
}

private fun playlistTrackCountLabel(count: Int): String {
    val noun = when {
        count % 100 in 11..14 -> "треков"
        count % 10 == 1 -> "трек"
        count % 10 in 2..4 -> "трека"
        else -> "треков"
    }
    return "$count $noun"
}

@Composable
fun ArtistTracksList(
    tracks: List<FullTrackInfo>,
    canLoadMore: Boolean,
    onLoadMore: () -> Unit,
    onBackClick: () -> Unit,
    onPlayTrack: (trackId: String, trackTitle: String, artistName: String) -> Unit,
    playingTrackId: String? = null,
    isPlaying: Boolean = false,
    isPaused: Boolean = false,
    onTogglePlayPause: () -> Unit = {},
    totalTracksCount: Int = tracks.size,
    isLoading: Boolean = false,
    isLoadingAllPages: Boolean = false,
    onLoadAllClick: () -> Unit = {},
    title: String = "Загружено треков",
    onRefresh: (() -> Unit)? = null,
    onAddToPlaylist: ((FullTrackInfo) -> Unit)? = null,
    onArtistClick: ((artistId: String, artistName: String) -> Unit)? = null,
    onOpenArtistAlbums: ((artistId: String, artistName: String) -> Unit)? = null,
    onStartArtistWave: ((artistId: String, artistName: String) -> Unit)? = null,
    currentArtistId: String? = null,
    currentArtistName: String? = null,
    scrollToTrackRequest: TrackListScrollRequest? = null,
    onScrollToTrackHandled: (TrackListScrollRequest) -> Unit = {},
    highlightedTrackId: String? = null,
    isPlaybackQueue: Boolean = true,
    chartPositions: Map<String, ChartPositionInfo> = emptyMap(),
    modifier: Modifier = Modifier,
    onQueuePlaylistTrack: ((FullTrackInfo) -> Unit)? = null,
    onManagePlaylistTrackRemoval: ((FullTrackInfo) -> Unit)? = null,
    onDownloadAllTracks: (() -> Unit)? = null,
    onDownloadSelectedTracks: ((List<FullTrackInfo>) -> Unit)? = null,
    externalDownloadLabel: String? = null,
    onDownloadExternalTracks: (() -> Unit)? = null,
    activeDownloadProgress: PlaylistDownloadProgress? = null,
    onCancelDownload: (() -> Unit)? = null,
    onDeleteLocalPlaylist: (() -> Unit)? = null,
    sortOrder: TrackListSort = TrackListSort(),
    onSelectSortField: ((TrackListSortField) -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(bottom = 16.dp),
) {
    val listState = rememberLazyListState()
    val visibleTrackIndices by listState.rememberVisiblePlaylistTrackIndices()
    var showSortDialog by remember { mutableStateOf(false) }
    var isSelectionMode by remember(title) { mutableStateOf(false) }
    var selectedTrackIds by remember(title) { mutableStateOf<Set<String>>(emptySet()) }
    var dragTargetState by remember { mutableStateOf<Boolean?>(null) }
    var lastDragIndex by remember { mutableStateOf<Int?>(null) }
    var activeDragY by remember { mutableStateOf<Float?>(null) }
    var lastAppliedSort by remember { mutableStateOf(sortOrder) }
    val currentTracks by rememberUpdatedState(tracks)

    fun exitSelectionMode() {
        isSelectionMode = false
        selectedTrackIds = emptySet()
        dragTargetState = null
        lastDragIndex = null
        activeDragY = null
    }

    fun applySelectionRange(fromIndex: Int, toIndex: Int, select: Boolean) {
        val list = currentTracks
        if (list.isEmpty()) return
        val start = minOf(fromIndex, toIndex).coerceIn(0, list.lastIndex)
        val end = maxOf(fromIndex, toIndex).coerceIn(0, list.lastIndex)
        val updated = selectedTrackIds.toMutableSet()
        for (i in start..end) {
            val id = list[i].id
            if (select) updated.add(id) else updated.remove(id)
        }
        selectedTrackIds = updated
    }

    fun toggleTrackAtIndex(index: Int) {
        val track = currentTracks.getOrNull(index) ?: return
        val updated = selectedTrackIds.toMutableSet()
        if (!updated.add(track.id)) {
            updated.remove(track.id)
        }
        selectedTrackIds = updated
    }

    fun itemIndexAtY(y: Float): Int? {
        val items = listState.layoutInfo.visibleItemsInfo
        if (items.isEmpty()) return null
        val exact = items.firstOrNull { y >= it.offset && y <= it.offset + it.size }
        if (exact != null && exact.index in currentTracks.indices) return exact.index
        val first = items.first()
        if (y < first.offset && first.index in currentTracks.indices) return first.index
        val last = items.lastOrNull { it.index in currentTracks.indices }
        if (last != null && y > last.offset + last.size) return last.index
        return null
    }

    val density = LocalDensity.current
    LaunchedEffect(isSelectionMode, activeDragY, dragTargetState) {
        val y = activeDragY ?: return@LaunchedEffect
        val target = dragTargetState ?: return@LaunchedEffect
        if (!isSelectionMode) return@LaunchedEffect
        val edgePx = with(density) { 52.dp.toPx() }
        while (true) {
            val viewportH = listState.layoutInfo.viewportSize.height.toFloat()
            val scrollDelta = when {
                viewportH <= 0f -> 0f
                y < edgePx -> -18f
                y > viewportH - edgePx -> 18f
                else -> 0f
            }
            if (scrollDelta != 0f) {
                listState.scrollBy(scrollDelta)
                itemIndexAtY(y)?.let { idx ->
                    val prev = lastDragIndex ?: idx
                    applySelectionRange(prev, idx, target)
                    lastDragIndex = idx
                }
            }
            delay(16L)
        }
    }
    LaunchedEffect(sortOrder) {
        if (sortOrder != lastAppliedSort) {
            lastAppliedSort = sortOrder
            if (tracks.isNotEmpty()) {
                listState.scrollToItem(0)
            }
        }
    }
    listState.OnBottomReached { if (canLoadMore) onLoadMore() }

    val scrollTargetIndex = scrollToTrackRequest?.let { request ->
        tracks.indexOfFirst { PlaybackQueueManager.isSameTrack(it, request.trackId) }
    } ?: -1
    LaunchedEffect(scrollToTrackRequest, scrollTargetIndex, tracks.size, isLoading, canLoadMore) {
        val request = scrollToTrackRequest ?: return@LaunchedEffect
        when {
            scrollTargetIndex >= 0 -> {
                listState.scrollToItem(scrollTargetIndex)
                onScrollToTrackHandled(request)
            }
            isLoading -> Unit
            canLoadMore -> onLoadMore()
            else -> onScrollToTrackHandled(request)
        }
    }

    val commonArtist = remember(tracks, title) {
        if (tracks.isNotEmpty() && !title.startsWith("Треки:")) {
            val firstArtist = tracks.firstOrNull()?.artists?.firstOrNull()
            if (firstArtist != null && tracks.all { t -> t.artists.any { it.name.equals(firstArtist.name, ignoreCase = true) } }) {
                firstArtist
            } else null
        } else null
    }
    val waveArtist = remember(tracks, title, commonArtist) {
        commonArtist ?: if (title.startsWith("Треки:")) {
            tracks.firstOrNull()?.artists?.firstOrNull { it.id > 0L && it.name.isNotBlank() }
        } else null
    }
    val albumsArtist = remember(currentArtistId, currentArtistName, commonArtist, waveArtist) {
        when {
            !currentArtistId.isNullOrBlank() ->
                currentArtistId to (currentArtistName?.takeIf { it.isNotBlank() } ?: commonArtist?.name ?: waveArtist?.name.orEmpty())
            commonArtist != null && commonArtist.id > 0L ->
                commonArtist.id.toString() to commonArtist.name
            waveArtist != null && waveArtist.id > 0L ->
                waveArtist.id.toString() to waveArtist.name
            else -> null
        }
    }

    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(
                horizontal = 8.dp,
                vertical = 4.dp,
            ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TopBarIconButton(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = if (isSelectionMode) "Отменить выбор" else "Назад",
                size = 40.dp,
                outlined = true,
                onClick = {
                    if (isSelectionMode) exitSelectionMode() else onBackClick()
                },
            )
            Spacer(modifier = Modifier.width(8.dp))
            val total = if (totalTracksCount > tracks.size) totalTracksCount else tracks.size
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "· " + when {
                        isLoading && tracks.isEmpty() -> "Загрузка…"
                        isLoading -> "Обновление…"
                        tracks.isEmpty() -> "Нет треков"
                        total > tracks.size -> "${tracks.size} из $total"
                        else -> playlistTrackCountLabel(total)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val sortBadge = sortOrder.shortBadge()
                if (sortBadge != null && onSelectSortField != null) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { showSortDialog = true }
                            .pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Text(
                            text = sortBadge,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            val hasSortAction = onSelectSortField != null && tracks.size > 1
            val hasDownloadAction = onDownloadAllTracks != null ||
                onDownloadSelectedTracks != null ||
                (externalDownloadLabel != null && onDownloadExternalTracks != null)
            val hasArtistAction = commonArtist != null && onArtistClick != null
            val hasAlbumsAction = albumsArtist != null && onOpenArtistAlbums != null
            val hasWaveAction = waveArtist != null && waveArtist.id > 0L && onStartArtistWave != null
            val hasRefreshAction = onRefresh != null
            val hasLoadAllAction = canLoadMore && total > tracks.size
            val hasDeleteAction = onDeleteLocalPlaylist != null
            val hasMenuActions = hasSortAction || hasDownloadAction || hasArtistAction || hasAlbumsAction ||
                hasWaveAction || hasRefreshAction || hasLoadAllAction || hasDeleteAction

            if (hasMenuActions) {
                var menuExpanded by remember { mutableStateOf(false) }
                val cleanTitle = title.removeSuffix(" [Офлайн-кеш]").trim()
                val isDownloadingThisList = activeDownloadProgress != null &&
                    activeDownloadProgress.playlistTitle.equals(cleanTitle, ignoreCase = true)

                Spacer(modifier = Modifier.width(8.dp))
                Box {
                    TopBarIconButton(
                        icon = Icons.Filled.MoreVert,
                        contentDescription = "Меню списка",
                        outlined = true,
                        isLoading = isDownloadingThisList || isLoadingAllPages,
                        onClick = { menuExpanded = true }
                    )
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        if (hasSortAction) {
                            val badge = sortOrder.shortBadge()
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (badge != null) "Сортировка · $badge" else "Сортировка",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null) },
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                onClick = {
                                    menuExpanded = false
                                    showSortDialog = true
                                }
                            )
                        }
                        if (onDownloadAllTracks != null) {
                            if (isDownloadingThisList && onCancelDownload != null) {
                                DropdownMenuItem(
                                    text = { Text("Отменить скачивание", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    leadingIcon = { Icon(Icons.Filled.Close, contentDescription = null) },
                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                    onClick = {
                                        menuExpanded = false
                                        onCancelDownload()
                                    }
                                )
                            } else {
                                val canStartDownload = (tracks.isNotEmpty() || total > 0) && activeDownloadProgress == null
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = if (activeDownloadProgress != null) "Идёт другое скачивание…" else "Скачать все треки",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    leadingIcon = { Icon(Icons.Filled.Download, contentDescription = null) },
                                    enabled = canStartDownload,
                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                    onClick = {
                                        menuExpanded = false
                                        onDownloadAllTracks()
                                    }
                                )
                            }
                        }
                        if (onDownloadSelectedTracks != null && !isDownloadingThisList) {
                            val canSelectForDownload = tracks.isNotEmpty() && activeDownloadProgress == null
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (isSelectionMode) "Выйти из выбора треков" else "Скачать выбранные треки",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                leadingIcon = { Icon(Icons.Filled.Checklist, contentDescription = null) },
                                enabled = isSelectionMode || canSelectForDownload,
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                onClick = {
                                    menuExpanded = false
                                    if (isSelectionMode) {
                                        exitSelectionMode()
                                    } else {
                                        isSelectionMode = true
                                    }
                                }
                            )
                        }

                        if (externalDownloadLabel != null && onDownloadExternalTracks != null && !isDownloadingThisList) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = externalDownloadLabel,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                leadingIcon = { Icon(Icons.Filled.Download, contentDescription = null) },
                                enabled = activeDownloadProgress == null,
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                onClick = {
                                    menuExpanded = false
                                    onDownloadExternalTracks()
                                }
                            )
                        }

                        if (albumsArtist != null && onOpenArtistAlbums != null) {
                            val label = if (!currentArtistId.isNullOrBlank() || albumsArtist.second.isBlank()) {
                                "Альбомы"
                            } else {
                                "Альбомы: ${albumsArtist.second}"
                            }
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                leadingIcon = { Icon(Icons.Filled.Album, contentDescription = null) },
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                onClick = {
                                    menuExpanded = false
                                    onOpenArtistAlbums(albumsArtist.first, albumsArtist.second)
                                }
                            )
                        }

                        if (commonArtist != null && onArtistClick != null) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Все треки: ${commonArtist.name}",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                leadingIcon = { Icon(Icons.Filled.Person, contentDescription = null) },
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                onClick = {
                                    menuExpanded = false
                                    onArtistClick(commonArtist.id.toString(), commonArtist.name)
                                }
                            )
                        }

                        if (waveArtist != null && waveArtist.id > 0L && onStartArtistWave != null) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Волна по артисту: ${waveArtist.name}",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                leadingIcon = { Icon(Icons.Filled.Waves, contentDescription = null) },
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                onClick = {
                                    menuExpanded = false
                                    onStartArtistWave(waveArtist.id.toString(), waveArtist.name)
                                }
                            )
                        }

                        if (hasLoadAllAction) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (isLoadingAllPages) "Загрузка списка…" else "Прогрузить весь список",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                leadingIcon = { Icon(Icons.Filled.UnfoldMore, contentDescription = null) },
                                enabled = !isLoadingAllPages,
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                onClick = {
                                    menuExpanded = false
                                    onLoadAllClick()
                                }
                            )
                        }

                        if (onRefresh != null) {
                            DropdownMenuItem(
                                text = { Text("Обновить список", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = { Icon(Icons.Filled.Refresh, contentDescription = null) },
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                onClick = {
                                    menuExpanded = false
                                    onRefresh()
                                }
                            )
                        }

                        if (onDeleteLocalPlaylist != null) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Удалить плейлист",
                                        color = MaterialTheme.colorScheme.error,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Filled.Delete,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                },
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                onClick = {
                                    menuExpanded = false
                                    onDeleteLocalPlaylist()
                                }
                            )
                        }
                    }
                }
            }
        }

        if (activeDownloadProgress != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val label = buildString {
                            if (activeDownloadProgress.isIndeterminate || activeDownloadProgress.totalCount <= 0) {
                                append("«${activeDownloadProgress.playlistTitle}»")
                                if (activeDownloadProgress.currentTrackTitle.isNotBlank()) {
                                    append(" · ")
                                    append(activeDownloadProgress.currentTrackTitle)
                                }
                            } else {
                                append("Скачивание «${activeDownloadProgress.playlistTitle}» (${activeDownloadProgress.downloadedCount}/${activeDownloadProgress.totalCount})")
                                if (activeDownloadProgress.alreadyOnDiskCount > 0) {
                                    append(" · на диске: ${activeDownloadProgress.alreadyOnDiskCount}")
                                }
                                if (activeDownloadProgress.currentTrackTitle.isNotBlank()) {
                                    append(" · ")
                                    append(activeDownloadProgress.currentTrackTitle)
                                }
                            }
                        }
                        Text(
                            text = label,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (onCancelDownload != null) {
                            IconButton(
                                onClick = onCancelDownload,
                                modifier = Modifier.size(24.dp).pointerHoverIcon(PointerIcon.Hand)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = "Отменить скачивание",
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                    if (activeDownloadProgress.isIndeterminate || activeDownloadProgress.totalCount <= 0) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else {
                        val fraction = (activeDownloadProgress.downloadedCount.toFloat() / activeDownloadProgress.totalCount.toFloat())
                            .coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        if (isSelectionMode && onDownloadSelectedTracks != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
            ) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Выбрано: ${selectedTrackIds.size}",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (tracks.size > 1) {
                        val firstBatchCount = minOf(20, tracks.size)
                        TextButton(
                            onClick = {
                                selectedTrackIds = tracks.take(firstBatchCount).map { it.id }.toSet()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text(
                                text = "Первые $firstBatchCount",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (selectedTrackIds.isNotEmpty()) {
                        TextButton(
                            onClick = { selectedTrackIds = emptySet() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text(
                                text = "Сбросить",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Button(
                        onClick = {
                            val selected = tracks.filter { it.id in selectedTrackIds }
                            if (selected.isNotEmpty()) {
                                onDownloadSelectedTracks(selected)
                                exitSelectionMode()
                            }
                        },
                        enabled = selectedTrackIds.isNotEmpty() && activeDownloadProgress == null,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Text(
                            text = "Скачать (${selectedTrackIds.size})",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = { exitSelectionMode() },
                        modifier = Modifier
                            .size(32.dp)
                            .pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Закрыть выбор треков",
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        BoxWithConstraints(modifier = Modifier.fillMaxWidth().weight(1f)) {
            val narrowRows = maxWidth < 360.dp
            if (tracks.isEmpty()) {
                if (isLoading) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(36.dp),
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Загрузка треков...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Треков не найдено",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(isSelectionMode, tracks.size) {
                            if (!isSelectionMode || tracks.isEmpty()) return@pointerInput
                            detectDragGesturesAfterLongPress(
                                onDragStart = { offset ->
                                    val startIdx = itemIndexAtY(offset.y) ?: return@detectDragGesturesAfterLongPress
                                    val target = tracks[startIdx].id !in selectedTrackIds
                                    dragTargetState = target
                                    lastDragIndex = startIdx
                                    activeDragY = offset.y
                                    applySelectionRange(startIdx, startIdx, target)
                                },
                                onDrag = { change, _ ->
                                    change.consume()
                                    activeDragY = change.position.y
                                    val idx = itemIndexAtY(change.position.y) ?: return@detectDragGesturesAfterLongPress
                                    val target = dragTargetState ?: (tracks[idx].id !in selectedTrackIds).also {
                                        dragTargetState = it
                                    }
                                    val prev = lastDragIndex ?: idx
                                    applySelectionRange(prev, idx, target)
                                    lastDragIndex = idx
                                },
                                onDragEnd = {
                                    dragTargetState = null
                                    lastDragIndex = null
                                    activeDragY = null
                                },
                                onDragCancel = {
                                    dragTargetState = null
                                    lastDragIndex = null
                                    activeDragY = null
                                },
                            )
                        },
                    contentPadding = contentPadding,
                ) {
                    itemsIndexed(tracks, key = { index, track -> "${track.id}_$index" }) { index, track ->
                        val artistsString = track.artists.joinToString { it.name }
                        val isCurrentTrackActive = (isPlaying || isPaused) &&
                            PlaybackQueueManager.isSameTrack(track, playingTrackId)
                        val isCurrentTrackPlaying = isCurrentTrackActive && isPlaying && !isPaused && isPlaybackQueue
                        val isHighlighted = highlightedTrackId != null && PlaybackQueueManager.isSameTrack(track, highlightedTrackId)
                        val isSelected = isSelectionMode && track.id in selectedTrackIds
                        val chartPos = chartPositions[track.id] ?: chartPositions[track.id.substringBefore(":")]
                        val loadThumbnail by remember(index, listState) {
                            derivedStateOf { index in visibleTrackIndices }
                        }
                        PlaylistTrackRow(
                            track = track,
                            artists = artistsString,
                            loadThumbnail = loadThumbnail,
                            isFirst = index == 0,
                            isLast = index == tracks.lastIndex,
                            isActive = isCurrentTrackActive || isHighlighted || isSelected,
                            isPlaying = isCurrentTrackPlaying && !isSelectionMode,
                            chartPosition = chartPos,
                            narrow = narrowRows,
                            leadingContent = if (isSelectionMode) {
                                {
                                    Checkbox(
                                        checked = isSelected,
                                        onCheckedChange = { toggleTrackAtIndex(index) },
                                    )
                                }
                            } else null,
                            onActivate = {
                                if (isSelectionMode) {
                                    toggleTrackAtIndex(index)
                                } else if (isCurrentTrackActive && isPlaybackQueue) {
                                    onTogglePlayPause()
                                } else {
                                    onPlayTrack(track.id, track.title, artistsString)
                                }
                            },
                            onAddToPlaylist = if (isSelectionMode) null else onAddToPlaylist?.let { add -> { add(track) } },
                            onQueue = if (isSelectionMode) null else onQueuePlaylistTrack?.let { enqueue -> { enqueue(track) } },
                            onRemove = if (isSelectionMode) null else onManagePlaylistTrackRemoval?.let { remove -> { remove(track) } },
                        )
                    }
                    if (canLoadMore) {
                        item {
                            Box(modifier = Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        }
                    }
                }

                if (isSelectionMode && tracks.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .width(48.dp)
                            .fillMaxHeight()
                            .pointerInput(isSelectionMode, tracks.size) {
                                detectVerticalDragGestures(
                                    onDragStart = { offset ->
                                        val startIdx = itemIndexAtY(offset.y) ?: return@detectVerticalDragGestures
                                        val target = tracks[startIdx].id !in selectedTrackIds
                                        dragTargetState = target
                                        lastDragIndex = startIdx
                                        activeDragY = offset.y
                                        applySelectionRange(startIdx, startIdx, target)
                                    },
                                    onVerticalDrag = { change, _ ->
                                        change.consume()
                                        activeDragY = change.position.y
                                        val idx = itemIndexAtY(change.position.y) ?: return@detectVerticalDragGestures
                                        val target = dragTargetState ?: (tracks[idx].id !in selectedTrackIds).also {
                                            dragTargetState = it
                                        }
                                        val prev = lastDragIndex ?: idx
                                        applySelectionRange(prev, idx, target)
                                        lastDragIndex = idx
                                    },
                                    onDragEnd = {
                                        dragTargetState = null
                                        lastDragIndex = null
                                        activeDragY = null
                                    },
                                    onDragCancel = {
                                        dragTargetState = null
                                        lastDragIndex = null
                                        activeDragY = null
                                    },
                                )
                            }
                    )
                }

                PlatformScrollbar(
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                    state = listState
                )
            }
        }
    }

    if (showSortDialog && onSelectSortField != null) {
        TrackListSortDialog(
            currentSort = sortOrder,
            onSelectField = { field -> onSelectSortField(field) },
            onDismiss = { showSortDialog = false }
        )
    }
}

@Composable
private fun TrackListSortDialog(
    currentSort: TrackListSort,
    onSelectField: (TrackListSortField) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(
        TrackListSortField.DEFAULT to "По умолчанию",
        TrackListSortField.TITLE to "По названию",
        TrackListSortField.ARTIST to "По исполнителю"
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Sort,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Сортировка списка",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                options.forEach { (field, label) ->
                    val isSelected = currentSort.field == field
                    val subtitle = when {
                        isSelected && field == TrackListSortField.DEFAULT -> if (currentSort.ascending) {
                            "Исходный порядок (нажмите ещё раз для обратного)"
                        } else {
                            "Обратный порядок (нажмите ещё раз для исходного)"
                        }
                        isSelected -> if (currentSort.ascending) {
                            "А → Я (нажмите ещё раз для Я → А)"
                        } else {
                            "Я → А (нажмите ещё раз для А → Я)"
                        }
                        field == TrackListSortField.DEFAULT -> "Исходный порядок"
                        else -> null
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelectField(field) }
                            .pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (subtitle != null) {
                                    Text(
                                        text = subtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = if (currentSort.ascending) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            ) {
                Text("Готово")
            }
        }
    )
}


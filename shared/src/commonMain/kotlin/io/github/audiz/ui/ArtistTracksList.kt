package io.github.audiz.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.audiz.models.ChartPositionInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.playlist.PlaylistDownloadProgress
import io.github.audiz.tracklist.TrackListScrollRequest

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
    onStartArtistWave: ((artistId: String, artistName: String) -> Unit)? = null,
    scrollToTrackRequest: TrackListScrollRequest? = null,
    onScrollToTrackHandled: (TrackListScrollRequest) -> Unit = {},
    highlightedTrackId: String? = null,
    isPlaybackQueue: Boolean = true,
    chartPositions: Map<String, ChartPositionInfo> = emptyMap(),
    modifier: Modifier = Modifier,
    onQueuePlaylistTrack: ((FullTrackInfo) -> Unit)? = null,
    onManagePlaylistTrackRemoval: ((FullTrackInfo) -> Unit)? = null,
    onDownloadAllTracks: (() -> Unit)? = null,
    activeDownloadProgress: PlaylistDownloadProgress? = null,
    onCancelDownload: (() -> Unit)? = null,
    onDeleteLocalPlaylist: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(bottom = 16.dp),
) {
    val listState = rememberLazyListState()
    val visibleTrackIndices by listState.rememberVisiblePlaylistTrackIndices()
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
                contentDescription = "Назад",
                size = 40.dp,
                outlined = true,
                onClick = onBackClick,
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
            }

            val hasDownloadAction = onDownloadAllTracks != null
            val hasArtistAction = commonArtist != null && onArtistClick != null
            val hasWaveAction = waveArtist != null && waveArtist.id > 0L && onStartArtistWave != null
            val hasRefreshAction = onRefresh != null
            val hasLoadAllAction = canLoadMore && total > tracks.size
            val hasDeleteAction = onDeleteLocalPlaylist != null
            val hasMenuActions = hasDownloadAction || hasArtistAction || hasWaveAction ||
                hasRefreshAction || hasLoadAllAction || hasDeleteAction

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
                        val counter = if (activeDownloadProgress.totalCount > 0) {
                            "${activeDownloadProgress.downloadedCount}/${activeDownloadProgress.totalCount}"
                        } else {
                            "…"
                        }
                        val label = buildString {
                            append("Скачивание «${activeDownloadProgress.playlistTitle}» ($counter)")
                            if (activeDownloadProgress.currentTrackTitle.isNotBlank()) {
                                append(" · ")
                                append(activeDownloadProgress.currentTrackTitle)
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
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = contentPadding,
                ) {
                    itemsIndexed(tracks, key = { index, track -> "${track.id}_$index" }) { index, track ->
                        val artistsString = track.artists.joinToString { it.name }
                        val isCurrentTrackActive = (isPlaying || isPaused) &&
                            PlaybackQueueManager.isSameTrack(track, playingTrackId)
                        val isCurrentTrackPlaying = isCurrentTrackActive && isPlaying && !isPaused && isPlaybackQueue
                        val isHighlighted = highlightedTrackId != null && PlaybackQueueManager.isSameTrack(track, highlightedTrackId)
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
                            isActive = isCurrentTrackActive || isHighlighted,
                            isPlaying = isCurrentTrackPlaying,
                            chartPosition = chartPos,
                            narrow = narrowRows,
                            onActivate = {
                                if (isCurrentTrackActive && isPlaybackQueue) onTogglePlayPause()
                                else onPlayTrack(track.id, track.title, artistsString)
                            },
                            onAddToPlaylist = onAddToPlaylist?.let { add -> { add(track) } },
                            onQueue = onQueuePlaylistTrack?.let { enqueue -> { enqueue(track) } },
                            onRemove = onManagePlaylistTrackRemoval?.let { remove -> { remove(track) } },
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

                PlatformScrollbar(
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                    state = listState
                )
            }
        }
    }
}


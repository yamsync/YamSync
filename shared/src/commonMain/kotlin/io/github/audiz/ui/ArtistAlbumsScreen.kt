package io.github.audiz.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.audiz.models.ArtistAlbumInfo
import io.github.audiz.tracklist.ArtistAlbumFilter
import io.github.audiz.tracklist.ArtistAlbumSort
import io.github.audiz.ui.playlists.formatTrackPlural

private const val ALBUMS_COMPACT_WIDTH_DP = 540

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ArtistAlbumsScreen(
    artistName: String,
    albums: List<ArtistAlbumInfo>,
    totalLoadedCount: Int,
    totalCount: Int,
    selectedFilter: ArtistAlbumFilter,
    sortBy: ArtistAlbumSort,
    canChangeSort: Boolean,
    isLoading: Boolean,
    isLoadingMore: Boolean,
    canLoadMore: Boolean,
    errorMessage: String?,
    gridState: LazyGridState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onSelectFilter: (ArtistAlbumFilter) -> Unit,
    onToggleSort: () -> Unit,
    onLoadMore: () -> Unit,
    onSelectAlbum: (ArtistAlbumInfo) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shouldLoadMore = remember(gridState) {
        derivedStateOf {
            val layoutInfo = gridState.layoutInfo
            val totalItems = layoutInfo.totalItemsCount
            val lastVisible = (layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) + 1
            totalItems > 0 && lastVisible >= totalItems - 4
        }
    }
    LaunchedEffect(shouldLoadMore.value, canLoadMore, isLoading, isLoadingMore) {
        if (shouldLoadMore.value && canLoadMore && !isLoading && !isLoadingMore) {
            onLoadMore()
        }
    }

    val titleText = if (artistName.isNotBlank()) "Альбомы: $artistName" else "Альбомы исполнителя"
    val displayedTotal = if (selectedFilter == ArtistAlbumFilter.ALL) {
        totalCount.coerceAtLeast(albums.size)
    } else {
        albums.size
    }

    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val compact = maxWidth < ALBUMS_COMPACT_WIDTH_DP.dp
        val columns = if (compact) GridCells.Fixed(2) else GridCells.Adaptive(156.dp)

        Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TopBarIconButton(
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Назад",
                    size = 40.dp,
                    outlined = true,
                    onClick = onBack,
                )
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = titleText,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!isLoading || totalLoadedCount > 0) {
                        Text(
                            text = "· $displayedTotal",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (isLoading) {
                    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                } else {
                    TopBarIconButton(
                        icon = Icons.Filled.Refresh,
                        contentDescription = "Обновить",
                        size = 40.dp,
                        onClick = onRefresh,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            when {
                isLoading && totalLoadedCount == 0 -> {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
                errorMessage != null && totalLoadedCount == 0 -> {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = errorMessage,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            TextButton(
                                onClick = onRefresh,
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                Text("Повторить")
                            }
                        }
                    }
                }
                totalLoadedCount == 0 -> {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text(
                            text = "Альбомы не найдены",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                else -> {
                    LazyVerticalGrid(
                        columns = columns,
                        state = gridState,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "filters_bar") {
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                ArtistAlbumFilter.entries.forEach { filter ->
                                    FilterChip(
                                        selected = selectedFilter == filter,
                                        onClick = { onSelectFilter(filter) },
                                        label = {
                                            Text(
                                                text = filter.label,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                    )
                                }
                                if (canChangeSort) {
                                    FilterChip(
                                        selected = sortBy == ArtistAlbumSort.RATING,
                                        onClick = onToggleSort,
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Filled.Sort,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = sortBy.label,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                    )
                                }
                            }
                        }
                        if (albums.isEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "empty_filter") {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "Нет релизов в выбранной категории",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                        } else {
                            items(albums, key = { it.stableKey }) { album ->
                                ArtistAlbumCard(
                                    album = album,
                                    onClick = { onSelectAlbum(album) },
                                )
                            }
                        }
                        if (isLoadingMore) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "loading_more") {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistAlbumCard(
    album: ArtistAlbumInfo,
    onClick: () -> Unit,
) {
    val cover = rememberCoverBitmap(album.coverUri, size = 300)
    val subtitle = remember(album) { buildArtistAlbumSubtitle(album) }
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (cover != null) {
                Image(
                    bitmap = cover,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.Album,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Column(
            modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = album.displayTitle,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun buildArtistAlbumSubtitle(album: ArtistAlbumInfo): String? {
    val yearLabel = album.year?.takeIf { it > 0 }?.toString()
    val typeLabel = when (album.type?.lowercase()?.trim()) {
        "single" -> "Сингл"
        "ep" -> "EP"
        "compilation" -> "Сборник"
        else -> null
    }
    val tracksLabel = album.trackCount.takeIf { it > 0 }?.let { "$it ${formatTrackPlural(it)}" }
    return listOfNotNull(yearLabel, typeLabel, tracksLabel)
        .joinToString(" · ")
        .takeIf { it.isNotBlank() }
}

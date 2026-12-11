@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.audiz.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.audiz.SearchViewModel
import io.github.audiz.TracksListOrigin
import io.github.audiz.isPlatformPickerSupported
import io.github.audiz.launchDirectoryPicker
import io.github.audiz.models.ChartCollection
import io.github.audiz.models.LastPlaybackType
import io.github.audiz.models.LocalSourceType
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PersonalPlaylistInfo
import io.github.audiz.models.PersonalPlaylistItemData
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.sync.YamSyncConnectionState
import io.github.audiz.ui.playlists.formatTrackPlural

@Composable
internal fun HomeHeroCoverBackdrop(
    coverBitmap: ImageBitmap?,
    heightDp: Dp,
    unscrolledHeightDp: Dp,
    modifier: Modifier = Modifier,
) {
    if (coverBitmap == null || heightDp <= 1.dp) return
    val colors = MaterialTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val imageHeight = maxOf(unscrolledHeightDp, heightDp)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(heightDp)
            .clipToBounds()
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color.Black,
                        0.56f to Color.Black.copy(alpha = 0.94f),
                        0.82f to Color.Black.copy(alpha = 0.45f),
                        1.0f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            }
    ) {
        Crossfade(
            targetState = coverBitmap,
            animationSpec = tween(durationMillis = 420),
            modifier = Modifier
                .fillMaxWidth()
                .requiredHeight(imageHeight)
                .align(Alignment.TopCenter),
            label = "HomeHeroCoverCrossfade",
        ) { bitmap ->
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        if (isDark) {
                            listOf(
                                Color.Black.copy(alpha = 0.34f),
                                Color.Black.copy(alpha = 0.44f),
                                Color.Black.copy(alpha = 0.64f),
                            )
                        } else {
                            listOf(
                                colors.background.copy(alpha = 0.52f),
                                colors.background.copy(alpha = 0.64f),
                                colors.background.copy(alpha = 0.80f),
                            )
                        }
                    )
                )
        )
    }
}

@Composable
internal fun HomeHub(
    viewModel: SearchViewModel,
    scrollState: ScrollState,
    onOpenMediaLibrary: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenCollections: () -> Unit,
    hasHeroCover: Boolean = false,
    onQuickAccessTopInRoot: (Float) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(scrollState)
                .padding(bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            HomeWaveSection(viewModel, hasHeroCover = hasHeroCover)
            QuickAccessSection(
                viewModel = viewModel,
                onOpenMediaLibrary = onOpenMediaLibrary,
                onOpenDevices = onOpenDevices,
                modifier = Modifier.onGloballyPositioned { coords ->
                    onQuickAccessTopInRoot(coords.positionInRoot().y)
                },
            )

            val lastSession = viewModel.playbackSessionManager.currentSession
            if (lastSession != null && lastSession.type != LastPlaybackType.WAVE && !viewModel.playerIsPlaying) {
                HomeListSurface {
                    HomeNavigationRow(
                        title = "Продолжить: ${lastSession.title ?: "Последний плейлист"}",
                        subtitle = lastSession.lastTrackTitle?.takeIf { it.isNotBlank() },
                        icon = Icons.Filled.History,
                        onClick = { viewModel.resumeLastSession(lastSession) },
                    )
                }
            }

            HomeListSurface {
                HomeNavigationRow(
                    "Подборки и чарты",
                    Icons.Filled.Layers,
                    iconTint = homeIconTint(Color(0xFFC3AEDB)),
                    onClick = onOpenCollections,
                )
            }

            if (viewModel.localPlaylists.isNotEmpty() || viewModel.customMediaSources.isNotEmpty() || isPlatformPickerSupported) {
                LocalLibrarySection(viewModel)
            }
        }
    }
}

@Composable
private fun HomeWaveSection(
    viewModel: SearchViewModel,
    hasHeroCover: Boolean,
) {
    var showThemes by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val accent = lerp(colors.primary, colors.onSurfaceVariant, 0.24f)
    val isCurrentTrackFromWave = viewModel.isWaveMode && !viewModel.playbackManager.isPlayingUpNextTrack &&
        viewModel.currentWaveTrack?.let { PlaybackQueueManager.isSameTrack(it, viewModel.playerTrackId) } == true
    val isWavePlaying = isCurrentTrackFromWave && viewModel.playerIsPlaying && !viewModel.playerIsPaused
    val isWavePaused = isCurrentTrackFromWave && viewModel.playerIsPaused
    val personalWaveTitle = "Персональная"
    val hasThematicWave = viewModel.currentWaveSeeds.isNotEmpty()
    val activeWaveDisplay = if (hasThematicWave) viewModel.currentWaveDisplay else null
    val themeTitle = activeWaveDisplay?.compactTitle?.takeIf { it.isNotBlank() }
        ?: viewModel.currentWaveTitle?.takeIf { hasThematicWave && it.isNotBlank() }
        ?: personalWaveTitle
    val activeTags = activeWaveDisplay?.tags.orEmpty()
    val eyebrowText = when {
        viewModel.isWaveLoading -> "МОЯ ВОЛНА · ЗАГРУЗКА…"
        isWavePaused -> "МОЯ ВОЛНА · НА ПАУЗЕ"
        else -> "МОЯ ВОЛНА"
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val isWide = maxWidth >= 520.dp
        val topBreath = when {
            !hasHeroCover -> 4.dp
            isWide -> 44.dp
            else -> 32.dp
        }
        val bottomBreath = if (hasHeroCover) 10.dp else 4.dp

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = topBreath, bottom = bottomBreath),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(role = Role.Button) { showThemes = true }
                    .pointerHoverIcon(PointerIcon.Hand)
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Waves,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = eyebrowText,
                        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.8.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface.copy(alpha = if (hasHeroCover) 0.80f else 0.72f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (activeTags.size > 1) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        activeTags.forEach { tag ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (hasHeroCover) {
                                    colors.surfaceContainerLow.copy(alpha = if (isDark) 0.56f else 0.76f)
                                } else {
                                    lerp(colors.surfaceContainerLow, accent, 0.14f)
                                },
                                border = BorderStroke(1.dp, accent.copy(alpha = if (hasHeroCover) 0.45f else 0.35f))
                            ) {
                                Text(
                                    text = tag,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = accent,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        Icon(
                            imageVector = Icons.Filled.ChevronRight,
                            contentDescription = "Настроить волну",
                            tint = colors.onSurface.copy(alpha = 0.72f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = themeTitle,
                            modifier = Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            imageVector = Icons.Filled.ChevronRight,
                            contentDescription = "Настроить волну",
                            tint = colors.onSurface.copy(alpha = 0.72f),
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }

            Surface(
                onClick = { viewModel.togglePlayPauseWave() },
                modifier = Modifier
                    .size(48.dp)
                    .pointerHoverIcon(PointerIcon.Hand),
                shape = CircleShape,
                color = if (hasHeroCover) {
                    colors.surfaceContainerLow.copy(alpha = if (isDark) 0.54f else 0.76f)
                } else {
                    wallpaperPanelColor(colors.surfaceContainerLow)
                },
                border = BorderStroke(
                    width = 1.dp,
                    color = when {
                        isWavePlaying -> accent.copy(alpha = 0.55f)
                        hasHeroCover -> colors.onSurface.copy(alpha = 0.22f)
                        else -> colors.outlineVariant.copy(alpha = 0.5f)
                    }
                ),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    when {
                        viewModel.isWaveLoading -> CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = accent,
                        )
                        isWavePlaying -> Icon(
                            imageVector = Icons.Filled.GraphicEq,
                            contentDescription = "Пауза Моей волны",
                            tint = accent,
                            modifier = Modifier.size(24.dp),
                        )
                        else -> Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = "Включить Мою волну",
                            tint = accent,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }

    if (showThemes) WaveThemesDialog(viewModel, onDismiss = { showThemes = false })
}

@Composable
private fun QuickAccessSection(
    viewModel: SearchViewModel,
    onOpenMediaLibrary: () -> Unit,
    onOpenDevices: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val deviceStateColor = when (viewModel.yamSyncManager.connectionState) {
        is YamSyncConnectionState.Connected, is YamSyncConnectionState.Syncing -> colors.primary
        is YamSyncConnectionState.Hosting, is YamSyncConnectionState.Connecting -> colors.tertiary
        is YamSyncConnectionState.Disconnected -> colors.onSurfaceVariant.copy(alpha = 0.4f)
    }
    Column(modifier = modifier) {
        HomeSectionHeading("Быстрый доступ")
        HomeListSurface {
            HomeNavigationRow(
                "Скачанное", Icons.Filled.Download, iconTint = homeIconTint(Color(0xFF8AC8AB)),
                onClick = { viewModel.loadDownloadedTracksPlaylist() },
            )
            HomeListDivider()
            HomeNavigationRow(
                "Любимые", Icons.Filled.Favorite, iconTint = homeIconTint(Color(0xFFE0A4B9)),
                onClick = { viewModel.loadLikesPlaylist() },
            )
            HomeListDivider()
            HomeNavigationRow(
                "Медиатека", Icons.Filled.LibraryMusic, iconTint = homeIconTint(Color(0xFFAEB5E1)),
                onClick = onOpenMediaLibrary,
            )
            HomeListDivider()
            HomeNavigationRow(
                "История", Icons.Filled.History, iconTint = homeIconTint(Color(0xFFD3B88C)),
                onClick = { viewModel.loadHistory() },
            )
            HomeListDivider()
            HomeNavigationRow(
                "Устройства", Icons.Filled.Devices, iconTint = homeIconTint(Color(0xFF8CC5CA)),
                statusColor = deviceStateColor, onClick = onOpenDevices,
            )
        }
    }
}

@Composable
private fun homeIconTint(color: Color): Color {
    val colors = MaterialTheme.colorScheme
    val neutralWeight = if (colors.surface.luminance() < 0.5f) 0.22f else 0.68f
    return lerp(color, colors.onSurfaceVariant, neutralWeight)
}

@Composable
private fun LocalLibrarySection(viewModel: SearchViewModel) {
    val colors = MaterialTheme.colorScheme
    val folderTint = lerp(colors.onSurfaceVariant, colors.primary, 0.42f)
    val folderBackground = lerp(colors.surfaceContainerLow, colors.primary, 0.065f)
    Column {
        HomeSectionHeading("Папки и плейлисты")
        HomeListSurface {
            viewModel.customMediaSources.forEachIndexed { index, source ->
                key(source.type, source.id) {
                    if (index > 0) HomeListDivider()
                    val isFolder = source.type == LocalSourceType.FOLDER
                    HomeNavigationRow(
                        title = source.name,
                        icon = when (source.type) {
                            LocalSourceType.FOLDER -> Icons.Filled.Folder
                            LocalSourceType.PLAYLIST_FILE -> Icons.AutoMirrored.Filled.QueueMusic
                            LocalSourceType.SINGLE_FILE -> Icons.Filled.MusicNote
                        },
                        count = source.trackCount.takeIf { source.type == LocalSourceType.PLAYLIST_FILE },
                        iconTint = if (isFolder) folderTint else colors.onSurfaceVariant,
                        background = if (isFolder) folderBackground else Color.Transparent,
                        onClick = {
                            if (isFolder) {
                                viewModel.openFolderPlaylist(
                                    source.path, source.name, source, isRecursive = true, origin = TracksListOrigin.HOME,
                                )
                            } else {
                                viewModel.openCustomSource(source)
                            }
                        },
                    )
                }
            }
            viewModel.localPlaylists.forEachIndexed { index, playlist ->
                key(playlist.id) {
                    if (index > 0 || viewModel.customMediaSources.isNotEmpty()) HomeListDivider()
                    HomeNavigationRow(
                        title = playlist.title,
                        icon = Icons.AutoMirrored.Filled.QueueMusic,
                        count = playlist.trackCount,
                        onClick = { viewModel.openLocalPlaylist(playlist) },
                    )
                }
            }
            if (isPlatformPickerSupported) {
                if (viewModel.customMediaSources.isNotEmpty() || viewModel.localPlaylists.isNotEmpty()) HomeListDivider()
                HomeNavigationRow(
                    title = "Добавить папку",
                    icon = Icons.Filled.Add,
                    onClick = {
                        launchDirectoryPicker { path ->
                            if (!path.isNullOrBlank()) viewModel.addCustomSource(path)
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun HomeSectionHeading(title: String) {
    Text(
        title,
        modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun HomeListSurface(content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = wallpaperPanelColor(colors.surfaceContainerLow),
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Column(content = content)
    }
}

@Composable
private fun HomeListDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 39.dp, end = 10.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.36f),
    )
}

@Composable
private fun HomeNavigationRow(
    title: String,
    icon: ImageVector,
    subtitle: String? = null,
    count: Int? = null,
    statusColor: Color? = null,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    background: Color = Color.Transparent,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().background(background)
            .clickable(role = Role.Button, onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand)
            .heightIn(min = 39.dp)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(19.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        count?.let { Text(it.toString(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        statusColor?.let { Box(Modifier.size(6.dp).background(it, CircleShape)) }
        Icon(Icons.Filled.ChevronRight, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
    }
}

private const val SHOWCASE_COMPACT_WIDTH_DP = 540

@Composable
internal fun CollectionsShowcaseScreen(
    personalPlaylists: List<PersonalPlaylistItemData>,
    charts: List<ChartCollection>,
    editorialPlaylists: List<PlaylistInfo>,
    newReleases: List<NewReleaseAlbum>,
    isLoading: Boolean,
    gridState: LazyGridState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onSelectPersonal: (PersonalPlaylistInfo, String) -> Unit,
    onSelectChart: (ChartCollection) -> Unit,
    onSelectPlaylist: (PlaylistInfo) -> Unit,
    onSelectRelease: (NewReleaseAlbum) -> Unit,
    modifier: Modifier = Modifier,
) {
    val personalItems = remember(personalPlaylists) {
        personalPlaylists.mapNotNull { item ->
            item.playlist?.takeIf { it.canOpen }?.let { Triple(it, item.displayTitle, item.description) }
        }.distinctBy { it.first.stableKey }
    }
    var showAllEditorialPlaylists by remember { mutableStateOf(false) }
    var showAllNewReleases by remember { mutableStateOf(false) }

    val hasAnyContent = charts.isNotEmpty() || personalItems.isNotEmpty() ||
        editorialPlaylists.isNotEmpty() || newReleases.isNotEmpty()

    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val compact = maxWidth < SHOWCASE_COMPACT_WIDTH_DP.dp
        val columns = if (compact) GridCells.Fixed(2) else GridCells.Adaptive(156.dp)
        val initialLimit = if (compact) 4 else 8
        val visibleEditorialPlaylists = if (showAllEditorialPlaylists) editorialPlaylists else editorialPlaylists.take(initialLimit)
        val visibleNewReleases = if (showAllNewReleases) newReleases else newReleases.take(initialLimit)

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
                Text(
                    text = "Подборки и чарты",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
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

            if (!hasAnyContent) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    if (isLoading) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("Подборки и чарты пока недоступны", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(
                                onClick = onRefresh,
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                            ) {
                                Text("Обновить")
                            }
                        }
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = columns,
                    state = gridState,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (charts.isNotEmpty()) {
                        item(key = "header_charts", span = { GridItemSpan(maxLineSpan) }) {
                            ShowcaseSectionHeader(
                                title = "Чарты и топы",
                                icon = Icons.AutoMirrored.Filled.TrendingUp,
                                iconTint = homeIconTint(Color(0xFFE0A4B9))
                            )
                        }
                        items(
                            items = charts,
                            key = { "chart_${it.chartId}" },
                            span = {
                                val spanCount = if (compact || maxLineSpan % 2 != 0) maxLineSpan else maxLineSpan / 2
                                GridItemSpan(spanCount)
                            }
                        ) { chart ->
                            ChartShowcaseCard(chart = chart, onClick = { onSelectChart(chart) })
                        }
                    }

                    if (personalItems.isNotEmpty()) {
                        item(key = "header_personal", span = { GridItemSpan(maxLineSpan) }) {
                            ShowcaseSectionHeader(
                                title = "Для вас",
                                icon = Icons.Filled.Layers,
                                iconTint = homeIconTint(Color(0xFFC3AEDB))
                            )
                        }
                        items(personalItems, key = { "personal_${it.first.stableKey}" }) { (playlist, title, description) ->
                            ShowcaseSquareCard(
                                title = title,
                                subtitle = description?.takeIf { it.isNotBlank() },
                                coverUri = playlist.cover?.uri,
                                fallbackIcon = Icons.Filled.Layers,
                                onClick = { onSelectPersonal(playlist, title) }
                            )
                        }
                    }

                    if (editorialPlaylists.isNotEmpty()) {
                        item(key = "header_new_playlists", span = { GridItemSpan(maxLineSpan) }) {
                            ShowcaseSectionHeader(
                                title = "Новые плейлисты",
                                icon = Icons.AutoMirrored.Filled.QueueMusic,
                                iconTint = homeIconTint(Color(0xFF8CC5CA)),
                                toggleLabel = if (editorialPlaylists.size > initialLimit) {
                                    if (showAllEditorialPlaylists) "Свернуть" else "Все (${editorialPlaylists.size})"
                                } else null,
                                onToggle = { showAllEditorialPlaylists = !showAllEditorialPlaylists }
                            )
                        }
                        items(
                            items = visibleEditorialPlaylists,
                            key = { pl -> "editorial_pl_${pl.playlistUuid?.takeIf(String::isNotBlank) ?: "${pl.uid}:${pl.kind ?: 0L}"}" }
                        ) { playlist ->
                            val subtitle = playlist.description?.takeIf { it.isNotBlank() }
                                ?: playlist.trackCount.takeIf { it > 0 }?.let { "$it ${formatTrackPlural(it)}" }
                            ShowcaseSquareCard(
                                title = playlist.title,
                                subtitle = subtitle,
                                coverUri = playlist.coverUri,
                                fallbackIcon = Icons.AutoMirrored.Filled.QueueMusic,
                                onClick = { onSelectPlaylist(playlist) }
                            )
                        }
                    }

                    if (newReleases.isNotEmpty()) {
                        item(key = "header_new_releases", span = { GridItemSpan(maxLineSpan) }) {
                            ShowcaseSectionHeader(
                                title = "Новые релизы",
                                icon = Icons.Filled.Album,
                                iconTint = homeIconTint(Color(0xFF8AC8AB)),
                                toggleLabel = if (newReleases.size > initialLimit) {
                                    if (showAllNewReleases) "Свернуть" else "Все (${newReleases.size})"
                                } else null,
                                onToggle = { showAllNewReleases = !showAllNewReleases }
                            )
                        }
                        items(visibleNewReleases, key = { "release_${it.id}" }) { release ->
                            ShowcaseSquareCard(
                                title = release.title,
                                subtitle = buildReleaseSubtitle(release),
                                coverUri = release.coverUri,
                                fallbackIcon = Icons.Filled.Album,
                                onClick = { onSelectRelease(release) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShowcaseSectionHeader(
    title: String,
    icon: ImageVector,
    iconTint: Color,
    toggleLabel: String? = null,
    onToggle: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(18.dp))
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (toggleLabel != null && onToggle != null) {
            Text(
                text = toggleLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClick = onToggle)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun ChartShowcaseCard(chart: ChartCollection, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val cover = rememberCoverBitmap(chart.coverUri, size = 200)
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().pointerHoverIcon(PointerIcon.Hand),
        shape = RoundedCornerShape(14.dp),
        color = wallpaperPanelColor(colors.surfaceContainerLow),
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier.size(68.dp).clip(RoundedCornerShape(10.dp))
                    .background(colors.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                if (cover != null) {
                    Image(cover, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else {
                    Icon(
                        Icons.AutoMirrored.Filled.TrendingUp,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = chart.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val previewTracks = chart.tracks.take(3)
                if (previewTracks.isNotEmpty()) {
                    previewTracks.forEachIndexed { idx, entry ->
                        val rank = entry.chart?.position ?: (idx + 1)
                        val artist = entry.track.artists.joinToString(", ") { it.name }.takeIf { it.isNotBlank() }
                        val line = if (artist != null) "$rank. $artist — ${entry.track.title}" else "$rank. ${entry.track.title}"
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    val fallbackText = chart.description?.takeIf { it.isNotBlank() }
                        ?: chart.trackCount.takeIf { it > 0 }?.let { "$it ${formatTrackPlural(it)}" }
                    if (fallbackText != null) {
                        Text(
                            text = fallbackText,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun ShowcaseSquareCard(
    title: String,
    subtitle: String?,
    coverUri: String?,
    fallbackIcon: ImageVector,
    onClick: () -> Unit
) {
    // Playlist and album cover URLs accept named dimensions such as 200x200.
    val cover = rememberCoverBitmap(coverUri, size = 200)
    Column(
        Modifier.clip(RoundedCornerShape(14.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (cover != null) {
                Image(cover, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Icon(
                    fallbackIcon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
        Column(
            modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun buildReleaseSubtitle(release: NewReleaseAlbum): String? {
    val artistText = release.artists.joinToString(", ").takeIf { it.isNotBlank() }
    val typeLabel = when (release.type?.lowercase()) {
        "single" -> "Сингл"
        else -> null
    }
    val yearLabel = release.year?.takeIf { it > 0 }?.toString()
    return listOfNotNull(typeLabel, artistText, yearLabel)
        .joinToString(" · ")
        .takeIf { it.isNotBlank() }
}

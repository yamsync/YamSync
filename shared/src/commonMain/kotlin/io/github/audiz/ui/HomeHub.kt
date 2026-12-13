@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.audiz.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.audiz.isPlatformPickerSupported
import io.github.audiz.launchDirectoryPicker
import kotlinx.coroutines.CancellationException
import io.github.audiz.models.ChartCollection
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.LastPlaybackType
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.LocalSourceType
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PersonalPlaylistInfo
import io.github.audiz.models.PersonalPlaylistItemData
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.sync.YamSyncConnectionState
import io.github.audiz.ui.playlists.formatTrackPlural
import io.github.audiz.wave.WaveDisplayInfo

@Composable
internal fun HomeHeroCoverBackdrop(
    coverBitmap: ImageBitmap?,
    heightDp: Dp,
    unscrolledHeightDp: Dp,
    modifier: Modifier = Modifier,
) {
    val scrimAlpha by animateFloatAsState(
        targetValue = if (coverBitmap != null) 1f else 0f,
        animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
        label = "HomeHeroScrimAlpha",
    )
    if ((coverBitmap == null && scrimAlpha <= 0.001f) || heightDp <= 1.dp) return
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
                        0.38f to Color.Black.copy(alpha = 0.98f),
                        0.56f to Color.Black.copy(alpha = 0.84f),
                        0.72f to Color.Black.copy(alpha = 0.56f),
                        0.86f to Color.Black.copy(alpha = 0.24f),
                        0.95f to Color.Black.copy(alpha = 0.06f),
                        1.0f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            }
    ) {
        Crossfade(
            targetState = coverBitmap,
            animationSpec = tween(durationMillis = 520, easing = FastOutSlowInEasing),
            modifier = Modifier
                .fillMaxWidth()
                .requiredHeight(imageHeight)
                .align(Alignment.TopCenter),
            label = "HomeHeroCoverCrossfade",
        ) { bitmap ->
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.Center,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        if (scrimAlpha > 0.001f) {
            val scrimBrush = remember(isDark, colors.background) {
                if (isDark) {
                    Brush.verticalGradient(
                        0.0f to Color.Black.copy(alpha = 0.18f),
                        0.38f to Color.Black.copy(alpha = 0.28f),
                        0.72f to Color.Black.copy(alpha = 0.42f),
                        1.0f to Color.Black.copy(alpha = 0.56f),
                    )
                } else {
                    Brush.verticalGradient(
                        0.0f to colors.background.copy(alpha = 0.08f),
                        0.40f to colors.background.copy(alpha = 0.20f),
                        0.72f to colors.background.copy(alpha = 0.40f),
                        1.0f to colors.background.copy(alpha = 0.62f),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = scrimAlpha }
                    .background(scrimBrush)
            )
        }
    }
}

internal val LocalHomeRowCoversEnabled = compositionLocalOf { true }
internal val LocalHeroTextShadow = compositionLocalOf<Shadow?> { null }

internal data class HomeHubUiState(
    val homeLayout: HomeLayout,
    val homeFreshSourceKey: String?,
    val homeFreshSources: List<HomeFreshSource>,
    val editorialCharts: List<ChartCollection>,
    val editorialNewReleases: List<NewReleaseAlbum>,
    val lastSession: LastPlaybackSession?,
    val isHomeRowCoversEnabled: Boolean,
    val isHomeRowCoversPinned: Boolean,
    val pinnedHomeQuickCoverUri: String?,
    val pinnedHomeSecondaryCoverUri: String?,
    val latestHistoryCoverUri: String?,
    val musicStoragePath: String,
    val likedTracksCount: Int,
    val playerTrackId: String?,
    val playerIsPlaying: Boolean,
    val playerIsPaused: Boolean,
    val playerCoverUri: String?,
    val isCurrentTrackLiked: Boolean,
    val isWaveMode: Boolean,
    val isWaveLoading: Boolean,
    val isPlayingUpNextTrack: Boolean,
    val currentWaveTrack: FullTrackInfo?,
    val currentWaveSeeds: List<String>,
    val currentWaveDisplay: WaveDisplayInfo?,
    val currentWaveTitle: String?,
    val yamSyncConnectionState: YamSyncConnectionState,
    val customMediaSources: List<CustomMediaSource>,
    val localPlaylists: List<LocalPlaylist>,
)

internal data class HomeHubActions(
    val onFetchPlaylistTracksForHome: suspend (uuid: String?, uid: Long, kind: Long, limit: Int) -> List<FullTrackInfo>,
    val onResolveCurrentLikesCoverUri: suspend () -> String?,
    val onResolveCachedHistoryCoverUri: suspend () -> String?,
    val onResumeLastSession: (LastPlaybackSession) -> Unit,
    val onLoadChart: (ChartCollection) -> Unit,
    val onLoadPlaylist: (PlaylistInfo) -> Unit,
    val onLoadAlbumTracks: (albumId: Long, title: String) -> Unit,
    val onTogglePlayPause: () -> Unit,
    val onPlayHomeFreshTrack: (FullTrackInfo, HomeFreshSource) -> Unit,
    val onAddToUpNext: (FullTrackInfo) -> Unit,
    val onLoadDownloadedTracksPlaylist: () -> Unit,
    val onLoadLikesPlaylist: () -> Unit,
    val onLoadHistory: () -> Unit,
    val onOpenFolderPlaylist: (path: String, name: String, source: CustomMediaSource) -> Unit,
    val onOpenCustomSource: (CustomMediaSource) -> Unit,
    val onOpenLocalPlaylist: (LocalPlaylist) -> Unit,
    val onAddCustomSource: (path: String) -> Unit,
)

@Composable
internal fun HomeHub(
    state: HomeHubUiState,
    actions: HomeHubActions,
    scrollState: ScrollState,
    onOpenMediaLibrary: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenCollections: () -> Unit,
    onOpenWaveThemes: () -> Unit,
    onAddToPlaylist: ((FullTrackInfo) -> Unit)? = null,
    hasHeroCover: Boolean = false,
    onQuickAccessTopInRoot: (Float?) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val layout = state.homeLayout
    val freshTracks = rememberHomeFreshTracks(
        state = state,
        fetchPlaylistTracks = actions.onFetchPlaylistTracksForHome,
        enabled = layout.isVisible(HomeSection.FRESH_TRACKS),
    )
    val lastSession = state.lastSession
    val hasContinue = lastSession != null && lastSession.type != LastPlaybackType.WAVE && !state.playerIsPlaying
    val hasNewReleases = state.editorialNewReleases.any { !it.coverUri.isNullOrBlank() }
    val hasLocalLibrary = state.localPlaylists.isNotEmpty() || state.customMediaSources.isNotEmpty() ||
        isPlatformPickerSupported

    val sections = layout.visibleSections.filter {
        when (it) {
            HomeSection.NEW_RELEASES -> hasNewReleases
            HomeSection.FRESH_TRACKS -> freshTracks != null
            HomeSection.CONTINUE -> hasContinue
            HomeSection.LOCAL_LIBRARY -> hasLocalLibrary
            else -> true
        }
    }
    // Фон главной тянется от верха экрана до второго по счёту блока, какой бы блок ни был первым.
    val sectionAfterWave = sections.getOrNull(1)
    LaunchedEffect(sectionAfterWave) {
        if (sectionAfterWave == null) onQuickAccessTopInRoot(null)
    }

    val density = LocalDensity.current
    val colors = MaterialTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val heroTextShadow = remember(hasHeroCover, isDark, colors.background, density) {
        if (!hasHeroCover) {
            null
        } else {
            val shadowColor = if (isDark) {
                Color.Black.copy(alpha = 0.55f)
            } else {
                colors.background.copy(alpha = 0.60f)
            }
            with(density) {
                Shadow(
                    color = shadowColor,
                    offset = Offset(0f, 0.75.dp.toPx()),
                    blurRadius = 3.dp.toPx(),
                )
            }
        }
    }

    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        CompositionLocalProvider(LocalHomeRowCoversEnabled provides state.isHomeRowCoversEnabled) {
            Column(
                modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(scrollState)
                    .padding(bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                sections.forEachIndexed { index, section ->
                    key(section) {
                        val positionModifier = if (section == sectionAfterWave) {
                            Modifier.onGloballyPositioned { coords ->
                                onQuickAccessTopInRoot(coords.positionInRoot().y)
                            }
                        } else {
                            Modifier
                        }
                        CompositionLocalProvider(
                            LocalHeroTextShadow provides if (index <= 1) heroTextShadow else null
                        ) {
                            when (section) {
                                HomeSection.WAVE -> HomeWaveSection(
                                    state = state,
                                    hasHeroCover = hasHeroCover,
                                    onOpenThemes = onOpenWaveThemes,
                                    modifier = positionModifier,
                                )
                                HomeSection.NEW_RELEASES -> HomeNewReleasesShelf(
                                    editorialNewReleases = state.editorialNewReleases,
                                    onOpenAlbum = actions.onLoadAlbumTracks,
                                    onOpenAll = onOpenCollections,
                                    modifier = positionModifier,
                                )
                                HomeSection.QUICK_ACCESS -> QuickAccessSection(
                                    state = state,
                                    onResolveLikesCoverUri = actions.onResolveCurrentLikesCoverUri,
                                    onLoadDownloaded = actions.onLoadDownloadedTracksPlaylist,
                                    onLoadLikes = actions.onLoadLikesPlaylist,
                                    onOpenCollections = onOpenCollections,
                                    modifier = positionModifier,
                                )
                                HomeSection.FRESH_TRACKS -> freshTracks?.let {
                                    HomeFreshTracksSection(
                                        state = state,
                                        actions = actions,
                                        fresh = it,
                                        onAddToPlaylist = onAddToPlaylist,
                                        modifier = positionModifier,
                                    )
                                }
                                HomeSection.LIBRARY -> Box(positionModifier) {
                                    SecondaryAccessSection(
                                        state = state,
                                        onResolveCachedHistoryCoverUri = actions.onResolveCachedHistoryCoverUri,
                                        onLoadHistory = actions.onLoadHistory,
                                        onOpenMediaLibrary = onOpenMediaLibrary,
                                        onOpenDevices = onOpenDevices,
                                    )
                                }
                                HomeSection.CONTINUE -> if (lastSession != null) {
                                    Box(positionModifier) {
                                        HomeListSurface {
                                            HomeNavigationRow(
                                                title = "Продолжить: ${lastSession.title ?: "Последний плейлист"}",
                                                subtitle = lastSession.lastTrackTitle?.takeIf { it.isNotBlank() },
                                                icon = Icons.Filled.History,
                                                onClick = { actions.onResumeLastSession(lastSession) },
                                            )
                                        }
                                    }
                                }
                                HomeSection.LOCAL_LIBRARY -> Box(positionModifier) {
                                    LocalLibrarySection(
                                        customMediaSources = state.customMediaSources,
                                        localPlaylists = state.localPlaylists,
                                        onOpenFolderPlaylist = actions.onOpenFolderPlaylist,
                                        onOpenCustomSource = actions.onOpenCustomSource,
                                        onOpenLocalPlaylist = actions.onOpenLocalPlaylist,
                                        onAddCustomSource = actions.onAddCustomSource,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private class HomeFreshTracks(val source: HomeFreshSource, val tracks: List<FullTrackInfo>)

@Composable
private fun rememberHomeFreshTracks(
    state: HomeHubUiState,
    fetchPlaylistTracks: suspend (uuid: String?, uid: Long, kind: Long, limit: Int) -> List<FullTrackInfo>,
    enabled: Boolean,
): HomeFreshTracks? {
    val key = state.homeFreshSourceKey.takeIf { enabled }
    val source = key?.let { k -> state.homeFreshSources.firstOrNull { it.key == k } }
    val chart = source?.chartId?.let { id -> state.editorialCharts.firstOrNull { it.chartId == id } }
    val result by produceState<List<FullTrackInfo>?>(initialValue = null, source?.key, chart?.tracks?.size) {
        if (source == null) {
            value = null
            return@produceState
        }
        value = try {
            if (chart != null && chart.tracks.isNotEmpty()) {
                chart.tracks.take(3).map { it.track }
            } else {
                fetchPlaylistTracks(source.uuid, source.uid, source.kind, 3)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    val tracks = result
    return if (source != null && !tracks.isNullOrEmpty()) HomeFreshTracks(source, tracks) else null
}

@Composable
private fun HomeFreshTracksSection(
    state: HomeHubUiState,
    actions: HomeHubActions,
    fresh: HomeFreshTracks,
    onAddToPlaylist: ((FullTrackInfo) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val source = fresh.source
    fun open() {
        val chart = source.chartId?.let { id -> state.editorialCharts.firstOrNull { it.chartId == id } }
        if (chart != null) {
            actions.onLoadChart(chart)
        } else {
            actions.onLoadPlaylist(source.toPlaylistInfo())
        }
    }
    Column(modifier = modifier) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = ::open)
                .pointerHoverIcon(PointerIcon.Hand)
        ) {
            HomeSectionHeading("Свежие треки · ${source.title}")
        }
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val narrow = maxWidth < 360.dp
            Column(modifier = Modifier.fillMaxWidth()) {
                fresh.tracks.forEachIndexed { index, track ->
                    key(track.id) {
                        val artists = track.artists.joinToString(", ") { it.name }
                        val isActive = (state.playerIsPlaying || state.playerIsPaused) &&
                            PlaybackQueueManager.isSameTrack(track, state.playerTrackId)
                        PlaylistTrackRow(
                            track = track,
                            artists = artists,
                            loadThumbnail = true,
                            isFirst = index == 0,
                            isLast = index == fresh.tracks.lastIndex,
                            isActive = isActive,
                            isPlaying = isActive && state.playerIsPlaying && !state.playerIsPaused,
                            chartPosition = null,
                            narrow = narrow,
                            onActivate = {
                                if (isActive) actions.onTogglePlayPause()
                                else actions.onPlayHomeFreshTrack(track, source)
                            },
                            onAddToPlaylist = onAddToPlaylist?.let { add -> { add(track) } },
                            onQueue = { actions.onAddToUpNext(track) },
                            onRemove = null,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeWaveSection(
    state: HomeHubUiState,
    hasHeroCover: Boolean,
    onOpenThemes: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val accent = lerp(colors.primary, colors.onSurfaceVariant, 0.20f)
    val isCurrentTrackFromWave = state.isWaveMode && !state.isPlayingUpNextTrack &&
        state.currentWaveTrack?.let { PlaybackQueueManager.isSameTrack(it, state.playerTrackId) } == true
    val isWavePaused = isCurrentTrackFromWave && state.playerIsPaused
    val personalWaveTitle = "Персональная"
    val hasThematicWave = state.currentWaveSeeds.isNotEmpty()
    val activeWaveDisplay = if (hasThematicWave) state.currentWaveDisplay else null
    val themeTitle = activeWaveDisplay?.compactTitle?.takeIf { it.isNotBlank() }
        ?: state.currentWaveTitle?.takeIf { hasThematicWave && it.isNotBlank() }
        ?: personalWaveTitle
    val activeTags = activeWaveDisplay?.tags.orEmpty()
    val eyebrowText = when {
        state.isWaveLoading -> "МОЯ ВОЛНА · ЗАГРУЗКА…"
        isWavePaused -> "МОЯ ВОЛНА · НА ПАУЗЕ"
        else -> "МОЯ ВОЛНА"
    }

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val topBreath = if (hasHeroCover) 4.dp else 0.dp
        val bottomBreath = if (hasHeroCover) 2.dp else 0.dp

        val textShadow = LocalHeroTextShadow.current
        val interactionSource = remember { MutableInteractionSource() }
        // Отделяем слой клика с clip от Column, чтобы внешнее размытие теней букв не обрезалось по краям карточки.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = topBreath, bottom = bottomBreath)
        ) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clip(RoundedCornerShape(12.dp))
                    .indication(interactionSource, LocalIndication.current)
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        role = Role.Button,
                        onClick = onOpenThemes,
                    )
                    .pointerHoverIcon(PointerIcon.Hand)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    WaveEqualizerIcon(
                        color = accent,
                        shadow = textShadow,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = eyebrowText,
                        style = MaterialTheme.typography.labelSmall.copy(
                            letterSpacing = 0.9.sp,
                            fontSize = 11.sp,
                            shadow = textShadow,
                        ),
                        fontWeight = FontWeight.Bold,
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (activeTags.size > 1) {
                        val tagsScrollState = rememberScrollState()
                        val fadeRight = tagsScrollState.canScrollForward
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                                .drawWithContent {
                                    drawContent()
                                    if (fadeRight) {
                                        val fadeWidthPx = 28.dp.toPx().coerceAtMost(size.width * 0.35f)
                                        val startX = (size.width - fadeWidthPx).coerceAtLeast(0f)
                                        drawRect(
                                            brush = Brush.horizontalGradient(
                                                colors = listOf(Color.Black, Color.Transparent),
                                                startX = startX,
                                                endX = size.width,
                                            ),
                                            blendMode = BlendMode.DstIn,
                                        )
                                    }
                                }
                                .horizontalScroll(tagsScrollState),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            activeTags.forEach { tag ->
                                Surface(
                                    shape = RoundedCornerShape(7.dp),
                                    color = if (hasHeroCover) {
                                        colors.surfaceContainerLow.copy(alpha = if (isDark) 0.56f else 0.76f)
                                    } else {
                                        lerp(colors.surfaceContainerLow, accent, 0.14f)
                                    },
                                    border = BorderStroke(1.dp, accent.copy(alpha = if (hasHeroCover) 0.42f else 0.35f)),
                                ) {
                                    Text(
                                        text = tag,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            text = themeTitle,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 17.sp,
                                shadow = textShadow,
                            ),
                            fontWeight = FontWeight.Bold,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    ShadowedIcon(
                        imageVector = Icons.Filled.ChevronRight,
                        contentDescription = "Настроить волну",
                        tint = colors.onSurface.copy(alpha = 0.72f),
                        shadow = textShadow,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ShadowedIcon(
    imageVector: ImageVector,
    contentDescription: String?,
    tint: Color,
    shadow: Shadow?,
    modifier: Modifier = Modifier,
) {
    if (shadow == null) {
        Icon(imageVector = imageVector, contentDescription = contentDescription, tint = tint, modifier = modifier)
    } else {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = imageVector,
                contentDescription = null,
                tint = shadow.color.copy(alpha = shadow.color.alpha * 0.55f),
                modifier = modifier.offset(y = 0.75.dp),
            )
            Icon(imageVector = imageVector, contentDescription = contentDescription, tint = tint, modifier = modifier)
        }
    }
}

private fun DrawScope.drawEqualizerBars(color: Color, offsetY: Float = 0f) {
    val tops = floatArrayOf(0.52f, 0.28f, 0.02f, 0.24f, 0.52f)
    val bottoms = floatArrayOf(0.82f, 0.82f, 0.92f, 1.00f, 0.82f)
    val count = tops.size
    val barWidth = size.width * 0.1075f
    val gap = size.width * 0.0975f
    val totalWidth = barWidth * count + gap * (count - 1)
    val startX = (size.width - totalWidth) / 2f
    val radius = CornerRadius(barWidth / 2f, barWidth / 2f)

    for (i in 0 until count) {
        val top = size.height * tops[i]
        val bottom = size.height * bottoms[i]
        val barHeight = (bottom - top).coerceAtLeast(barWidth)
        val left = startX + i * (barWidth + gap)
        drawRoundRect(
            color = color,
            topLeft = Offset(left, top + offsetY),
            size = Size(barWidth, barHeight),
            cornerRadius = radius,
        )
    }
}

@Composable
private fun WaveEqualizerIcon(
    color: Color,
    shadow: Shadow? = null,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (shadow != null) {
            drawEqualizerBars(
                color = shadow.color.copy(alpha = shadow.color.alpha * 0.55f),
                offsetY = 0.75.dp.toPx(),
            )
        }
        drawEqualizerBars(color = color)
    }
}

@Composable
private fun HomeNewReleasesShelf(
    editorialNewReleases: List<NewReleaseAlbum>,
    onOpenAlbum: (albumId: Long, title: String) -> Unit,
    onOpenAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var shuffleSeed by remember { mutableIntStateOf(0) }

    val candidates = remember(editorialNewReleases.size) {
        val withCovers = editorialNewReleases.filter { !it.coverUri.isNullOrBlank() }
        val topPool = withCovers.take(15)
        if (topPool.size >= 3) topPool else withCovers
    }
    val visibleReleases = remember(candidates, shuffleSeed) {
        candidates.shuffled().take(3)
    }
    if (visibleReleases.isEmpty()) return

    val textShadow = LocalHeroTextShadow.current
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "Новые релизы",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall.copy(shadow = textShadow),
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (candidates.size > 3) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { shuffleSeed++ }
                        .pointerHoverIcon(PointerIcon.Hand),
                    contentAlignment = Alignment.Center,
                ) {
                    ShadowedIcon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Другие релизы",
                        tint = colors.onSurfaceVariant,
                        shadow = textShadow,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClick = onOpenAll)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Все",
                    style = MaterialTheme.typography.labelMedium.copy(shadow = textShadow),
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
                ShadowedIcon(
                    imageVector = Icons.Filled.ChevronRight,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    shadow = textShadow,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val isWide = maxWidth >= 460.dp
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                visibleReleases.forEach { release ->
                    key(release.id) {
                        HomeReleaseMiniCard(
                            release = release,
                            compactCoverHeight = isWide,
                            onClick = { onOpenAlbum(release.id, release.title) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeReleaseMiniCard(
    release: NewReleaseAlbum,
    compactCoverHeight: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val cover = rememberCoverBitmap(release.coverUri, size = 200)
    val artistLine = release.artists.joinToString(", ").takeIf { it.isNotBlank() }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Surface(
            modifier = if (compactCoverHeight) {
                Modifier.fillMaxWidth().height(112.dp)
            } else {
                Modifier.fillMaxWidth().aspectRatio(1f)
            },
            shape = RoundedCornerShape(11.dp),
            color = colors.surfaceContainerHigh,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.35f)),
        ) {
            Box(contentAlignment = Alignment.Center) {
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
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
        Column(
            modifier = Modifier.padding(horizontal = 2.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = release.title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (artistLine != null) {
                Text(
                    text = artistLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun QuickAccessSection(
    state: HomeHubUiState,
    onResolveLikesCoverUri: suspend () -> String?,
    onLoadDownloaded: () -> Unit,
    onLoadLikes: () -> Unit,
    onOpenCollections: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val storagePath = state.musicStoragePath
    val likedCount = state.likedTracksCount
    val isRowCoversPinned = state.isHomeRowCoversPinned
    val pinnedQuickCoverUri = state.pinnedHomeQuickCoverUri?.takeIf { it.isNotBlank() }

    val resolvedLikesCoverUri by produceState<String?>(
        initialValue = null,
        key1 = storagePath,
        key2 = likedCount,
        key3 = isRowCoversPinned,
    ) {
        if (isRowCoversPinned) {
            value = null
            return@produceState
        }
        value = onResolveLikesCoverUri()
    }
    val quickCoverUri = if (isRowCoversPinned) {
        pinnedQuickCoverUri
    } else {
        resolvedLikesCoverUri
            ?: state.playerCoverUri?.takeIf { it.isNotBlank() && state.isCurrentTrackLiked }
    }

    Column(modifier = modifier) {
        HomeSectionHeading("Быстрый доступ")
        HomeListSurface(coverUri = quickCoverUri) {
            HomeNavigationRow(
                title = "Скачанное",
                icon = Icons.Filled.Download,
                iconTint = homeIconTint(Color(0xFF8AC8AB)),
                onClick = onLoadDownloaded,
            )
            HomeListDivider()
            HomeNavigationRow(
                title = "Любимые",
                icon = Icons.Filled.Favorite,
                iconTint = homeIconTint(Color(0xFFE0A4B9)),
                onClick = onLoadLikes,
            )
            HomeListDivider()
            HomeNavigationRow(
                title = "Подборки и чарты",
                icon = Icons.Filled.Layers,
                iconTint = homeIconTint(Color(0xFFC3AEDB)),
                onClick = onOpenCollections,
            )
        }
    }
}

@Composable
private fun SecondaryAccessSection(
    state: HomeHubUiState,
    onResolveCachedHistoryCoverUri: suspend () -> String?,
    onLoadHistory: () -> Unit,
    onOpenMediaLibrary: () -> Unit,
    onOpenDevices: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val storagePath = state.musicStoragePath
    val deviceStateColor = when (state.yamSyncConnectionState) {
        is YamSyncConnectionState.Connected, is YamSyncConnectionState.Syncing -> colors.primary
        is YamSyncConnectionState.Hosting, is YamSyncConnectionState.Connecting -> colors.tertiary
        is YamSyncConnectionState.Disconnected -> colors.onSurfaceVariant.copy(alpha = 0.4f)
    }

    val isRowCoversPinned = state.isHomeRowCoversPinned
    val cachedHistoryCoverUri by produceState<String?>(
        initialValue = null,
        key1 = storagePath,
        key2 = isRowCoversPinned,
    ) {
        if (isRowCoversPinned || storagePath.isBlank()) {
            value = null
            return@produceState
        }
        value = onResolveCachedHistoryCoverUri()
    }
    val historyCoverUri = if (isRowCoversPinned) {
        state.pinnedHomeSecondaryCoverUri?.takeIf { it.isNotBlank() }
    } else {
        state.latestHistoryCoverUri?.takeIf(String::isNotBlank) ?: cachedHistoryCoverUri
    }

    HomeListSurface(coverUri = historyCoverUri) {
        HomeNavigationRow(
            "Медиатека", Icons.Filled.LibraryMusic, iconTint = homeIconTint(Color(0xFFAEB5E1)),
            onClick = onOpenMediaLibrary,
        )
        HomeListDivider()
        HomeNavigationRow(
            "История", Icons.Filled.History, iconTint = homeIconTint(Color(0xFFD3B88C)),
            onClick = onLoadHistory,
        )
        HomeListDivider()
        HomeNavigationRow(
            "Устройства", Icons.Filled.Devices, iconTint = homeIconTint(Color(0xFF8CC5CA)),
            statusColor = deviceStateColor, onClick = onOpenDevices,
        )
    }
}

@Composable
private fun homeIconTint(color: Color): Color {
    val colors = MaterialTheme.colorScheme
    val neutralWeight = if (colors.surface.luminance() < 0.5f) 0.22f else 0.34f
    return lerp(color, colors.onSurfaceVariant, neutralWeight)
}

@Composable
private fun LocalLibrarySection(
    customMediaSources: List<CustomMediaSource>,
    localPlaylists: List<LocalPlaylist>,
    onOpenFolderPlaylist: (path: String, name: String, source: CustomMediaSource) -> Unit,
    onOpenCustomSource: (CustomMediaSource) -> Unit,
    onOpenLocalPlaylist: (LocalPlaylist) -> Unit,
    onAddCustomSource: (path: String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val folderTint = lerp(colors.onSurfaceVariant, colors.primary, 0.42f)
    val folderBackground = lerp(colors.surfaceContainerLow, colors.primary, 0.065f)
    Column {
        HomeSectionHeading("Папки и плейлисты")
        HomeListSurface {
            customMediaSources.forEachIndexed { index, source ->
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
                                onOpenFolderPlaylist(source.path, source.name, source)
                            } else {
                                onOpenCustomSource(source)
                            }
                        },
                    )
                }
            }
            localPlaylists.forEachIndexed { index, playlist ->
                key(playlist.id) {
                    if (index > 0 || customMediaSources.isNotEmpty()) HomeListDivider()
                    HomeNavigationRow(
                        title = playlist.title,
                        icon = Icons.AutoMirrored.Filled.QueueMusic,
                        count = playlist.trackCount,
                        onClick = { onOpenLocalPlaylist(playlist) },
                    )
                }
            }
            if (isPlatformPickerSupported) {
                if (customMediaSources.isNotEmpty() || localPlaylists.isNotEmpty()) HomeListDivider()
                HomeNavigationRow(
                    title = "Добавить папку",
                    icon = Icons.Filled.Add,
                    onClick = {
                        launchDirectoryPicker { path ->
                            if (!path.isNullOrBlank()) onAddCustomSource(path)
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
        style = MaterialTheme.typography.titleSmall.copy(shadow = LocalHeroTextShadow.current),
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun HomeListSurface(
    coverUri: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val coverBitmap = if (LocalHomeRowCoversEnabled.current && !coverUri.isNullOrBlank()) rememberCoverBitmap(coverUri, size = 400) else null
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = wallpaperPanelColor(colors.surfaceContainerLow),
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Box(modifier = Modifier.fillMaxWidth().clipToBounds()) {
            if (coverBitmap != null) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    0.0f to Color.Transparent,
                                    (if (isDark) 0.34f else 0.40f) to Color.Transparent,
                                    0.66f to Color.Black.copy(alpha = if (isDark) 0.66f else 0.70f),
                                    1.0f to Color.Black.copy(alpha = if (isDark) 0.94f else 0.96f),
                                ),
                                blendMode = BlendMode.DstIn,
                            )
                        }
                ) {
                    Image(
                        bitmap = coverBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        alignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth(0.68f)
                            .fillMaxHeight()
                            .align(Alignment.CenterEnd),
                    )
                }
            }
            Column(content = content)
        }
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
    coverUri: String? = null,
    onClick: () -> Unit,
) {
    val coverBitmap = if (LocalHomeRowCoversEnabled.current && !coverUri.isNullOrBlank()) rememberCoverBitmap(coverUri, size = 200) else null
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(background)
            .clipToBounds()
            .clickable(role = Role.Button, onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand),
    ) {
        if (coverBitmap != null) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        drawRect(
                            brush = Brush.horizontalGradient(
                                0.0f to Color.Transparent,
                                (if (isDark) 0.34f else 0.40f) to Color.Transparent,
                                0.66f to Color.Black.copy(alpha = if (isDark) 0.66f else 0.70f),
                                1.0f to Color.Black.copy(alpha = if (isDark) 0.94f else 0.96f),
                            ),
                            blendMode = BlendMode.DstIn,
                        )
                    }
            ) {
                Image(
                    bitmap = coverBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth(0.68f)
                        .fillMaxHeight()
                        .align(Alignment.CenterEnd),
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = if (coverBitmap != null) 42.dp else 39.dp)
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
                tint = if (coverBitmap != null) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f) else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp))
        }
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

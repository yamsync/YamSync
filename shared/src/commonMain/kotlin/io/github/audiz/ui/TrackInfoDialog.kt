package io.github.audiz.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.audiz.external.resolveTrackCoverUri
import io.github.audiz.models.ArtistYandexProfile
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.TrackChartEntrySummary
import io.github.audiz.models.TrackExtendedInfo
import io.github.audiz.models.TrackVideoSummary
import io.github.audiz.models.TrackWikiSummary
import io.github.audiz.player.PlayerUiState
import io.github.audiz.ui.playlists.formatTrackPlural
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrackInfoDialog(
    state: PlayerUiState,
    loadTrackInfo: suspend (state: PlayerUiState, forceRefresh: Boolean) -> TrackExtendedInfo,
    onOpenArtist: ((FullArtistInfo) -> Unit)? = null,
    onOpenAlbum: ((albumId: Long, albumTitle: String) -> Unit)? = null,
    onPlaySimilarTrack: ((FullTrackInfo) -> Unit)? = null,
    onQueueSimilarTrack: ((FullTrackInfo) -> Unit)? = null,
    onAddSimilarTrackToPlaylist: ((FullTrackInfo) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    var info by remember { mutableStateOf<TrackExtendedInfo?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var reloadNonce by remember { mutableIntStateOf(0) }
    var queuedTrackId by remember { mutableStateOf<String?>(null) }
    var queuedTrackTitle by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(queuedTrackId) {
        if (queuedTrackId != null) {
            delay(2_200L)
            queuedTrackId = null
            queuedTrackTitle = null
        }
    }

    val trackKey = "${state.trackId.orEmpty()}|${state.trackTitle}|${state.artistName}"

    LaunchedEffect(trackKey, reloadNonce) {
        isLoading = true
        info = loadTrackInfo(state, reloadNonce > 0)
        isLoading = false
    }

    val uriHandler = LocalUriHandler.current
    val coverBitmap = rememberCoverBitmap(info?.coverUri ?: state.coverUri, 200)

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
            val dialogMaxHeight = minOf(maxHeight, 720.dp)

            Surface(
                modifier = Modifier
                    .width(dialogWidth)
                    .heightIn(min = 240.dp, max = dialogMaxHeight),
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Заголовок
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 8.dp, top = 14.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Text(
                            text = "О треке",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        IconButton(
                            onClick = { reloadNonce++ },
                            enabled = !isLoading,
                            modifier = Modifier.size(36.dp).pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = "Обновить",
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

                    if (isLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp))
                    } else {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    }

                    val scrollState = rememberScrollState()
                    val current = info
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .fillMaxWidth()
                            .verticalScroll(scrollState)
                            .padding(horizontal = if (isCompact) 16.dp else 20.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        // Шапка трека: обложка + название + версия + Explicit
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(if (isCompact) 64.dp else 76.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (coverBitmap != null) {
                                    Image(
                                        painter = remember(coverBitmap) {
                                            BitmapPainter(coverBitmap, filterQuality = FilterQuality.Medium)
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.Album,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                        modifier = Modifier.size(32.dp),
                                    )
                                }
                            }

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = current?.title ?: state.trackTitle,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (current?.isExplicit == true) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(MaterialTheme.colorScheme.errorContainer)
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                        ) {
                                            Text(
                                                text = "E",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onErrorContainer,
                                            )
                                        }
                                    }
                                }

                                val versionText = current?.version
                                if (!versionText.isNullOrBlank()) {
                                    Text(
                                        text = versionText,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }

                                // Кликабельные артисты
                                val artists = current?.artists?.takeIf { it.isNotEmpty() } ?: state.trackArtists
                                if (artists.isNotEmpty()) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        artists.forEach { artist ->
                                            val clickableArtist = onOpenArtist != null && artist.id > 0L
                                            Surface(
                                                shape = RoundedCornerShape(8.dp),
                                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                                modifier = if (clickableArtist) {
                                                    Modifier
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .clickable {
                                                            onDismiss()
                                                            onOpenArtist.invoke(artist)
                                                        }
                                                        .pointerHoverIcon(PointerIcon.Hand)
                                                } else Modifier,
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Filled.Person,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.primary,
                                                        modifier = Modifier.size(13.dp),
                                                    )
                                                    Text(
                                                        text = artist.name,
                                                        style = MaterialTheme.typography.labelMedium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                } else if (state.artistName.isNotBlank()) {
                                    Text(
                                        text = state.artistName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        // Краткая справка (Википедия / Яндекс brief-info)
                        val wiki = current?.wikiSummary
                        if (wiki != null) {
                            WikiSummaryCard(
                                summary = wiki,
                                onOpenUrl = { url ->
                                    runCatching { uriHandler.openUri(url) }
                                },
                            )
                        }

                        // Описание трека/выпуска из Яндекса
                        val trackDesc = current?.trackDescription?.takeIf { it != wiki?.extract }
                        if (trackDesc != null) {
                            InfoSectionCard(title = "Описание от Яндекса") {
                                Text(
                                    text = trackDesc,
                                    style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 20.sp),
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.90f),
                                )
                            }
                        }

                        // Секция релиза
                        if (current != null) {
                            val releaseItems = buildList<Pair<String, String>> {
                                current.albumTitle?.let { title ->
                                    add("Альбом" to "$title${formatTrackPosition(current)}")
                                }
                                formatAlbumType(current.albumType)?.let { add("Тип" to it) }
                                val dateStr = current.releaseDate ?: current.albumYear?.toString()
                                if (!dateStr.isNullOrBlank()) add("Релиз" to dateStr)
                                current.albumLikesCount?.takeIf { it > 0 }?.let { likes ->
                                    add("Лайки альбома" to formatCompactCount(likes))
                                }
                                current.chartPositions.forEach { entry ->
                                    add("Чарт · ${entry.chartTitle}" to formatChartPosition(entry))
                                }
                                current.genre?.let { genre ->
                                    add("Жанр" to genre.replaceFirstChar { it.uppercase() })
                                }
                                if (current.labels.isNotEmpty()) {
                                    add("Лейбл" to current.labels.joinToString(", "))
                                }
                                current.lyricist?.let { add("Слова" to it) }
                                current.composer?.let { add("Музыка" to it) }
                                formatLyricsAvailability(current)?.let { add("Текст" to it) }
                                if (current.trackSource.equals("OWN_REPLACED_TO_UGC", ignoreCase = true)) {
                                    add("Источник" to "Загружен пользователем (UGC)")
                                }
                                if (current.disclaimers.isNotEmpty()) {
                                    add("Пометки" to current.disclaimers.joinToString(", "))
                                }
                                if (current.playlists.isNotEmpty()) {
                                    add("В плейлистах" to current.playlists.joinToString(", "))
                                }
                            }

                            if (releaseItems.isNotEmpty() || current.otherAlbums.isNotEmpty()) {
                                InfoSectionCard(title = "Релиз") {
                                    val albumId = current.albumId
                                    val albumTitle = current.albumTitle
                                    releaseItems.forEach { (label, value) ->
                                        val isAlbumClickable = label == "Альбом" &&
                                            albumId != null &&
                                            albumTitle != null &&
                                            onOpenAlbum != null
                                        InfoKeyValueRow(
                                            label = label,
                                            value = value,
                                            accentValue = isAlbumClickable,
                                            onClick = if (isAlbumClickable) {
                                                {
                                                    onDismiss()
                                                    onOpenAlbum.invoke(albumId, albumTitle)
                                                }
                                            } else null,
                                        )
                                    }
                                    if (current.otherAlbums.isNotEmpty()) {
                                        Text(
                                            text = "Другие издания",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(top = 2.dp),
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            current.otherAlbums.forEach { album ->
                                                val meta = listOfNotNull(
                                                    album.year?.toString(),
                                                    formatAlbumType(album.type),
                                                ).joinToString(" · ").takeIf { it.isNotBlank() }
                                                val chipLabel = if (meta != null) "${album.title} ($meta)" else album.title
                                                TrackActionChip(
                                                    label = chipLabel,
                                                    icon = Icons.Filled.Album,
                                                    onClick = onOpenAlbum?.let { open ->
                                                        {
                                                            onDismiss()
                                                            open(album.id, album.title)
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // Статистика и ссылки главного артиста на Яндексе
                            val profile = current.artistProfile?.takeIf { it.hasAnyInfo }
                            if (profile != null) {
                                ArtistYandexSectionCard(
                                    profile = profile,
                                    onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                                )
                            }

                            // Видео и клипы
                            if (current.videos.isNotEmpty()) {
                                TrackVideosSectionCard(
                                    videos = current.videos,
                                    onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                                )
                            }

                            // Технические данные
                            val techItems = buildList<Pair<String, String>> {
                                if (current.durationMs > 0L) {
                                    add("Длительность" to formatTime(current.durationMs))
                                }
                                current.bitrate?.let { br ->
                                    add("Битрейт" to "$br кбит/с")
                                }
                                current.fileSizeBytes?.let { bytes ->
                                    val mb = ((bytes / (1024.0 * 1024.0)) * 10.0).roundToInt() / 10.0
                                    add("Размер" to "$mb МБ")
                                }
                                current.r128?.let { r128 ->
                                    val lufs = (r128.integratedLoudness * 10.0).roundToInt() / 10.0
                                    val peak = (r128.truePeak * 10.0).roundToInt() / 10.0
                                    add("Громкость (R128)" to "$lufs LUFS • Peak $peak dBTP")
                                }
                                current.localFilePath?.let { path ->
                                    add("Файл на диске" to path)
                                }
                                current.trackId?.takeIf { it.isNotBlank() && !it.startsWith("local:") }?.let { id ->
                                    add("ID трека" to id)
                                }
                            }

                            if (techItems.isNotEmpty()) {
                                InfoSectionCard(title = "Аудио и файл") {
                                    techItems.forEach { (label, value) ->
                                        InfoKeyValueRow(label = label, value = value)
                                    }
                                }
                            }

                            // Похожие артисты
                            if (current.similarArtists.isNotEmpty()) {
                                InfoSectionCard(title = "Похожие артисты") {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        current.similarArtists.forEach { artist ->
                                            TrackActionChip(
                                                label = artist.name,
                                                icon = Icons.Filled.Person,
                                                onClick = onOpenArtist?.let { open ->
                                                    {
                                                        onDismiss()
                                                        open(
                                                            FullArtistInfo(
                                                                id = artist.id,
                                                                name = artist.name,
                                                                available = true,
                                                            )
                                                        )
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            // Похожие треки
                            if (current.similarTracks.isNotEmpty()) {
                                InfoSectionCard(title = "Похожие треки") {
                                    current.similarTracks.forEachIndexed { idx, simTrack ->
                                        SimilarTrackItemRow(
                                            track = simTrack,
                                            justQueued = queuedTrackId == simTrack.id,
                                            onPlay = onPlaySimilarTrack?.let { play ->
                                                {
                                                    onDismiss()
                                                    play(simTrack)
                                                }
                                            },
                                            onQueue = onQueueSimilarTrack?.let { queue ->
                                                {
                                                    queue(simTrack)
                                                    queuedTrackId = simTrack.id
                                                    queuedTrackTitle = simTrack.title
                                                }
                                            },
                                            onAddToPlaylist = onAddSimilarTrackToPlaylist?.let { add ->
                                                { add(simTrack) }
                                            },
                                        )
                                        if (idx < current.similarTracks.lastIndex) {
                                            HorizontalDivider(
                                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Подтверждение добавления в очередь
                    val toastTitle = queuedTrackTitle
                    if (toastTitle != null) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF1D9E75).copy(alpha = 0.14f))
                                .padding(horizontal = 16.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = null,
                                tint = Color(0xFF1D9E75),
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "«$toastTitle» добавлен в очередь",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color(0xFF1D9E75),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SimilarTrackItemRow(
    track: FullTrackInfo,
    justQueued: Boolean,
    onPlay: (() -> Unit)?,
    onQueue: (() -> Unit)?,
    onAddToPlaylist: (() -> Unit)?,
) {
    val thumb = rememberCoverBitmap(resolveTrackCoverUri(track.coverUri, track.id), 120)
    var menuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .then(
                if (onPlay != null) {
                    Modifier
                        .clickable(onClick = onPlay)
                        .pointerHoverIcon(PointerIcon.Hand)
                } else Modifier
            )
            .padding(vertical = 4.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            if (thumb != null) {
                Image(
                    painter = remember(thumb) { BitmapPainter(thumb, filterQuality = FilterQuality.Medium) },
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.MusicNote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val artistStr = track.artists.joinToString(", ") { it.name }
            if (artistStr.isNotBlank()) {
                Text(
                    text = artistStr,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (track.durationMs > 0L) {
            Text(
                text = formatTime(track.durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }

        if (onQueue != null || onAddToPlaylist != null) {
            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(30.dp).pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(
                        imageVector = if (justQueued) Icons.Filled.Check else Icons.Filled.MoreVert,
                        contentDescription = if (justQueued) "Добавлено в очередь" else "Действия с треком",
                        tint = if (justQueued) Color(0xFF1D9E75) else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    if (onQueue != null) {
                        DropdownMenuItem(
                            text = { Text("Следующим в очередь", maxLines = 1) },
                            leadingIcon = {
                                Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null)
                            },
                            onClick = {
                                menuExpanded = false
                                onQueue()
                            },
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        )
                    }
                    if (onAddToPlaylist != null) {
                        DropdownMenuItem(
                            text = { Text("Добавить в плейлист", maxLines = 1) },
                            leadingIcon = {
                                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null)
                            },
                            onClick = {
                                menuExpanded = false
                                onAddToPlaylist()
                            },
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WikiSummaryCard(
    summary: TrackWikiSummary,
    onOpenUrl: (String) -> Unit,
) {
    val isLong = summary.extract.length > 340
    var expanded by remember(summary.extract) { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = summary.subject.label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = summary.sourceName,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                    )
                }
            }

            Text(
                text = summary.extract,
                style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 21.sp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.90f),
                maxLines = if (expanded || !isLong) Int.MAX_VALUE else 5,
                overflow = TextOverflow.Ellipsis,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isLong) {
                    TextButton(
                        onClick = { expanded = !expanded },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp).pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Text(
                            text = if (expanded) "Свернуть" else "Показать полностью",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                } else {
                    Spacer(Modifier.width(1.dp))
                }

                summary.sourceUrl?.let { url ->
                    TextButton(
                        onClick = { onOpenUrl(url) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp).pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Text(
                            text = "Открыть статью",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoSectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

@Composable
private fun InfoKeyValueRow(
    label: String,
    value: String,
    accentValue: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onClick)
                        .pointerHoverIcon(PointerIcon.Hand)
                        .padding(vertical = 2.dp)
                } else Modifier
            ),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(min = 100.dp, max = 128.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (accentValue) FontWeight.SemiBold else FontWeight.Normal,
            color = if (accentValue) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArtistYandexSectionCard(
    profile: ArtistYandexProfile,
    onOpenUrl: (String) -> Unit,
) {
    val rows = buildList<Pair<String, String>> {
        profile.likesCount?.takeIf { it > 0 }?.let { likes ->
            add("Лайки артиста" to formatCompactCount(likes))
        }
        profile.monthListeners?.takeIf { it > 0L }?.let { listeners ->
            val delta = profile.monthListenersDelta?.takeIf { it != 0L }?.let { d ->
                val sign = if (d > 0L) "+" else "−"
                " ($sign${formatCompactCount(abs(d))})"
            }.orEmpty()
            add("Слушателей/мес" to "${formatCompactCount(listeners)}$delta")
        }
        val catalogParts = buildList {
            profile.tracksCount?.takeIf { it > 0 }?.let { add(formatTrackPlural(it)) }
            profile.albumsCount?.takeIf { it > 0 }?.let { add("$it альб.") }
        }
        if (catalogParts.isNotEmpty()) {
            add("В каталоге" to catalogParts.joinToString(" · "))
        }
        if (profile.genres.isNotEmpty()) {
            add("Жанры" to profile.genres.joinToString(", ") { g -> g.replaceFirstChar { it.uppercase() } })
        }
    }

    InfoSectionCard(title = "На Яндексе · ${profile.name}") {
        rows.forEach { (label, value) ->
            InfoKeyValueRow(label = label, value = value)
        }
        if (profile.links.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = if (rows.isNotEmpty()) Modifier.padding(top = 2.dp) else Modifier,
            ) {
                profile.links.forEach { link ->
                    TrackActionChip(
                        label = link.title,
                        icon = Icons.AutoMirrored.Filled.OpenInNew,
                        onClick = { onOpenUrl(link.url) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrackVideosSectionCard(
    videos: List<TrackVideoSummary>,
    onOpenUrl: (String) -> Unit,
) {
    InfoSectionCard(title = "Видео и клипы") {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            videos.forEach { video ->
                val label = video.provider?.takeIf { !video.title.contains(it, ignoreCase = true) }
                    ?.let { "${video.title} ($it)" }
                    ?: video.title
                TrackActionChip(
                    label = label,
                    icon = Icons.Filled.PlayCircleOutline,
                    onClick = { onOpenUrl(video.url) },
                )
            }
        }
    }
}

@Composable
private fun TrackActionChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: (() -> Unit)?,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = if (onClick != null) {
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClick)
                .pointerHoverIcon(PointerIcon.Hand)
        } else Modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun formatTrackPosition(info: TrackExtendedInfo): String {
    val idx = info.trackPosition ?: return ""
    val total = info.albumTrackCount?.let { "/$it" }.orEmpty()
    val disc = info.discNumber?.takeIf { it > 1 }?.let { "диск $it, " }.orEmpty()
    return " ($disc#$idx$total)"
}

private fun formatAlbumType(type: String?): String? = when (type?.lowercase()) {
    "single" -> "Сингл"
    "compilation" -> "Сборник"
    "podcast" -> "Подкаст"
    "audiobook" -> "Аудиокнига"
    "album" -> "Альбом"
    else -> null
}

private fun formatChartPosition(entry: TrackChartEntrySummary): String {
    val shiftStr = when {
        entry.shift > 0 -> " (+${entry.shift})"
        entry.shift < 0 -> " (−${abs(entry.shift)})"
        else -> ""
    }
    val listenersStr = entry.listeners?.takeIf { it > 0L }?.let { " · ${formatCompactCount(it)} слуш." }.orEmpty()
    return "#${entry.position}$shiftStr$listenersStr"
}

private fun formatLyricsAvailability(info: TrackExtendedInfo): String? = when {
    info.hasSyncedLyrics == true -> "Синхронизированный (LRC)"
    info.lyricsAvailable == true -> "Есть на Яндексе"
    info.lyricsAvailable == false -> "Нет на Яндексе"
    else -> null
}

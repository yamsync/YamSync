package io.github.audiz.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.audiz.wave.TasteArtistStat
import io.github.audiz.wave.TasteGenreStat
import io.github.audiz.wave.TasteStatisticsSnapshot
import io.github.audiz.wave.TasteTrackStat
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TasteStatisticsContent(
    stats: TasteStatisticsSnapshot?,
    isLoading: Boolean,
    isExporting: Boolean,
    exportResultPath: String?,
    exportMessage: String?,
    onRefresh: () -> Unit,
    onExport: () -> Unit,
) {
    LaunchedEffect(Unit) {
        if (stats == null && !isLoading) {
            onRefresh()
        }
    }

    if (isLoading && stats == null) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                Text(
                    "Собираем статистику вкуса…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    val data = stats ?: TasteStatisticsSnapshot()
    val accent = MaterialTheme.colorScheme.primary

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. Четыре карточки-метрики (4×1 на широких окнах, 2×2 на узких)
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val isWide = maxWidth >= 520.dp
            val gap = 8.dp
            val coveragePct = if (data.likedArtistsTotal > 0) {
                (data.likedArtistsCovered * 100) / data.likedArtistsTotal
            } else 0

            val cards = listOf(
                Triple("Дослушано", "${data.totalCompletedPlays}", formatListeningDuration(data.estimatedListeningMinutes)),
                Triple("Любимые", "${data.likesCount}", if (data.softLikesCount > 0) "+${data.softLikesCount} мягких" else "в библиотеке"),
                Triple("Граф вкуса", "${data.graphArtistCount}", if (data.likedArtistsTotal > 0) "покрытие $coveragePct%" else "${data.graphEdgeCount} связей"),
                Triple("Точность волны", data.waveLockedHitRatePercent?.let { "$it%" } ?: "—", if (data.waveEvaluatedTracks > 0) "оценок: ${data.waveEvaluatedTracks}" else "мало данных"),
            )

            if (isWide) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                ) {
                    cards.forEach { (title, value, subtitle) ->
                        StatMetricCard(
                            title = title,
                            value = value,
                            subtitle = subtitle,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    cards.chunked(2).forEach { rowCards ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(gap),
                        ) {
                            rowCards.forEach { (title, value, subtitle) ->
                                StatMetricCard(
                                    title = title,
                                    value = value,
                                    subtitle = subtitle,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2. Музыкальный портрет (Топ жанров)
        if (data.topGenres.isNotEmpty()) {
            StatsCardContainer(title = "Музыкальный портрет", icon = Icons.Filled.PieChart) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    data.topGenres.forEach { genre ->
                        GenreBarRow(genre = genre, accent = accent)
                    }
                }
            }
        }

        // 3. Топ артистов и связи в графе
        if (data.topArtists.isNotEmpty()) {
            StatsCardContainer(title = "Топ артистов и связи в графе", icon = Icons.Filled.Hub) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    data.topArtists.forEach { artist ->
                        ArtistGraphRow(artist = artist, accent = accent)
                    }
                }
            }
        }

        // 4. Самые частые треки
        if (data.topTracks.isNotEmpty()) {
            StatsCardContainer(title = "Чаще всего дослушиваете", icon = Icons.Filled.Replay) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    data.topTracks.forEachIndexed { idx, track ->
                        StatTrackRow(index = idx + 1, track = track)
                    }
                }
            }
        }

        // 5. Мягкие лайки (нравятся, но ещё без лайка)
        if (data.topSoftLikedTracks.isNotEmpty()) {
            StatsCardContainer(title = "Нравятся, но ещё без лайка", icon = Icons.Filled.FavoriteBorder) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    data.topSoftLikedTracks.forEachIndexed { idx, track ->
                        StatTrackRow(index = idx + 1, track = track)
                    }
                }
            }
        }

        // 6. Экспорт графа и диагностики Нашей Волны
        StatsCardContainer(title = "Экспорт профиля Нашей Волны", icon = Icons.Filled.FileDownload) {
            val clipboard = LocalClipboardManager.current
            var justCopied by remember { mutableStateOf(false) }
            LaunchedEffect(justCopied) {
                if (justCopied) {
                    delay(2000)
                    justCopied = false
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Выгружает граф схожести, статистику треков и последние события Нашей Волны в один JSON-файл (без токенов и путей к файлам) — удобно для анализа подбора треков.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onExport,
                        enabled = !isExporting,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                        modifier = Modifier.height(36.dp).pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        if (isExporting) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        } else {
                            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                        }
                        Text("Экспортировать JSON", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onRefresh,
                        enabled = !isLoading,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.height(36.dp).pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Обновить", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                    if (!exportResultPath.isNullOrBlank()) {
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(exportResultPath))
                                justCopied = true
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.height(36.dp).pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Icon(
                                if (justCopied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (justCopied) "Скопировано" else "Копировать путь", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                        }
                    }
                }
                if (!exportMessage.isNullOrBlank()) {
                    Text(
                        text = exportMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun StatMetricCard(
    title: String,
    value: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun StatsCardContainer(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        content()
    }
}

@Composable
private fun GenreBarRow(genre: TasteGenreStat, accent: androidx.compose.ui.graphics.Color) {
    val pct = (genre.share * 100f).toInt().coerceIn(1, 100)
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = genre.name,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "$pct%",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(genre.share.coerceIn(0.05f, 1f))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(3.dp))
                    .background(accent.copy(alpha = 0.85f)),
            )
        }
    }
}

@Composable
private fun ArtistGraphRow(artist: TasteArtistStat, accent: androidx.compose.ui.graphics.Color) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = artist.name,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            val badges = buildList {
                if (artist.likesCount > 0) add("♥ ${artist.likesCount}")
                if (artist.completedCount > 0) add("▶ ${artist.completedCount}")
            }.joinToString(" · ")
            if (badges.isNotEmpty()) {
                Text(
                    text = badges,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(artist.share)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(3.dp))
                    .background(accent.copy(alpha = 0.75f)),
            )
        }
        if (artist.topNeighbors.isNotEmpty()) {
            Text(
                text = "Рядом в графе: ${artist.topNeighbors.joinToString(", ")}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun StatTrackRow(index: Int, track: TasteTrackStat) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "$index.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(18.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = track.artist,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (track.isLiked) {
            Icon(
                imageVector = Icons.Filled.Favorite,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(15.dp),
            )
        } else if (track.softLikeLevel > 0f) {
            SoftFavoriteHeartIcon(
                level = track.softLikeLevel,
                contentDescription = "Потенциально нравится",
                modifier = Modifier.size(15.dp),
            )
        }
        Text(
            text = "×${track.completedCount}",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
        )
    }
}

private fun formatListeningDuration(totalMinutes: Long): String {
    if (totalMinutes <= 0L) return "0 мин"
    val hours = totalMinutes / 60L
    val mins = totalMinutes % 60L
    return when {
        hours > 0L && mins > 0L -> "~$hours ч $mins мин"
        hours > 0L -> "~$hours ч"
        else -> "~$mins мин"
    }
}

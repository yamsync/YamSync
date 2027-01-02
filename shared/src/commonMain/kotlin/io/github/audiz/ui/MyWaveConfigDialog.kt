package io.github.audiz.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.audiz.wave.MyWaveArtistFilterMode
import io.github.audiz.wave.MyWaveArtistOption
import io.github.audiz.wave.MyWaveConfig
import io.github.audiz.wave.MyWaveConfiguratorPreview
import io.github.audiz.wave.MyWaveDiskSourceOption
import io.github.audiz.wave.MyWaveGenreOption
import io.github.audiz.wave.MyWaveLikedArtistsMode
import io.github.audiz.wave.MyWaveMixSource
import io.github.audiz.wave.MyWavePlaylistOption
import io.github.audiz.wave.MyWavePresets
import io.github.audiz.wave.MyWaveRotationMode
import kotlinx.coroutines.CancellationException

private const val MAX_VISIBLE_ARTIST_CHIPS = 50

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MyWaveConfigDialog(
    initialConfig: MyWaveConfig,
    isOnlineAvailable: Boolean,
    onLoadPreview: suspend (MyWaveConfig) -> MyWaveConfiguratorPreview,
    onSave: (MyWaveConfig) -> Unit,
    onStart: (MyWaveConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    var draftConfig by remember(initialConfig) { mutableStateOf(initialConfig.sanitized()) }
    var preview by remember { mutableStateOf(MyWaveConfiguratorPreview(isLoading = true)) }
    var lastSourceWarning by remember { mutableStateOf(false) }

    var playlistsExpanded by remember { mutableStateOf(initialConfig.selectedPlaylistKeys.isNotEmpty()) }
    var diskExpanded by remember { mutableStateOf(initialConfig.selectedDiskSourceIds.isNotEmpty()) }
    var genresExpanded by remember {
        mutableStateOf(initialConfig.selectedGenreFamilies.isNotEmpty() || initialConfig.selectedRawGenres.isNotEmpty())
    }
    var artistsExpanded by remember {
        mutableStateOf(initialConfig.artistFilterMode != MyWaveArtistFilterMode.ALL && initialConfig.selectedArtistKeys.isNotEmpty())
    }
    var artistSearchQuery by remember { mutableStateOf("") }

    LaunchedEffect(draftConfig) {
        try {
            preview = onLoadPreview(draftConfig)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            preview = preview.copy(isLoading = false)
        }
    }

    fun updateDraft(transform: (MyWaveConfig) -> MyWaveConfig) {
        val next = transform(draftConfig)
        if (!next.hasAnySource) {
            lastSourceWarning = true
            return
        }
        lastSourceWarning = false
        draftConfig = next
    }

    val listState = rememberLazyListState()
    val sanitizedForMatch = remember(draftConfig) { draftConfig.sanitized() }
    val activeSubtitle = remember(sanitizedForMatch) { sanitizedForMatch.compactSubtitle() }

    BackHandler(onBack = onDismiss)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val compact = maxWidth < 520.dp
            val isShortWindow = maxHeight < 520.dp
            Card(
                modifier = Modifier
                    .padding(if (isShortWindow) 6.dp else 10.dp)
                    .widthIn(max = 580.dp)
                    .fillMaxWidth()
                    .heightIn(max = 720.dp)
                    .fillMaxHeight(if (isShortWindow) 0.98f else 0.92f),
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(Modifier.fillMaxSize().padding(if (compact || isShortWindow) 10.dp else 14.dp)) {
                    MyWaveDialogHeader(
                        subtitle = activeSubtitle,
                        onDismiss = onDismiss,
                    )
                    Spacer(Modifier.height(6.dp))

                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize().padding(end = 6.dp),
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            item(key = "presets") {
                                MyWavePresetsSection(
                                    currentSanitized = sanitizedForMatch,
                                    onApplyPreset = { presetConfig ->
                                        lastSourceWarning = false
                                        draftConfig = presetConfig
                                    },
                                )
                            }

                            item(key = "sources") {
                                MyWaveSourcesSection(
                                    config = draftConfig,
                                    preview = preview,
                                    isOnlineAvailable = isOnlineAvailable,
                                    showLastSourceWarning = lastSourceWarning,
                                    playlistsExpanded = playlistsExpanded,
                                    onTogglePlaylistsExpanded = { playlistsExpanded = !playlistsExpanded },
                                    diskExpanded = diskExpanded,
                                    onToggleDiskExpanded = { diskExpanded = !diskExpanded },
                                    onUpdateConfig = ::updateDraft,
                                )
                            }

                            item(key = "similar_mix") {
                                MyWaveMixSection(
                                    config = draftConfig,
                                    isOnlineAvailable = isOnlineAvailable,
                                    onUpdateConfig = ::updateDraft,
                                )
                            }

                            item(key = "rotation") {
                                MyWaveRotationSection(
                                    rotationMode = draftConfig.rotationMode,
                                    onSelectMode = { mode -> updateDraft { it.copy(rotationMode = mode) } },
                                )
                            }

                            item(key = "filters") {
                                MyWaveFiltersSection(
                                    config = draftConfig,
                                    preview = preview,
                                    genresExpanded = genresExpanded,
                                    onToggleGenresExpanded = { genresExpanded = !genresExpanded },
                                    artistsExpanded = artistsExpanded,
                                    onToggleArtistsExpanded = { artistsExpanded = !artistsExpanded },
                                    artistSearchQuery = artistSearchQuery,
                                    onArtistSearchQueryChange = { artistSearchQuery = it },
                                    onUpdateConfig = ::updateDraft,
                                )
                            }
                        }
                        PlatformScrollbar(listState, Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    }

                    Spacer(Modifier.height(8.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Spacer(Modifier.height(8.dp))

                    MyWaveDialogFooter(
                        preview = preview,
                        compact = compact,
                        onReset = {
                            lastSourceWarning = false
                            artistSearchQuery = ""
                            draftConfig = MyWaveConfig.DEFAULT
                        },
                        onSave = {
                            onSave(draftConfig.sanitized())
                            onDismiss()
                        },
                        onStart = {
                            onStart(draftConfig.sanitized())
                            onDismiss()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MyWaveDialogHeader(
    subtitle: String,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(colors.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Tune,
                contentDescription = null,
                tint = colors.onPrimaryContainer,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = "Настройка «Моё»",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(
            onClick = onDismiss,
            modifier = Modifier.size(32.dp).pointerHoverIcon(PointerIcon.Hand),
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "Закрыть",
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MyWavePresetsSection(
    currentSanitized: MyWaveConfig,
    onApplyPreset: (MyWaveConfig) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "Быстрые рецепты",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MyWavePresets.ALL.forEach { preset ->
                val selected = currentSanitized == preset.config.sanitized()
                MyWavePillChip(
                    label = preset.title,
                    selected = selected,
                    onClick = { onApplyPreset(preset.config) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MyWaveSourcesSection(
    config: MyWaveConfig,
    preview: MyWaveConfiguratorPreview,
    isOnlineAvailable: Boolean,
    showLastSourceWarning: Boolean,
    playlistsExpanded: Boolean,
    onTogglePlaylistsExpanded: () -> Unit,
    diskExpanded: Boolean,
    onToggleDiskExpanded: () -> Unit,
    onUpdateConfig: ((MyWaveConfig) -> MyWaveConfig) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    MyWaveSectionCard(title = "Источники") {
        MyWaveSourceToggleRow(
            icon = Icons.Filled.Favorite,
            title = "Любимые треки",
            subtitle = if (preview.isLoading) "…" else "${preview.likedTracksTotal} треков",
            checked = config.includeLikedTracks,
            onCheckedChange = { checked -> onUpdateConfig { it.copy(includeLikedTracks = checked) } },
        )

        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.35f))

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MyWaveSourceToggleRow(
                icon = Icons.Filled.Person,
                title = "Любимые артисты",
                subtitle = if (preview.isLoading) "…" else "${preview.likedArtistsTotal} арт.",
                checked = config.includeLikedArtists,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(includeLikedArtists = checked) } },
            )
            AnimatedVisibility(visible = config.includeLikedArtists) {
                Column(
                    modifier = Modifier.padding(start = 34.dp, bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        MyWaveLikedArtistsMode.entries.forEach { mode ->
                            MyWavePillChip(
                                label = mode.title,
                                selected = config.likedArtistsMode == mode,
                                onClick = { onUpdateConfig { it.copy(likedArtistsMode = mode) } },
                            )
                        }
                    }
                    val modeHint = when {
                        config.likedArtistsMode == MyWaveLikedArtistsMode.ALL_TRACKS && !isOnlineAvailable ->
                            "Без сети используются только сохранённые треки этих артистов"
                        config.likedArtistsMode == MyWaveLikedArtistsMode.ALL_TRACKS ->
                            "Играют любые треки любимых артистов, включая нелайкнутые"
                        else ->
                            "Только те треки любимых артистов, которые вы лайкнули"
                    }
                    Text(
                        text = modeHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.35f))

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val playlistBadge = when {
                !config.includePlaylists -> null
                config.selectedPlaylistKeys.isEmpty() -> "Все"
                else -> "Выбрано: ${config.selectedPlaylistKeys.size}"
            }
            MyWaveSourceToggleRow(
                icon = Icons.AutoMirrored.Filled.QueueMusic,
                title = "Плейлисты",
                subtitle = if (preview.isLoading) "…" else "${preview.playlistsTotal} плейлистов",
                checked = config.includePlaylists,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(includePlaylists = checked) } },
                trailingBadge = playlistBadge,
                expandable = config.includePlaylists && preview.playlistOptions.isNotEmpty(),
                expanded = playlistsExpanded,
                onToggleExpand = onTogglePlaylistsExpanded,
            )
            AnimatedVisibility(visible = config.includePlaylists && playlistsExpanded && preview.playlistOptions.isNotEmpty()) {
                MyWavePlaylistPicker(
                    options = preview.playlistOptions,
                    selectedKeys = config.selectedPlaylistKeys,
                    onSelectAll = { onUpdateConfig { it.copy(selectedPlaylistKeys = emptySet()) } },
                    onToggleKey = { key ->
                        onUpdateConfig { cur ->
                            val updated = if (key in cur.selectedPlaylistKeys) {
                                cur.selectedPlaylistKeys - key
                            } else {
                                cur.selectedPlaylistKeys + key
                            }
                            cur.copy(selectedPlaylistKeys = updated)
                        }
                    },
                )
            }
        }

        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.35f))

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val diskBadge = when {
                !config.includeDisk -> null
                config.selectedDiskSourceIds.isEmpty() -> "Всё"
                else -> "Выбрано: ${config.selectedDiskSourceIds.size}"
            }
            MyWaveSourceToggleRow(
                icon = Icons.Filled.Folder,
                title = "Диск и папки",
                subtitle = if (preview.isLoading) "…" else "${preview.diskTracksTotal} треков",
                checked = config.includeDisk,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(includeDisk = checked) } },
                trailingBadge = diskBadge,
                expandable = config.includeDisk && preview.diskSourceOptions.size > 1,
                expanded = diskExpanded,
                onToggleExpand = onToggleDiskExpanded,
            )
            AnimatedVisibility(visible = config.includeDisk && diskExpanded && preview.diskSourceOptions.isNotEmpty()) {
                MyWaveDiskSourcePicker(
                    options = preview.diskSourceOptions,
                    selectedIds = config.selectedDiskSourceIds,
                    onSelectAll = { onUpdateConfig { it.copy(selectedDiskSourceIds = emptySet()) } },
                    onToggleId = { id ->
                        onUpdateConfig { cur ->
                            val updated = if (id in cur.selectedDiskSourceIds) {
                                cur.selectedDiskSourceIds - id
                            } else {
                                cur.selectedDiskSourceIds + id
                            }
                            cur.copy(selectedDiskSourceIds = updated)
                        }
                    },
                )
            }
        }

        if (showLastSourceWarning) {
            Text(
                text = "Оставьте включённым хотя бы один источник",
                style = MaterialTheme.typography.labelSmall,
                color = colors.error,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MyWaveSourceToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    trailingBadge: String? = null,
    expandable: Boolean = false,
    expanded: Boolean = false,
    onToggleExpand: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Checkbox, onClick = { onCheckedChange(!checked) })
            .pointerHoverIcon(PointerIcon.Hand)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            modifier = Modifier.size(22.dp),
        )
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (checked) colors.primary else colors.onSurfaceVariant,
            modifier = Modifier.size(17.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (checked) colors.onSurface else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (trailingBadge != null) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = colors.secondaryContainer.copy(alpha = 0.7f),
            ) {
                Text(
                    text = trailingBadge,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSecondaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (expandable && onToggleExpand != null) {
            IconButton(
                onClick = onToggleExpand,
                modifier = Modifier.size(28.dp).pointerHoverIcon(PointerIcon.Hand),
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Свернуть" else "Выбрать",
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MyWavePlaylistPicker(
    options: List<MyWavePlaylistOption>,
    selectedKeys: Set<String>,
    onSelectAll: () -> Unit,
    onToggleKey: (String) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(start = 34.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MyWavePillChip(
            label = "Все плейлисты",
            selected = selectedKeys.isEmpty(),
            onClick = onSelectAll,
        )
        options.forEach { pl ->
            val suffix = if (pl.trackCount > 0) " · ${pl.trackCount}" else ""
            MyWavePillChip(
                label = "${pl.title}$suffix",
                selected = pl.key in selectedKeys,
                onClick = { onToggleKey(pl.key) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MyWaveDiskSourcePicker(
    options: List<MyWaveDiskSourceOption>,
    selectedIds: Set<String>,
    onSelectAll: () -> Unit,
    onToggleId: (String) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(start = 34.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MyWavePillChip(
            label = "Весь диск",
            selected = selectedIds.isEmpty(),
            onClick = onSelectAll,
        )
        options.forEach { src ->
            val suffix = if (src.trackCount > 0) " · ${src.trackCount}" else ""
            MyWavePillChip(
                label = "${src.title}$suffix",
                selected = src.id in selectedIds,
                onClick = { onToggleId(src.id) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MyWaveMixSection(
    config: MyWaveConfig,
    isOnlineAvailable: Boolean,
    onUpdateConfig: ((MyWaveConfig) -> MyWaveConfig) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    MyWaveSectionCard(
        title = "Подмешивание близких треков",
        icon = Icons.Filled.AutoAwesome,
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MyWaveConfig.ALLOWED_MIX_PERCENTS.forEach { pct ->
                val label = if (pct == 0) "0% (только моё)" else "+$pct%"
                MyWavePillChip(
                    label = label,
                    selected = MyWaveConfig.snapMixPercent(config.similarMixPercent) == pct,
                    onClick = { onUpdateConfig { it.copy(similarMixPercent = pct) } },
                )
            }
        }
        AnimatedVisibility(visible = config.usesPlusOneMix) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MyWaveMixSource.entries.forEach { src ->
                        MyWavePillChip(
                            label = src.title,
                            selected = config.mixSource == src,
                            onClick = { onUpdateConfig { it.copy(mixSource = src) } },
                        )
                    }
                }
                val hint = if (!isOnlineAvailable) {
                    "Офлайн: для подмешивания новых треков нужен доступ к сети"
                } else if (config.mixSource == MyWaveMixSource.SAME_ARTISTS) {
                    "Добавляем нелайкнутые треки тех же артистов из вашей выборки"
                } else {
                    "Добавляем близкие по вкусу треки похожих артистов"
                }
                Text(
                    text = hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MyWaveRotationSection(
    rotationMode: MyWaveRotationMode,
    onSelectMode: (MyWaveRotationMode) -> Unit,
) {
    MyWaveSectionCard(
        title = "Подача",
        icon = Icons.Filled.LibraryMusic,
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MyWaveRotationMode.entries.forEach { mode ->
                MyWavePillChip(
                    label = mode.title,
                    selected = rotationMode == mode,
                    onClick = { onSelectMode(mode) },
                )
            }
        }
        val hint = when (rotationMode) {
            MyWaveRotationMode.BALANCED -> "Обычный баланс новых и знакомых треков из вашей коллекции"
            MyWaveRotationMode.FORGOTTEN -> "Чаще поднимает треки, которые давно не звучали или ещё не играли"
            MyWaveRotationMode.FAVORITES -> "Чаще ставит любимые треки, которые вы регулярно дослушиваете"
        }
        Text(
            text = hint,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MyWaveFiltersSection(
    config: MyWaveConfig,
    preview: MyWaveConfiguratorPreview,
    genresExpanded: Boolean,
    onToggleGenresExpanded: () -> Unit,
    artistsExpanded: Boolean,
    onToggleArtistsExpanded: () -> Unit,
    artistSearchQuery: String,
    onArtistSearchQueryChange: (String) -> Unit,
    onUpdateConfig: ((MyWaveConfig) -> MyWaveConfig) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val genreFilterCount = config.selectedGenreFamilies.size + config.selectedRawGenres.size
    val artistBadge = when {
        config.artistFilterMode == MyWaveArtistFilterMode.INCLUDE_ONLY && config.selectedArtistKeys.isNotEmpty() ->
            "Только ${config.selectedArtistKeys.size}"
        config.artistFilterMode == MyWaveArtistFilterMode.EXCLUDE && config.selectedArtistKeys.isNotEmpty() ->
            "Исключено: ${config.selectedArtistKeys.size}"
        else -> "Все"
    }

    MyWaveSectionCard(title = "Фильтры по вкусу") {
        MyWaveCollapsibleHeader(
            title = "Жанры",
            badge = if (genreFilterCount == 0) "Все" else "Выбрано: $genreFilterCount",
            hasActiveFilter = genreFilterCount > 0,
            expanded = genresExpanded,
            onToggleExpand = onToggleGenresExpanded,
            onClear = if (genreFilterCount > 0) {
                {
                    onUpdateConfig {
                        it.copy(selectedGenreFamilies = emptySet(), selectedRawGenres = emptySet())
                    }
                }
            } else {
                null
            },
        )
        AnimatedVisibility(visible = genresExpanded) {
            if (preview.genreOptions.isEmpty()) {
                Text(
                    text = if (preview.isLoading) "Загружаем жанры…" else "Для выбранных источников жанры не определены",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            } else {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    preview.genreOptions.forEach { genre ->
                        val selected = isGenreSelected(genre, config)
                        MyWavePillChip(
                            label = "${genre.title} · ${genre.trackCount}",
                            selected = selected,
                            onClick = { onUpdateConfig { cur -> toggleGenre(cur, genre) } },
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.35f))

        MyWaveCollapsibleHeader(
            title = "Артисты",
            badge = artistBadge,
            hasActiveFilter = config.artistFilterMode != MyWaveArtistFilterMode.ALL && config.selectedArtistKeys.isNotEmpty(),
            expanded = artistsExpanded,
            onToggleExpand = onToggleArtistsExpanded,
            onClear = if (config.artistFilterMode != MyWaveArtistFilterMode.ALL || config.selectedArtistKeys.isNotEmpty()) {
                {
                    onUpdateConfig {
                        it.copy(artistFilterMode = MyWaveArtistFilterMode.ALL, selectedArtistKeys = emptySet())
                    }
                }
            } else {
                null
            },
        )
        AnimatedVisibility(visible = artistsExpanded) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MyWaveArtistFilterMode.entries.forEach { mode ->
                        MyWavePillChip(
                            label = mode.title,
                            selected = config.artistFilterMode == mode,
                            onClick = {
                                onUpdateConfig { cur ->
                                    if (mode == MyWaveArtistFilterMode.ALL) {
                                        cur.copy(artistFilterMode = mode, selectedArtistKeys = emptySet())
                                    } else {
                                        cur.copy(artistFilterMode = mode)
                                    }
                                }
                            },
                        )
                    }
                }

                OutlinedTextField(
                    value = artistSearchQuery,
                    onValueChange = onArtistSearchQueryChange,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = "Поиск артиста…",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Filled.Search,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    trailingIcon = if (artistSearchQuery.isNotEmpty()) {
                        {
                            IconButton(
                                onClick = { onArtistSearchQueryChange("") },
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = "Очистить",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    } else {
                        null
                    },
                    textStyle = MaterialTheme.typography.bodySmall,
                    shape = RoundedCornerShape(10.dp),
                )

                val query = artistSearchQuery.trim().lowercase()
                val filteredArtists = remember(preview.artistOptions, query) {
                    if (query.isEmpty()) {
                        preview.artistOptions
                    } else {
                        preview.artistOptions.filter {
                            it.displayName.lowercase().contains(query) || it.normKey.contains(query)
                        }
                    }
                }
                val visibleArtists = remember(filteredArtists) {
                    filteredArtists.take(MAX_VISIBLE_ARTIST_CHIPS)
                }

                if (visibleArtists.isEmpty()) {
                    Text(
                        text = if (preview.isLoading) "Загружаем артистов…" else "Артисты не найдены",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        visibleArtists.forEach { artist ->
                            val selected = artist.normKey in config.selectedArtistKeys
                            val label = formatArtistChipLabel(artist)
                            MyWavePillChip(
                                label = label,
                                selected = selected,
                                isDestructive = selected && config.artistFilterMode == MyWaveArtistFilterMode.EXCLUDE,
                                onClick = {
                                    onUpdateConfig { cur ->
                                        val nextKeys = if (artist.normKey in cur.selectedArtistKeys) {
                                            cur.selectedArtistKeys - artist.normKey
                                        } else {
                                            cur.selectedArtistKeys + artist.normKey
                                        }
                                        val nextMode = when {
                                            nextKeys.isEmpty() -> cur.artistFilterMode
                                            cur.artistFilterMode == MyWaveArtistFilterMode.ALL ->
                                                MyWaveArtistFilterMode.INCLUDE_ONLY
                                            else -> cur.artistFilterMode
                                        }
                                        cur.copy(artistFilterMode = nextMode, selectedArtistKeys = nextKeys)
                                    }
                                },
                            )
                        }
                    }
                    if (filteredArtists.size > MAX_VISIBLE_ARTIST_CHIPS) {
                        Text(
                            text = "Показано $MAX_VISIBLE_ARTIST_CHIPS из ${filteredArtists.size} — уточните поиск",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MyWaveCollapsibleHeader(
    title: String,
    badge: String,
    hasActiveFilter: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onClear: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClick = onToggleExpand)
            .pointerHoverIcon(PointerIcon.Hand)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = if (hasActiveFilter) colors.primaryContainer else colors.surfaceContainerHighest,
        ) {
            Text(
                text = badge,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall,
                color = if (hasActiveFilter) colors.onPrimaryContainer else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onClear != null) {
            IconButton(
                onClick = onClear,
                modifier = Modifier.size(24.dp).pointerHoverIcon(PointerIcon.Hand),
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Сбросить фильтр",
                    modifier = Modifier.size(15.dp),
                )
            }
        }
        Icon(
            imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = if (expanded) "Свернуть" else "Развернуть",
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MyWaveDialogFooter(
    preview: MyWaveConfiguratorPreview,
    compact: Boolean,
    onReset: () -> Unit,
    onSave: () -> Unit,
    onStart: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val canApply = preview.isLoading || preview.hasPlayablePool
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (preview.isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 1.8.dp,
                )
                Text(
                    text = "Подсчитываем подходящие треки…",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else if (!preview.hasPlayablePool) {
                Text(
                    text = "Нет подходящих треков — ослабьте фильтры или выберите другой источник",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                val summary = buildString {
                    if (preview.matchedTrackCount > 0) {
                        append("Доступно: ${preview.matchedTrackCount} треков · ${preview.matchedArtistCount} арт.")
                        if (preview.onlineCatalogArtistsCount > 0) {
                            append(" + каталог ${preview.onlineCatalogArtistsCount} любим. арт.")
                        }
                    } else {
                        append("Каталог ${preview.onlineCatalogArtistsCount} любимых артистов")
                    }
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (compact) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TextButton(
                    onClick = onReset,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text("Сбросить", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onSave,
                    enabled = canApply,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text("Сохранить", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Button(
                    onClick = onStart,
                    enabled = canApply,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("Запустить", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = onReset,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text("Сбросить", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = onSave,
                    enabled = canApply,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text("Сохранить", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Button(
                    onClick = onStart,
                    enabled = canApply,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("Запустить", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun MyWaveSectionCard(
    title: String,
    icon: ImageVector? = null,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainerLow,
        border = BorderStroke(0.75.dp, colors.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(15.dp),
                    )
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            content()
        }
    }
}

@Composable
private fun MyWavePillChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    isDestructive: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val bg = when {
        selected && isDestructive -> colors.errorContainer
        selected -> colors.primaryContainer
        else -> colors.surfaceContainerHigh
    }
    val fg = when {
        selected && isDestructive -> colors.onErrorContainer
        selected -> colors.onPrimaryContainer
        else -> colors.onSurface
    }
    val border = when {
        selected && isDestructive -> colors.error.copy(alpha = 0.65f)
        selected -> colors.primary.copy(alpha = 0.65f)
        else -> colors.outlineVariant.copy(alpha = 0.5f)
    }
    Surface(
        shape = RoundedCornerShape(9.dp),
        color = bg,
        border = BorderStroke(if (selected) 1.dp else 0.75.dp, border),
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (selected) {
                Icon(
                    imageVector = if (isDestructive) Icons.Filled.Close else Icons.Filled.Check,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(13.dp),
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp),
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun isGenreSelected(option: MyWaveGenreOption, config: MyWaveConfig): Boolean {
    if (option.familyId != null && option.familyId in config.selectedGenreFamilies) return true
    if (option.rawGenreKey != null && option.rawGenreKey in config.selectedRawGenres) return true
    return false
}

private fun toggleGenre(config: MyWaveConfig, option: MyWaveGenreOption): MyWaveConfig {
    return if (option.familyId != null) {
        val next = if (option.familyId in config.selectedGenreFamilies) {
            config.selectedGenreFamilies - option.familyId
        } else {
            config.selectedGenreFamilies + option.familyId
        }
        config.copy(selectedGenreFamilies = next)
    } else if (option.rawGenreKey != null) {
        val next = if (option.rawGenreKey in config.selectedRawGenres) {
            config.selectedRawGenres - option.rawGenreKey
        } else {
            config.selectedRawGenres + option.rawGenreKey
        }
        config.copy(selectedRawGenres = next)
    } else {
        config
    }
}

private fun formatArtistChipLabel(artist: MyWaveArtistOption): String {
    val star = if (artist.isLikedArtist) "★ " else ""
    val count = if (artist.trackCount > 0) " · ${artist.trackCount}" else ""
    return "$star${artist.displayName}$count"
}

@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.audiz.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.wave.WaveCatalogOrganizer
import io.github.audiz.wave.WaveDiversityMode
import io.github.audiz.wave.WaveEngineSource
import io.github.audiz.wave.WaveGenreFamilyGroup

@Composable
internal fun WaveThemesDialogHeader(
    isCatalogLoading: Boolean,
    onRefreshCatalog: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Настройка волны",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (isCatalogLoading) {
            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            }
        } else {
            IconButton(
                onClick = onRefreshCatalog,
                modifier = Modifier.size(36.dp).pointerHoverIcon(PointerIcon.Hand),
            ) {
                Icon(Icons.Filled.Refresh, "Обновить подборки волны", modifier = Modifier.size(20.dp))
            }
        }
        IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp).pointerHoverIcon(PointerIcon.Hand)) {
            Icon(Icons.Filled.Close, "Закрыть")
        }
    }
}

@Composable
internal fun WaveSelectedFiltersBar(
    visible: Boolean,
    selectedOptions: List<WaveThemeOption>,
    isWaveLoading: Boolean,
    onRemoveOption: (WaveThemeOption) -> Unit,
    onClearAll: () -> Unit,
    onStart: () -> Unit,
) {
    AnimatedVisibility(visible = visible) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        ) {
            BoxWithConstraints(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                val isWideBar = maxWidth >= 460.dp
                val chipsRow: @Composable (Modifier) -> Unit = { rowModifier ->
                    val chipsScrollState = rememberScrollState()
                    val fadeRight = chipsScrollState.canScrollForward
                    Row(
                        modifier = rowModifier
                            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                            .drawWithContent {
                                drawContent()
                                if (fadeRight) {
                                    val fadeWidthPx = 24.dp.toPx().coerceAtMost(size.width * 0.35f)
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
                            .horizontalScroll(chipsScrollState),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        selectedOptions.forEach { option ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(role = Role.Button) { onRemoveOption(option) }
                                    .pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = option.title,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = "Убрать фильтр",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                val clearButton: @Composable () -> Unit = {
                    TextButton(
                        onClick = onClearAll,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(34.dp).pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(
                            Icons.Filled.Clear,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "Сбросить",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }

                val startButton: @Composable () -> Unit = {
                    Button(
                        onClick = onStart,
                        enabled = !isWaveLoading,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.height(34.dp).pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Запустить", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    }
                }

                if (isWideBar) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        chipsRow(Modifier.weight(1f))
                        clearButton()
                        startButton()
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        chipsRow(Modifier.fillMaxWidth())
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            clearButton()
                            startButton()
                        }
                    }
                }
            }
        }
    }
}

internal fun LazyListScope.waveGenreSection(
    category: WaveThemeCategory,
    prioritizedGenres: List<WaveThemeOption>,
    matchingGenres: List<WaveThemeOption>,
    genreFamilies: List<WaveGenreFamilyGroup>,
    selectedGenre: WaveThemeOption?,
    isSearching: Boolean,
    showAllGenres: Boolean,
    selectedFamilyId: String?,
    isWaveLoading: Boolean,
    onToggleOption: (WaveThemeOption) -> Unit,
    onSetShowAll: (Boolean) -> Unit,
    onSelectFamily: (String?) -> Unit,
) {
    if (isSearching) {
        if (matchingGenres.isEmpty()) return
        item(key = "cat_header_genre_search") {
            WaveThemesHeading("${category.title} (${matchingGenres.size})")
        }
        item(key = "cat_chips_genre_search") {
            WaveOptionFlowRow(
                options = matchingGenres,
                isWaveLoading = isWaveLoading,
                isSelected = { selectedGenre?.id == it.id },
                onOptionClick = onToggleOption,
            )
        }
        return
    }

    if (prioritizedGenres.isEmpty()) return

    if (!showAllGenres) {
        val collapsed = WaveCatalogOrganizer.buildCollapsedGenres(
            prioritizedItems = prioritizedGenres,
            selectedOption = selectedGenre,
            limit = WaveCatalogOrganizer.DEFAULT_COLLAPSED_GENRE_LIMIT,
        )
        val hiddenCount = (prioritizedGenres.size - collapsed.size).coerceAtLeast(0)
        item(key = "cat_header_genre") {
            WaveThemesHeading(category.title)
        }
        item(key = "cat_chips_genre_collapsed") {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                collapsed.forEach { option ->
                    WaveQuickActionChip(
                        title = option.title,
                        selected = selectedGenre?.id == option.id,
                        enabled = !isWaveLoading,
                        onClick = { onToggleOption(option) },
                    )
                }
                if (hiddenCount > 0) {
                    WaveQuickActionChip(
                        title = "Все жанры (+$hiddenCount)",
                        selected = false,
                        enabled = true,
                        icon = Icons.Filled.KeyboardArrowDown,
                        emphasize = true,
                        onClick = { onSetShowAll(true) },
                    )
                }
            }
        }
    } else {
        item(key = "cat_header_genre_expanded") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${category.title} (${prioritizedGenres.size})",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Surface(
                    onClick = {
                        onSetShowAll(false)
                        onSelectFamily(null)
                    },
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Filled.KeyboardArrowUp,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            "Свернуть",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        if (genreFamilies.size > 1) {
            item(key = "genre_family_tabs") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    WaveQuickActionChip(
                        title = "Все",
                        selected = selectedFamilyId == null,
                        enabled = true,
                        onClick = { onSelectFamily(null) },
                    )
                    genreFamilies.forEach { family ->
                        WaveQuickActionChip(
                            title = family.title,
                            selected = selectedFamilyId == family.id,
                            enabled = true,
                            onClick = {
                                onSelectFamily(if (selectedFamilyId == family.id) null else family.id)
                            },
                        )
                    }
                }
            }
        }

        val visibleFamilies = if (selectedFamilyId == null) {
            genreFamilies
        } else {
            genreFamilies.filter { it.id == selectedFamilyId }
        }
        visibleFamilies.forEach { family ->
            if (selectedFamilyId == null && genreFamilies.size > 1) {
                item(key = "genre_family_hdr_${family.id}") {
                    Text(
                        text = "${family.title} (${family.items.size})",
                        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            item(key = "genre_family_items_${family.id}") {
                WaveOptionFlowRow(
                    options = family.items,
                    isWaveLoading = isWaveLoading,
                    isSelected = { selectedGenre?.id == it.id },
                    onOptionClick = onToggleOption,
                )
            }
        }
    }
}

@Composable
internal fun WaveThemesSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val borderColor = if (isFocused || query.isNotEmpty()) colors.primary.copy(alpha = 0.7f) else colors.outlineVariant.copy(alpha = 0.55f)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .background(colors.surfaceContainerLow, RoundedCornerShape(12.dp))
            .border(1.dp, borderColor, RoundedCornerShape(12.dp))
            .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Filled.Search,
            contentDescription = "Поиск жанра или темы",
            tint = if (isFocused || query.isNotEmpty()) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.75f),
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            interactionSource = interactionSource,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(
                onSearch = {
                    keyboardController?.hide()
                    focusManager.clearFocus()
                },
            ),
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .focusOnlyOnTap()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape && query.isNotEmpty()) {
                        onClear()
                        true
                    } else {
                        false
                    }
                },
            decorationBox = { innerTextField ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(
                            "Поиск жанра, темы или артиста…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    innerTextField()
                }
            },
        )
        if (query.isNotEmpty()) {
            IconButton(
                onClick = onClear,
                modifier = Modifier.size(32.dp).pointerHoverIcon(PointerIcon.Hand),
            ) {
                Icon(Icons.Filled.Close, contentDescription = "Очистить поиск", modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
internal fun WaveEmptySearchState(query: String, onReset: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp, horizontal = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            Icons.Filled.Search,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.size(28.dp),
        )
        Text(
            "Ничего не найдено по запросу «$query»",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            "Попробуйте жанр на русском или английском (например: рок, lofi, драм)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        TextButton(
            onClick = onReset,
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        ) {
            Text("Сбросить поиск")
        }
    }
}

@Composable
internal fun WaveOptionFlowRow(
    options: List<WaveThemeOption>,
    isWaveLoading: Boolean,
    isSelected: (WaveThemeOption) -> Boolean,
    icon: ImageVector? = null,
    onOptionClick: (WaveThemeOption) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEach { option ->
            WaveQuickActionChip(
                title = option.title,
                selected = isSelected(option),
                enabled = !isWaveLoading,
                icon = icon,
                onClick = { onOptionClick(option) },
            )
        }
    }
}

@Composable
internal fun WaveThemesHeading(text: String) {
    Text(
        text,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun OurWaveDiversityCompactBar(
    selectedMode: WaveDiversityMode,
    onSelectMode: (WaveDiversityMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
    ) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            val stacked = maxWidth < 340.dp
            val segmentedToggle: @Composable (Boolean) -> Unit = { fillWidth ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = colors.surfaceContainerHigh,
                    modifier = if (fillWidth) Modifier.fillMaxWidth() else Modifier,
                ) {
                    Row(
                        modifier = Modifier.padding(2.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WaveDiversityMode.entries.forEach { mode ->
                            val selected = mode == selectedMode
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .then(if (fillWidth) Modifier.weight(1f) else Modifier)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (selected) colors.primaryContainer else Color.Transparent)
                                    .clickable(role = Role.RadioButton) { onSelectMode(mode) }
                                    .pointerHoverIcon(PointerIcon.Hand)
                                    .padding(horizontal = if (stacked) 6.dp else 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = mode.title,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            if (stacked) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = "Разнообразие · ИИ+",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    segmentedToggle(true)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Разнообразие · ИИ+",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    segmentedToggle(false)
                }
            }
        }
    }
}

@Composable
internal fun WaveQuickActionChip(
    title: String,
    selected: Boolean,
    enabled: Boolean,
    icon: ImageVector? = null,
    emphasize: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val bgColor = when {
        selected -> lerp(colors.surfaceContainerLow, colors.primary, 0.16f)
        emphasize -> lerp(colors.surfaceContainerLow, colors.primary, 0.08f)
        else -> colors.surfaceContainerLow
    }
    val borderColor = when {
        selected -> colors.primary.copy(alpha = 0.65f)
        emphasize -> colors.primary.copy(alpha = 0.4f)
        else -> colors.outlineVariant.copy(alpha = 0.45f)
    }
    val contentColor = when {
        selected || emphasize -> colors.primary
        else -> colors.onSurface
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.heightIn(min = 36.dp).pointerHoverIcon(PointerIcon.Hand),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(14.dp))
            }
            Text(
                text = title,
                color = contentColor,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected || emphasize) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun ActiveWaveBanner(
    title: String,
    source: WaveEngineSource,
    isLoading: Boolean,
    compact: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.primary.copy(alpha = 0.09f),
        border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.28f)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            WaveEqualizerIcon(
                color = colors.primary,
                modifier = Modifier.size(15.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = if (isLoading) "ЗАГРУЗКА ВОЛНЫ" else "СЕЙЧАС ИГРАЕТ",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 9.sp,
                        lineHeight = 11.sp,
                        letterSpacing = 0.7.sp,
                    ),
                    fontWeight = FontWeight.Bold,
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            WaveSourcePill(source = source, emphasized = true, compact = compact)
        }
    }
}

@Composable
internal fun WaveThemeItem(
    title: String,
    subtitle: String? = null,
    source: WaveEngineSource? = null,
    compact: Boolean = false,
    theme: ThematicWavePreset?,
    isWaveMode: Boolean,
    currentWaveSeeds: List<String>,
    isWaveLoading: Boolean,
    onSelect: () -> Unit,
) {
    val selected = isWaveMode && currentWaveSeeds == theme?.seeds.orEmpty()
    val colors = MaterialTheme.colorScheme
    val accent = colors.primary
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = !isWaveLoading, role = Role.Button, onClick = onSelect)
            .pointerHoverIcon(PointerIcon.Hand),
        shape = RoundedCornerShape(10.dp),
        color = if (selected) accent.copy(alpha = 0.13f) else colors.surfaceVariant.copy(alpha = 0.4f),
        border = if (selected) BorderStroke(1.dp, accent.copy(alpha = 0.35f)) else null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = if (subtitle != null) 7.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Icon(
                Icons.Filled.Waves,
                contentDescription = null,
                tint = if (selected) accent else colors.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = title,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 18.sp),
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (source != null) {
                        WaveSourcePill(source = source, emphasized = selected, compact = compact)
                    }
                }
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                if (selected) Icons.Filled.Check else Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = if (selected) accent else colors.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

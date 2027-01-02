package io.github.audiz.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.wave.WaveCatalogOrganizer
import io.github.audiz.wave.WaveDiversityMode
import io.github.audiz.wave.WaveEngineSource
import io.github.audiz.wave.WaveGenreFamilyGroup
import io.github.audiz.wave.WaveManager
import io.github.audiz.wave.WaveTitleFormatter

internal data class WaveThemesUiState(
    val recentThematicWaves: List<ThematicWavePreset>,
    val personalWaveStations: List<WaveThemeOption>,
    val suggestedWaveArtists: List<WaveThemeOption>,
    val currentWaveTrackCandidate: WaveThemeOption?,
    val waveCategories: List<WaveThemeCategory>,
    val currentWaveTitle: String? = null,
    val currentWaveSeeds: List<String>,
    val activeWaveSource: WaveEngineSource = WaveEngineSource.YANDEX,
    val isYouTubeEnabled: Boolean = false,
    val hasYandexAccessToken: Boolean = false,
    val isRemoteWaveActive: Boolean = false,
    val waveDiversityMode: WaveDiversityMode = WaveDiversityMode.AUTO,
    val isWaveMode: Boolean,
    val isWaveLoading: Boolean,
    val isWaveCatalogLoading: Boolean,
    val canLoadCatalog: Boolean,
    val genreAffinity: Map<String, Int>,
)

internal data class WaveThemesActions(
    val onLoadCatalog: (forceRefresh: Boolean) -> Unit,
    val onStartThematicWave: (title: String, seeds: List<String>) -> Unit,
    val onSelectWaveTheme: (ThematicWavePreset?) -> Unit,
    val onSaveWaveDiversityMode: (WaveDiversityMode) -> Unit = {},
)

@Composable
internal fun WaveThemesDialog(
    state: WaveThemesUiState,
    actions: WaveThemesActions,
    onDismiss: () -> Unit,
) {
    val categories = state.waveCategories
    val listState = rememberLazyListState()

    var searchQuery by remember { mutableStateOf("") }
    var showAllGenres by remember { mutableStateOf(false) }
    var selectedGenreFamilyId by remember { mutableStateOf<String?>(null) }

    val selectedByCategory = remember { mutableStateMapOf<String, WaveThemeOption>() }
    LaunchedEffect(Unit) {
        if (state.personalWaveStations.isEmpty() && state.canLoadCatalog) {
            actions.onLoadCatalog(false)
        }
    }
    LaunchedEffect(state.currentWaveSeeds, categories) {
        if (selectedByCategory.isEmpty() && state.currentWaveSeeds.isNotEmpty()) {
            val activeSeedSet = state.currentWaveSeeds.toSet()
            for (cat in categories) {
                val match = cat.items.firstOrNull { opt -> opt.seeds.all { it in activeSeedSet } }
                if (match != null) selectedByCategory[cat.id] = match
            }
        }
    }

    val trimmedQuery = searchQuery.trim()
    val isSearching = trimmedQuery.isNotEmpty()
    LaunchedEffect(trimmedQuery) {
        if (trimmedQuery.isNotEmpty()) {
            listState.scrollToItem(0)
        }
    }

    val coreGenreSeeds = remember { WaveManager.ALL_STYLE_PRESETS.flatMap { it.seeds } }
    val prioritizedGenres = remember(categories, state.genreAffinity) {
        val rawGenres = categories.firstOrNull { it.id == "genre" }?.items.orEmpty()
        WaveCatalogOrganizer.prioritizeGenres(rawGenres, state.genreAffinity, coreGenreSeeds)
    }
    val genreFamilies = remember(prioritizedGenres) {
        WaveCatalogOrganizer.groupGenresByFamily(prioritizedGenres)
    }
    LaunchedEffect(genreFamilies) {
        if (selectedGenreFamilyId != null && genreFamilies.none { it.id == selectedGenreFamilyId }) {
            selectedGenreFamilyId = null
        }
    }

    val canShowOnlineOurWave = state.isYouTubeEnabled || state.hasYandexAccessToken
    val ourWaveOptions = remember(canShowOnlineOurWave) {
        buildOurWaveOptions(canShowOnlineOurWave)
    }
    val filtered = remember(state, prioritizedGenres, ourWaveOptions, trimmedQuery) {
        buildWaveThemesFilteredContent(state, prioritizedGenres, ourWaveOptions, trimmedQuery)
    }

    val selectedOptions = remember(categories, selectedByCategory.toMap()) {
        WaveTitleFormatter.sortOptionsSemantically(categories.mapNotNull { selectedByCategory[it.id] })
    }
    val combinedSeeds = remember(selectedOptions) {
        selectedOptions.flatMap { it.seeds }.distinct()
    }
    val combinedTitle = remember(selectedOptions) {
        selectedOptions.joinToString(" • ") { it.title }
    }

    BackHandler(onBack = onDismiss)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val compact = maxWidth < 540.dp
            val isShortWindow = maxHeight < 520.dp
            Card(
                modifier = Modifier
                    .padding(if (isShortWindow) 6.dp else 10.dp)
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .heightIn(max = 700.dp)
                    .fillMaxHeight(if (isShortWindow) 0.98f else 0.92f),
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(Modifier.fillMaxSize().padding(if (compact || isShortWindow) 10.dp else 14.dp)) {
                    WaveThemesDialogHeader(
                        isCatalogLoading = state.isWaveCatalogLoading,
                        onRefreshCatalog = { actions.onLoadCatalog(true) },
                        onDismiss = onDismiss,
                    )
                    Spacer(Modifier.height(4.dp))

                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        LazyColumn(
                            Modifier.fillMaxSize().padding(end = 6.dp),
                            state = listState,
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            waveTopBannerOrSearchSection(
                                state = state,
                                categories = categories,
                                isSearching = isSearching,
                                searchQuery = searchQuery,
                                compact = compact,
                                onQueryChange = { searchQuery = it },
                                onClearQuery = { searchQuery = "" },
                            )

                            if (!filtered.hasAnySearchResult) {
                                item(key = "empty_search") {
                                    WaveEmptySearchState(
                                        query = trimmedQuery,
                                        onReset = { searchQuery = "" },
                                    )
                                }
                            } else {
                                waveQuickStreamsSection(
                                    state = state,
                                    filtered = filtered,
                                    categories = categories,
                                    isSearching = isSearching,
                                    compact = compact,
                                    actions = actions,
                                    onDismiss = onDismiss,
                                )

                                if (!isSearching && filtered.hasYandexCatalogSearch) {
                                    item(key = "yandex_search_bar", contentType = "search_bar") {
                                        WaveThemesSearchBar(
                                            query = searchQuery,
                                            onQueryChange = { searchQuery = it },
                                            onClear = { searchQuery = "" },
                                            modifier = Modifier.padding(top = 6.dp),
                                        )
                                    }
                                }

                                waveDiscoverySections(
                                    state = state,
                                    filtered = filtered,
                                    categories = categories,
                                    prioritizedGenres = prioritizedGenres,
                                    genreFamilies = genreFamilies,
                                    selectedByCategory = selectedByCategory,
                                    isSearching = isSearching,
                                    showAllGenres = showAllGenres,
                                    selectedGenreFamilyId = selectedGenreFamilyId,
                                    actions = actions,
                                    onDismiss = onDismiss,
                                    onSetShowAllGenres = { showAllGenres = it },
                                    onSelectGenreFamily = { selectedGenreFamilyId = it },
                                )
                            }
                        }
                        PlatformScrollbar(listState, Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    }

                    WaveSelectedFiltersBar(
                        visible = combinedSeeds.isNotEmpty(),
                        selectedOptions = selectedOptions,
                        isWaveLoading = state.isWaveLoading,
                        onRemoveOption = { option ->
                            val mapKey = selectedByCategory.entries
                                .firstOrNull { it.value.id == option.id }
                                ?.key
                                ?: option.categoryId
                            selectedByCategory.remove(mapKey)
                        },
                        onClearAll = { selectedByCategory.clear() },
                        onStart = {
                            actions.onStartThematicWave(combinedTitle, combinedSeeds)
                            onDismiss()
                        },
                    )
                }
            }
        }
    }
}

private fun LazyListScope.waveTopBannerOrSearchSection(
    state: WaveThemesUiState,
    categories: List<WaveThemeCategory>,
    isSearching: Boolean,
    searchQuery: String,
    compact: Boolean,
    onQueryChange: (String) -> Unit,
    onClearQuery: () -> Unit,
) {
    if (isSearching) {
        item(key = "yandex_search_bar", contentType = "search_bar") {
            WaveThemesSearchBar(
                query = searchQuery,
                onQueryChange = onQueryChange,
                onClear = onClearQuery,
                modifier = Modifier.padding(top = 0.dp),
            )
        }
        return
    }
    item(key = "subtitle") {
        Text(
            "Запустите готовый поток или соберите свой из фильтров",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (state.isWaveMode) {
        item(key = "active_wave") {
            val activeWaveName = remember(state.currentWaveTitle, state.currentWaveSeeds, categories) {
                resolveActiveWaveBannerTitle(state.currentWaveTitle, state.currentWaveSeeds, categories)
            }
            ActiveWaveBanner(
                title = activeWaveName,
                source = state.activeWaveSource,
                isLoading = state.isWaveLoading,
                compact = compact,
            )
        }
    }
}

private fun LazyListScope.waveQuickStreamsSection(
    state: WaveThemesUiState,
    filtered: WaveThemesFilteredContent,
    categories: List<WaveThemeCategory>,
    isSearching: Boolean,
    compact: Boolean,
    actions: WaveThemesActions,
    onDismiss: () -> Unit,
) {
    fun displaySourceFor(seeds: List<String>, isSelected: Boolean): WaveEngineSource =
        if (isSelected) {
            state.activeWaveSource
        } else {
            resolveDisplayWaveSource(seeds, state.isYouTubeEnabled, state.hasYandexAccessToken)
        }

    if (filtered.visibleOurWaveOptions.isNotEmpty()) {
        item(key = "our_wave_header") {
            WaveThemesHeading(
                when {
                    state.isYouTubeEnabled && state.hasYandexAccessToken -> "Наша Волна · Яндекс, YouTube и диск"
                    state.isYouTubeEnabled -> "Наша Волна · YouTube и диск"
                    state.hasYandexAccessToken -> "Наша Волна · Яндекс и диск"
                    else -> "Офлайн-волна · диск"
                }
            )
        }
        items(filtered.visibleOurWaveOptions, key = { "our_${it.id}" }) { option ->
            val preset = ThematicWavePreset(option.title, option.seeds, option.subtitle)
            val isSelected = state.isWaveMode && state.currentWaveSeeds == option.seeds
            WaveThemeItem(
                title = option.title,
                subtitle = option.subtitle,
                source = displaySourceFor(option.seeds, isSelected),
                compact = compact,
                theme = preset,
                isWaveMode = state.isWaveMode,
                currentWaveSeeds = state.currentWaveSeeds,
                isWaveLoading = state.isWaveLoading,
                onSelect = {
                    actions.onStartThematicWave(option.title, option.seeds)
                    onDismiss()
                },
            )
        }
        if (!isSearching && state.isRemoteWaveActive) {
            item(key = "our_wave_diversity_bar") {
                OurWaveDiversityCompactBar(
                    selectedMode = state.waveDiversityMode,
                    onSelectMode = actions.onSaveWaveDiversityMode,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }

    if (filtered.showPersonalRow || filtered.visibleCurrentTrack != null) {
        item(key = "yandex_wave_header") { WaveThemesHeading("Яндекс Музыка") }
    }

    if (filtered.showPersonalRow) {
        item(key = "personal") {
            WaveThemeItem(
                title = "Персональная",
                subtitle = "Под ваш вкус",
                source = WaveEngineSource.YANDEX,
                compact = compact,
                theme = null,
                isWaveMode = state.isWaveMode,
                currentWaveSeeds = state.currentWaveSeeds,
                isWaveLoading = state.isWaveLoading,
                onSelect = {
                    actions.onSelectWaveTheme(null)
                    onDismiss()
                },
            )
        }
    }

    val currentTrack = filtered.visibleCurrentTrack
    if (currentTrack != null) {
        item(key = "current_track_wave") {
            val trackTheme = ThematicWavePreset(currentTrack.title, currentTrack.seeds, currentTrack.subtitle)
            val isSelected = state.isWaveMode && state.currentWaveSeeds == currentTrack.seeds
            WaveThemeItem(
                title = currentTrack.title,
                subtitle = currentTrack.subtitle,
                source = displaySourceFor(currentTrack.seeds, isSelected),
                compact = compact,
                theme = trackTheme,
                isWaveMode = state.isWaveMode,
                currentWaveSeeds = state.currentWaveSeeds,
                isWaveLoading = state.isWaveLoading,
                onSelect = {
                    actions.onSelectWaveTheme(trackTheme)
                    onDismiss()
                },
            )
        }
    }

    if (filtered.visibleRecent.isNotEmpty()) {
        item(key = "recent_header") { WaveThemesHeading("Недавно слушали") }
        items(filtered.visibleRecent, key = { "recent_${it.seeds.joinToString()}" }) { theme ->
            val display = WaveTitleFormatter.format(theme.title, theme.seeds, categories)
            val isSelected = state.isWaveMode && state.currentWaveSeeds == theme.seeds
            WaveThemeItem(
                title = display.compactTitle,
                subtitle = display.fullTitle.takeIf { display.tags.size > 1 },
                source = displaySourceFor(theme.seeds, isSelected),
                compact = compact,
                theme = theme,
                isWaveMode = state.isWaveMode,
                currentWaveSeeds = state.currentWaveSeeds,
                isWaveLoading = state.isWaveLoading,
                onSelect = {
                    actions.onSelectWaveTheme(theme)
                    onDismiss()
                },
            )
        }
    }
}

private fun LazyListScope.waveDiscoverySections(
    state: WaveThemesUiState,
    filtered: WaveThemesFilteredContent,
    categories: List<WaveThemeCategory>,
    prioritizedGenres: List<WaveThemeOption>,
    genreFamilies: List<WaveGenreFamilyGroup>,
    selectedByCategory: MutableMap<String, WaveThemeOption>,
    isSearching: Boolean,
    showAllGenres: Boolean,
    selectedGenreFamilyId: String?,
    actions: WaveThemesActions,
    onDismiss: () -> Unit,
    onSetShowAllGenres: (Boolean) -> Unit,
    onSelectGenreFamily: (String?) -> Unit,
) {
    if (filtered.visiblePersonalStations.isNotEmpty()) {
        item(key = "dashboard_header") { WaveThemesHeading("Подобрано для вас") }
        item(key = "dashboard_chips") {
            WaveOptionFlowRow(
                options = filtered.visiblePersonalStations,
                icon = Icons.Filled.AutoAwesome,
                isWaveLoading = state.isWaveLoading,
                isSelected = { state.isWaveMode && state.currentWaveSeeds == it.seeds },
                onOptionClick = { station ->
                    actions.onStartThematicWave(station.title, station.seeds)
                    onDismiss()
                },
            )
        }
    }

    if (filtered.visibleArtistWaves.isNotEmpty()) {
        item(key = "artists_header") { WaveThemesHeading("По вашим артистам") }
        item(key = "artists_chips") {
            WaveOptionFlowRow(
                options = filtered.visibleArtistWaves,
                icon = Icons.Filled.Person,
                isWaveLoading = state.isWaveLoading,
                isSelected = { state.isWaveMode && state.currentWaveSeeds == it.seeds },
                onOptionClick = { artistWave ->
                    actions.onStartThematicWave(artistWave.title, artistWave.seeds)
                    onDismiss()
                },
            )
        }
    }

    categories.forEach { category ->
        if (category.id == "genre") {
            waveGenreSection(
                category = category,
                prioritizedGenres = prioritizedGenres,
                matchingGenres = filtered.matchingGenres,
                genreFamilies = genreFamilies,
                selectedGenre = selectedByCategory["genre"],
                isSearching = isSearching,
                showAllGenres = showAllGenres,
                selectedFamilyId = selectedGenreFamilyId,
                isWaveLoading = state.isWaveLoading,
                onToggleOption = { option -> toggleCategoryOption(selectedByCategory, category.id, option) },
                onSetShowAll = onSetShowAllGenres,
                onSelectFamily = onSelectGenreFamily,
            )
        } else {
            val items = filtered.visibleNonGenreByCatId[category.id].orEmpty()
            if (items.isNotEmpty()) {
                item(key = "cat_header_${category.id}") {
                    WaveThemesHeading(category.title)
                }
                item(key = "cat_chips_${category.id}") {
                    val activeInCategory = selectedByCategory[category.id]
                    WaveOptionFlowRow(
                        options = items,
                        isWaveLoading = state.isWaveLoading,
                        isSelected = { activeInCategory?.id == it.id },
                        onOptionClick = { option -> toggleCategoryOption(selectedByCategory, category.id, option) },
                    )
                }
            }
        }
    }
}

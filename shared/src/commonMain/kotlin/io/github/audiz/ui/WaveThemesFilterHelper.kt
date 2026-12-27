package io.github.audiz.ui

import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.wave.OurWaveSeeds
import io.github.audiz.wave.WaveCatalogOrganizer
import io.github.audiz.wave.WaveEngineSource
import io.github.audiz.wave.WaveTitleFormatter
import io.github.audiz.wave.resolveWaveEngineSource

internal data class WaveThemesFilteredContent(
    val visibleRecent: List<ThematicWavePreset>,
    val visiblePersonalStations: List<WaveThemeOption>,
    val visibleArtistWaves: List<WaveThemeOption>,
    val showPersonalRow: Boolean,
    val visibleCurrentTrack: WaveThemeOption?,
    val visibleOurWaveOptions: List<WaveThemeOption>,
    val visibleNonGenreByCatId: Map<String, List<WaveThemeOption>>,
    val matchingGenres: List<WaveThemeOption>,
    val hasAnySearchResult: Boolean,
    val hasYandexCatalogSearch: Boolean,
)

internal fun resolveDisplayWaveSource(
    seeds: List<String>,
    isYouTubeEnabled: Boolean,
    hasYandexAccessToken: Boolean,
): WaveEngineSource {
    val resolved = resolveWaveEngineSource(seeds)
    return if (resolved == WaveEngineSource.OUR_YOUTUBE && !isYouTubeEnabled && hasYandexAccessToken) {
        WaveEngineSource.OUR_MICROAI
    } else {
        resolved
    }
}

internal fun buildOurWaveOptions(canShowOnlineOurWave: Boolean): List<WaveThemeOption> =
    OurWaveSeeds.PRESETS
        .filter { canShowOnlineOurWave || resolveWaveEngineSource(it.seeds) != WaveEngineSource.OUR_YOUTUBE }
        .map { preset ->
            WaveThemeOption(
                id = preset.seeds.first(),
                title = preset.title,
                seeds = preset.seeds,
                categoryId = "our_wave",
                subtitle = preset.subTitle,
                isPersonal = true,
            )
        }

internal fun buildWaveThemesFilteredContent(
    state: WaveThemesUiState,
    prioritizedGenres: List<WaveThemeOption>,
    ourWaveOptions: List<WaveThemeOption>,
    trimmedQuery: String,
): WaveThemesFilteredContent {
    val isSearching = trimmedQuery.isNotEmpty()
    val canShowOnlineOurWave = state.isYouTubeEnabled || state.hasYandexAccessToken
    val recent = state.recentThematicWaves.take(3)
    val recentSeeds = recent.map { it.seeds }.toSet()
    val personalStations = state.personalWaveStations.filterNot { it.seeds in recentSeeds }
    val artistWaves = state.suggestedWaveArtists

    val allowedRecent = if (canShowOnlineOurWave) {
        recent
    } else {
        recent.filter { resolveWaveEngineSource(it.seeds) != WaveEngineSource.OUR_YOUTUBE }
    }
    val visibleRecent = if (!isSearching) {
        allowedRecent
    } else {
        allowedRecent.filter { WaveCatalogOrganizer.matchesQuery(it, trimmedQuery) }
    }
    val visiblePersonalStations = if (!isSearching) {
        personalStations
    } else {
        filterAndRankOptions(personalStations, trimmedQuery)
    }
    val visibleArtistWaves = if (!isSearching) {
        artistWaves
    } else {
        filterAndRankOptions(artistWaves, trimmedQuery)
    }
    val showPersonalRow = !isSearching || WaveCatalogOrganizer.matchScore(
        title = "Персональная",
        subtitle = "Под ваш вкус",
        seeds = listOf("personal", "user:onyourwave"),
        query = trimmedQuery,
    ) > 0
    val visibleCurrentTrack = state.currentWaveTrackCandidate?.takeIf {
        (canShowOnlineOurWave || resolveWaveEngineSource(it.seeds) != WaveEngineSource.OUR_YOUTUBE) &&
            (!isSearching || WaveCatalogOrganizer.matchesQuery(it, trimmedQuery))
    }
    val visibleOurWaveOptions = if (trimmedQuery.isEmpty()) {
        ourWaveOptions
    } else {
        filterAndRankOptions(ourWaveOptions, trimmedQuery)
    }
    val visibleNonGenreByCatId = state.waveCategories
        .filter { it.id != "genre" }
        .associate { cat ->
            val items = if (!isSearching) cat.items else filterAndRankOptions(cat.items, trimmedQuery)
            cat.id to items
        }
    val matchingGenres = if (!isSearching) {
        prioritizedGenres
    } else {
        filterAndRankOptions(prioritizedGenres, trimmedQuery)
    }
    val hasAnySearchResult = !isSearching ||
        showPersonalRow ||
        visibleOurWaveOptions.isNotEmpty() ||
        visibleCurrentTrack != null ||
        visibleRecent.isNotEmpty() ||
        visiblePersonalStations.isNotEmpty() ||
        visibleArtistWaves.isNotEmpty() ||
        visibleNonGenreByCatId.values.any { it.isNotEmpty() } ||
        matchingGenres.isNotEmpty()
    val hasYandexCatalogSearch = state.waveCategories.isNotEmpty() ||
        personalStations.isNotEmpty() ||
        artistWaves.isNotEmpty() ||
        isSearching

    return WaveThemesFilteredContent(
        visibleRecent = visibleRecent,
        visiblePersonalStations = visiblePersonalStations,
        visibleArtistWaves = visibleArtistWaves,
        showPersonalRow = showPersonalRow,
        visibleCurrentTrack = visibleCurrentTrack,
        visibleOurWaveOptions = visibleOurWaveOptions,
        visibleNonGenreByCatId = visibleNonGenreByCatId,
        matchingGenres = matchingGenres,
        hasAnySearchResult = hasAnySearchResult,
        hasYandexCatalogSearch = hasYandexCatalogSearch,
    )
}

internal fun resolveActiveWaveBannerTitle(
    currentWaveTitle: String?,
    currentWaveSeeds: List<String>,
    categories: List<WaveThemeCategory>,
): String {
    if (currentWaveSeeds.isEmpty()) return "Персональная"
    return WaveTitleFormatter.format(currentWaveTitle, currentWaveSeeds, categories)
        .compactTitle
        .ifBlank { currentWaveTitle?.takeIf { it.isNotBlank() } ?: "Персональная" }
}

internal fun filterAndRankOptions(options: List<WaveThemeOption>, query: String): List<WaveThemeOption> {
    if (query.isBlank()) return options
    return options.withIndex()
        .mapNotNull { indexed ->
            val score = WaveCatalogOrganizer.matchScore(indexed.value, query)
            if (score > 0) Triple(score, indexed.index, indexed.value) else null
        }
        .sortedWith(compareByDescending<Triple<Int, Int, WaveThemeOption>> { it.first }.thenBy { it.second })
        .map { it.third }
}

internal fun toggleCategoryOption(
    selectedByCategory: MutableMap<String, WaveThemeOption>,
    categoryId: String,
    option: WaveThemeOption,
) {
    if (selectedByCategory[categoryId]?.id == option.id) {
        selectedByCategory.remove(categoryId)
    } else {
        selectedByCategory[categoryId] = option
    }
}

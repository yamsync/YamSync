package io.github.audiz.wave

import io.github.audiz.AppConfigKeys
import io.github.audiz.loadAppConfig
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.saveAppConfig
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.ai.AiWaveSessionContext
import io.github.audiz.wave.ai.PersistedAiWaveContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class WavePresetHistoryStore(
    private val loadConfig: (String) -> String? = ::loadAppConfig,
    private val saveConfig: (String, String) -> Unit = ::saveAppConfig,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun selectDefaultThematicWaves(recentThematicWaves: List<ThematicWavePreset>): List<ThematicWavePreset> {
        val available = ALL_STYLE_PRESETS.filterNot { preset ->
            recentThematicWaves.any { it.title.equals(preset.title, ignoreCase = true) || it.seeds == preset.seeds }
        }
        return available.shuffled().take(MAX_RECENT_WAVES)
    }

    fun buildQuickWaveChips(
        recentThematicWaves: List<ThematicWavePreset>,
        personalWaveStations: List<WaveThemeOption>,
        waveCategories: List<WaveThemeCategory>,
        defaultThematicWaves: List<ThematicWavePreset>,
        artistWaves: List<WaveThemeOption> = emptyList(),
        limit: Int = 4,
        includeOnlineOurWave: Boolean = true,
    ): List<ThematicWavePreset> {
        val result = mutableListOf<ThematicWavePreset>()
        val seenSeeds = mutableSetOf<List<String>>()
        fun addUnique(preset: ThematicWavePreset): Boolean {
            if (preset.seeds.isEmpty() || !seenSeeds.add(preset.seeds)) return false
            if (!includeOnlineOurWave && resolveWaveEngineSource(preset.seeds) == WaveEngineSource.OUR_YOUTUBE) return false
            result.add(preset)
            return result.size >= limit
        }

        for (recent in recentThematicWaves.take(2)) {
            if (addUnique(recent)) return result
        }
        personalWaveStations.firstOrNull()?.let { station ->
            if (addUnique(ThematicWavePreset(station.title, station.seeds, station.subtitle))) return result
        }
        waveCategories.firstOrNull { it.id == "diversity" || it.id == "mood" }?.items?.firstOrNull()?.let { option ->
            if (addUnique(ThematicWavePreset(option.title, option.seeds, option.subtitle))) return result
        }
        artistWaves.firstOrNull()?.let { artist ->
            if (addUnique(ThematicWavePreset(artist.title, artist.seeds, artist.subtitle))) return result
        }
        for (station in personalWaveStations.drop(1)) {
            if (addUnique(ThematicWavePreset(station.title, station.seeds, station.subtitle))) return result
        }
        for (cat in waveCategories.filter { it.id != "genre" }) {
            for (opt in cat.items) {
                if (addUnique(ThematicWavePreset(opt.title, opt.seeds, opt.subtitle))) return result
            }
        }
        for (preset in defaultThematicWaves) {
            if (addUnique(preset)) return result
        }
        return result
    }

    fun persistAiWaveContext(seed: String, ctx: AiWaveSessionContext) {
        if (seed.isBlank()) return
        try {
            saveConfig(
                AppConfigKeys.LAST_AI_WAVE_CONTEXT,
                json.encodeToString(PersistedAiWaveContext.from(seed, ctx)),
            )
        } catch (e: Throwable) {
            AppLogger.w("WaveManager", "Не удалось сохранить контекст ИИ-волны: ${e.message}")
        }
    }

    fun restorePersistedAiWaveContext(seed: String): AiWaveSessionContext? {
        if (seed.isBlank()) return null
        val raw = loadConfig(AppConfigKeys.LAST_AI_WAVE_CONTEXT)?.takeIf { it.isNotBlank() } ?: return null
        return try {
            json.decodeFromString<PersistedAiWaveContext>(raw)
                .takeIf { it.seed == seed }
                ?.toSessionContext()
        } catch (_: Throwable) {
            null
        }
    }

    fun loadSavedWaveStyle(): ThematicWavePreset? {
        return try {
            val jsonStr = loadConfig(AppConfigKeys.LAST_WAVE_STYLE)
            if (!jsonStr.isNullOrBlank()) {
                json.decodeFromString<ThematicWavePreset>(jsonStr)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun saveWaveStyle(title: String?, seeds: List<String>, logError: Boolean = true) {
        if (seeds.isEmpty()) return
        try {
            val displayTitle = title?.takeIf { it.isNotBlank() } ?: "Моя Волна"
            saveConfig(AppConfigKeys.LAST_WAVE_STYLE, json.encodeToString(ThematicWavePreset(displayTitle, seeds)))
        } catch (e: Throwable) {
            if (logError) {
                AppLogger.e("WaveManager", "Ошибка сохранения последнего стиля волны: ${e.message}", e)
            }
        }
    }

    fun clearSavedWaveStyle() {
        try {
            saveConfig(AppConfigKeys.LAST_WAVE_STYLE, "")
        } catch (_: Throwable) {
        }
    }

    fun loadRecentThematicWaves(): List<ThematicWavePreset> {
        return try {
            val jsonStr = loadConfig(AppConfigKeys.RECENT_THEMATIC_WAVES)
            if (!jsonStr.isNullOrBlank()) {
                json.decodeFromString<List<ThematicWavePreset>>(jsonStr).take(MAX_RECENT_WAVES)
            } else {
                emptyList()
            }
        } catch (e: Throwable) {
            AppLogger.e("WaveManager", "Ошибка загрузки недавних волн: ${e.message}", e)
            emptyList()
        }
    }

    fun recordThematicWave(
        title: String?,
        seeds: List<String>,
        currentRecent: List<ThematicWavePreset>,
    ): List<ThematicWavePreset> {
        if (seeds.isEmpty()) return currentRecent
        val displayTitle = title?.takeIf { it.isNotBlank() } ?: "Моя Волна"
        val entry = ThematicWavePreset(displayTitle, seeds)
        val filtered = currentRecent.filterNot { it.seeds == seeds || it.title == displayTitle }
        val updated = (listOf(entry) + filtered).take(MAX_RECENT_WAVES)
        try {
            saveConfig(AppConfigKeys.RECENT_THEMATIC_WAVES, json.encodeToString(updated))
        } catch (e: Throwable) {
            AppLogger.e("WaveManager", "Ошибка сохранения недавних волн: ${e.message}", e)
        }
        return updated
    }

    companion object {
        private const val MAX_RECENT_WAVES = 3

        val ALL_STYLE_PRESETS: List<ThematicWavePreset> = listOf(
            ThematicWavePreset("Рок", listOf("genre:rock")),
            ThematicWavePreset("Поп", listOf("genre:pop")),
            ThematicWavePreset("Поп-рок", listOf("genre:pop-rock")),
            ThematicWavePreset("Хип-хоп", listOf("genre:rap")),
            ThematicWavePreset("Электроника", listOf("genre:electronic")),
            ThematicWavePreset("Метал", listOf("genre:metal")),
            ThematicWavePreset("Джаз", listOf("genre:jazz")),
            ThematicWavePreset("Инди", listOf("genre:indie")),
            ThematicWavePreset("Панк", listOf("genre:punk")),
            ThematicWavePreset("Lo-Fi", listOf("genre:lofi")),
            ThematicWavePreset("Классика", listOf("genre:classical")),
            ThematicWavePreset("R&B", listOf("genre:rnb")),
            ThematicWavePreset("Фолк", listOf("genre:folk")),
            ThematicWavePreset("Саундтреки", listOf("genre:soundtrack")),
            ThematicWavePreset("Диско", listOf("genre:disco")),
            ThematicWavePreset("Блюз", listOf("genre:blues")),
            ThematicWavePreset("Альтернатива", listOf("genre:alternative")),
            ThematicWavePreset("Эмбиент", listOf("genre:ambient")),
            ThematicWavePreset("Регги", listOf("genre:reggae")),
            ThematicWavePreset("Синти-поп", listOf("genre:synthpop")),
            ThematicWavePreset("Фанк", listOf("genre:funk")),
        )

        val LOCAL_FALLBACK_CATEGORIES: List<WaveThemeCategory> = listOf(
            WaveThemeCategory(
                id = "diversity",
                title = "Характер",
                items = listOf(
                    WaveThemeOption("diversity:discover", "Незнакомое", listOf("diversity:discover"), "diversity"),
                    WaveThemeOption("diversity:favorite", "Любимое", listOf("diversity:favorite"), "diversity"),
                    WaveThemeOption("diversity:popular", "Популярное", listOf("diversity:popular"), "diversity"),
                ),
            ),
            WaveThemeCategory(
                id = "mood",
                title = "Настроение",
                items = listOf(
                    WaveThemeOption("mood:active", "Бодрое", listOf("mood:active"), "mood"),
                    WaveThemeOption("mood:calm", "Спокойное", listOf("mood:calm"), "mood"),
                    WaveThemeOption("mood:fun", "Весёлое", listOf("mood:fun"), "mood"),
                    WaveThemeOption("mood:sad", "Грустное", listOf("mood:sad"), "mood"),
                ),
            ),
            WaveThemeCategory(
                id = "language",
                title = "Язык",
                items = listOf(
                    WaveThemeOption("language:russian", "На русском", listOf("language:russian"), "language"),
                    WaveThemeOption("language:not-russian", "Иностранное", listOf("language:not-russian"), "language"),
                ),
            ),
            WaveThemeCategory(
                id = "genre",
                title = "Жанры",
                items = ALL_STYLE_PRESETS.map { preset ->
                    WaveThemeOption(
                        id = preset.seeds.joinToString(","),
                        title = preset.title,
                        seeds = preset.seeds,
                        categoryId = "genre",
                        subtitle = preset.subTitle,
                    )
                },
            ),
        )
    }
}

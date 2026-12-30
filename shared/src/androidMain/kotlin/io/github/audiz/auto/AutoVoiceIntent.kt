package io.github.audiz.auto

import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption

internal sealed interface AutoVoiceTarget {
    data object DefaultWave : AutoVoiceTarget
    data object OurPersonalWave : AutoVoiceTarget
    data object OurDiscoverWave : AutoVoiceTarget
    data object OurOfflineWave : AutoVoiceTarget
    data object OurLibraryWave : AutoVoiceTarget
    data object Likes : AutoVoiceTarget
    data object History : AutoVoiceTarget
    data object Downloaded : AutoVoiceTarget
    data class WaveOption(val option: WaveThemeOption) : AutoVoiceTarget
}

internal object AutoVoiceIntentMatcher {
    fun matchBuiltIn(
        rawQuery: String,
        waveCategories: List<WaveThemeCategory>,
    ): AutoVoiceTarget? {
        val q = rawQuery.trim().lowercase().replace('ё', 'е')
        if (q.isEmpty()) return null

        return when {
            q in OFFLINE_WAVE_ALIASES -> AutoVoiceTarget.OurOfflineWave
            q in DISCOVER_WAVE_ALIASES -> AutoVoiceTarget.OurDiscoverWave
            q in LIBRARY_WAVE_ALIASES -> AutoVoiceTarget.OurLibraryWave
            q in OUR_WAVE_ALIASES -> AutoVoiceTarget.OurPersonalWave
            q in DEFAULT_WAVE_ALIASES -> AutoVoiceTarget.DefaultWave
            q in LIKES_ALIASES -> AutoVoiceTarget.Likes
            q in HISTORY_ALIASES -> AutoVoiceTarget.History
            q in DOWNLOADED_ALIASES -> AutoVoiceTarget.Downloaded
            else -> matchWaveOption(q, waveCategories)
        }
    }

    private fun matchWaveOption(
        normalizedQuery: String,
        categories: List<WaveThemeCategory>,
    ): AutoVoiceTarget.WaveOption? {
        val stripped = normalizedQuery
            .removePrefix("волна ")
            .removePrefix("моя волна ")
            .removePrefix("включи ")
            .removePrefix("включить ")
            .removePrefix("play ")
            .trim()
        if (stripped.length < 2) return null

        for (category in categories) {
            for (option in category.items) {
                val titleNorm = option.title.trim().lowercase().replace('ё', 'е')
                if (titleNorm == stripped || titleNorm == normalizedQuery) {
                    return AutoVoiceTarget.WaveOption(option)
                }
            }
        }
        return null
    }

    private val DEFAULT_WAVE_ALIASES = setOf(
        "моя волна",
        "волна",
        "включи мою волну",
        "my wave",
        "wave",
        "радио",
        "поток",
    )
    private val OUR_WAVE_ALIASES = setOf(
        "наша волна",
        "волна плюс",
        "моя волна плюс",
        "our wave",
    )
    private val OFFLINE_WAVE_ALIASES = setOf(
        "офлайн волна",
        "оффлайн волна",
        "офлайн-волна",
        "оффлайн-волна",
        "offline wave",
    )
    private val DISCOVER_WAVE_ALIASES = setOf(
        "открытия",
        "волна открытий",
        "новое",
        "discover",
    )
    private val LIBRARY_WAVE_ALIASES = setOf(
        "только мое",
        "мое",
        "моя музыка",
        "my library",
    )
    private val LIKES_ALIASES = setOf(
        "мне нравится",
        "избранное",
        "любимые",
        "любимые треки",
        "лайки",
        "favorites",
        "favourites",
        "liked",
        "liked songs",
    )
    private val HISTORY_ALIASES = setOf(
        "история",
        "история прослушиваний",
        "недавние",
        "history",
        "recent",
    )
    private val DOWNLOADED_ALIASES = setOf(
        "загруженная музыка",
        "загруженные",
        "скачанное",
        "скачанные треки",
        "на диске",
        "downloaded",
        "downloads",
    )
}

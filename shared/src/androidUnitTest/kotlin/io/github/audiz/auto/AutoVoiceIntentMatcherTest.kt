package io.github.audiz.auto

import io.github.audiz.wave.WaveManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class AutoVoiceIntentMatcherTest {
    private val categories = WaveManager.LOCAL_FALLBACK_CATEGORIES

    @Test
    fun matchesBuiltInWavesAndLibraryCommands() {
        assertEquals(AutoVoiceTarget.DefaultWave, AutoVoiceIntentMatcher.matchBuiltIn("Моя Волна", categories))
        assertEquals(AutoVoiceTarget.OurPersonalWave, AutoVoiceIntentMatcher.matchBuiltIn("наша волна", categories))
        assertEquals(AutoVoiceTarget.OurOfflineWave, AutoVoiceIntentMatcher.matchBuiltIn("Оффлайн волна", categories))
        assertEquals(AutoVoiceTarget.OurDiscoverWave, AutoVoiceIntentMatcher.matchBuiltIn("Открытия", categories))
        assertEquals(AutoVoiceTarget.OurLibraryWave, AutoVoiceIntentMatcher.matchBuiltIn("Только моё", categories))
        assertEquals(AutoVoiceTarget.Likes, AutoVoiceIntentMatcher.matchBuiltIn("Мне нравится", categories))
        assertEquals(AutoVoiceTarget.Likes, AutoVoiceIntentMatcher.matchBuiltIn("избранное", categories))
        assertEquals(AutoVoiceTarget.History, AutoVoiceIntentMatcher.matchBuiltIn("история прослушиваний", categories))
        assertEquals(AutoVoiceTarget.Downloaded, AutoVoiceIntentMatcher.matchBuiltIn("Загруженная музыка", categories))
    }

    @Test
    fun matchesWaveThemesAndNormalizesYo() {
        val rock = AutoVoiceIntentMatcher.matchBuiltIn("волна рок", categories)
        assertIs<AutoVoiceTarget.WaveOption>(rock)
        assertEquals("Рок", rock.option.title)

        val funMood = AutoVoiceIntentMatcher.matchBuiltIn("включи веселое", categories)
        assertIs<AutoVoiceTarget.WaveOption>(funMood)
        assertEquals("Весёлое", funMood.option.title)
    }

    @Test
    fun regularArtistOrTrackQueryReturnsNullForSearchFallback() {
        assertNull(AutoVoiceIntentMatcher.matchBuiltIn("Кино Группа крови", categories))
        assertNull(AutoVoiceIntentMatcher.matchBuiltIn("Linkin Park", categories))
        assertNull(AutoVoiceIntentMatcher.matchBuiltIn("   ", categories))
    }
}

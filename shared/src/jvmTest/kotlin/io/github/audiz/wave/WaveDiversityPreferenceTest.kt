package io.github.audiz.wave

import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.MicroAiDeviceReplica
import io.github.audiz.wave.microai.MicroAiDiversityCounter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaveDiversityPreferenceTest {

    @Test
    fun parsesWaveDiversityModeKeysWithAutoFallback() {
        assertEquals(WaveDiversityMode.FOCUSED, WaveDiversityMode.fromKey("focused"))
        assertEquals(WaveDiversityMode.WIDE, WaveDiversityMode.fromKey("WIDE"))
        assertEquals(WaveDiversityMode.AUTO, WaveDiversityMode.fromKey("auto"))
        assertEquals(WaveDiversityMode.AUTO, WaveDiversityMode.fromKey(null))
        assertEquals(WaveDiversityMode.AUTO, WaveDiversityMode.fromKey("unknown"))
    }

    @Test
    fun learnsDistinctDiversityPreferencesPerGenreFamilyAndSanitizesReplicas() {
        val emptyAgg = MicroAiCrdt.aggregate(emptyMap())
        assertNull(emptyAgg.resolvedDiversityPreference(7))

        var rep = MicroAiDeviceReplica()
        // Family 7 (ambient/new age): user loves repeats and skips unfamiliar peers -> low diversity pref
        repeat(10) {
            rep = MicroAiCrdt.updateFamilyDiversity(rep, familyId = 7, isFreshArtist = false, isRepeatCore = true, isPositive = true)
        }
        repeat(8) {
            rep = MicroAiCrdt.updateFamilyDiversity(rep, familyId = 7, isFreshArtist = true, isRepeatCore = false, isPositive = false)
        }
        // Family 4 (rock): user completes fresh peers and skips repeats -> high diversity pref
        repeat(10) {
            rep = MicroAiCrdt.updateFamilyDiversity(rep, familyId = 4, isFreshArtist = true, isRepeatCore = false, isPositive = true)
        }
        repeat(6) {
            rep = MicroAiCrdt.updateFamilyDiversity(rep, familyId = 4, isFreshArtist = false, isRepeatCore = true, isPositive = false)
        }

        val agg = MicroAiCrdt.aggregate(mapOf("dev1" to MicroAiCrdt.sanitizeReplica(rep)))
        val narrowPref = agg.resolvedDiversityPreference(7)
        val widePref = agg.resolvedDiversityPreference(4)
        assertNotNull(narrowPref)
        assertNotNull(widePref)
        assertTrue(narrowPref < 0.35f, "expected tight focus preference for family 7, got $narrowPref")
        assertTrue(widePref > 0.60f, "expected wide variety preference for family 4, got $widePref")

        // Sanitizer clamps NaN/negative values and scales oversized buckets without losing direction
        val dirty = MicroAiDeviceReplica(
            familyDiversity = mapOf(
                4 to MicroAiDiversityCounter(freshPos = 300f, freshSkip = -5f, repeatPos = Float.NaN, repeatSkip = 100f),
                99 to MicroAiDiversityCounter(freshPos = 10f),
            ),
        )
        val clean = MicroAiCrdt.sanitizeReplica(dirty)
        assertNull(clean.familyDiversity[99])
        val cleanFam4 = clean.familyDiversity[4]
        assertNotNull(cleanFam4)
        assertTrue(cleanFam4.totalTrials <= 120.01f)
        assertTrue(cleanFam4.freshPos > cleanFam4.repeatSkip)
    }
}

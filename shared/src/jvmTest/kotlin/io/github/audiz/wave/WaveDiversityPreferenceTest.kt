package io.github.audiz.wave

import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.MicroAiDeviceReplica
import io.github.audiz.wave.microai.MicroAiDiversityCounter
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaveDiversityPreferenceTest {

    private fun testTrack(id: String, artist: String, genre: String = "rock") = FullTrackInfo(
        id = id,
        title = "Song $id",
        artists = listOf(FullArtistInfo(id = artist.hashCode().toLong(), name = artist)),
        albums = listOf(FullAlbumInfo(id = 1L, title = "Album", genre = genre)),
        durationMs = 210_000L,
    )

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

    @Test
    fun localRankerAdaptsEffectiveDiversityAndArtistSpread() {
        val narrowPool = listOf(
            testTrack("a1", "Gregorian"),
            testTrack("a2", "Gregorian"),
            testTrack("b1", "Enigma"),
            testTrack("c1", "Enya"),
            testTrack("d1", "Era"),
        )
        val richPool = buildList {
            for (i in 1..4) add(testTrack("core1_$i", "The Cardigans"))
            for (i in 1..4) add(testTrack("core2_$i", "Garbage"))
            for (i in 1..4) add(testTrack("core3_$i", "No Doubt"))
            for (peer in 1..12) {
                add(testTrack("peer_${peer}_1", "AltPeer$peer"))
                add(testTrack("peer_${peer}_2", "AltPeer$peer"))
            }
        }

        val narrowAuto = OurWaveRanker.resolveEffectiveDiversity(
            diversityMode = WaveDiversityMode.AUTO,
            learnedPref = null,
            candidates = narrowPool,
            anchorArtistKeys = setOf("gregorian"),
        )
        val richAuto = OurWaveRanker.resolveEffectiveDiversity(
            diversityMode = WaveDiversityMode.AUTO,
            learnedPref = null,
            candidates = richPool,
            anchorArtistKeys = setOf("the cardigans"),
        )
        assertTrue(narrowAuto < 0.38f, "expected narrow scene diversity < 0.38, got $narrowAuto")
        assertTrue(richAuto >= 0.65f, "expected rich scene diversity >= 0.65, got $richAuto")
        assertEquals(
            0.15f,
            OurWaveRanker.resolveEffectiveDiversity(WaveDiversityMode.FOCUSED, 0.85f, richPool, emptySet()),
        )
        assertEquals(
            0.85f,
            OurWaveRanker.resolveEffectiveDiversity(WaveDiversityMode.WIDE, 0.15f, narrowPool, emptySet()),
        )

        val profile = OurWaveTasteProfile(
            artistWeights = mapOf(
                "the cardigans" to 3.0f,
                "garbage" to 2.6f,
                "no doubt" to 2.4f,
            ),
            genreWeights = mapOf("rock" to 1.0f),
            likedKeys = emptySet(),
        )
        val mood = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.LOCKED,
            moodConfidence = 0.8f,
            positiveAnchors = listOf(testTrack("anchor", "The Cardigans")),
            cooledArtists = emptySet(),
            lockedGenres = setOf("rock"),
            cooledGenres = emptySet(),
        )

        val focusedBatch = OurWaveRanker.rankAndDiversifyDetailed(
            candidates = richPool,
            profile = profile,
            mode = OurWaveMode.PERSONAL,
            limit = 10,
            recentArtistNames = emptyList(),
            sessionMood = mood,
            nowMs = 1_700_000_000_000L,
            explorationEpsilon = 0f,
            effectiveDiversity = 0.15f,
            random = Random(42),
        )
        val wideBatch = OurWaveRanker.rankAndDiversifyDetailed(
            candidates = richPool,
            profile = profile,
            mode = OurWaveMode.PERSONAL,
            limit = 10,
            recentArtistNames = emptyList(),
            sessionMood = mood,
            nowMs = 1_700_000_000_000L,
            explorationEpsilon = 0f,
            effectiveDiversity = 0.85f,
            random = Random(42),
        )

        val focusedUnique = focusedBatch.tracks.map { it.artists.first().name }.toSet().size
        val wideUnique = wideBatch.tracks.map { it.artists.first().name }.toSet().size
        assertEquals(10, focusedBatch.tracks.size)
        assertEquals(10, wideBatch.tracks.size)
        assertTrue(
            wideUnique > focusedUnique,
            "expected wide mode ($wideUnique unique artists) to diversify more than focused mode ($focusedUnique)",
        )
        assertEquals(10, wideUnique, "expected max 1 track per artist in wide mode")
    }
}

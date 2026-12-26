package io.github.audiz.wave

import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.ThematicWavePreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaveHelpersTest {
    private fun track(id: String, artist: String, title: String = "Track $id") = FullTrackInfo(
        id = id,
        title = title,
        artists = listOf(FullArtistInfo(id = artist.hashCode().toLong(), name = artist)),
        durationMs = 200_000L,
    )

    @Test
    fun presetHistoryStoreDeduplicatesAndCapsRecentWaves() {
        val backing = mutableMapOf<String, String>()
        val store = WavePresetHistoryStore(
            loadConfig = { backing[it] },
            saveConfig = { k, v -> backing[k] = v },
        )

        var recent = emptyList<ThematicWavePreset>()
        recent = store.recordThematicWave("Рок", listOf("genre:rock"), recent)
        recent = store.recordThematicWave("Поп", listOf("genre:pop"), recent)
        recent = store.recordThematicWave("Джаз", listOf("genre:jazz"), recent)
        recent = store.recordThematicWave("Эмбиент", listOf("genre:ambient"), recent)

        assertEquals(listOf("Эмбиент", "Джаз", "Поп"), recent.map { it.title })
        assertEquals(recent, store.loadRecentThematicWaves())

        recent = store.recordThematicWave("Поп", listOf("genre:pop"), recent)
        assertEquals(listOf("Поп", "Эмбиент", "Джаз"), recent.map { it.title })

        store.saveWaveStyle("Эмбиент", listOf("genre:ambient"))
        assertEquals("Эмбиент", store.loadSavedWaveStyle()?.title)
        store.clearSavedWaveStyle()
        assertNull(store.loadSavedWaveStyle())
    }

    @Test
    fun pruneRejectedTracksOnlyTouchesQueueTail() {
        val tracks = mutableListOf(
            track("t0", "Cooled Artist"),
            track("t1", "Active Artist"),
            track("t2", "Cooled Artist"),
            track("t3", "Good Artist"),
            track("t4", "Rejected Seed Artist"),
        )
        val removed = WaveQueueTailMaintenance.pruneRejectedTracksFromTail(
            tracks = tracks,
            currentIndex = 1,
            cooledArtists = setOf("cooled artist"),
            rejectedSeeds = setOf("seed-bad"),
            originSeedFor = { id -> if (id == "t4") "seed-bad" else "seed-ok" },
        )

        assertEquals(2, removed)
        assertEquals(listOf("t0", "t1", "t3"), tracks.map { it.id })
    }

    @Test
    fun boostSimilarTracksPromotesTopTwoAfterCurrent() {
        val liked = track("liked", "Gregorian")
        val tracks = mutableListOf(
            liked,
            track("next", "Other"),
            track("far1", "Enigma"),
            track("far2", "Unrelated"),
            track("far3", "Era"),
        )
        val vectors = mapOf(
            "liked" to floatArrayOf(1f, 0f, 0f),
            "next" to floatArrayOf(0f, 1f, 0f),
            "far1" to floatArrayOf(0.85f, 0.52f, 0f),
            "far2" to floatArrayOf(0.10f, 0.99f, 0f),
            "far3" to floatArrayOf(0.95f, 0.31f, 0f),
        )

        val promoted = WaveQueueTailMaintenance.boostSimilarTracksInTail(
            tracks = tracks,
            currentIndex = 0,
            likedTrack = liked,
            subgenreThreshold = 0.75f,
            resolveTrackVector = { vectors[it] },
        )

        assertTrue(promoted)
        assertEquals(listOf("liked", "far1", "far3", "next", "far2"), tracks.map { it.id })
    }

    @Test
    fun findRecommendedNextIndexPrefersNonSkippedTrackWithinLookahead() {
        val tracks = listOf(
            track("t0", "Current"),
            track("t1", "Repeat"),
            track("t2", "SoftSkip"),
            track("t3", "Clean"),
        )
        val idx = WaveQueueTailMaintenance.findRecommendedNextIndex(
            tracks = tracks,
            start = 1,
            currentId = "t0",
            isRecentRepeat = { it.id == "t1" },
            shouldSkipTrack = { it.id == "t2" },
        )
        assertEquals(3, idx)

        val fallbackOnly = WaveQueueTailMaintenance.findRecommendedNextIndex(
            tracks = tracks.take(3),
            start = 1,
            currentId = "t0",
            isRecentRepeat = { it.id == "t1" },
            shouldSkipTrack = { it.id == "t2" },
        )
        assertEquals(2, fallbackOnly)
        assertFalse(WaveQueueTailMaintenance.dropOriginSeedFromTail(tracks.toMutableList(), 3, "any") { null } > 0)
    }
}

package io.github.audiz.wave

import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.wave.remote.RemotePlaybackEvent
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaveHelpersTest {
    private fun track(id: String, artist: String, title: String = "Track $id", genre: String? = null) = FullTrackInfo(
        id = id,
        title = title,
        artists = listOf(FullArtistInfo(id = artist.hashCode().toLong(), name = artist)),
        albums = genre?.let { listOf(FullAlbumInfo(id = 1L, title = "Album", genre = it)) } ?: emptyList(),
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

    @Test
    fun neighborOnlySkipsDoNotCoolDominantAnchorAndCrossGenreFavsDoNotCountAsAnchorSkips() {
        val mood = OurWaveSessionMood()
        val gregorian = track("g1", "Gregorian", "Enjoy the Silence", genre = "newage")
        mood.onTrackOutcome(gregorian, listenedMs = 260_000L, durationMs = 280_000L, completed = true, familyId = 11)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)

        // 5 neighbor skips enter SHIFTING (35%) without ever skipping Gregorian
        for (i in 1..5) {
            mood.onTrackOutcome(
                track("n$i", "Neighbor $i", genre = "newage"),
                listenedMs = 3_000L,
                durationMs = 240_000L,
                completed = false,
                familyId = 11,
            )
        }
        assertEquals(WaveMoodPhase.SHIFTING, mood.phase)

        // Skipping unrelated known favorites (rock/metal) in SHIFTING must NOT count as anchor skips
        val unrelatedFav = track("rock1", "Garbage", "The World Is Not Enough", genre = "rock")
        val act1 = mood.onTrackOutcome(
            unrelatedFav,
            listenedMs = 2_000L,
            durationMs = 230_000L,
            completed = false,
            familyId = 1,
            isKnownFavorite = true,
        )
        assertEquals(WaveMoodPhase.SHIFTING, mood.phase)
        assertFalse(act1.reason?.contains("якоря") == true)

        // Even after reaching 9 total neighbor skips and exiting to EXPLORING, unskipped Gregorian must NOT be cooled
        for (i in 7..9) {
            mood.onTrackOutcome(
                track("other$i", "Other $i", genre = "rock"),
                listenedMs = 2_000L,
                durationMs = 230_000L,
                completed = false,
                familyId = 1,
                isKnownFavorite = true,
            )
        }
        assertEquals(WaveMoodPhase.EXPLORING, mood.phase)
        assertFalse("gregorian" in mood.snapshot().cooledArtists, "Unskipped anchor must not be cooled: ${mood.snapshot().cooledArtists}")
    }

    @Test
    fun shortSkippedTrackIsNeutralAndDoesNotBecomeSecondAnchor() {
        assertEquals(
            TrackListenVerdict.NEUTRAL,
            classifyTrackListen(listenedMs = 62_100L, durationMs = 95_400L, completed = false),
        )
        assertEquals(
            TrackListenVerdict.POSITIVE_VIBE,
            classifyTrackListen(listenedMs = 95_400L, durationMs = 95_400L, completed = true),
        )
        val mood = OurWaveSessionMood()
        val gregorian = track("g1", "Gregorian", "Enjoy the Silence", genre = "newage")
        val shortTrack = track("s1", "Charles-Henri Avelange", "We Are All Alone", genre = "soundtrack")
        mood.onTrackOutcome(gregorian, listenedMs = 260_000L, durationMs = 280_000L, completed = true, familyId = 11)
        mood.onTrackOutcome(shortTrack, listenedMs = 62_100L, durationMs = 95_400L, completed = false, familyId = 12)
        val anchorIds = mood.snapshot().positiveAnchors.map { it.id }
        assertEquals(listOf("g1"), anchorIds)
    }

    @Test
    fun remoteLockedChildWithUnknownFamilyKeepsExistingAnchor() {
        val mood = OurWaveSessionMood()
        val gregorian = track("g1", "Gregorian", "Behind Blue Eyes", genre = "newage")
        val magna = track("m1", "Magna Canta", "Recordare", genre = "newage")
        mood.registerBatchOrigins(mapOf(gregorian.id to "remote:art:gregorian", magna.id to "remote:art:magna canta"))
        mood.onTrackOutcome(gregorian, listenedMs = 270_000L, durationMs = 280_000L, completed = true, familyId = 11)
        mood.onTrackOutcome(
            magna,
            listenedMs = 175_000L,
            durationMs = 212_000L,
            completed = true,
            familyId = 0,
            isRelatedAnchor = { false },
        )
        val anchorIds = mood.snapshot().positiveAnchors.map { it.id }
        assertTrue("g1" in anchorIds && "m1" in anchorIds, "Both remote locked anchors should coexist: $anchorIds")
    }

    @Test
    fun strongSpacedCandidateBeatsWeakOffVibeTrackAtBatchFront() {
        val enigma = track("e1", "Enigma", "Age Of Loneliness", genre = "newage")
        val weak1 = track("w1", "Unknown One", "Drift", genre = "folk")
        val weak2 = track("w2", "Unknown Two", "Mist", genre = "folk")
        val gregorian = track("g0", "Gregorian", "So Sad", genre = "newage")
        val profile = OurWaveTasteProfile(
            artistWeights = mapOf("enigma" to 9.0f, "gregorian" to 9.0f),
            genreWeights = mapOf("newage" to 6.0f),
            likedKeys = setOf("enigma|age of loneliness", "gregorian|so sad"),
        )
        val ranked = OurWaveRanker.rankAndDiversify(
            candidates = listOf(weak1, weak2, enigma),
            profile = profile,
            mode = OurWaveMode.PERSONAL,
            limit = 3,
            recentArtistNames = listOf("Enigma", "Gregorian"),
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                moodConfidence = 0.95f,
                positiveAnchors = listOf(gregorian),
                lockedGenres = setOf("newage"),
            ),
            startsAfterFamiliar = true,
            random = Random(42),
        )
        assertEquals("e1", ranked.first().id, "Strong Enigma candidate must not sit behind weak off-vibe tracks: ${ranked.map { it.id }}")
    }

    @Test
    fun skippedRestoredStartAnchorIsCooledAndReplacedOnFirstRealListen() {
        val mood = OurWaveSessionMood()
        val limahl = track("l1", "Limahl", "Never Ending Story", genre = "pop")
        val martika = track("m1", "Martika", "Temptation", genre = "pop")
        mood.seedRestoredStartAnchor(limahl, familyId = 2)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)

        mood.onTrackOutcome(limahl, listenedMs = 3_700L, durationMs = 210_000L, completed = false, familyId = 2)
        assertTrue("limahl" in mood.snapshot().cooledArtists, "Skipped unconfirmed start anchor should be cooled immediately")

        val act = mood.onTrackOutcome(martika, listenedMs = 259_000L, durationMs = 286_000L, completed = true, familyId = 2)
        assertTrue(act.shouldRebuildTail, "First real listen after skipped start anchor must rebuild tail")
        assertEquals(listOf("m1"), mood.snapshot().positiveAnchors.map { it.id })
    }

    @Test
    fun firstRealListenOfDifferentArtistAfterRestoredStartRebuildsTailKeepingBothAnchors() {
        val mood = OurWaveSessionMood()
        val enigma = track("e1", "Enigma", "The Child In Us", genre = "newage")
        val gregorian = track("g1", "Gregorian", "Moment of Peace", genre = "newage")
        mood.seedRestoredStartAnchor(enigma, familyId = 11)

        val act = mood.onTrackOutcome(gregorian, listenedMs = 229_000L, durationMs = 238_000L, completed = true, familyId = 11)
        assertTrue(act.shouldRebuildTail, "Confirming new direction from restored start should refresh tail")
        val ids = mood.snapshot().positiveAnchors.map { it.id }
        assertTrue("e1" in ids && "g1" in ids, "Both Enigma and Gregorian should coexist in anchors: $ids")
    }

    @Test
    fun midTrackLockAppendsActiveAnchorAtTailAfterPreviousCompletedScene() {
        val prevRock = RemotePlaybackEvent(
            trackId = "37729706",
            yandexTrackId = 37729706L,
            artist = "Anavae",
            title = "Stay",
            endReason = "NATURAL_END",
            actualListenedMs = 222_000L,
            durationMs = 255_000L,
            phase = "LOCKED",
            tsAgoSec = 300L,
        )
        val skipEv = RemotePlaybackEvent(
            trackId = "159946633",
            yandexTrackId = 159946633L,
            artist = "Ally Nicholas",
            title = "Fall Into",
            endReason = "USER_SKIP",
            actualListenedMs = 2_400L,
            durationMs = 186_000L,
            phase = "SHIFTING",
            tsAgoSec = 180L,
        )
        val gregAnchor = track("33355197", "Gregorian", "So Sad", genre = "newage")
        val lockedMood = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.LOCKED,
            moodConfidence = 0.55f,
            positiveAnchors = listOf(gregAnchor),
        )

        val synced = OurWaveRemoteBatchBuilder.syncActiveAnchorEvents(
            exportedEvents = listOf(prevRock, skipEv),
            sessionMood = lockedMood,
        )
        assertEquals(3, synced.size)
        assertEquals("Gregorian", synced.last().artist)
        assertEquals(33355197L, synced.last().yandexTrackId)
        assertEquals(0L, synced.last().tsAgoSec)

        // When primary anchor is already the latest positive event followed by skips, preserve skip trail.
        val unchanged = OurWaveRemoteBatchBuilder.syncActiveAnchorEvents(
            exportedEvents = listOf(synced.last(), skipEv),
            sessionMood = lockedMood,
        )
        assertEquals(2, unchanged.size)
        assertEquals("USER_SKIP", unchanged.last().endReason)
    }

    @Test
    fun spaceConsecutiveSameArtistSeparatesBackToBackDuplicates() {
        val items = listOf(
            "sarah brightman" to "t1",
            "sarah brightman" to "t2",
            "enigma" to "t3",
            "gregorian" to "t4",
        )
        val spaced = OurWaveRemoteBatchBuilder.spaceConsecutiveSameArtist(
            items = items,
            limit = 4,
            primaryArtistKey = { it.first },
        )
        assertEquals(listOf("t1", "t3", "t2", "t4"), spaced.map { it.second })
    }

    @Test
    fun shiftingRecoversSameSceneWithoutCoolingUnskippedAnchor() {
        val mood = OurWaveSessionMood()
        val gregorian = track("g1", "Gregorian", "Missing", genre = "newage")
        val enigma = track("e1", "Enigma", "Return To Innocence", genre = "newage")
        mood.onTrackOutcome(gregorian, listenedMs = 200_000L, durationMs = 210_000L, completed = true, familyId = 7)
        repeat(5) { idx ->
            mood.onTrackOutcome(track("n$idx", "Neighbor $idx", "Skip $idx"), listenedMs = 2_000L, durationMs = 200_000L, completed = false, familyId = 6)
        }
        assertEquals(WaveMoodPhase.SHIFTING, mood.phase)

        val act = mood.onTrackOutcome(enigma, listenedMs = 200_000L, durationMs = 210_000L, completed = true, familyId = 7)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)
        assertTrue(act.shouldRebuildTail)
        assertFalse("gregorian" in mood.snapshot().cooledArtists, "Same-scene recovery must not cool Gregorian")
        assertTrue(mood.snapshot().positiveAnchors.any { it.id == "g1" })
    }
}

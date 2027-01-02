package io.github.audiz.wave

import com.sun.net.httpserver.HttpServer
import io.github.audiz.api.MusicRepository
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.wave.microai.AggregatedArtistTaste
import io.github.audiz.wave.microai.AggregatedTasteModel
import io.github.audiz.wave.microai.ArtistCatalogGateway
import io.github.audiz.wave.microai.ExploreHookQuotaSelector
import io.github.audiz.wave.microai.PersonalPackStore
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.WaveHookSource
import io.github.audiz.wave.remote.RecSysWaveClient
import io.github.audiz.wave.remote.RemoteActivationResult
import io.github.audiz.wave.remote.RemoteBase64
import io.github.audiz.wave.remote.RemotePlaybackEvent
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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

        val synced = RemoteWaveRequestBuilder.syncActiveAnchorEvents(
            exportedEvents = listOf(prevRock, skipEv),
            sessionMood = lockedMood,
        )
        assertEquals(3, synced.size)
        assertEquals("Gregorian", synced.last().artist)
        assertEquals(33355197L, synced.last().yandexTrackId)
        assertEquals(0L, synced.last().tsAgoSec)

        // When primary anchor is already the latest positive event followed by skips, preserve skip trail.
        val unchanged = RemoteWaveRequestBuilder.syncActiveAnchorEvents(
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
        val spaced = RemoteWaveReranker.spaceConsecutiveSameArtist(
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

    @Test
    fun remoteSuppressionMatchesPersistentDislikeThresholdAndIncludesRepulsionRing() {
        val ring = SessionRepulsionRing()
        ring.recordSkip(artistKey = "Enya", artistSlot = -1, artistAffinity = 0f)
        val anchor = track("e1", "Enigma", "Sadeness")
        val mood = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.LOCKED,
            moodConfidence = 0.9f,
            positiveAnchors = listOf(anchor),
        )
        val agg = AggregatedTasteModel(
            bias = 0f,
            deltaWeights = FloatArray(16),
            totalSteps = 50L,
            totalPlays = 50L,
            totalSkips = 20L,
            artistTaste = mapOf(
                "jens gad presents" to AggregatedArtistTaste(posW = 0.70f, negW = 2.50f, alpha = 1.7f, beta = 3.5f, hourHist = FloatArray(8)),
                "akoviani" to AggregatedArtistTaste(posW = 0.70f, negW = 2.25f, alpha = 1.7f, beta = 3.2f, hourHist = FloatArray(8)),
                "enigma" to AggregatedArtistTaste(posW = 0.50f, negW = 3.00f, alpha = 1.5f, beta = 4.0f, hourHist = FloatArray(8)),
                "chronic liked" to AggregatedArtistTaste(posW = 0.50f, negW = 3.00f, alpha = 1.5f, beta = 4.0f, hourHist = FloatArray(8)),
                "balanced liked" to AggregatedArtistTaste(posW = 2.00f, negW = 2.50f, alpha = 3.0f, beta = 3.5f, hourHist = FloatArray(8)),
            ),
        )
        val likes = listOf(
            LikedTrackEntry(key = "chronic liked::old", title = "Old", artist = "Chronic Liked"),
            LikedTrackEntry(key = "balanced liked::hit", title = "Hit", artist = "Balanced Liked"),
        )
        val profile = OurWaveTasteProfile(
            artistWeights = mapOf(
                "enigma" to 8.0f,
                "chronic liked" to 1.4f,
                "balanced liked" to 3.2f,
            ),
            genreWeights = emptyMap(),
            likedKeys = emptySet(),
        )

        val lists = RemoteWaveRequestBuilder.buildSuppressionLists(
            hiddenArtists = emptySet(),
            likes = likes,
            profile = profile,
            aggTaste = agg,
            sessionMood = mood,
            vectorMap = null,
            repulsionRing = ring,
        )
        val cooledLower = lists.cooledArtists.map { it.lowercase() }.toSet()
        val dislikedLower = lists.dislikedArtists.map { it.lowercase() }.toSet()
        assertTrue("jens gad presents" in cooledLower, "Persistently skipped artist must be cooled for remote wave")
        assertTrue("akoviani" in cooledLower, "Persistently skipped artist above 2.0/1.5x threshold must be cooled")
        assertTrue("enya" in cooledLower, "Active session repulsion ring entry must be cooled for remote wave")
        assertTrue("chronic liked" in cooledLower, "Chronically skipped liked artist must be cooled for remote wave")
        assertFalse("chronic liked" in dislikedLower, "Liked artist must not enter dislikedArtists neighborhood ban")
        assertFalse("enigma" in cooledLower, "Active positive anchor must stay protected")
        assertFalse("balanced liked" in cooledLower, "Moderately skipped liked artist must stay protected")

        val tasteArtists = RemoteWaveRequestBuilder.buildRemoteTasteArtists(
            profile = profile,
            likes = likes,
            aggTaste = agg,
            sessionMood = mood,
            vectorMap = null,
            limit = 10,
        ).map { it.artist.lowercase() }.toSet()
        assertTrue("enigma" in tasteArtists)
        assertTrue("balanced liked" in tasteArtists)
        assertFalse("chronic liked" in tasteArtists, "Chronically skipped liked artist must not be sent as taste seed")
    }

    @Test
    fun remoteRerankSelectionDropsHardRejectedAndTrimsNegativeLockedTail() {
        data class FakeItem(
            val id: String,
            val artist: String,
            val score: Float,
            val localScore: Float,
            val familyId: Int = 0,
            val hardRejected: Boolean = false,
            val protected: Boolean = false,
        )

        val items = listOf(
            FakeItem("t1", "enigma", score = 2.4f, localScore = 2.6f, protected = true),
            FakeItem("t2", "gregorian", score = 2.2f, localScore = 2.9f, protected = true),
            FakeItem("t3", "magna canta", score = 1.4f, localScore = 0.6f),
            FakeItem("t4", "enigma", score = 2.1f, localScore = 2.5f, protected = true),
            FakeItem("t5", "era", score = 0.9f, localScore = 0.2f),
            FakeItem("t6", "ruth ann", score = 0.5f, localScore = -1.15f),
            FakeItem("bad_dis", "stive morgan", score = 1.8f, localScore = -2.4f, hardRejected = true),
            FakeItem("bad_rep", "enya", score = 1.6f, localScore = -4.2f, hardRejected = true),
            FakeItem("tail_low_mid", "indian calling", score = 0.1f, localScore = -1.25f),
            FakeItem("tail_low_1", "madonna", score = -0.5f, localScore = -1.6f),
            FakeItem("tail_low_2", "oxygene", score = -0.9f, localScore = -1.9f),
        )

        val selected = RemoteWaveReranker.selectRerankedRemoteItems(
            scored = items,
            phase = WaveMoodPhase.LOCKED,
            mode = OurWaveMode.PERSONAL,
            batchSize = 14,
            scoreOf = { it.score },
            localScoreOf = { it.localScore },
            isHardRejected = { it.hardRejected },
            isProtected = { it.protected },
            primaryArtistKey = { it.artist },
        )

        val ids = selected.map { it.id }
        assertFalse("bad_dis" in ids, "Hard-disliked candidate must be removed")
        assertFalse("bad_rep" in ids, "Hard-repulsed candidate must be removed")
        assertFalse("tail_low_mid" in ids, "Below-cutoff tail track must be trimmed in LOCKED mode")
        assertFalse("tail_low_1" in ids, "Low-confidence tail track must be trimmed in LOCKED mode")
        assertFalse("tail_low_2" in ids, "Low-confidence tail track must be trimmed in LOCKED mode")
        assertEquals(6, selected.size)
        assertTrue(ids.indexOf("t2") < ids.indexOf("t6"))
    }

    @Test
    fun remoteExploringRerankDiversifiesTopFourFamilies() {
        data class FakeItem(
            val id: String,
            val artist: String,
            val score: Float,
            val familyId: Int,
        )

        val items = listOf(
            FakeItem("e1", "timecop1983", score = 2.5f, familyId = 1),
            FakeItem("e2", "nina", score = 2.4f, familyId = 1),
            FakeItem("e3", "morgan willis", score = 2.3f, familyId = 1),
            FakeItem("n1", "gregorian", score = 2.1f, familyId = 7),
            FakeItem("r1", "garbage", score = 1.9f, familyId = 4),
            FakeItem("p1", "roxette", score = 1.8f, familyId = 2),
        )

        val selected = RemoteWaveReranker.selectRerankedRemoteItems(
            scored = items,
            phase = WaveMoodPhase.EXPLORING,
            mode = OurWaveMode.PERSONAL,
            batchSize = 6,
            scoreOf = { it.score },
            localScoreOf = { it.score },
            isHardRejected = { false },
            isProtected = { false },
            primaryArtistKey = { it.artist },
            familyIdOf = { it.familyId },
        )

        assertEquals(listOf(1, 7, 4, 2), selected.take(4).map { it.familyId })
        assertEquals(6, selected.size)
    }

    @Test
    fun adaptiveBatchSizeScalesUniformlyByPhaseAcrossAllModesAndSources() {
        for (mode in OurWaveMode.entries) {
            for (source in listOf(
                WaveEngineSource.OUR_SERVER,
                WaveEngineSource.OUR_MICROAI,
                WaveEngineSource.OUR_YOUTUBE,
                WaveEngineSource.OUR_OFFLINE,
            )) {
                assertEquals(
                    9,
                    OurWaveEngine.resolveBatchSize(
                        OurWaveEngine.ADAPTIVE_BATCH_SIZE,
                        mode,
                        WaveMoodPhase.EXPLORING,
                        source,
                    ),
                    "Expected exploring batch size 9 for mode=$mode source=$source",
                )
                assertEquals(
                    7,
                    OurWaveEngine.resolveBatchSize(
                        OurWaveEngine.ADAPTIVE_BATCH_SIZE,
                        mode,
                        WaveMoodPhase.SHIFTING,
                        source,
                    ),
                    "Expected shifting batch size 7 for mode=$mode source=$source",
                )
                assertEquals(
                    7,
                    OurWaveEngine.resolveBatchSize(
                        OurWaveEngine.ADAPTIVE_BATCH_SIZE,
                        mode,
                        WaveMoodPhase.LOCKED,
                        source,
                    ),
                    "Expected locked batch size 7 for mode=$mode source=$source",
                )
            }
        }
        assertEquals(
            14,
            OurWaveEngine.resolveBatchSize(
                14,
                OurWaveMode.PERSONAL,
                WaveMoodPhase.LOCKED,
                WaveEngineSource.OUR_SERVER,
            ),
        )
    }

    @Test
    fun replenishSlidingWindowReplacesStaleTailWhilePreservingImmediateNextWithoutSkips() {
        val queue = mutableListOf(
            track("old0", "Enigma"),
            track("old1", "Gregorian"),
            track("old2", "Enya"),
            track("old3", "ERA"),
            track("old4_next", "Sarah Brightman"),
            track("old5_stale", "Stale A"),
            track("old6_stale", "Stale B"),
        )
        val fresh = (1..7).map { i -> track("new$i", "Fresh Artist $i") }

        val updated = OurWaveBatchController.mergeReplenishedWaveTail(
            queue = queue,
            currentIndex = 3,
            pastTrackIds = setOf("old0", "old1"),
            freshBatch = fresh,
            preserveImmediateNext = true,
        )

        assertTrue(updated)
        val aheadIds = queue.drop(4).map { it.id }
        assertEquals(7, aheadIds.size, "Queue ahead should stay bounded to one window size")
        assertEquals("old4_next", aheadIds.first(), "Immediate next track stays intact for smooth transition")
        assertFalse("old5_stale" in aheadIds)
        assertFalse("old6_stale" in aheadIds)
        assertEquals(listOf("old4_next", "new1", "new2", "new3", "new4", "new5", "new6"), aheadIds)

        val skipFresh = (1..7).map { i -> track("skip_new$i", "After Skip $i") }
        val updatedAfterSkip = OurWaveBatchController.mergeReplenishedWaveTail(
            queue = queue,
            currentIndex = 3,
            pastTrackIds = setOf("old0", "old1", "skip_new1"),
            freshBatch = skipFresh,
            preserveImmediateNext = false,
        )
        assertTrue(updatedAfterSkip)
        val afterSkipAheadIds = queue.drop(4).map { it.id }
        assertFalse("old4_next" in afterSkipAheadIds, "Immediate next should also be replaced after skips")
        assertFalse("skip_new1" in afterSkipAheadIds, "Already played past tracks must not re-enter tail")
        assertEquals(listOf("skip_new2", "skip_new3", "skip_new4", "skip_new5", "skip_new6", "skip_new7"), afterSkipAheadIds)
    }

    @Test
    fun mergeReplenishedWaveTailPreservesProtectedForwardHistoryTracks() {
        fun track(id: String, artist: String) = FullTrackInfo(
            id = id,
            title = id,
            artists = listOf(FullArtistInfo(id.hashCode().toLong(), artist)),
        )

        val queue = mutableListOf(
            track("old0", "Enigma"),
            track("cur1", "Gregorian"),
            track("fut1", "Sarah Brightman"),
            track("fut2", "Enya"),
            track("stale3", "Stale"),
        )
        val fresh = (1..5).map { i -> track("new$i", "Fresh Artist $i") }

        val updated = OurWaveBatchController.mergeReplenishedWaveTail(
            queue = queue,
            currentIndex = 1,
            pastTrackIds = setOf("old0"),
            freshBatch = fresh,
            preserveImmediateNext = false,
            protectedTrackIds = setOf("fut1", "fut2"),
        )

        assertTrue(updated)
        assertEquals(listOf("old0", "cur1", "fut1", "fut2", "new1", "new2", "new3"), queue.map { it.id })
    }

    @Test
    fun remoteLockedRerankCapsSingleArtistDominanceAndAvoidsJustSkippedArtistAtSlotZero() {
        data class FakeItem(
            val id: String,
            val artist: String,
            val score: Float,
            val localScore: Float,
            val isProtected: Boolean = false,
        )

        val items = listOf(
            FakeItem("sg1", "secret garden", score = 2.6f, localScore = 2.4f, isProtected = true),
            FakeItem("sg2", "secret garden", score = 2.5f, localScore = 2.3f, isProtected = true),
            FakeItem("sg3", "secret garden", score = 2.4f, localScore = 2.2f, isProtected = true),
            FakeItem("sg4", "secret garden", score = 2.3f, localScore = 2.1f, isProtected = true),
            FakeItem("sg5", "secret garden", score = 2.2f, localScore = 2.0f, isProtected = true),
            FakeItem("sg6", "secret garden", score = 2.1f, localScore = 1.9f, isProtected = true),
            FakeItem("g1", "gregorian", score = 1.9f, localScore = 1.6f, isProtected = true),
            FakeItem("e1", "enigma", score = 1.8f, localScore = 1.5f),
            FakeItem("en1", "enya", score = 1.5f, localScore = 1.1f),
            FakeItem("v1", "vangelis", score = 1.2f, localScore = 0.8f),
        )

        val selected = RemoteWaveReranker.selectRerankedRemoteItems(
            scored = items,
            phase = WaveMoodPhase.LOCKED,
            mode = OurWaveMode.PERSONAL,
            batchSize = 7,
            scoreOf = { it.score },
            localScoreOf = { it.localScore },
            isHardRejected = { false },
            isProtected = { it.isProtected },
            primaryArtistKey = { it.artist },
            avoidFirstArtistKeys = setOf("secret garden"),
        )

        assertEquals(7, selected.size)
        assertTrue(selected.first().artist != "secret garden", "Slot #0 must not repeat the just-skipped/current artist")
        val sgCount = selected.count { it.artist == "secret garden" }
        assertTrue(sgCount <= 3, "Single anchor artist must be capped at <=3 in a 7-track batch, got $sgCount")
        for (i in 1 until selected.size) {
            assertTrue(
                selected[i].artist != selected[i - 1].artist,
                "Back-to-back same artist at #${i - 1}/#$i: ${selected.map { it.artist }}",
            )
        }
    }

    @Test
    fun postSkipTailActionRespectsLockedCooldownAndReplenishThreshold() {
        assertEquals(
            OurWaveBatchController.PostSkipTailAction.QUIET_LOCKED_REFRESH,
            OurWaveBatchController.resolvePostSkipTailAction(
                shouldRebuildTail = false,
                exploringRebuildInFlight = false,
                phase = WaveMoodPhase.LOCKED,
                consecutiveMoodSkips = 2,
                canRunQuietLockedRefresh = true,
                remainingAhead = 5,
                replenishThreshold = 3,
            ),
        )
        assertEquals(
            OurWaveBatchController.PostSkipTailAction.NONE,
            OurWaveBatchController.resolvePostSkipTailAction(
                shouldRebuildTail = false,
                exploringRebuildInFlight = false,
                phase = WaveMoodPhase.LOCKED,
                consecutiveMoodSkips = 3,
                canRunQuietLockedRefresh = true,
                remainingAhead = 5,
                replenishThreshold = 3,
            ),
        )
        assertEquals(
            OurWaveBatchController.PostSkipTailAction.REPLENISH_AHEAD,
            OurWaveBatchController.resolvePostSkipTailAction(
                shouldRebuildTail = false,
                exploringRebuildInFlight = false,
                phase = WaveMoodPhase.LOCKED,
                consecutiveMoodSkips = 2,
                canRunQuietLockedRefresh = false,
                remainingAhead = 3,
                replenishThreshold = 3,
            ),
        )
    }

    @Test
    fun remoteLockedTrimmedFiveTrackBatchAvoidsBackToBackWithAvoidFirstArtist() {
        data class FakeItem(
            val id: String,
            val artist: String,
            val score: Float,
            val localScore: Float,
            val isProtected: Boolean = false,
        )

        val items = listOf(
            FakeItem("mc1", "magna canta", score = 0.94f, localScore = 0.90f, isProtected = true),
            FakeItem("e1", "enigma", score = 0.70f, localScore = 0.50f),
            FakeItem("mc2", "magna canta", score = 0.57f, localScore = 0.40f, isProtected = true),
            FakeItem("mc3", "magna canta", score = 0.22f, localScore = 0.10f, isProtected = true),
            FakeItem("gs1", "green sun", score = -0.72f, localScore = -0.90f),
            FakeItem("ls1", "lesiem", score = -0.99f, localScore = -1.35f),
            FakeItem("os1", "oliver shanti", score = -1.25f, localScore = -1.55f),
        )

        val selected = RemoteWaveReranker.selectRerankedRemoteItems(
            scored = items,
            phase = WaveMoodPhase.LOCKED,
            mode = OurWaveMode.PERSONAL,
            batchSize = 7,
            scoreOf = { it.score },
            localScoreOf = { it.localScore },
            isHardRejected = { false },
            isProtected = { it.isProtected },
            primaryArtistKey = { it.artist },
            avoidFirstArtistKeys = setOf("magna canta"),
        )

        assertEquals(5, selected.size)
        assertTrue(selected.first().artist != "magna canta")
        assertTrue(selected.count { it.artist == "magna canta" } <= 2)
        for (i in 1 until selected.size) {
            assertTrue(
                selected[i].artist != selected[i - 1].artist,
                "Back-to-back same artist at #${i - 1}/#$i: ${selected.map { it.artist }}",
            )
        }
    }

    @Test
    fun spaceConsecutiveSameArtistPreventsTailClusterOfLowScoringArtist() {
        val items = listOf(
            "sarah brightman" to "sb1",
            "secret garden" to "sg1",
            "sarah brightman" to "sb2",
            "mirko buschiazzo" to "mb1",
            "gregorian" to "g1",
            "gregorian" to "g2",
            "gregorian" to "g3",
        )

        val spaced = RemoteWaveReranker.spaceConsecutiveSameArtist(
            items = items,
            limit = 7,
            primaryArtistKey = { it.first },
            avoidFirstArtistKeys = setOf("gregorian"),
        )

        assertEquals(7, spaced.size)
        assertEquals(listOf("sb1", "sg1"), spaced.take(2).map { it.second })
        assertTrue(spaced.first().first != "gregorian")
        for (i in 1 until spaced.size) {
            assertTrue(
                spaced[i].first != spaced[i - 1].first,
                "Back-to-back same artist at #${i - 1}/#$i: ${spaced.map { it.first }}",
            )
        }
    }

    @Test
    fun diversifierScalesLockedAnchorCapAndAvoidsTwoRecentArtistsAtSlotZero() {
        assertEquals(2, WaveQueueDiversifier.lockedAnchorMaxInBatch(5, effectiveDiversity = 0.25f))
        assertEquals(3, WaveQueueDiversifier.lockedAnchorMaxInBatch(7, effectiveDiversity = 0.25f))
        assertEquals(5, WaveQueueDiversifier.lockedAnchorMaxInBatch(12, effectiveDiversity = 0.25f))
        assertEquals(2, WaveQueueDiversifier.lockedAnchorMaxInBatch(7, effectiveDiversity = 0.50f))
        assertEquals(3, WaveQueueDiversifier.lockedAnchorMaxInBatch(12, effectiveDiversity = 0.50f))
        assertEquals(1, WaveQueueDiversifier.lockedAnchorMaxInBatch(7, effectiveDiversity = 0.85f))
        assertEquals(2, WaveQueueDiversifier.lockedAnchorMaxInBatch(12, effectiveDiversity = 0.85f))

        fun cand(id: String, artist: String, score: Float) = RankedWaveCandidate(
            track = track(id, artist),
            primaryArtist = artist,
            originSeed = null,
            isFamiliar = false,
            baseScore = score,
            vecScore = score,
            artistW = 0f,
            genreW = 0f,
            moodW = 0f,
            graphPos = 0f,
            graphCool = 0f,
            modeW = 0f,
            freshW = 0f,
            cooldownW = 0f,
            vecW = score,
            vecPos = 0f,
            vecRep = 0f,
            vecMeta = 0f,
            jitter = 0f,
        )

        val candidates = listOf(
            cand("g1", "gregorian", 2.8f),
            cand("g2", "gregorian", 2.7f),
            cand("g3", "gregorian", 2.6f),
            cand("g4", "gregorian", 2.5f),
            cand("g5", "gregorian", 2.4f),
            cand("e1", "enigma", 2.3f),
            cand("sb1", "sarah brightman", 1.9f),
            cand("en1", "enya", 1.7f),
            cand("sg1", "secret garden", 1.5f),
        )
        val picks = WaveQueueDiversifier.selectDiversified(
            candidates = candidates,
            useVectorScore = true,
            limit = 7,
            mode = OurWaveMode.PERSONAL,
            focusedArtist = null,
            maxPerArtistInBatch = 2,
            hardMaxPerArtist = 2,
            minArtistSpacing = 6,
            recentArtistNames = listOf("Gregorian", "Enigma"),
            startsAfterFamiliar = false,
            interleaveClusters = false,
            canExplore = false,
            safeEpsilon = 0f,
            random = Random(7),
            primaryAnchorArtistNorm = "gregorian",
            effectiveDiversity = 0.25f,
        )
        assertEquals(7, picks.size)
        assertTrue(picks.first().candidate.primaryArtist !in setOf("gregorian", "enigma"))
        assertTrue(picks.count { it.candidate.primaryArtist == "gregorian" } <= 3)
    }

    @Test
    fun diversifierPreventsAdjacentSameArtistInOpenCapModesAndBackfillsSingleArtistPool() {
        fun cand(id: String, artist: String, score: Float) = RankedWaveCandidate(
            track = track(id, artist),
            primaryArtist = artist,
            originSeed = null,
            isFamiliar = false,
            baseScore = score,
            vecScore = score,
            artistW = 0f,
            genreW = 0f,
            moodW = 0f,
            graphPos = 0f,
            graphCool = 0f,
            modeW = 0f,
            freshW = 0f,
            cooldownW = 0f,
            vecW = score,
            vecPos = 0f,
            vecRep = 0f,
            vecMeta = 0f,
            jitter = 0f,
        )

        val multiArtistPool = buildList {
            repeat(8) { i -> add(cand("m$i", "mental discipline", 12.0f - i * 0.1f)) }
            repeat(4) { i -> add(cand("d$i", "depeche mode", 2.0f - i * 0.1f)) }
            repeat(4) { i -> add(cand("c$i", "camouflage", 1.5f - i * 0.1f)) }
        }
        val picks = WaveQueueDiversifier.selectDiversified(
            candidates = multiArtistPool,
            useVectorScore = true,
            limit = 10,
            mode = OurWaveMode.OFFLINE,
            focusedArtist = null,
            maxPerArtistInBatch = 2,
            hardMaxPerArtist = null,
            minArtistSpacing = 2,
            recentArtistNames = listOf("Mental Discipline"),
            startsAfterFamiliar = false,
            interleaveClusters = false,
            canExplore = false,
            safeEpsilon = 0f,
            random = Random(1),
        )
        assertEquals(10, picks.size)
        assertTrue(picks.first().candidate.primaryArtist != "mental discipline", "Slot 0 must not repeat immediate previous artist")
        for (idx in 1 until picks.size) {
            assertTrue(
                picks[idx].candidate.primaryArtist != picks[idx - 1].candidate.primaryArtist,
                "Found back-to-back artist repeat at $idx: ${picks.map { it.candidate.primaryArtist }}",
            )
        }

        val singleArtistPool = (1..5).map { i -> cand("s$i", "mylene farmer", 5.0f - i * 0.1f) }
        val singlePicks = WaveQueueDiversifier.selectDiversified(
            candidates = singleArtistPool,
            useVectorScore = true,
            limit = 5,
            mode = OurWaveMode.LIBRARY,
            focusedArtist = null,
            maxPerArtistInBatch = 2,
            hardMaxPerArtist = null,
            minArtistSpacing = 0,
            recentArtistNames = emptyList(),
            startsAfterFamiliar = false,
            interleaveClusters = false,
            canExplore = false,
            safeEpsilon = 0f,
            random = Random(1),
        )
        assertEquals(5, singlePicks.size, "Single-artist library pool must still fill the requested batch")
    }

    @Test
    fun trackSourceShortLabelDistinguishesYouTubeAndWebFallback() {
        assertEquals("YT", resolveTrackSourceShortLabel("yt:dQw4w9WgXcQ", isLocalTrack = false, isRemoteFallback = false))
        assertEquals("WEB", resolveTrackSourceShortLabel("yt:dQw4w9WgXcQ", isLocalTrack = false, isRemoteFallback = true))
        assertEquals("YT · выкл", resolveTrackSourceShortLabel("liked:yt:dQw4w9WgXcQ", isLocalTrack = false))
        assertEquals("SC", resolveTrackSourceShortLabel("sc:12345", isLocalTrack = false))
        assertEquals("Диск", resolveTrackSourceShortLabel("local:/music/a.mp3", isLocalTrack = true))
        assertEquals("ЯМ", resolveTrackSourceShortLabel("12345678", isLocalTrack = false))
    }

    @Test
    fun trimWeakLockedCandidatesDropsLowTailWhileProtectingMultiArtistFloor() {
        fun cand(id: String, artist: String, score: Float, familiar: Boolean = false) = RankedWaveCandidate(
            track = track(id, artist),
            primaryArtist = artist,
            originSeed = null,
            isFamiliar = familiar,
            baseScore = score,
            vecScore = score,
            artistW = 0f,
            genreW = 0f,
            moodW = 0f,
            graphPos = 0f,
            graphCool = 0f,
            modeW = 0f,
            freshW = 0f,
            cooldownW = 0f,
            vecW = score,
            vecPos = 0f,
            vecRep = 0f,
            vecMeta = 0f,
            jitter = 0f,
        )

        val richPool = listOf(
            cand("g1", "gregorian", 1.5f),
            cand("g2", "gregorian", 1.2f),
            cand("g3", "gregorian", 0.9f),
            cand("e1", "enigma", 0.6f),
            cand("en1", "enya", -0.4f),
            cand("weak1", "random a", -1.6f),
            cand("weak2", "random b", -2.1f),
        )
        val (trimmed, effLimit) = OurWaveRanker.trimWeakLockedCandidates(
            scored = richPool,
            phase = WaveMoodPhase.LOCKED,
            mode = OurWaveMode.PERSONAL,
            limit = 7,
            focusedArtist = null,
            primaryAnchorArtistNorm = "gregorian",
            maxPerArtistInBatch = 2,
            effectiveDiversity = 0.25f,
        )
        assertEquals(5, trimmed.size)
        assertEquals(5, effLimit)
        assertTrue(trimmed.none { it.track.id.startsWith("weak") })

        val singleArtistEligible = listOf(
            cand("g1", "gregorian", 1.5f),
            cand("g2", "gregorian", 1.2f),
            cand("g3", "gregorian", 0.9f),
            cand("g4", "gregorian", 0.7f),
            cand("g5", "gregorian", 0.5f),
            cand("weak1", "random a", -1.6f),
            cand("weak2", "random b", -2.1f),
        )
        val (fallbackPool, fallbackLimit) = OurWaveRanker.trimWeakLockedCandidates(
            scored = singleArtistEligible,
            phase = WaveMoodPhase.LOCKED,
            mode = OurWaveMode.PERSONAL,
            limit = 7,
            focusedArtist = null,
            primaryAnchorArtistNorm = "gregorian",
            maxPerArtistInBatch = 2,
        )
        assertEquals(singleArtistEligible.size, fallbackPool.size)
        assertEquals(7, fallbackLimit)
    }

    @Test
    fun hookQuotaSelectorRotatesPopularFlagshipAboveTailAcrossSeeds() {
        val secondSlotSources = (0 until 24).map { seed ->
            val hooks = ExploreHookQuotaSelector.selectHooks(
                likes = listOf(track("l1", "Roxette")),
                softLikes = listOf(track("s1", "Enigma")),
                playlistTracks = listOf(track("p1", "Nightwish")),
                popularFlagshipTracks = listOf(track("f1", "Garbage")),
                limit = 4,
                familyResolver = {
                    when (it.artists.first().name) {
                        "Roxette" -> 2
                        "Enigma" -> 7
                        "Nightwish" -> 5
                        else -> 4
                    }
                },
                random = Random(seed),
            )
            assertEquals(WaveHookSource.LIKE, hooks.first().source)
            hooks[1].source
        }.toSet()
        assertTrue(WaveHookSource.POPULAR_FLAGSHIP in secondSlotSources)
    }

    @Test
    fun forceNetworkOrProxyChangeRebuildsActiveWaveTailEvenFromServerSource() = runBlocking {
        val nextCalls = AtomicInteger(0)
        val receivedBodies = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/api/recsys/activate") { ex ->
            val resp = """
                {
                  "access_token": "tok_live",
                  "refresh_token": "ref_live",
                  "api_base_url": "$baseUrl",
                  "expires_at": 4102444800,
                  "devices_used": 1,
                  "devices_limit": 3
                }
            """.trimIndent().encodeToByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api/recsys/next") { ex ->
            val body = ex.requestBody.readBytes().decodeToString()
            receivedBodies.add(body)
            val callNum = nextCalls.incrementAndGet()
            val resp = if (callNum == 1) {
                """
                {
                  "model_version": 2,
                  "server_basis_epoch": 1,
                  "ota_update_available": false,
                  "cold_start": false,
                  "tracks": [
                    {
                      "artist": "Alpha Band 1",
                      "title": "YM Track One",
                      "duration_ms": 210000,
                      "yandex_track_id": 500001,
                      "reason_code": "session_vibe"
                    },
                    {
                      "artist": "Beta Band 1",
                      "title": "YM Track Two",
                      "duration_ms": 215000,
                      "yandex_track_id": 500002,
                      "reason_code": "session_vibe"
                    }
                  ]
                }
                """.trimIndent().encodeToByteArray()
            } else {
                """
                {
                  "model_version": 2,
                  "server_basis_epoch": 1,
                  "ota_update_available": false,
                  "cold_start": false,
                  "tracks": [
                    {
                      "artist": "Gamma Band $callNum",
                      "title": "YT Fresh One $callNum",
                      "duration_ms": 210000,
                      "yt_video_id": "9bZkp7q19f0",
                      "reason_code": "session_vibe"
                    },
                    {
                      "artist": "Delta Band $callNum",
                      "title": "YT Fresh Two $callNum",
                      "duration_ms": 215000,
                      "yt_video_id": "fJ9rUzIMcZQ",
                      "reason_code": "session_vibe"
                    }
                  ]
                }
                """.trimIndent().encodeToByteArray()
            }
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val configMap = HashMap<String, String>()
        val likesStore = LikedTracksStore(
            scope = scope,
            getMusicStoragePath = { "" },
            readStorage = { null },
            writeStorage = { _, _ -> true },
        )
        val history = RecentPlaybackHistory(scope = scope, read = { null }, write = {})
        try {
            likesStore.loadFromDisk()
            history.awaitLoaded()
            val recSysClient = RecSysWaveClient(
                loadConfig = { configMap[it] },
                saveConfig = { k, v -> configMap[k] = v },
                generateDeviceId = { "dev-live-1" },
            )
            val coordinator = RemoteWaveCoordinator(
                scope = scope,
                client = recSysClient,
                personalPackStore = PersonalPackStore(
                    getMusicStoragePath = { "" },
                    readBytes = { null },
                    writeBytes = { _, _ -> true },
                ),
            )
            val ticket = "yamsync://recsys?t=${RemoteBase64.encodeUrlNoPad("""{"e":"$baseUrl","c":"otc1"}""".encodeToByteArray())}"
            assertIs<RemoteActivationResult.Success>(coordinator.activateWithTicket(ticket))

            var ytAvailable = false
            val availabilityResets = AtomicInteger(0)
            val fakeGateway = object : ArtistCatalogGateway {
                override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> = emptyList()
                override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> = listOf(
                    track("500001", "Alpha Band 1", "YM Track One").copy(available = true),
                    track("500002", "Beta Band 1", "YM Track Two").copy(available = true),
                ).filter { it.id in trackIds }
                override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> = emptyList()
            }
            val engine = OurWaveEngine(
                repository = MusicRepository(),
                likedTracksStore = likesStore,
                recentPlaybackHistory = history,
                getDownloadedTracks = { emptyList() },
                isTrackDisliked = { false },
                shouldSkipTrack = { false },
                isRecentRepeat = { false },
                checkYouTubeAvailable = { ytAvailable },
                hasYandexAccessToken = { true },
                remoteWaveCoordinator = coordinator,
                catalogGateway = fakeGateway,
            )
            val waveManager = WaveManager(
                scope = scope,
                repository = MusicRepository(),
                getAccessToken = { "ym-token" },
                ourWaveEngineProvider = { engine },
                onResetYouTubeAvailability = { availabilityResets.incrementAndGet() },
            )
            waveManager.attachRemoteWaveCoordinator(coordinator)
            waveManager.installInitialTracks(
                tracks = listOf(
                    track("1001", "Current Artist", "Current"),
                    track("1002", "Old Next", "Old 1"),
                    track("1003", "Old Tail", "Old 2"),
                ),
                seeds = listOf(OurWaveSeeds.PERSONAL),
            )
            waveManager.onRemoteWaveModeChanged("подключение")
            withTimeout(5_000L) {
                while (waveManager.effectiveWaveSource != WaveEngineSource.OUR_SERVER) {
                    delay(20L)
                }
            }
            // Wait until first rebuild settles before testing passive vs forced change.
            withTimeout(5_000L) {
                while (nextCalls.get() < 1 || waveManager.waveTracks.size < 2 || waveManager.waveTracks[1].id == "1002") {
                    delay(20L)
                }
            }
            assertEquals(1, nextCalls.get())
            assertEquals(listOf("1001", "500001", "500002"), waveManager.waveTracks.map { it.id })
            assertFalse(receivedBodies.first().contains("\"youtube\""), "Initial YM-only request must not advertise youtube")

            // Passive recovery keeps healthy queue unchanged when source is already OUR_SERVER.
            ytAvailable = true
            waveManager.onNetworkOrProxyChanged(forceRebuildTail = false)
            delay(150L)
            assertEquals(1, nextCalls.get())
            assertEquals(0, availabilityResets.get())

            // Explicit settings change forces availability reset and immediate tail rebuild without debounce.
            waveManager.onNetworkOrProxyChanged(forceRebuildTail = true)
            withTimeout(5_000L) {
                while (nextCalls.get() < 2 || waveManager.waveTracks.getOrNull(1)?.id != "yt:9bZkp7q19f0") {
                    delay(20L)
                }
            }
            assertEquals(1, availabilityResets.get())
            assertTrue(receivedBodies.last().contains("\"youtube\""), "Rebuilt request must include youtube in allowed_sources")
            assertEquals(listOf("1001", "yt:9bZkp7q19f0", "yt:fJ9rUzIMcZQ"), waveManager.waveTracks.map { it.id })
        } finally {
            likesStore.close()
            history.close()
            scope.cancel()
            server.stop(0)
        }
    }
}

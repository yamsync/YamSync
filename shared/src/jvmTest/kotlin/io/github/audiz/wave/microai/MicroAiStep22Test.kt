package io.github.audiz.wave.microai

import io.github.audiz.addons.AiFilterMode
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.ArtistSimilarityGraph
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.OurWaveTasteProfile
import io.github.audiz.wave.WaveMoodPhase
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MicroAiStep22Test {

    private fun loadBundledMap(): ArtistVectorMap {
        val candidates = listOf(
            File("src/commonMain/composeResources/files/artist_vectors.bin"),
            File("shared/src/commonMain/composeResources/files/artist_vectors.bin"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("artist_vectors.bin not found in ${candidates.map { it.absolutePath }}")
        return ArtistVectorMap.parse(file.readBytes())
    }

    private fun makeTrack(
        id: String,
        artist: String,
        title: String,
        artistId: Long = 0L,
        year: Int? = null,
        available: Boolean = true,
        durationMs: Long = 210_000L,
    ): FullTrackInfo = FullTrackInfo(
        id = id,
        title = title,
        artists = listOf(FullArtistInfo(id = artistId, name = artist)),
        albums = if (year != null) listOf(FullAlbumInfo(id = 1L, title = "Album", year = year)) else emptyList(),
        durationMs = durationMs,
        available = available,
    )

    @Test
    fun `ArtistVectorMap reverse ymArtistId index and topKLocalNeighborsOfSlot work on bundled 60k map`() {
        val map = loadBundledMap()
        val daftSlot = map.findSlotByName("Daft Punk")
        assertTrue(daftSlot >= 0)
        val ymId = map.ymArtistId(daftSlot)
        assertTrue(ymId > 0L, "Expected positive YM artist ID for Daft Punk, got $ymId")
        assertEquals(daftSlot, map.findSlotByYmId(ymId))

        val neighbors = map.topKLocalNeighborsOfSlot(daftSlot, k = 10, excludeConfirmedAi = true)
        assertEquals(10, neighbors.size)
        assertTrue(neighbors.none { it.slot == daftSlot })
        assertTrue(neighbors.all { map.aiLevel(it.slot) < 2 })
        assertTrue(neighbors.first().score >= 0.25f)
    }

    @Test
    fun `WaveSwitchbackController guarantees paired 50-50 balance and respects block size and modes`() {
        val ctrl = WaveSwitchbackController(
            experimentMode = WavePoolExperimentMode.SWITCHBACK,
            blockSize = 10,
            minSessionRotateOutcomes = 6,
            nowMs = { 1_700_000_000_000L },
            random = Random(12345),
        )

        // Non-switchback modes (OFFLINE, AI_PROMPT, or missing map) never participate in Switchback.
        assertNull(ctrl.currentAssignment(OurWaveMode.OFFLINE, mapAvailable = true).experimentName)
        assertNull(ctrl.currentAssignment(OurWaveMode.AI_PROMPT, mapAvailable = true).experimentName)
        assertNull(ctrl.currentAssignment(OurWaveMode.PERSONAL, mapAvailable = false).experimentName)

        // Paired balance: every pair of consecutive blocks has 1 LEGACY_RADIO + 1 VECTOR_CATALOG.
        val arms = ArrayList<WavePoolArm>()
        repeat(6) {
            val a = ctrl.currentAssignment(OurWaveMode.PERSONAL, mapAvailable = true)
            assertEquals(WaveSwitchbackController.EXPERIMENT_NAME, a.experimentName)
            assertNotNull(a.blockId)
            arms.add(a.arm)
            // Arm stays locked for all 9 outcomes before hitting blockSize = 10.
            repeat(9) {
                ctrl.onEvaluatedOutcome(a.arm.id)
                assertEquals(a.blockId, ctrl.currentAssignment(OurWaveMode.PERSONAL, true).blockId)
            }
            // 10th outcome rotates to next block.
            ctrl.onEvaluatedOutcome(a.arm.id)
            assertNotEquals(a.blockId, ctrl.currentAssignment(OurWaveMode.PERSONAL, true).blockId)
        }
        assertEquals(3, arms.count { it == WavePoolArm.VECTOR_CATALOG })
        assertEquals(3, arms.count { it == WavePoolArm.LEGACY_RADIO })
        for (pair in 0 until 3) {
            assertNotEquals(arms[pair * 2], arms[pair * 2 + 1])
        }

        // Session boundary rotates if >= 6 outcomes occurred in the current block, otherwise stays locked.
        val beforeShort = ctrl.currentAssignment(OurWaveMode.PERSONAL, true)
        repeat(4) { ctrl.onEvaluatedOutcome(beforeShort.arm.id) }
        ctrl.onNewSessionStarted()
        assertEquals(beforeShort.blockId, ctrl.currentAssignment(OurWaveMode.PERSONAL, true).blockId)
        repeat(2) { ctrl.onEvaluatedOutcome(beforeShort.arm.id) }
        ctrl.onNewSessionStarted()
        assertNotEquals(beforeShort.blockId, ctrl.currentAssignment(OurWaveMode.PERSONAL, true).blockId)
    }

    @Test
    fun `VectorCatalogPoolCollector selects coherent 32D artists in EXPLORING, LOCKED and DISCOVER`() {
        val map = loadBundledMap()
        val likes = listOf(
            LikedTrackEntry(key = "k1", artist = "Кино", title = "Группа крови", likedAt = 1_700_000_000_000L),
            LikedTrackEntry(key = "k2", artist = "Daft Punk", title = "Around the World", likedAt = 1_700_000_000_000L),
            LikedTrackEntry(key = "k3", artist = "Enigma", title = "Sadeness", likedAt = 1_700_000_000_000L),
            LikedTrackEntry(key = "k4", artist = "Within Temptation", title = "Ice Queen", likedAt = 1_700_000_000_000L),
        )
        val agg = MicroAiCrdt.aggregate(emptyMap())
        val clusters = MicroAiCrdt.rebuildClusters(map, agg, likes, hiddenArtistNames = listOf("Скриптонит"), nowMs = 1_705_000_000_000L)
        val profile = OurWaveTasteProfile(
            artistWeights = mapOf("кино" to 3.0f, "daft punk" to 3.0f, "enigma" to 3.0f, "within temptation" to 2.5f),
            genreWeights = emptyMap(),
            likedKeys = setOf("k1", "k2", "k3", "k4"),
        )
        val ring = SessionRepulsionRing()
        val kinoSlot = map.findSlotByName("Кино")
        ring.recordSkip("кино", kinoSlot, artistAffinity = 0f, explicitNotInMood = true)

        // EXPLORING PERSONAL: selects multi-cluster targets while respecting SessionRepulsionRing & AI filter.
        val explorePlan = VectorCatalogPoolCollector.selectTargetArtists(
            map = map,
            clusters = clusters,
            repulsionRing = ring,
            sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.EXPLORING),
            profile = profile,
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = setOf("Скриптонит"),
            aiFilterMode = AiFilterMode.SKIP_IN_WAVE,
            random = Random(7),
        )
        assertTrue(explorePlan.targets.size >= 6, "FAILED explore size=${explorePlan.targets.size} clusters=${clusters.clusters.size}")
        assertTrue(explorePlan.targets.none { it.slot == kinoSlot }, "FAILED Repulsed Кино must be excluded")
        assertTrue(explorePlan.targets.all { map.aiLevel(it.slot) < 2 }, "FAILED Confirmed AI must be excluded")

        // DISCOVER: excludes known liked artists (weights > 0.35).
        val discoverPlan = VectorCatalogPoolCollector.selectTargetArtists(
            map = map,
            clusters = clusters,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.EXPLORING),
            profile = profile,
            mode = OurWaveMode.DISCOVER,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = emptySet(),
            aiFilterMode = AiFilterMode.SKIP_IN_WAVE,
            random = Random(9),
        )
        assertTrue(discoverPlan.targets.size >= 5, "FAILED discover size=${discoverPlan.targets.size}")
        assertTrue(
            discoverPlan.targets.none { it.matchKey in setOf("кино", "daft punk", "enigma", "within temptation") },
            "FAILED DISCOVER picked known artist: ${discoverPlan.targets.map { it.matchKey }}",
        )

        // LOCKED on Enigma: selects close Enigma peers & tags anchorOriginSeedKeys.
        val enigmaSlot = map.findSlotByName("Enigma")
        val lockedPlan = VectorCatalogPoolCollector.selectTargetArtists(
            map = map,
            clusters = clusters,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                positiveAnchors = listOf(makeTrack("a1", "Enigma", "Sadeness", year = 1990)),
            ),
            profile = profile,
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = emptySet(),
            aiFilterMode = AiFilterMode.SKIP_IN_WAVE,
            random = Random(11),
        )
        assertTrue(lockedPlan.targets.size >= 6, "FAILED locked size=${lockedPlan.targets.size}")
        assertTrue("anchor:$enigmaSlot" in lockedPlan.anchorOriginSeedKeys, "FAILED anchorOrigin missing")
        assertTrue(lockedPlan.targets.all { it.originSeed == "anchor:$enigmaSlot" }, "FAILED origin mismatch")
        // Every non-anchor target must have real density-normalized localSimilarity >= 0.10 to Enigma.
        assertTrue(
            lockedPlan.targets.all { it.slot == enigmaSlot || map.localSimilarity(it.slot, enigmaSlot) >= 0.10f },
            "FAILED locked localSim < 0.10",
        )
    }

    @Test
    fun `VectorCatalogPoolCollector batches Yandex details, falls back to YouTube on region-lock and caches top-10`() = runBlocking {
        val map = loadBundledMap()
        val enigmaSlot = map.findSlotByName("Enigma")
        val enigmaYm = map.ymArtistId(enigmaSlot)
        assertTrue(enigmaYm > 0L)

        var ymIdCalls = 0
        var ymDetailBatchCalls = 0
        var ytSearchCalls = 0
        val fakeGateway = object : ArtistCatalogGateway {
            override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> {
                ymIdCalls++
                // Simulate region-lock on Enigma (unavailable on Yandex), while neighbors are available on Yandex!
                return if (ymArtistId == enigmaYm) {
                    listOf("999001:1", "999002:1")
                } else {
                    listOf("${ymArtistId}01:1", "${ymArtistId}02:1", "${ymArtistId}03:1")
                }
            }

            override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> {
                ymDetailBatchCalls++
                return trackIds.map { raw ->
                    val num = raw.substringBefore(':')
                    if (num.startsWith("99900")) {
                        // Region-locked unavailable track on Yandex
                        makeTrack(num, "Enigma", "Unavailable $num", available = false)
                    } else {
                        val ymArtId = num.dropLast(2).toLongOrNull() ?: 0L
                        val slot = map.findSlotByYmId(ymArtId)
                        val name = if (slot >= 0) map.displayName(slot) else "Artist $ymArtId"
                        makeTrack(num, name, "Track $num", artistId = ymArtId, available = true)
                    }
                }
            }

            override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> {
                ytSearchCalls++
                return listOf(
                    makeTrack("yt:good1_$artistName", artistName, "Real Song 1"),
                    makeTrack("yt:good2_$artistName", artistName, "Real Song 2"),
                    // Polluted unrelated search result + slowed junk upload must be rejected!
                    makeTrack("yt:wrong_$artistName", "Random Cover Band", "$artistName Tribute"),
                    makeTrack("yt:junk_$artistName", artistName, "Real Song (slowed + reverb)"),
                )
            }
        }

        val collector = VectorCatalogPoolCollector(
            gateway = fakeGateway,
            nowMs = { 1_700_000_000_000L },
            interYtRequestDelayMs = 0L,
        )
        val sessionMood = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.LOCKED,
            positiveAnchors = listOf(makeTrack("seed_e", "Enigma", "Sadeness", year = 1990)),
        )
        val emptyProfile = OurWaveTasteProfile(emptyMap(), emptyMap(), emptySet())

        val first = collector.collect(
            map = map,
            clusters = TasteClusterSnapshot.EMPTY,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = sessionMood,
            profile = emptyProfile,
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = emptySet(),
            excludedNormalizedIds = emptySet(),
            excludedTasteKeys = emptySet(),
            isTrackDisliked = { false },
            shouldSkipTrack = { false },
            isRecentRepeat = { false },
            hasYandexAccessToken = true,
            isYouTubeAvailable = { true },
            aiFilterMode = AiFilterMode.SKIP_IN_WAVE,
            random = Random(42),
        )
        assertTrue(first.candidates.size >= 12, "Expected rich catalog pool, got ${first.candidates.size}")
        assertTrue(first.yandexTrackCount > 0, "Expected Yandex native catalog tracks")
        assertTrue(ymDetailBatchCalls in 1..2, "Expected batched Yandex details (<=2 calls), got $ymDetailBatchCalls")
        // Verify unrelated YouTube cover and slowed upload were strictly filtered out.
        assertTrue(first.candidates.none { it.second.id.contains("wrong_") || it.second.id.contains("junk_") })

        val callsAfterFirst = ymIdCalls + ymDetailBatchCalls + ytSearchCalls

        // Second call for the same neighborhood hits top-10 artist cache with minimal/zero new network calls.
        val second = collector.collect(
            map = map,
            clusters = TasteClusterSnapshot.EMPTY,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = sessionMood,
            profile = emptyProfile,
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = emptySet(),
            excludedNormalizedIds = emptySet(),
            excludedTasteKeys = emptySet(),
            isTrackDisliked = { false },
            shouldSkipTrack = { false },
            isRecentRepeat = { false },
            hasYandexAccessToken = true,
            isYouTubeAvailable = { true },
            aiFilterMode = AiFilterMode.SKIP_IN_WAVE,
            random = Random(42),
        )
        assertTrue(second.cacheHitArtists >= 5, "Expected >=5 cached artist hits on second batch, got ${second.cacheHitArtists}")
        assertTrue((ymIdCalls + ymDetailBatchCalls + ytSearchCalls) <= callsAfterFirst + 2)
    }

    @Test
    fun `OurWaveRanker rankAndDiversifyWithMicroAi ranks 32D peers above repulsed and out-of-season tracks`() {
        val map = loadBundledMap()
        val ring = SessionRepulsionRing()
        val kinoSlot = map.findSlotByName("Кино")
        ring.recordSkip("кино", kinoSlot, artistAffinity = 0f, explicitNotInMood = true)

        val sessionMood = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.LOCKED,
            positiveAnchors = listOf(makeTrack("a1", "Enigma", "Sadeness", year = 1990)),
            lockedYears = listOf(1990),
        )
        val ctx = MicroAiRankingContext.build(
            map = map,
            aggregated = MicroAiCrdt.aggregate(emptyMap()),
            clusters = TasteClusterSnapshot.EMPTY,
            sessionMood = sessionMood,
            repulsionRing = ring,
            similarityGraph = ArtistSimilarityGraph.EMPTY,
            mode = OurWaveMode.PERSONAL,
            focusedArtist = null,
            recentArtistNames = emptyList(),
            timeContext = LocalTimeContext(month = 7, dayOfMonth = 15, isWeekend = false, dayBucket = 2),
        )
        val enigmaSlot = map.findSlotByName("Enigma")
        val candidates = listOf(
            makeTrack("t_df", "Deep Forest", "Sweet Lullaby", year = 1992),
            makeTrack("t_xmas", "Wham!", "Last Christmas", year = 1984),
            makeTrack("t_kino", "Кино", "Группа крови", year = 1988),
            makeTrack("t_bs", "Blue Stone", "Breathe", year = 2004),
        )
        val ranked = OurWaveRanker.rankAndDiversifyWithMicroAi(
            candidates = candidates,
            profile = OurWaveTasteProfile(emptyMap(), emptyMap(), emptySet()),
            rankingContext = ctx,
            mode = OurWaveMode.PERSONAL,
            limit = 4,
            recentArtistNames = emptyList(),
            sessionMood = sessionMood,
            originSeedsByTrackId = mapOf("t_df" to "anchor:$enigmaSlot", "t_bs" to "anchor:$enigmaSlot"),
            anchorOriginSeedKeys = setOf("anchor:$enigmaSlot"),
            explorationEpsilon = 0f,
            random = Random(1),
        )
        assertEquals(4, ranked.tracks.size)
        assertTrue(ranked.tracks[0].id in setOf("t_df", "t_bs"), "Expected Enigma peer first, got ${ranked.tracks[0].id}")
        assertTrue(ranked.tracks.last().id in setOf("t_kino", "t_xmas"), "Expected repulsed/out-of-season last, got ${ranked.tracks.last().id}")
        assertEquals(4, ranked.topPoolCandidates.size)
        assertTrue(ranked.traceItems.first().score > ranked.traceItems.last().score + 2.0f)
    }

    @Test
    fun `artistMatchesCatalogTarget rejects covers and unrelated YouTube search results`() {
        val exact = makeTrack("yt:1", "Daft Punk", "One More Time")
        val topic = makeTrack("yt:2", "Daft Punk - Topic", "Around the World")
        val collab = makeTrack("yt:3", "Daft Punk", "Instant Crush (feat. Julian Casablancas)")
        val cover = makeTrack("yt:4", "Vitamin String Quartet", "Daft Punk Tribute")
        val key = ArtistNameNormalizer.normalizeArtistMatchKey("Daft Punk")

        assertTrue(VectorCatalogPoolCollector.artistMatchesCatalogTarget(exact, "Daft Punk", key))
        assertTrue(VectorCatalogPoolCollector.artistMatchesCatalogTarget(topic, "Daft Punk", key))
        assertTrue(VectorCatalogPoolCollector.artistMatchesCatalogTarget(collab, "Daft Punk", key))
        assertFalse(VectorCatalogPoolCollector.artistMatchesCatalogTarget(cover, "Daft Punk", key))
    }
}

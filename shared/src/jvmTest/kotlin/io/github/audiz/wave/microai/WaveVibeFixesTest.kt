package io.github.audiz.wave.microai

import io.github.audiz.addons.AiFilterMode
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackEndReason
import io.github.audiz.player.TrackPlayStatEntry
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.ArtistSimilarityGraph
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker
import io.github.audiz.wave.OurWaveSessionMood
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.OurWaveTasteProfile
import io.github.audiz.wave.WaveMoodPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaveVibeFixesTest {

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
        genre: String? = null,
        year: Int? = null,
        extraArtists: List<String> = emptyList(),
        version: String? = null,
        albumTitle: String? = null,
    ): FullTrackInfo = FullTrackInfo(
        id = id,
        title = title,
        version = version,
        artists = (listOf(artist) + extraArtists).map { FullArtistInfo(id = 0L, name = it) },
        albums = if (genre != null || year != null || albumTitle != null) {
            listOf(FullAlbumInfo(id = 1L, title = albumTitle ?: "Album", genre = genre, year = year))
        } else {
            emptyList()
        },
        durationMs = 210_000L,
        available = true,
    )

    @Test
    fun `anchor-scaled local similarity ranks closer cosine peers ahead of noisy high-sigma hubs`() {
        val map = loadBundledMap()
        val blankJones = map.findSlotByName("Blank & Jones")
        val ayla = map.findSlotByName("Ayla")
        assertTrue(blankJones >= 0 && ayla >= 0)

        val bjTop = map.topKLocalNeighborsOfSlot(blankJones, k = 5, excludeConfirmedAi = true)
            .map { map.displayName(it.slot) }
        assertTrue("Rue Du Soleil" in bjTop, "Expected Rue Du Soleil in Blank & Jones top-5: $bjTop")
        assertFalse("Miro" in bjTop, "Broad homonym Miro should not outrank closer peers: $bjTop")

        val aylaTop = map.topKLocalNeighborsOfSlot(ayla, k = 3, excludeConfirmedAi = true)
            .map { map.displayName(it.slot) }
        assertEquals("Rank 1", aylaTop.first(), "Expected Rank 1 (#1 cosine) at top for Ayla, got $aylaTop")
    }

    @Test
    fun `active anchor origin survives two skips while stale anchor origin is dropped`() {
        val mood = OurWaveSessionMood()
        val anchorTrack = makeTrack("1001", "Ayla", "Ayla, Pt. 2", genre = "trance", year = 1999)
        mood.onTrackLiked(anchorTrack)
        mood.recordActiveAnchorOrigins(setOf("anchor:2247"))
        mood.registerBatchOrigins(
            mapOf(
                "2001" to "anchor:2247",
                "2002" to "anchor:2247",
                "3001" to "anchor:999",
                "3002" to "anchor:999",
            )
        )

        val s1 = mood.onTrackOutcome(makeTrack("2001", "Peer A", "A"), listenedMs = 3_000L, durationMs = 200_000L, completed = false)
        val s2 = mood.onTrackOutcome(makeTrack("2002", "Peer B", "B"), listenedMs = 3_000L, durationMs = 200_000L, completed = false)
        assertNull(s1.dropOriginSeedId)
        assertNull(s2.dropOriginSeedId, "Active anchor:* origin must not be dropped after 2 skips")

        val moodStale = OurWaveSessionMood()
        moodStale.onTrackLiked(anchorTrack)
        moodStale.recordActiveAnchorOrigins(setOf("anchor:2247"))
        moodStale.registerBatchOrigins(mapOf("3001" to "anchor:999", "3002" to "anchor:999"))
        moodStale.onTrackOutcome(makeTrack("3001", "Old A", "A"), listenedMs = 3_000L, durationMs = 200_000L, completed = false)
        val stale2 = moodStale.onTrackOutcome(makeTrack("3002", "Old B", "B"), listenedMs = 3_000L, durationMs = 200_000L, completed = false)
        assertEquals("anchor:999", stale2.dropOriginSeedId)
    }

    @Test
    fun `neutral listen while locked does not hijack anchors and positive steps decay old genres faster`() {
        val mood = OurWaveSessionMood()
        mood.onTrackLiked(makeTrack("1", "Roxette", "The Look", genre = "pop", year = 1989))
        mood.onTrackOutcome(makeTrack("2", "Ayla", "Ayla, Pt. 2", genre = "trance", year = 1999), listenedMs = 200_000L, durationMs = 200_000L, completed = true)
        mood.onTrackOutcome(makeTrack("3", "Blank & Jones", "Mind of the Wonderful", genre = "trance", year = 2004), listenedMs = 120_000L, durationMs = 240_000L, completed = false)
        val snap = mood.snapshot()
        assertFalse(snap.positiveAnchors.any { it.title == "Mind of the Wonderful" })

        mood.onTrackOutcome(makeTrack("4", "Rank 1", "Airwave", genre = "trance", year = 2000), listenedMs = 200_000L, durationMs = 200_000L, completed = true)
        mood.onTrackOutcome(makeTrack("5", "ATB", "9 PM", genre = "trance", year = 1999), listenedMs = 200_000L, durationMs = 200_000L, completed = true)
        assertFalse("pop" in mood.snapshot().lockedGenres, "Old genre should decay out quickly: ${mood.snapshot().lockedGenres}")
    }

    @Test
    fun `graph fusion, alias dedup, cover filtering, collab mismatch and collab anchor slot alignment work`() {
        val map = loadBundledMap()
        val graph = ArtistSimilarityGraph(
            mapOf(
                "blank & jones" to mapOf(
                    "schiller" to 0.72f,
                    "paul van dyk" to 0.56f,
                    "atb" to 0.42f,
                ),
                "roxette" to mapOf(
                    "belinda carlisle" to 0.60f,
                ),
            )
        )
        val bjPlan = VectorCatalogPoolCollector.selectTargetArtists(
            map = map,
            clusters = TasteClusterSnapshot.EMPTY,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                positiveAnchors = listOf(makeTrack("b1", "Blank & Jones", "Mind of the Wonderful", year = 2004)),
            ),
            profile = OurWaveTasteProfile(emptyMap(), emptyMap(), emptySet()),
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = emptySet(),
            aiFilterMode = AiFilterMode.LABELS,
            similarityGraph = graph,
            random = Random(3),
        )
        val bjNames = bjPlan.targets.map { it.displayName }.toSet()
        assertTrue("Schiller" in bjNames || "Paul van Dyk" in bjNames, "Expected graph peers for Blank & Jones: $bjNames")

        val roxPlan = VectorCatalogPoolCollector.selectTargetArtists(
            map = map,
            clusters = TasteClusterSnapshot.EMPTY,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                positiveAnchors = listOf(makeTrack("r1", "Roxette", "The Look", year = 1989)),
            ),
            profile = OurWaveTasteProfile(emptyMap(), emptyMap(), emptySet()),
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = emptySet(),
            aiFilterMode = AiFilterMode.LABELS,
            similarityGraph = graph,
            random = Random(3),
        )
        val roxNames = roxPlan.targets.map { it.displayName }
        assertTrue(roxNames.none { OurWaveRanker.isLowQualityArtistName(it) }, "Cover compilation leaked: $roxNames")
        assertFalse("Roxette" in roxNames && "PG Roxette" in roxNames, "Expected alias dedup between Roxette & PG Roxette: $roxNames")

        val enigmaSlot = map.findSlotByName("Enigma")
        assertTrue(VectorCatalogPoolCollector.hasMismatchedCollaboration(makeTrack("c1", "Enigma", "Track", extraArtists = listOf("Metallica")), enigmaSlot, map))
        assertFalse(VectorCatalogPoolCollector.hasMismatchedCollaboration(makeTrack("c2", "Enigma", "Track", extraArtists = listOf("Deep Forest")), enigmaSlot, map))

        val atbSlot = map.findSlotByName("ATB")
        val heatherSlot = map.findSlotByName("Heather Nova")
        if (atbSlot >= 0 && heatherSlot >= 0 && map.familyId(atbSlot) != map.familyId(heatherSlot)) {
            val picked = map.resolveAnchorSlotForSession(
                artists = listOf(FullArtistInfo(0L, "ATB"), FullArtistInfo(0L, "Heather Nova")),
                fallbackArtistName = "ATB",
                referenceFamilies = setOf(map.familyId(heatherSlot)),
            )
            assertEquals(heatherSlot, picked)
        }

        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q1", "PPK", "Reloaded Robots (Outro)")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q2", "Moodswings", "Sleepy Head (beats intro)")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q3", "The Big 80s Guys", "Time After Time")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q4", "80's Greatest Hits", "Down Under")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q5", "Someone", "Take On Me | Female Cover | Band")))
    }

    @Test
    fun `script comfort skips bias-absorbing updates and weightsEpoch resets stale weights preserving artist deltas`(): Unit = runBlocking {
        val features = FloatArray(MicroAiWeightSpec.FEATURE_COUNT).apply {
            this[MicroAiWeightSpec.IDX_SCRIPT_COMFORT] = 1.0f
            this[MicroAiWeightSpec.IDX_COS_ACTIVE] = 0.7f
        }
        val res = MicroAiLearner.processOutcome(
            localReplica = MicroAiDeviceReplica(),
            aggregated = MicroAiCrdt.aggregate(emptyMap()),
            event = MicroAiTrainingEvent(
                artistKey = "ayla",
                artistSlot = 1,
                artistAffinityBeforePlay = 0f,
                featuresBeforePlay = features,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.LOCKED,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 4_000L,
                durationMs = 200_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = LocalTimeContext(month = 12, dayOfMonth = 24, isWeekend = false, dayBucket = 3),
            ),
            repulsionRing = SessionRepulsionRing(),
            autoplayStreakBefore = 0,
        )
        assertEquals(0f, res.updatedReplica.deltaWeights[MicroAiWeightSpec.IDX_SCRIPT_COMFORT], 1e-6f)

        val storage = HashMap<String, String>()
        val oldFile = MicroAiTasteModelFile(
            version = 1,
            weightsEpoch = 1,
            localDeviceId = "dev_test",
            replicas = mapOf(
                "dev_test" to MicroAiDeviceReplica(
                    seq = 10L,
                    deltaBias = -1.2f,
                    deltaWeights = List(MicroAiWeightSpec.FEATURE_COUNT) { -0.5f },
                    artistDeltas = mapOf("enigma" to MicroAiArtistDelta(posW = 3.5f)),
                )
            ),
        )
        val path = TasteModelStore.modelFilePath("/mem")
        storage[path] = Json { encodeDefaults = true }.encodeToString(MicroAiTasteModelFile.serializer(), oldFile)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = TasteModelStore(
                scope = scope,
                getMusicStoragePath = { "/mem" },
                readStorage = { storage[it] },
                writeStorage = { p, content -> storage[p] = content; true },
                debounceMs = 0L,
            )
            store.awaitLoaded()
            val agg = store.snapshotAggregated()
            assertEquals(0f, agg.bias, 1e-6f)
            assertTrue(agg.deltaWeights.all { it == 0f })
            assertEquals(3.5f, agg.artistTaste["enigma"]?.posW ?: 0f, 1e-5f)
            store.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `exploring keeps more than 8 scenes, caps single-artist dominance and rotates via triedExploreClusters`() {
        val map = loadBundledMap()
        val distinctArtists = listOf(
            "Roxette", "Enigma", "Mylène Farmer", "Marvel83'", "Nightwish",
            "Garbage", "Sarah Brightman", "Robert Miles", "Keep Shelly in Athens",
            "Fleetwood Mac", "Gregorian", "OceanLab",
        )
        val likes = distinctArtists.mapIndexed { idx, name ->
            LikedTrackEntry(key = "k$idx", artist = name, title = "Song $idx", likedAt = 1_700_000_000_000L)
        }
        val agg = MicroAiCrdt.aggregate(
            mapOf(
                "d" to MicroAiDeviceReplica(
                    seq = 50L,
                    artistDeltas = mapOf(
                        "timo tolkki's avalon" to MicroAiArtistDelta(posW = 32.9f, alpha = 32.9f, beta = 1.0f),
                    ),
                )
            )
        )
        val snap = MicroAiCrdt.rebuildClusters(map, agg, likes, nowMs = 1_705_000_000_000L)
        assertTrue(snap.clusters.size > 8, "Expected >8 distinct clusters, got ${snap.clusters.size}")
        val avalonCluster = snap.clusters.firstOrNull { it.label.contains("Timo Tolkki", ignoreCase = true) }
        assertTrue(avalonCluster == null || avalonCluster.alpha <= 6.5f, "Single artist alpha must be capped: $avalonCluster")

        val allTried = snap.clusters.dropLast(3).mapTo(HashSet()) {
            VectorCatalogPoolCollector.clusterOriginKey(it.medoidSlot)
        }
        val expectedRemaining = snap.clusters.takeLast(3).mapTo(HashSet()) {
            VectorCatalogPoolCollector.clusterOriginKey(it.medoidSlot)
        }
        val plan = VectorCatalogPoolCollector.selectTargetArtists(
            map = map,
            clusters = snap,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.EXPLORING,
                triedExploreClusters = allTried,
            ),
            profile = OurWaveTasteProfile(emptyMap(), emptyMap(), emptySet()),
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = emptySet(),
            aiFilterMode = AiFilterMode.LABELS,
            random = Random(7),
        )
        assertEquals(expectedRemaining, plan.exploredClusterKeys.toSet())
    }

    @Test
    fun `exploring stratifies families, cools skipped family, prioritizes core scenes and survives index renumbering`() {
        val map = loadBundledMap()
        val roxetteSlot = map.findSlotByName("Roxette")
        val enigmaSlot = map.findSlotByName("Enigma")
        val gregorianSlot = map.findSlotByName("Gregorian")
        val nightwishSlot = map.findSlotByName("Nightwish")
        val marvelSlot = map.findSlotByName("Marvel83'")
        val dynatronSlot = map.findSlotByName("Dynatron")
        val garbageSlot = map.findSlotByName("Garbage")
        assertTrue(listOf(roxetteSlot, enigmaSlot, gregorianSlot, nightwishSlot, marvelSlot, dynatronSlot, garbageSlot).all { it >= 0 })

        // Build clusters where index order differs from medoid identity and family 1 (synth/electronic) has multiple scenes.
        val synthFam = map.familyId(marvelSlot)
        val snap = TasteClusterSnapshot(
            basisEpoch = map.basisEpoch,
            clusters = listOf(
                TasteCluster(0, marvelSlot, intArrayOf(marvelSlot), "Marvel83'", 10f, 10f, 3f, FloatArray(8), synthFam, likesCount = 6),
                TasteCluster(1, dynatronSlot, intArrayOf(dynatronSlot), "Dynatron", 6f, 5f, 2f, FloatArray(8), synthFam, likesCount = 3),
                TasteCluster(2, roxetteSlot, intArrayOf(roxetteSlot), "Roxette", 12f, 13f, 7f, FloatArray(8), map.familyId(roxetteSlot), likesCount = 12),
                TasteCluster(3, enigmaSlot, intArrayOf(enigmaSlot), "Enigma", 12f, 12f, 6f, FloatArray(8), map.familyId(enigmaSlot), likesCount = 11),
                TasteCluster(4, nightwishSlot, intArrayOf(nightwishSlot), "Nightwish", 9f, 15f, 7f, FloatArray(8), map.familyId(nightwishSlot), likesCount = 5),
                TasteCluster(5, garbageSlot, intArrayOf(garbageSlot), "Garbage", 1.5f, 1.8f, 1.0f, FloatArray(8), map.familyId(garbageSlot), likesCount = 1),
            ),
            dislikedSlots = IntArray(0),
            scriptComfortByClass = emptyMap(),
        )

        // Legacy index-renumbered key "cluster:99:<marvelSlot>" must still exclude marvelSlot even though its current index is 0.
        val mood = OurWaveSessionMood()
        val dummyTrack = makeTrack("s1", "Marvel83'", "Lost Highway")
        mood.onTrackOutcome(dummyTrack, listenedMs = 2_000L, durationMs = 200_000L, completed = false, familyId = synthFam)
        mood.onTrackOutcome(dummyTrack, listenedMs = 2_000L, durationMs = 200_000L, completed = false, familyId = synthFam)
        val cooledSnap = mood.snapshot()
        assertTrue(synthFam in cooledSnap.cooledFamilies, "Expected skipped family $synthFam to cool after 2 EXPLORING skips")

        val plan = VectorCatalogPoolCollector.selectTargetArtists(
            map = map,
            clusters = snap,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = cooledSnap.copy(triedExploreClusters = setOf("cluster:99:$marvelSlot")),
            profile = OurWaveTasteProfile(emptyMap(), emptyMap(), emptySet()),
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = emptySet(),
            aiFilterMode = AiFilterMode.LABELS,
            random = Random(3),
        )
        val pickedFamilies = plan.exploredClusterKeys.mapNotNull { key ->
            val slot = VectorCatalogPoolCollector.parseMedoidSlotKey(key)
            snap.clusters.firstOrNull { it.medoidSlot == slot }?.familyId
        }
        assertTrue(synthFam !in pickedFamilies, "Cooled family must be avoided when non-cooled alternatives exist: $pickedFamilies")
        assertEquals(pickedFamilies.size, pickedFamilies.distinct().size, "Each picked cluster must represent a distinct family: $pickedFamilies")

        // Core scenes (>=2 likes) must dominate the first 2 slots even when a 1-like cluster has higher variance.
        val corePlan = VectorCatalogPoolCollector.selectTargetArtists(
            map = map,
            clusters = snap,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.EXPLORING),
            profile = OurWaveTasteProfile(emptyMap(), emptyMap(), emptySet()),
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = emptySet(),
            aiFilterMode = AiFilterMode.LABELS,
            random = Random(11),
        )
        val firstTwoSlots = corePlan.exploredClusterKeys.take(2).mapNotNull { VectorCatalogPoolCollector.parseMedoidSlotKey(it) }
        val firstTwoCoreCount = firstTwoSlots.count { sl ->
            (snap.clusters.firstOrNull { it.medoidSlot == sl }?.likesCount ?: 0) >= MicroAiCrdt.CORE_CLUSTER_MIN_LIKES
        }
        assertEquals(2, firstTwoCoreCount, "First two EXPLORING scenes must come from core (>=2 likes) clusters: $firstTwoSlots")
    }

    @Test
    fun `exploring skips dampen bias drop relative to locked skips`() {
        val baseFeatures = FloatArray(MicroAiWeightSpec.FEATURE_COUNT).apply {
            this[MicroAiWeightSpec.IDX_BEST_CLUSTER_SIM] = 0.6f
        }
        val baseAgg = MicroAiCrdt.aggregate(emptyMap())
        val tc = LocalTimeContext(month = 12, dayOfMonth = 24, isWeekend = false, dayBucket = 3)
        val exploringRes = MicroAiLearner.processOutcome(
            localReplica = MicroAiDeviceReplica(),
            aggregated = baseAgg,
            event = MicroAiTrainingEvent(
                artistKey = "test",
                artistSlot = 1,
                artistAffinityBeforePlay = 0f,
                featuresBeforePlay = baseFeatures,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.EXPLORING,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 2_000L,
                durationMs = 200_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = tc,
            ),
            repulsionRing = SessionRepulsionRing(),
            autoplayStreakBefore = 0,
        )
        val lockedRes = MicroAiLearner.processOutcome(
            localReplica = MicroAiDeviceReplica(),
            aggregated = baseAgg,
            event = MicroAiTrainingEvent(
                artistKey = "test",
                artistSlot = 1,
                artistAffinityBeforePlay = 0f,
                featuresBeforePlay = baseFeatures,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.LOCKED,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 2_000L,
                durationMs = 200_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = tc,
            ),
            repulsionRing = SessionRepulsionRing(),
            autoplayStreakBefore = 0,
        )
        assertTrue(
            exploringRes.updatedReplica.deltaBias > lockedRes.updatedReplica.deltaBias * 0.25f,
            "EXPLORING skip bias drop (${exploringRes.updatedReplica.deltaBias}) must be far smaller than LOCKED (${lockedRes.updatedReplica.deltaBias})",
        )
    }

    @Test
    fun `exploring opens with familiar hook track even when cluster candidates have origins`() {
        val map = loadBundledMap()
        val enigmaSlot = map.findSlotByName("Enigma")
        val marvelSlot = map.findSlotByName("Marvel83'")
        val dynatronSlot = map.findSlotByName("Dynatron")
        assertTrue(enigmaSlot >= 0 && marvelSlot >= 0 && dynatronSlot >= 0)

        val hook = makeTrack("h1", "Enigma", "Sadeness")
        val c1 = makeTrack("c1", "Unknown Artist A", "Track A")
        val c2 = makeTrack("c2", "Unknown Artist B", "Track B")
        val c3 = makeTrack("c3", "Unknown Artist C", "Track C")
        val hookKeys = OurWaveRanker.trackTasteKeys(hook).toSet()
        val snap = TasteClusterSnapshot(
            basisEpoch = map.basisEpoch,
            clusters = listOf(
                TasteCluster(0, enigmaSlot, intArrayOf(enigmaSlot), "Enigma", 12f, 12f, 5f, FloatArray(8), map.familyId(enigmaSlot), likesCount = 11),
                TasteCluster(1, marvelSlot, intArrayOf(marvelSlot), "Marvel83'", 10f, 10f, 3f, FloatArray(8), map.familyId(marvelSlot), likesCount = 6),
            ),
            dislikedSlots = IntArray(0),
            scriptComfortByClass = emptyMap(),
        )
        val ctx = MicroAiRankingContext.build(
            map = map,
            aggregated = MicroAiCrdt.aggregate(emptyMap()),
            clusters = snap,
            sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.EXPLORING),
            repulsionRing = SessionRepulsionRing(),
            similarityGraph = ArtistSimilarityGraph.EMPTY,
            mode = OurWaveMode.PERSONAL,
            focusedArtist = null,
            recentArtistNames = emptyList(),
            timeContext = LocalTimeContext(month = 12, dayOfMonth = 24, isWeekend = false, dayBucket = 3),
        )
        val ranked = OurWaveRanker.rankAndDiversifyWithMicroAi(
            candidates = listOf(c1, c2, c3, hook),
            profile = OurWaveTasteProfile(
                artistWeights = mapOf("enigma" to 5.0f),
                genreWeights = emptyMap(),
                likedKeys = hookKeys,
            ),
            rankingContext = ctx,
            mode = OurWaveMode.PERSONAL,
            limit = 4,
            recentArtistNames = emptyList(),
            sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.EXPLORING),
            originSeedsByTrackId = mapOf(
                "c1" to "medoid:$marvelSlot",
                "c2" to "medoid:$marvelSlot",
                "c3" to "medoid:$dynatronSlot",
            ),
            startsAfterFamiliar = false,
            explorationEpsilon = 0f,
            random = Random(1),
        )
        assertEquals("h1", ranked.tracks.firstOrNull()?.id, "Expected familiar hook at index 0, got ${ranked.tracks.map { it.id }}")
    }

    @Test
    fun `skipping neighbor never poisons anchor via repulsion ring or disliked slots`() {
        val map = loadBundledMap()
        val gregorianSlot = map.findSlotByName("Gregorian")
        val avscvltateSlot = map.findSlotByName("Avscvltate")
        val enigmaSlot = map.findSlotByName("Enigma")
        val deepForestSlot = map.findSlotByName("Deep Forest")
        assertTrue(listOf(gregorianSlot, avscvltateSlot, enigmaSlot, deepForestSlot).all { it >= 0 })

        // Verify the real dataset has strong reverse similarity (>= 0.35) where old code poisoned anchors.
        assertTrue(map.localSimilarityToAnchor(gregorianSlot, avscvltateSlot) >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD)
        assertTrue(map.localSimilarityToAnchor(enigmaSlot, deepForestSlot) >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD)

        val ring = SessionRepulsionRing()
        ring.recordSkip("Avscvltate", avscvltateSlot, artistAffinity = 0f, explicitNotInMood = true)
        ring.recordSkip("Deep Forest", deepForestSlot, artistAffinity = 0f, explicitNotInMood = true)

        val gregRep = ring.evaluate(
            map = map,
            candSlots = TrackSlotMatch(gregorianSlot),
            candArtistKey = "Gregorian",
            protectedSlots = setOf(gregorianSlot),
            protectedArtistKeys = setOf("gregorian"),
        )
        assertEquals(0f, gregRep.twinHit, 1e-6f)
        assertEquals(0f, gregRep.subgenreRamp, 1e-6f)
        assertFalse(
            ring.isImmediateTwinOf(
                map = map,
                skippedSlot = avscvltateSlot,
                skippedArtistKey = "Avscvltate",
                candidateSlots = TrackSlotMatch(gregorianSlot),
                candidateArtistKey = "Gregorian",
                protectedSlots = setOf(gregorianSlot),
                protectedArtistKeys = setOf("gregorian"),
            )
        )
        assertEquals(1f, ring.evaluate(map, TrackSlotMatch(deepForestSlot), "Deep Forest").twinHit, 1e-6f)

        // Deep Forest with negW=1.75, posW=0 must enter dislikedSlots without blocking Enigma.
        val agg = MicroAiCrdt.aggregate(
            mapOf(
                "d" to MicroAiDeviceReplica(
                    seq = 10L,
                    artistDeltas = mapOf(
                        "deep forest" to MicroAiArtistDelta(posW = 0f, negW = 1.75f, beta = 2.8f),
                        "enigma" to MicroAiArtistDelta(posW = 4.9f, alpha = 4.9f),
                    ),
                )
            )
        )
        val snap = MicroAiCrdt.rebuildClusters(map, agg, emptyList())
        assertTrue(deepForestSlot in snap.dislikedSlots, "Strictly skipped Deep Forest (negW=1.75) should enter dislikedSlots")

        val plan = VectorCatalogPoolCollector.selectTargetArtists(
            map = map,
            clusters = snap,
            repulsionRing = ring,
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                moodConfidence = 0.8f,
                positiveAnchors = listOf(makeTrack("e1", "Enigma", "Mea Culpa")),
            ),
            profile = OurWaveTasteProfile(
                artistWeights = mapOf("enigma" to 4.9f),
                genreWeights = emptyMap(),
                likedKeys = emptySet(),
            ),
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = listOf("Enigma", "Enigma", "Enigma"),
            hiddenArtists = emptySet(),
            aiFilterMode = AiFilterMode.LABELS,
            random = Random(5),
        )
        assertTrue(plan.targets.any { it.slot == enigmaSlot && it.isDirectAnchor }, "Enigma must remain direct anchor despite Deep Forest dislike/skip and recency")
        assertTrue(plan.targets.none { it.slot == deepForestSlot }, "Disliked Deep Forest must stay excluded")
    }

    @Test
    fun `session retains dominant anchor across neighbor skips and secondary listens, exits on 3 anchor skips`() {
        val mood = OurWaveSessionMood()
        val g1 = makeTrack("g1", "Gregorian", "So Sad")
        val g2 = makeTrack("g2", "Gregorian", "Engel")
        val era = makeTrack("e1", "Era", "Ameno")

        mood.onTrackOutcome(g1, 200_000L, 210_000L, completed = true)
        mood.onTrackOutcome(g2, 200_000L, 210_000L, completed = true)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)

        mood.onTrackOutcome(makeTrack("n1", "Lesiëm", "Navigator"), 2_000L, 210_000L, completed = false)
        mood.onTrackOutcome(makeTrack("n2", "Deep Forest", "Night Bird"), 2_000L, 210_000L, completed = false)
        mood.onTrackOutcome(makeTrack("n3", "Avscvltate", "Last Christmas"), 2_000L, 210_000L, completed = false)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)

        mood.onTrackOutcome(era, 200_000L, 210_000L, completed = true)
        val afterEra = mood.snapshot()
        assertEquals(WaveMoodPhase.LOCKED, afterEra.phase)
        assertEquals("Gregorian", afterEra.positiveAnchors.first().artists.first().name)

        mood.onTrackOutcome(makeTrack("g3", "Gregorian", "Track 3"), 2_000L, 210_000L, completed = false)
        mood.onTrackOutcome(makeTrack("g4", "Gregorian", "Track 4"), 2_000L, 210_000L, completed = false)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)
        val shiftLow = mood.onTrackOutcome(makeTrack("g5", "Gregorian", "Track 5"), 2_000L, 210_000L, completed = false)
        assertEquals(WaveMoodPhase.SHIFTING, mood.phase)
        assertEquals(0.35f, mood.snapshot().shiftRatio, 1e-4f)
        assertTrue(shiftLow.shouldRebuildTail)

        mood.onTrackOutcome(makeTrack("g6", "Gregorian", "Track 6"), 2_000L, 210_000L, completed = false)
        val shiftHigh = mood.onTrackOutcome(makeTrack("g7", "Gregorian", "Track 7"), 2_000L, 210_000L, completed = false)
        assertEquals(WaveMoodPhase.SHIFTING, mood.phase)
        assertEquals(0.65f, mood.snapshot().shiftRatio, 1e-4f)
        assertTrue(shiftHigh.shouldRebuildTail)

        mood.onTrackOutcome(makeTrack("g8", "Gregorian", "Track 8"), 2_000L, 210_000L, completed = false)
        val exit = mood.onTrackOutcome(makeTrack("g9", "Gregorian", "Track 9"), 2_000L, 210_000L, completed = false)
        assertEquals(WaveMoodPhase.EXPLORING, mood.phase)
        assertEquals(0f, mood.snapshot().shiftRatio, 1e-4f)
        assertTrue(exit.shouldRebuildTail)
        assertTrue("gregorian" in mood.snapshot().cooledArtists)
    }

    @Test
    fun `shifting recovers on anchor listen and pivots immediately on new hook listen`() {
        val mood = OurWaveSessionMood()
        mood.onTrackOutcome(makeTrack("g1", "Gregorian", "So Sad"), 200_000L, 210_000L, completed = true)
        repeat(3) { idx ->
            mood.onTrackOutcome(makeTrack("gs$idx", "Gregorian", "Skip $idx"), 2_000L, 210_000L, completed = false)
        }
        assertEquals(WaveMoodPhase.SHIFTING, mood.phase)
        assertEquals(0.35f, mood.snapshot().shiftRatio, 1e-4f)

        val recover = mood.onTrackOutcome(makeTrack("g2", "Gregorian", "Engel"), 200_000L, 210_000L, completed = true)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)
        assertEquals(0f, mood.snapshot().shiftRatio, 1e-4f)
        assertTrue(recover.shouldRebuildTail)

        // Known favorite skips also advance SHIFTING, and listening to a new hook pivots immediately.
        repeat(3) { idx ->
            mood.onTrackOutcome(
                makeTrack("fav$idx", "Enigma", "Track $idx"),
                listenedMs = 2_000L,
                durationMs = 210_000L,
                completed = false,
                isKnownFavorite = true,
            )
        }
        assertEquals(WaveMoodPhase.SHIFTING, mood.phase)
        val pivot = mood.onTrackOutcome(makeTrack("r1", "Roxette", "Joyride"), 200_000L, 210_000L, completed = true)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)
        assertEquals(0f, mood.snapshot().shiftRatio, 1e-4f)
        assertTrue(pivot.shouldRebuildTail)
        assertEquals("Roxette", mood.snapshot().positiveAnchors.first().artists.first().name)
        assertTrue("gregorian" in mood.snapshot().cooledArtists)
    }

    @Test
    fun `hook quota selector balances 4 tiers, diversifies families and filters cooled or holiday tracks`() {
        val famByArtist = mapOf(
            "Roxette" to 2,
            "Enigma" to 7,
            "Nightwish" to 5,
            "Garbage" to 4,
            "Marvel83'" to 1,
        )
        val hooks = ExploreHookQuotaSelector.selectHooks(
            likes = listOf(makeTrack("l1", "Roxette", "Joyride")),
            softLikes = listOf(makeTrack("s1", "Enigma", "Return To Innocence")),
            playlistTracks = listOf(makeTrack("p1", "Nightwish", "Nemo")),
            popularFlagshipTracks = listOf(
                makeTrack("f_xmas", "Avscvltate", "Last Christmas"),
                makeTrack("f_cooled", "Marvel83'", "Lost Highway"),
                makeTrack("f_spam", "Studio Group", "Runaway - Sound-A-Like"),
                makeTrack("f1", "Garbage", "Only Happy When It Rains"),
            ),
            limit = 4,
            familyResolver = { famByArtist[it.artists.firstOrNull()?.name] ?: 0 },
            cooledFamilies = setOf(1),
            random = Random(42),
        )
        assertEquals(4, hooks.size)
        assertEquals(
            setOf(WaveHookSource.LIKE, WaveHookSource.SOFT_LIKE, WaveHookSource.PLAYLIST, WaveHookSource.POPULAR_FLAGSHIP),
            hooks.map { it.source }.toSet(),
        )
        assertEquals(4, hooks.map { it.familyId }.distinct().size)
        assertTrue(hooks.none { it.track.id in setOf("f_xmas", "f_cooled", "f_spam") })
    }

    @Test
    fun `shifting blends fading anchor picks with curated hook tracks and records hookSource`() {
        val map = loadBundledMap()
        val gregorianSlot = map.findSlotByName("Gregorian")
        assertTrue(gregorianSlot >= 0)
        val anchors = (1..6).map { makeTrack("g$it", "Gregorian", "Chant $it") }
        val hooks = listOf(
            makeTrack("h1", "Roxette", "Joyride"),
            makeTrack("h2", "Garbage", "Push It"),
            makeTrack("h3", "Nightwish", "Nemo"),
            makeTrack("h4", "Fleetwood Mac", "Dreams"),
        )
        val hookSources = mapOf(
            "h1" to WaveHookSource.LIKE.traceKey,
            "h2" to WaveHookSource.SOFT_LIKE.traceKey,
            "h3" to WaveHookSource.PLAYLIST.traceKey,
            "h4" to WaveHookSource.POPULAR_FLAGSHIP.traceKey,
        )
        val moodSnap = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.SHIFTING,
            moodConfidence = 0.7f,
            shiftRatio = 0.35f,
            positiveAnchors = listOf(anchors.first()),
        )
        val snap = TasteClusterSnapshot(
            basisEpoch = map.basisEpoch,
            clusters = listOf(
                TasteCluster(0, gregorianSlot, intArrayOf(gregorianSlot), "Gregorian", 10f, 10f, 2f, FloatArray(8), map.familyId(gregorianSlot), likesCount = 5),
            ),
            dislikedSlots = IntArray(0),
            scriptComfortByClass = emptyMap(),
        )
        val ctx = MicroAiRankingContext.build(
            map = map,
            aggregated = MicroAiCrdt.aggregate(emptyMap()),
            clusters = snap,
            sessionMood = moodSnap,
            repulsionRing = SessionRepulsionRing(),
            similarityGraph = ArtistSimilarityGraph.EMPTY,
            mode = OurWaveMode.PERSONAL,
            focusedArtist = null,
            recentArtistNames = emptyList(),
            timeContext = LocalTimeContext(month = 12, dayOfMonth = 25, isWeekend = false, dayBucket = 0),
        )
        val ranked = OurWaveRanker.rankAndDiversifyWithMicroAi(
            candidates = anchors + hooks,
            profile = OurWaveTasteProfile(mapOf("gregorian" to 6f), emptyMap(), emptySet()),
            rankingContext = ctx,
            mode = OurWaveMode.PERSONAL,
            limit = 8,
            recentArtistNames = emptyList(),
            sessionMood = moodSnap,
            explorationEpsilon = 0f,
            hookSourcesByTrackId = hookSources,
            shiftHookIds = hookSources.keys,
            random = Random(3),
        )
        val hookCount = ranked.tracks.count { it.id in hookSources }
        assertTrue(hookCount in 2..4, "Expected ~35% hooks in SHIFTING batch of 8, got $hookCount: ${ranked.tracks.map { it.id }}")
        assertTrue(ranked.traceItems.any { it.hookSource == WaveHookSource.PLAYLIST.traceKey || it.hookSource == WaveHookSource.POPULAR_FLAGSHIP.traceKey })
    }

    @Test
    fun `locked personal allows up to 5 tracks of primary anchor and filters holiday and sound-a-like spam`() {
        val map = loadBundledMap()
        val gregorianSlot = map.findSlotByName("Gregorian")
        assertTrue(gregorianSlot >= 0)
        val gregTracks = (1..6).map { makeTrack("g$it", "Gregorian", "Chant $it") }
        val others = (1..6).map { makeTrack("o$it", "Artist $it", "Song $it") }
        val snap = TasteClusterSnapshot(
            basisEpoch = map.basisEpoch,
            clusters = listOf(
                TasteCluster(0, gregorianSlot, intArrayOf(gregorianSlot), "Gregorian", 10f, 10f, 2f, FloatArray(8), map.familyId(gregorianSlot), likesCount = 5),
            ),
            dislikedSlots = IntArray(0),
            scriptComfortByClass = emptyMap(),
        )
        val moodSnap = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.LOCKED,
            moodConfidence = 0.9f,
            positiveAnchors = listOf(gregTracks.first()),
        )
        val ctx = MicroAiRankingContext.build(
            map = map,
            aggregated = MicroAiCrdt.aggregate(emptyMap()),
            clusters = snap,
            sessionMood = moodSnap,
            repulsionRing = SessionRepulsionRing(),
            similarityGraph = ArtistSimilarityGraph.EMPTY,
            mode = OurWaveMode.PERSONAL,
            focusedArtist = null,
            recentArtistNames = emptyList(),
            timeContext = LocalTimeContext(month = 12, dayOfMonth = 25, isWeekend = false, dayBucket = 0),
        )
        val ranked = OurWaveRanker.rankAndDiversifyWithMicroAi(
            candidates = gregTracks + others,
            profile = OurWaveTasteProfile(
                artistWeights = mapOf("gregorian" to 6.0f),
                genreWeights = emptyMap(),
                likedKeys = emptySet(),
            ),
            rankingContext = ctx,
            mode = OurWaveMode.PERSONAL,
            limit = 12,
            recentArtistNames = emptyList(),
            sessionMood = moodSnap,
            explorationEpsilon = 0f,
            random = Random(1),
        )
        val gregCount = ranked.tracks.count { it.artists.firstOrNull()?.name == "Gregorian" }
        assertTrue(gregCount in 3..5, "Expected 3..5 Gregorian tracks in LOCKED batch, got $gregCount")

        val decCtx = LocalTimeContext(month = 12, dayOfMonth = 25, isWeekend = false, dayBucket = 0)
        assertEquals(-3.00f, MicroAiTextClassifier.seasonalAdjustment(makeTrack("x1", "Avscvltate", "Do They Know It's Christmas?"), decCtx), 1e-5f)
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("sq1", "Studio Group", "Runaway - Sound-A-Like")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("mv1", "Lavaros", "Bitter Sweet Symphony (Retrowave Remix) - Music Video")))
        assertTrue(OurWaveRanker.isLowQualityArtistName("Studio Group"))
    }

    @Test
    fun `source isolation blocks yt leaks in hooks and resolves dual likes cleanly in both single-source modes`() {
        val dualLike = LikedTrackEntry(
            key = "enigma::sadeness",
            artist = "Enigma",
            title = "Sadeness",
            sourceIds = mapOf("ym" to "437924", "yt" to "4F9DxYhqmKw"),
        )
        val ytOnlyLike = LikedTrackEntry(
            key = "neon nox::into the storm",
            artist = "Neon Nox",
            title = "Into the Storm",
            sourceIds = mapOf("yt" to "A_xcdt-o_m8"),
        )

        val ymOnlyDual = dualLike.toPlaybackTrackInfo(
            allowYandex = true,
            allowYouTube = false,
            allowSoundCloud = false,
            preferYandex = true,
        )
        val ymOnlyYtLike = ytOnlyLike.toPlaybackTrackInfo(
            allowYandex = true,
            allowYouTube = false,
            allowSoundCloud = false,
            preferYandex = true,
        )
        assertEquals("437924", ymOnlyDual.id)
        assertTrue(ymOnlyYtLike.id.startsWith("liked:"))

        val ytOnlyDual = dualLike.toPlaybackTrackInfo(
            allowYandex = false,
            allowYouTube = true,
            allowSoundCloud = false,
            preferYandex = false,
        )
        assertEquals("yt:4F9DxYhqmKw", ytOnlyDual.id)

        val hooksYmOnly = ExploreHookQuotaSelector.selectHooks(
            likes = listOf(ymOnlyDual, makeTrack("yt:A_xcdt-o_m8", "Neon Nox", "Into the Storm")),
            softLikes = listOf(
                makeTrack("yt:CumWUl5-CpQ", "Sarah Brightman", "Fleurs du Mal"),
                makeTrack("529649", "Sting", "Fields Of Gold"),
            ),
            playlistTracks = listOf(makeTrack("local:/music/rox.mp3", "Roxette", "Listen To Your Heart")),
            popularFlagshipTracks = listOf(
                makeTrack("yt:IGEvpLPZSCI", "Miami Nights 1984", "Ocean Drive"),
                makeTrack("60266659", "Gregorian", "Join Me"),
            ),
            limit = 6,
            familyResolver = { 0 },
            allowYandex = true,
            allowYouTube = false,
            random = Random(7),
        )
        assertTrue(hooksYmOnly.isNotEmpty())
        assertTrue(hooksYmOnly.none { it.track.id.startsWith("yt:") }, "Leaked yt: in YM-only hooks: ${hooksYmOnly.map { it.track.id }}")

        val hooksYtOnly = ExploreHookQuotaSelector.selectHooks(
            likes = listOf(ytOnlyDual, makeTrack("437924", "Enigma", "Sadeness")),
            softLikes = listOf(makeTrack("529649", "Sting", "Fields Of Gold"), makeTrack("yt:CumWUl5-CpQ", "Sarah Brightman", "Fleurs du Mal")),
            playlistTracks = emptyList(),
            popularFlagshipTracks = emptyList(),
            limit = 4,
            familyResolver = { 0 },
            allowYandex = false,
            allowYouTube = true,
            random = Random(7),
        )
        assertTrue(hooksYtOnly.isNotEmpty())
        assertTrue(hooksYtOnly.all { it.track.id.startsWith("yt:") }, "Leaked numeric YM ID in YT-only hooks: ${hooksYtOnly.map { it.track.id }}")
    }

    @Test
    fun `graph gate blocks cross-family pop and metal homonyms from Enigma locked pool and filters holiday tracks`(): Unit = runBlocking {
        val map = loadBundledMap()
        val noisyGraph = ArtistSimilarityGraph(
            mapOf(
                "enigma" to mapOf(
                    "madonna" to 0.75f,
                    "duran duran" to 0.70f,
                    "dieez" to 0.65f,
                    "antaeus" to 0.68f,
                    "gregorian" to 0.80f,
                )
            )
        )
        val plan = VectorCatalogPoolCollector.selectTargetArtists(
            map = map,
            clusters = TasteClusterSnapshot.EMPTY,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                moodConfidence = 0.9f,
                positiveAnchors = listOf(makeTrack("437924", "Enigma", "Sadeness", genre = "newage", year = 1990)),
            ),
            profile = OurWaveTasteProfile(emptyMap(), emptyMap(), emptySet()),
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            seedTracks = emptyList(),
            recentArtistNames = emptyList(),
            hiddenArtists = emptySet(),
            aiFilterMode = AiFilterMode.SKIP_IN_WAVE,
            similarityGraph = noisyGraph,
            random = Random(11),
        )
        val pickedArtists = plan.targets.map { it.matchKey }.toSet()
        assertFalse("madonna" in pickedArtists, "Cross-family pop Madonna leaked into Enigma LOCKED: $pickedArtists")
        assertFalse("duran duran" in pickedArtists, "Cross-family pop Duran Duran leaked into Enigma LOCKED: $pickedArtists")
        assertFalse("dieez" in pickedArtists, "Cross-family dance DIEEZ leaked into Enigma LOCKED: $pickedArtists")
        assertFalse("antaeus" in pickedArtists, "Black-metal homonym Antaeus leaked into Enigma LOCKED: $pickedArtists")
        assertTrue("gregorian" in pickedArtists, "Same-family graph peer Gregorian must stay eligible for Enigma LOCKED: $pickedArtists")

        val gateway = object : ArtistCatalogGateway {
            override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> = listOf("33355224", "60266659", "33355226")
            override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> = listOf(
                makeTrack("33355224", "Gregorian", "Happy X-Mas (War Is Over)", genre = "newage", year = 2011),
                makeTrack("60266659", "Gregorian", "Join Me", genre = "newage", year = 2000),
                makeTrack("33355226", "Gregorian", "Sadness, Pt. 1", genre = "newage", year = 1999),
            )
            override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> = emptyList()
        }
        val collector = VectorCatalogPoolCollector(gateway)
        val collected = collector.collect(
            map = map,
            clusters = TasteClusterSnapshot.EMPTY,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                moodConfidence = 0.9f,
                positiveAnchors = listOf(makeTrack("60266659", "Gregorian", "Join Me", genre = "newage", year = 2000)),
            ),
            profile = OurWaveTasteProfile(mapOf("gregorian" to 6f), emptyMap(), emptySet()),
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
            isYouTubeAvailable = { false },
            aiFilterMode = AiFilterMode.SKIP_IN_WAVE,
            random = Random(5),
        )
        assertTrue(collected.candidates.isNotEmpty())
        assertTrue(
            collected.candidates.none { it.second.id == "33355224" || it.second.title.contains("X-Mas", ignoreCase = true) },
            "Holiday track Happy X-Mas must be hard-filtered from collector pool: ${collected.candidates.map { it.second.title }}",
        )
    }

    @Test
    fun `session mood deduplicates anchor artists and retains multi-listen dominant anchor across secondary completions`() {
        val mood = OurWaveSessionMood()
        mood.onTrackOutcome(makeTrack("r1", "Roxette", "The Look", genre = "pop", year = 1989), 200_000L, 200_000L, completed = true)
        mood.onTrackOutcome(makeTrack("r2", "Roxette", "Joyride", genre = "pop", year = 1991), 200_000L, 200_000L, completed = true)
        mood.onTrackOutcome(makeTrack("m1", "Martika", "Toy Soldiers", genre = "pop", year = 1989), 200_000L, 200_000L, completed = true)

        val roxSnap = mood.snapshot()
        val roxAnchorArtists = roxSnap.positiveAnchors.map { it.artists.first().name }
        assertEquals(listOf("Roxette", "Martika"), roxAnchorArtists, "Duplicate artist must not occupy two anchor slots")

        val enigmaSession = OurWaveSessionMood()
        enigmaSession.onTrackOutcome(makeTrack("e1", "Enigma", "Sadeness", genre = "newage", year = 1990), 200_000L, 200_000L, completed = true)
        enigmaSession.onTrackOutcome(makeTrack("e2", "Enigma", "Return To Innocence", genre = "newage", year = 1993), 200_000L, 200_000L, completed = true)
        enigmaSession.onTrackOutcome(makeTrack("e3", "Enigma", "Beyond The Invisible", genre = "newage", year = 1996), 200_000L, 200_000L, completed = true)
        enigmaSession.onTrackOutcome(makeTrack("n1", "La Musica De Los Dioses", "Lullaby", genre = "newage", year = 2005), 200_000L, 200_000L, completed = true)
        enigmaSession.onTrackOutcome(makeTrack("n2", "Schiller", "Let Me Love You", genre = "electronic", year = 2008), 200_000L, 200_000L, completed = true)
        enigmaSession.onTrackOutcome(makeTrack("n3", "Sting", "Fields Of Gold", genre = "rock", year = 1993), 200_000L, 200_000L, completed = true)

        val afterThreeNeighbors = enigmaSession.snapshot()
        val anchorArtists = afterThreeNeighbors.positiveAnchors.map { it.artists.first().name }
        assertEquals("Enigma", anchorArtists.firstOrNull(), "3x-confirmed Enigma must remain #1 anchor after 3 secondary completions: $anchorArtists")
    }

    @Test
    fun `weightsEpoch 4 migration clamps legacy duplicate-storm posW spike while preserving genuine favorites`(): Unit = runBlocking {
        val storage = HashMap<String, String>()
        val oldFile = MicroAiTasteModelFile(
            version = 1,
            weightsEpoch = 3,
            localDeviceId = "dev_pc",
            replicas = mapOf(
                "dev_pc" to MicroAiDeviceReplica(
                    seq = 1219L,
                    deltaBias = -0.725f,
                    deltaWeights = List(MicroAiWeightSpec.FEATURE_COUNT) { -0.35f },
                    artistDeltas = mapOf(
                        "timo tolkki's avalon" to MicroAiArtistDelta(posW = 32.9f, negW = 1.5f, alpha = 32.9f, beta = 1.5f),
                        "enigma" to MicroAiArtistDelta(posW = 9.1f, negW = 1.25f, alpha = 9.1f, beta = 1.25f),
                        "gregorian" to MicroAiArtistDelta(posW = 8.4f, negW = 0.25f, alpha = 8.4f, beta = 0.25f),
                    ),
                )
            ),
        )
        val path = TasteModelStore.modelFilePath("/mem")
        storage[path] = Json { encodeDefaults = true }.encodeToString(MicroAiTasteModelFile.serializer(), oldFile)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = TasteModelStore(
                scope = scope,
                getMusicStoragePath = { "/mem" },
                readStorage = { storage[it] },
                writeStorage = { p, content -> storage[p] = content; true },
                debounceMs = 0L,
            )
            store.awaitLoaded()
            store.flushNowForTest()
            val agg = store.snapshotAggregated()
            assertEquals(0f, agg.bias, 1e-6f)
            assertTrue(agg.deltaWeights.all { it == 0f })
            assertEquals(6.0f, agg.artistTaste["timo tolkki's avalon"]?.posW ?: 0f, 1e-5f)
            assertEquals(9.1f, agg.artistTaste["enigma"]?.posW ?: 0f, 1e-5f)
            assertEquals(8.4f, agg.artistTaste["gregorian"]?.posW ?: 0f, 1e-5f)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `exiting to exploring rejects active anchor origin keys and unrelated cross-family anchors fade smoothly`() {
        val mood = OurWaveSessionMood()
        val rockTrack = makeTrack("r1", "Blacktop Mojo", "Tail Lights")
        val danceTrack = makeTrack("d1", "DJ Dado", "Dreaming")
        val danceTrack2 = makeTrack("d2", "Robert Miles", "Children")
        val danceTrack3 = makeTrack("d3", "ATB", "Ecstasy")
        val ambientTrack = makeTrack("a1", "Enigma", "Gravity Of Love")

        val lockAct = mood.onTrackOutcome(rockTrack, listenedMs = 200_000L, durationMs = 210_000L, completed = true, familyId = 4)
        assertTrue(lockAct.shouldRebuildTail)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)
        mood.recordActiveAnchorOrigins(listOf("anchor:10675"))

        // Unrelated incompatible macro-family (electronic=1 vs rock=4) requests a tail update and focuses
        // positiveAnchors cleanly on the newly chosen scene instead of mixing disparate vibes.
        val crossAct = mood.onTrackOutcome(danceTrack, listenedMs = 238_000L, durationMs = 244_000L, completed = true, familyId = 1)
        assertTrue(crossAct.shouldRebuildTail)
        assertEquals(listOf("d1"), mood.snapshot().positiveAnchors.map { it.id })

        // Continuing in electronic keeps focus inside the active scene.
        mood.onTrackOutcome(danceTrack2, listenedMs = 220_000L, durationMs = 230_000L, completed = true, familyId = 1)
        mood.onTrackOutcome(danceTrack3, listenedMs = 220_000L, durationMs = 230_000L, completed = true, familyId = 1)
        assertFalse("r1" in mood.snapshot().positiveAnchors.map { it.id })

        // Compatible adjacent family (ambient=7 with electronic=1) coexists without triggering a rebuild.
        val compatAct = mood.onTrackOutcome(ambientTrack, listenedMs = 230_000L, durationMs = 240_000L, completed = true, familyId = 7)
        assertFalse(compatAct.shouldRebuildTail)
        assertTrue("a1" in mood.snapshot().positiveAnchors.map { it.id })

        mood.recordActiveAnchorOrigins(listOf("anchor:142", "anchor:181"))
        repeat(9) { idx ->
            mood.onTrackOutcome(
                makeTrack("s$idx", "SkipArtist$idx", "Track $idx"),
                listenedMs = 2_000L,
                durationMs = 200_000L,
                completed = false,
            )
        }
        assertEquals(WaveMoodPhase.EXPLORING, mood.phase)
        val snap = mood.snapshot()
        assertTrue("anchor:142" in snap.rejectedSeedIds)
        assertTrue("anchor:181" in snap.rejectedSeedIds)
    }

    @Test
    fun `close neighbor or active-origin child never wipes locked anchor even across different families`() {
        val map = loadBundledMap()
        val keepShellySlot = map.findSlotByName("Keep Shelly in Athens")
        val cannonsSlot = map.findSlotByName("Cannons")
        assertTrue(keepShellySlot >= 0 && cannonsSlot >= 0)

        val mood = OurWaveSessionMood()
        val ksTrack = makeTrack("ks1", "Keep Shelly in Athens", "Bendable")
        val cannonsTrack = makeTrack("cn1", "Cannons", "Mood Ring")
        val originKey = "anchor:$keepShellySlot"

        mood.onTrackOutcome(ksTrack, listenedMs = 200_000L, durationMs = 210_000L, completed = true, familyId = map.familyId(keepShellySlot))
        mood.recordActiveAnchorOrigins(listOf(originKey))
        mood.registerBatchOrigins(mapOf(cannonsTrack.id to originKey))

        val neighborAct = mood.onTrackOutcome(
            track = cannonsTrack,
            listenedMs = 200_000L,
            durationMs = 207_000L,
            completed = true,
            familyId = map.familyId(cannonsSlot),
            isRelatedAnchor = { anc ->
                val ancSlot = map.resolveTrackSlots(anc.artists, anc.artists.firstOrNull()?.name.orEmpty())?.primarySlot ?: -1
                ancSlot >= 0 && (
                    map.localSimilarityToAnchor(cannonsSlot, ancSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD ||
                        map.localSimilarityToAnchor(ancSlot, cannonsSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD
                    )
            },
        )
        assertFalse(neighborAct.shouldRebuildTail, "Neighbor child from active anchor must not trigger a direction wipe: $neighborAct")
        assertEquals(setOf("ks1", "cn1"), mood.snapshot().positiveAnchors.map { it.id }.toSet())
    }

    @Test
    fun `single scene focus switches cleanly to new incompatible vibe while combining up to 3 anchors inside one scene`() {
        val mood = OurWaveSessionMood()
        val gregorian = makeTrack("g1", "Gregorian", "Moment of Peace")
        val enigma = makeTrack("e1", "Enigma", "Sadeness")
        val schiller = makeTrack("s1", "Schiller", "Everything")
        val garbage = makeTrack("r1", "Garbage", "Milk")
        val placebo = makeTrack("r2", "Placebo", "Every You Every Me")
        val cranberries = makeTrack("r3", "The Cranberries", "Zombie")

        val rockGroup = setOf("Garbage", "Placebo", "The Cranberries")
        val rockMatcher: (FullTrackInfo) -> Boolean = { anc -> anc.artists.firstOrNull()?.name in rockGroup }

        // Within one compatible scene (ambient/newage + electronic), up to 3 anchors reinforce the single vibe.
        mood.onTrackOutcome(gregorian, 200_000L, 210_000L, completed = true, familyId = 7)
        mood.onTrackOutcome(enigma, 200_000L, 210_000L, completed = true, familyId = 7)
        mood.onTrackOutcome(schiller, 200_000L, 210_000L, completed = true, familyId = 1)
        assertEquals(
            setOf("Gregorian", "Enigma", "Schiller"),
            mood.snapshot().positiveAnchors.map { it.artists.first().name }.toSet(),
        )

        // Switching to an incompatible rock scene focuses positiveAnchors exclusively on rock instead of blending.
        mood.onTrackOutcome(garbage, 200_000L, 210_000L, completed = true, familyId = 4, isRelatedAnchor = rockMatcher)
        mood.onTrackOutcome(placebo, 200_000L, 210_000L, completed = true, familyId = 4, isRelatedAnchor = rockMatcher)
        mood.onTrackOutcome(cranberries, 200_000L, 210_000L, completed = true, familyId = 4, isRelatedAnchor = rockMatcher)

        val anchorArtists = mood.snapshot().positiveAnchors.map { it.artists.first().name }
        assertTrue(anchorArtists.all { it in rockGroup }, "Incompatible prior vibe must not blur active scene: $anchorArtists")
        assertEquals(3, anchorArtists.size)
    }

    @Test
    fun `exploring skips cap cooled artists window so favorite scenes never stay locked out for 30+ skips`() {
        val mood = OurWaveSessionMood()
        repeat(34) { idx ->
            mood.onTrackOutcome(
                makeTrack("exp_$idx", "Artist$idx", "Track $idx"),
                listenedMs = 2_000L,
                durationMs = 200_000L,
                completed = false,
            )
        }
        val cooled = mood.snapshot().cooledArtists
        assertTrue(cooled.size <= 28, "Exploring cooledArtists must be capped to prevent scorching all scenes: $cooled")
        assertFalse("artist0" in cooled, "Earliest exploring skip must have rotated out: $cooled")
        assertTrue("artist33" in cooled, "Most recent exploring skip should still be cooled: $cooled")
    }

    @Test
    fun `slow skips carry half weight compared to fast skips in locked shift thresholds`() {
        val mood = OurWaveSessionMood()
        val anchor = makeTrack("a1", "Enigma", "Sadeness")
        mood.onTrackOutcome(anchor, 200_000L, 210_000L, completed = true, familyId = 7)

        // 4 slow anchor skips (30s each = 2.0 weighted < 3.0) keep LOCKED instead of over-shifting.
        repeat(4) { idx ->
            val act = mood.onTrackOutcome(
                makeTrack("as$idx", "Enigma", "Slow Skip $idx"),
                listenedMs = 30_000L,
                durationMs = 240_000L,
                completed = false,
            )
            assertEquals(WaveMoodPhase.LOCKED, mood.phase)
            assertFalse(act.shouldRebuildTail)
        }
        // One fast anchor skip (+1.0 -> 3.0) crosses into gentle SHIFTING (0.35).
        val shiftAct = mood.onTrackOutcome(
            makeTrack("af1", "Enigma", "Fast Skip"),
            listenedMs = 3_000L,
            durationMs = 240_000L,
            completed = false,
        )
        assertEquals(WaveMoodPhase.SHIFTING, mood.phase)
        assertEquals(0.35f, mood.snapshot().shiftRatio, 1e-4f)
        assertTrue(shiftAct.shouldRebuildTail)
    }

    @Test
    fun `hook selector caps unknown-family tracks during distinct-family pass`() {
        val likes = listOf(
            makeTrack("oov1", "Unknown One", "Song 1"),
            makeTrack("oov2", "Unknown Two", "Song 2"),
            makeTrack("oov3", "Unknown Three", "Song 3"),
            makeTrack("rock1", "Garbage", "Milk"),
            makeTrack("elec1", "Chicane", "Offshore"),
            makeTrack("met1", "Nightwish", "Nemo"),
        )
        val famMap = mapOf("Garbage" to 4, "Chicane" to 1, "Nightwish" to 5)
        val hooks = ExploreHookQuotaSelector.selectHooks(
            likes = likes,
            softLikes = emptyList(),
            playlistTracks = emptyList(),
            popularFlagshipTracks = emptyList(),
            limit = 4,
            familyResolver = { famMap[it.artists.firstOrNull()?.name] ?: 0 },
            random = Random(7),
        )
        assertEquals(4, hooks.size)
        val oovCount = hooks.count { it.familyId == 0 }
        assertEquals(1, oovCount, "Only 1 unknown-family track should be selected before known families are covered: ${hooks.map { it.track.id }}")
        assertEquals(setOf(0, 1, 4, 5), hooks.map { it.familyId }.toSet())
    }

    @Test
    fun `low quality filter rejects radio show cuts dub mixes and standalone intros without blocking clean tracks`() {
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q1", "4 Clubbers", "Intro")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q2", "Andain", "Beautiful Things (Asot 1170)")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q3", "Luminary", "Amsterdam [ABGT221]")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q4", "Robert Miles", "Children (Fyh269) [Classic Selection]")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q5", "Matt Darey", "See the Sun (Asot 1064) [Service for Dreamers]")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q6", "Three Drives", "Feel The Rhythm (Ton TB Dub)")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("q7", "Bassjackers", "Derp (Mix Cut)")))

        assertFalse(OurWaveRanker.isLowQualityUpload(makeTrack("ok1", "Andain", "Beautiful Things")))
        assertFalse(OurWaveRanker.isLowQualityUpload(makeTrack("ok2", "Luminary", "Amsterdam")))
        assertFalse(OurWaveRanker.isLowQualityUpload(makeTrack("ok3", "Keep Shelly in Athens", "Intro Peristeri")))
    }

    @Test
    fun `rapid skip bursts dampen online weight drops relative to isolated skips`() {
        val features = FloatArray(MicroAiWeightSpec.FEATURE_COUNT).apply {
            this[MicroAiWeightSpec.IDX_COS_ACTIVE] = 0.6f
            this[MicroAiWeightSpec.IDX_FAMILY_MATCH] = 1.0f
            this[MicroAiWeightSpec.IDX_ANCHOR_ORIGIN] = 1.0f
            this[MicroAiWeightSpec.IDX_ERA_PROXIMITY] = 0.8f
        }
        val baseAgg = MicroAiCrdt.aggregate(emptyMap())
        val tc = LocalTimeContext(month = 12, dayOfMonth = 26, isWeekend = true, dayBucket = 1)
        val skipEvent = MicroAiTrainingEvent(
            artistKey = "test",
            artistSlot = 1,
            artistAffinityBeforePlay = 0f,
            featuresBeforePlay = features,
            mode = OurWaveMode.PERSONAL,
            phaseAtStart = WaveMoodPhase.LOCKED,
            isFocusedArtist = false,
            endReason = PlaybackEndReason.USER_SKIP,
            listenedMs = 1_500L,
            durationMs = 240_000L,
            completed = false,
            liked = false,
            isForeground = true,
            seekBackCount = 0,
            seekForwardCount = 0,
            replayCount = 0,
            timeContext = tc,
        )
        val isolated = MicroAiLearner.processOutcome(
            localReplica = MicroAiDeviceReplica(),
            aggregated = baseAgg,
            event = skipEvent,
            repulsionRing = SessionRepulsionRing(),
            autoplayStreakBefore = 0,
            rapidSkipBurstCount = 0,
        )
        val burst = MicroAiLearner.processOutcome(
            localReplica = MicroAiDeviceReplica(),
            aggregated = baseAgg,
            event = skipEvent,
            repulsionRing = SessionRepulsionRing(),
            autoplayStreakBefore = 0,
            rapidSkipBurstCount = 3,
        )
        assertTrue(
            kotlin.math.abs(burst.updatedReplica.deltaWeights[MicroAiWeightSpec.IDX_COS_ACTIVE]) <
                kotlin.math.abs(isolated.updatedReplica.deltaWeights[MicroAiWeightSpec.IDX_COS_ACTIVE]) * 0.4f,
            "Burst skip step should be dampened strongly compared to isolated skip",
        )
    }

    @Test
    fun `canonical song key and alternate edition detection preserve parts remasters and ordinary titles`() {
        assertEquals("ameno", VectorCatalogPoolCollector.canonicalSongBaseKey("Ameno"))
        assertEquals("ameno", VectorCatalogPoolCollector.canonicalSongBaseKey("Ameno (2010 Remix)"))
        assertEquals("ameno", VectorCatalogPoolCollector.canonicalSongBaseKey("Ameno - Radio Edit"))
        assertEquals("ameno", VectorCatalogPoolCollector.canonicalSongBaseKey("Ameno [2019 Remastered Version]"))
        assertEquals("ameno", VectorCatalogPoolCollector.canonicalSongBaseKey("Ameno - 2010 Remaster - Live"))

        val part1 = VectorCatalogPoolCollector.canonicalSongBaseKey("Sadeness - Part I")
        val part1Edit = VectorCatalogPoolCollector.canonicalSongBaseKey("Sadeness - Part I (Radio Edit)")
        val part2 = VectorCatalogPoolCollector.canonicalSongBaseKey("Sadeness - Part II")
        assertEquals(part1, part1Edit)
        assertFalse(part1 == part2, "Distinct multi-part songs must keep distinct base keys")

        assertFalse(VectorCatalogPoolCollector.isAlternateEdition(makeTrack("t1", "Oasis", "Live Forever")))
        assertFalse(VectorCatalogPoolCollector.isAlternateEdition(makeTrack("t2", "Ayla", "Ayla (Original Mix)")))
        assertFalse(VectorCatalogPoolCollector.isAlternateEdition(makeTrack("t3", "Pink Floyd", "Time (2011 Remastered)")))
        assertFalse(VectorCatalogPoolCollector.isAlternateEdition(makeTrack("t4", "Chicane", "Saltwater", version = "Original Mix")))

        assertTrue(VectorCatalogPoolCollector.isAlternateEdition(makeTrack("t5", "Era", "Ameno (2010 Remix)")))
        assertTrue(VectorCatalogPoolCollector.isAlternateEdition(makeTrack("t6", "Era", "Ameno - Radio Edit")))
        assertTrue(VectorCatalogPoolCollector.isAlternateEdition(makeTrack("t7", "Era", "Ameno", version = "Live")))
        assertTrue(VectorCatalogPoolCollector.isAlternateEdition(makeTrack("t8", "Era", "Ameno", version = "Acoustic Version")))
    }

    @Test
    fun `intra-artist track selector avoids skipped and duplicate versions and aligns with session mood`() {
        val now = 1_750_000_000_000L
        val skippedHit = makeTrack("1", "Era", "Divano", genre = "newage", year = 2000)
        val studioMatch = makeTrack("2", "Era", "Ameno", genre = "newage", year = 1996)
        val remixDup = makeTrack("3", "Era", "Ameno (2010 Remix)", genre = "newage", year = 2010)
        val liveDup = makeTrack("4", "Era", "Ameno", genre = "newage", year = 2005, version = "Live")
        val cooledGenreTrack = makeTrack("5", "Era", "Club Cut", genre = "pop", year = 2022)
        val softLikedMatch = makeTrack("6", "Era", "Enae Volare Mezzo", genre = "newage", year = 1996)

        val statsEntries = LinkedHashMap<String, TrackPlayStatEntry>()
        for (k in OurWaveRanker.trackTasteKeys(skippedHit)) {
            statsEntries[k] = TrackPlayStatEntry(
                key = k,
                trackId = skippedHit.id,
                artist = "Era",
                title = skippedHit.title,
                playCount = 1,
                completedCount = 0,
                skipCount = 1,
                recentSkips = 1,
                lastPlayedAt = now - 5 * 86_400_000L,
                lastSkippedAt = now - 5 * 86_400_000L,
            )
        }
        for (k in OurWaveRanker.trackTasteKeys(softLikedMatch)) {
            statsEntries[k] = TrackPlayStatEntry(
                key = k,
                trackId = softLikedMatch.id,
                artist = "Era",
                title = softLikedMatch.title,
                playCount = 3,
                completedCount = 3,
                skipCount = 0,
                recentSkips = 0,
                lastPlayedAt = now - 10 * 86_400_000L,
                lastCompletedAt = now - 10 * 86_400_000L,
            )
        }
        val statsView = TrackPlayStatsView(statsEntries)
        val emptyProfile = OurWaveTasteProfile(emptyMap(), emptyMap(), emptySet())
        val usable = listOf(skippedHit, remixDup, liveDup, cooledGenreTrack, studioMatch, softLikedMatch)

        val personalCtx = ArtistTrackSelectionContext(
            anchorGenres = setOf("newage"),
            cooledGenres = setOf("pop"),
            anchorYears = listOf(1996),
            preferFamiliarTracks = true,
        )
        val personalPicked = VectorCatalogPoolCollector.selectTracksForArtist(
            usable = usable,
            perArtistLimit = 2,
            context = personalCtx,
            profile = emptyProfile,
            trackStats = statsView,
            nowMs = now,
            random = Random(7),
        )
        assertEquals(
            setOf("2", "6"),
            personalPicked.map { it.id }.toSet(),
            "PERSONAL should pick aligned studio track + non-fatigued soft-liked track, skipping bad history & dup editions: ${personalPicked.map { it.id to it.title }}",
        )

        // When only two editions of the same song are available, dedup must emit at most one version (the studio cut).
        val dedupOnly = VectorCatalogPoolCollector.selectTracksForArtist(
            usable = listOf(remixDup, studioMatch, liveDup),
            perArtistLimit = 2,
            context = personalCtx,
            profile = emptyProfile,
            trackStats = statsView,
            nowMs = now,
            random = Random(3),
        )
        assertEquals(listOf("2"), dedupOnly.map { it.id })

        // In DISCOVER mode, unheard aligned studio track must outrank already-completed soft-liked track.
        val unheardAlt = makeTrack("7", "Era", "Mother", genre = "newage", year = 1996)
        val discoverCtx = personalCtx.copy(preferFamiliarTracks = false)
        val discoverPicked = VectorCatalogPoolCollector.selectTracksForArtist(
            usable = listOf(softLikedMatch, studioMatch, unheardAlt, skippedHit),
            perArtistLimit = 2,
            context = discoverCtx,
            profile = emptyProfile,
            trackStats = statsView,
            nowMs = now,
            random = Random(11),
        )
        assertEquals(
            setOf("2", "7"),
            discoverPicked.map { it.id }.toSet(),
            "DISCOVER should favor unheard aligned studio tracks over already-completed or skipped tracks: ${discoverPicked.map { it.id to it.title }}",
        )
    }

    @Test
    fun `bundled artist catalog has denoised genre families while preserving homonym conflict guards`() {
        val map = loadBundledMap()
        val expectedFamilies = mapOf(
            "Epica" to 5,
            "Paradise Lost" to 5,
            "Within Temptation" to 5,
            "ARCH ENEMY" to 5,
            "Katatonia" to 5,
            "Antaeus" to 5,
            "Oasis" to 4,
            "Poe" to 4,
            "Muse" to 4,
            "U2" to 4,
            "Земфира" to 4,
            "Keep Shelly in Athens" to 1,
            "Röyksopp" to 1,
            "Eminem" to 3,
            "Ludovico Einaudi" to 6,
            "Enigma" to 7,
        )
        for ((name, expectedFamily) in expectedFamilies) {
            val slot = map.findSlotByName(name)
            assertTrue(slot >= 0, "Artist '$name' must exist in bundled catalog")
            assertEquals(expectedFamily, map.familyId(slot), "Unexpected familyId for '$name'")
        }
    }

    @Test
    fun `live performance filter blocks concert and bootleg live recordings while keeping studio releases`() {
        val mustBlock = listOf(
            makeTrack("b1", "Roxette", "It Must Have Been in Love", genre = "rock", year = 2025, albumTitle = "Zurich 1991"),
            makeTrack("b2", "Paramore", "Stop This Song (Lovesick Melody)", genre = "rock", year = 2026, albumTitle = "Norway 2008"),
            makeTrack("b3", "Duran Duran", "Come Undone", genre = "pop", year = 2025, albumTitle = "Pretoria 1993"),
            makeTrack("b4", "Men At Work", "Down Under", genre = "pop", year = 2025, albumTitle = "San Diego 1982"),
            makeTrack("b5", "Roxette", "Crash! Boom! Bang! / Anyone", genre = "pop", year = 2011, version = "Live at Forest National, Brussels, October 22, 2001", albumTitle = "Way Out"),
            makeTrack("b6", "Gregorian", "One of Us", genre = "newage", year = 2025, version = "25th Anniversary Tour Version [Live]", albumTitle = "25 Live (The Best of 25 Years)"),
            makeTrack("b7", "Gregorian", "Ave Maria", genre = "newage", year = 2010, albumTitle = "Christmas Chants:Live In Berlin"),
            makeTrack("b8", "Schiller", "Ein schöner Tag", genre = "electronic", year = 2014, version = "Live", albumTitle = "Symphonia"),
            makeTrack("b9", "Sia", "Unstoppable (Live)"),
            makeTrack("b10", "Eagles", "Hotel California (Live 1976)"),
            makeTrack("b11", "New Constellations", "Hot Blooded | Audiotree Live"),
            makeTrack("b12", "Кино", "Группа крови (Концерт в Москве)"),
            makeTrack("b13", "Gregorian", "Voyage Voyage - Live in Prague"),
        )
        for (track in mustBlock) {
            assertTrue(
                OurWaveRanker.isLivePerformanceTrack(track),
                "Live/concert recording should be filtered: ${track.artists.first().name} - ${track.title} (ver=${track.version}, alb=${track.albums.firstOrNull()?.title})",
            )
        }

        val mustAllow = listOf(
            makeTrack("ok1", "Roxette", "It Must Have Been Love", genre = "pop", year = 2015, albumTitle = "It Must Have Been Love"),
            makeTrack("ok2", "Roxette", "She Doesn't Live Here Anymore", genre = "pop", year = 2025, albumTitle = "Don't Bore Us - Get to the Chorus!"),
            makeTrack("ok3", "Kamelot", "The Great Pandemonium", genre = "metal", year = 2011, albumTitle = "Poetry for the Poisoned & Live from Wacken"),
            makeTrack("ok4", "Cutting Crew", "(I Just) Died In Your Arms", genre = "pop", year = 1987, albumTitle = "Broadcast"),
            makeTrack("ok5", "Gregorian", "Wonderful Life", genre = "newage", year = 2016, albumTitle = "Masters of Chant X: The Final Chapter (Tour Edition)"),
            makeTrack("ok6", "Long Distance Calling", "Hazard", genre = "rock", year = 2020, albumTitle = "How Do We Want To Live?"),
            makeTrack("ok7", "Oasis", "Live Forever", genre = "rock", year = 1994, albumTitle = "Definitely Maybe"),
            makeTrack("ok8", "Queen", "Who Wants to Live Forever", genre = "rock", year = 1986, albumTitle = "A Kind Of Magic (Deluxe Edition)"),
            makeTrack("ok9", "The Cardigans", "Live And Learn"),
            makeTrack("ok10", "To/Die/For", "Live In You", albumTitle = "All Eternity"),
            makeTrack("ok11", "Bee Gees", "Stayin' Alive", albumTitle = "The Ultimate Bee Gees"),
            makeTrack("ok12", "Safri Duo", "Played-A-Live"),
            makeTrack("ok13", "Hans Zimmer", "Themyscira", genre = "soundtrack", year = 2020, albumTitle = "Wonder Woman 1984"),
            makeTrack("ok14", "Vivaldi", "Violin Concerto No. 2 in G Minor"),
            makeTrack("ok15", "П. И. Чайковский", "Концерт для фортепиано с оркестром № 1"),
            makeTrack("ok16", "Gregorian", "Moment of Peace", genre = "newage", year = 2019, albumTitle = "20/2020"),
            makeTrack("ok17", "Roxette", "Roxette - She Doesn't Live Here Anymore"),
        )
        for (track in mustAllow) {
            assertFalse(
                OurWaveRanker.isLivePerformanceTrack(track),
                "Studio/classical track must NOT be filtered as live: ${track.artists.first().name} - ${track.title} (alb=${track.albums.firstOrNull()?.title})",
            )
        }
    }

    @Test
    fun `vector catalog collector drops concert and bootleg live recordings in favor of studio tracks`() = runBlocking {
        val map = loadBundledMap()
        val gateway = object : ArtistCatalogGateway {
            override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> =
                listOf("141871522", "18833655", "17193879", "308973")
            override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> = listOf(
                makeTrack("141871522", "Roxette", "It Must Have Been in Love", genre = "rock", year = 2025, albumTitle = "Zurich 1991"),
                makeTrack("18833655", "Roxette", "Crash! Boom! Bang! / Anyone", genre = "pop", year = 2011, version = "Live at Forest National, Brussels, October 22, 2001", albumTitle = "Way Out"),
                makeTrack("17193879", "Roxette", "It Must Have Been Love", genre = "pop", year = 2014, albumTitle = "The Best Love...Ever!"),
                makeTrack("308973", "Roxette", "The Look", genre = "pop", year = 2006, albumTitle = "A Collection Of Roxette Hits!"),
            )
            override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> = emptyList()
        }
        val collector = VectorCatalogPoolCollector(gateway)
        val collected = collector.collect(
            map = map,
            clusters = TasteClusterSnapshot.EMPTY,
            repulsionRing = SessionRepulsionRing(),
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                moodConfidence = 0.9f,
                positiveAnchors = listOf(makeTrack("312329", "Roxette", "Listen to Your Heart", genre = "pop", year = 1988)),
            ),
            profile = OurWaveTasteProfile(mapOf("roxette" to 6f), emptyMap(), emptySet()),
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
            isYouTubeAvailable = { false },
            aiFilterMode = AiFilterMode.SKIP_IN_WAVE,
            random = Random(13),
        )
        val pickedIds = collected.candidates.map { it.second.id }.toSet()
        assertFalse("141871522" in pickedIds, "Bootleg concert recording Zurich 1991 must be excluded: $pickedIds")
        assertFalse("18833655" in pickedIds, "Live at Forest National must be excluded: $pickedIds")
        assertTrue("17193879" in pickedIds || "308973" in pickedIds, "Studio Roxette tracks must be kept: $pickedIds")
    }

    @Test
    fun `spoken word commentary and narration tracks are filtered while ordinary story songs pass`() {
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("sp1", "Enigma", "La Historia De 'The Omega Point'")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("sp2", "Enigma", "The Story of 'Sadeness'")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("sp3", "Enigma", "L'Histoire De 'Amen'")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("sp4", "Band", "Album Audio Commentary")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("sp5", "Band", "Track by Track")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("sp6", "Band", "Spoken Word")))

        assertFalse(OurWaveRanker.isLowQualityUpload(makeTrack("ok1", "One Direction", "Story of My Life")))
        assertFalse(OurWaveRanker.isLowQualityUpload(makeTrack("ok2", "Taylor Swift", "Love Story")))
        assertFalse(OurWaveRanker.isLowQualityUpload(makeTrack("ok3", "Enigma", "The Omega Point")))
    }

    @Test
    fun `remote server batch enrichment fills covers r128 albums and drops region-locked tracks`() = runBlocking {
        val rawFromServer = listOf(
            FullTrackInfo(id = "40637798", title = "On the Run", artists = listOf(FullArtistInfo(0L, "Timecop1983")), durationMs = 240_000L, available = true),
            FullTrackInfo(id = "999001", realId = "yt:backup123", title = "Locked Track", artists = listOf(FullArtistInfo(0L, "Artist")), durationMs = 200_000L, available = true),
            FullTrackInfo(id = "141871522", title = "It Must Have Been in Love", artists = listOf(FullArtistInfo(0L, "Roxette")), durationMs = 433_000L, available = true),
        )
        val fakeGateway = object : ArtistCatalogGateway {
            override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> = emptyList()
            override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> = listOf(
                FullTrackInfo(
                    id = "40637798",
                    title = "On the Run",
                    artists = listOf(FullArtistInfo(1L, "Timecop1983")),
                    albums = listOf(FullAlbumInfo(10L, "Night Drive", year = 2018, genre = "synthwave")),
                    coverUri = "avatars.yandex.net/get-music-content/1/cover/%%",
                    durationMs = 241_000L,
                    available = true,
                ),
                FullTrackInfo(
                    id = "999001",
                    title = "Locked Track",
                    artists = listOf(FullArtistInfo(2L, "Artist")),
                    available = false,
                ),
                FullTrackInfo(
                    id = "141871522",
                    title = "It Must Have Been in Love",
                    artists = listOf(FullArtistInfo(89578L, "Roxette")),
                    albums = listOf(FullAlbumInfo(37798261L, "Zurich 1991", year = 2025, genre = "rock")),
                    available = true,
                ),
            )
            override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> = emptyList()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val deadStore = DeadTrackIdsStore(scope = scope, getMusicStoragePath = { "" }, readStorage = { null }, writeStorage = { _, _ -> true })
            val likesStore = io.github.audiz.likes.LikedTracksStore(scope = scope, getMusicStoragePath = { "" }, readStorage = { null }, writeStorage = { _, _ -> true })
            val history = io.github.audiz.player.RecentPlaybackHistory(scope = scope, read = { null }, write = {})
            val engine = io.github.audiz.wave.OurWaveEngine(
                repository = io.github.audiz.api.MusicRepository(),
                likedTracksStore = likesStore,
                recentPlaybackHistory = history,
                getDownloadedTracks = { emptyList() },
                isTrackDisliked = { false },
                shouldSkipTrack = { false },
                isRecentRepeat = { false },
                deadTrackIdsStore = deadStore,
                catalogGateway = fakeGateway,
            )

            val enrichedYmOnly = engine.enrichRemoteServerTracks(rawFromServer, allowYandex = true, allowYouTube = false)
            assertEquals(listOf("40637798", "141871522"), enrichedYmOnly.map { it.id })
            assertEquals("avatars.yandex.net/get-music-content/1/cover/%%", enrichedYmOnly.first().coverUri)
            assertEquals("Night Drive", enrichedYmOnly.first().albums.first().title)
            assertTrue(deadStore.isDead("999001"), "Region-locked Yandex track must be marked dead")
            // Enriched album title enables bootleg concert detection that server metadata alone lacked.
            assertTrue(OurWaveRanker.isLivePerformanceTrack(enrichedYmOnly[1]))

            // When YouTube is allowed, region-locked Yandex track falls back to its yt: backup.
            val enrichedWithYt = engine.enrichRemoteServerTracks(rawFromServer, allowYandex = true, allowYouTube = true)
            assertTrue("yt:backup123" in enrichedWithYt.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `daily taste scenes diversify families, boost time-matched scene, and produce unique titles`() {
        val map = loadBundledMap()
        val roxetteSlot = map.findSlotByName("Roxette")
        val enigmaSlot = map.findSlotByName("Enigma")
        val nightwishSlot = map.findSlotByName("Nightwish")
        val marvelSlot = map.findSlotByName("Marvel83'")
        val dynatronSlot = map.findSlotByName("Dynatron")
        assertTrue(listOf(roxetteSlot, enigmaSlot, nightwishSlot, marvelSlot, dynatronSlot).all { it >= 0 })

        // Evening weekday bucket is index 3 (isWeekend=false, dayBucket=3).
        val eveningHist = FloatArray(8).apply { this[3] = 0.70f }
        val flatHist = FloatArray(8) { 0.125f }
        val snap = TasteClusterSnapshot(
            basisEpoch = map.basisEpoch,
            clusters = listOf(
                TasteCluster(0, roxetteSlot, intArrayOf(roxetteSlot), "Roxette", 10f, 9f, 2f, flatHist, 2, likesCount = 10),
                TasteCluster(1, marvelSlot, intArrayOf(marvelSlot, dynatronSlot), "Marvel83'", 9.5f, 9f, 2f, eveningHist, 1, likesCount = 6),
                TasteCluster(2, dynatronSlot, intArrayOf(dynatronSlot), "Dynatron", 9.0f, 8f, 2f, flatHist, 1, likesCount = 4),
                TasteCluster(3, enigmaSlot, intArrayOf(enigmaSlot), "Enigma", 8f, 8f, 2f, flatHist, 7, likesCount = 8),
                TasteCluster(4, nightwishSlot, intArrayOf(nightwishSlot), "Nightwish", 7f, 7f, 2f, flatHist, 5, likesCount = 5),
                TasteCluster(5, roxetteSlot, intArrayOf(roxetteSlot), "Weak", 0.5f, 1f, 1f, flatHist, 4, likesCount = 1),
            ),
            dislikedSlots = IntArray(0),
            scriptComfortByClass = emptyMap(),
        )

        val eveningCtx = LocalTimeContext(month = 12, dayOfMonth = 26, isWeekend = false, dayBucket = 3)
        val scenes = io.github.audiz.wave.TasteSceneCatalog.buildDailyScenes(map, snap, eveningCtx, limit = 4)
        assertEquals(4, scenes.size)
        // Time-boosted electronic scene outranks slightly heavier flat pop cluster in the evening.
        assertEquals(marvelSlot, scenes.first().medoidSlot)
        assertEquals("Ночная электроника", scenes.first().title)
        assertTrue(scenes.first().subtitle.contains("Marvel83'"))
        // Distinct macro-families across the 4 scenes (dynatronSlot in family 1 skipped on first pass).
        assertEquals(4, scenes.map { it.familyId }.distinct().size)
        assertEquals(4, scenes.map { it.title.lowercase() }.distinct().size)

        // Seed round-trip.
        val seed = io.github.audiz.wave.OurWaveSeeds.sceneSeed(marvelSlot)
        assertTrue(io.github.audiz.wave.OurWaveSeeds.isOurWaveSeeds(listOf(seed)))
        assertEquals(marvelSlot, io.github.audiz.wave.OurWaveSeeds.extractSceneMedoidSlot(listOf(seed)))
        assertNull(io.github.audiz.wave.OurWaveSeeds.extractSceneMedoidSlot(listOf("our:personal")))
    }

    @Test
    fun `acoustic alignment boosts matching energy in locked mood and stays neutral when unmeasured or exploring`() {
        val anchor = makeTrack("a1", "Lazerpunk", "Covenant")
        val driving = makeTrack("c1", "Perturbator", "Future Club")
        val ballad = makeTrack("c2", "Enigma", "Return to Innocence (Acoustic)")
        val unknown = makeTrack("c3", "Unmeasured", "Mystery")

        val features = mapOf(
            OurWaveRanker.trackTasteKeys(anchor).first() to io.github.audiz.dsp.TrackAudioFeatures(
                energy = 0.88f, crestDb = 6.5f, bassRatio = 0.45f, midRatio = 0.30f, highRatio = 0.25f, analyzedSeconds = 190f
            ),
            OurWaveRanker.trackTasteKeys(driving).first() to io.github.audiz.dsp.TrackAudioFeatures(
                energy = 0.85f, crestDb = 7.0f, bassRatio = 0.42f, midRatio = 0.33f, highRatio = 0.25f, analyzedSeconds = 210f
            ),
            OurWaveRanker.trackTasteKeys(ballad).first() to io.github.audiz.dsp.TrackAudioFeatures(
                energy = 0.18f, crestDb = 18.5f, bassRatio = 0.12f, midRatio = 0.72f, highRatio = 0.16f, analyzedSeconds = 200f
            ),
        )

        val exploringSnap = OurWaveSessionSnapshot(phase = WaveMoodPhase.EXPLORING, positiveAnchors = listOf(anchor))
        assertNull(OurWaveRanker.buildAcousticTarget(exploringSnap, features))

        val lockedSnap = OurWaveSessionSnapshot(phase = WaveMoodPhase.LOCKED, positiveAnchors = listOf(anchor))
        val target = OurWaveRanker.buildAcousticTarget(lockedSnap, features)
        assertTrue(target != null)
        val drivingAdj = OurWaveRanker.scoreAcousticAlignment(OurWaveRanker.trackTasteKeys(driving), target, features)
        val balladAdj = OurWaveRanker.scoreAcousticAlignment(OurWaveRanker.trackTasteKeys(ballad), target, features)
        val unknownAdj = OurWaveRanker.scoreAcousticAlignment(OurWaveRanker.trackTasteKeys(unknown), target, features)

        assertTrue(drivingAdj > 0.15f, "Matching high-energy track should get positive boost, got $drivingAdj")
        assertTrue(balladAdj < -0.15f, "Contrasting quiet ballad should get negative penalty, got $balladAdj")
        assertEquals(0f, unknownAdj, 1e-6f)

        // Per-scene fallback: even when exact anchor track is unmeasured, scene artist tracks supply acoustic target.
        val unmeasuredAnchor = makeTrack("a2", "Lazerpunk", "Brand New Track")
        val lockedUnmeasured = OurWaveSessionSnapshot(phase = WaveMoodPhase.LOCKED, positiveAnchors = listOf(unmeasuredAnchor))
        val sceneTarget = OurWaveRanker.buildAcousticTarget(lockedUnmeasured, features, sceneArtistKeys = setOf("lazerpunk"))
        assertTrue(sceneTarget != null, "Expected scene-level acoustic fallback from measured tracks of anchor artist")
        assertTrue(sceneTarget.energy > 0.80f)
    }

    @Test
    fun `established favorite artist skips are dampened while unfamiliar skips keep full penalty`() {
        val tc = LocalTimeContext(month = 12, dayOfMonth = 26, isWeekend = false, dayBucket = 3)
        val initialReplica = MicroAiDeviceReplica(
            artistDeltas = mapOf(
                "roxette" to MicroAiArtistDelta(posW = 5.0f, negW = 0.5f, alpha = 5.0f, beta = 0.5f),
            ),
        )
        val agg = MicroAiCrdt.aggregate(mapOf("dev" to initialReplica))

        val favSkip = MicroAiLearner.processOutcome(
            localReplica = initialReplica,
            aggregated = agg,
            event = MicroAiTrainingEvent(
                artistKey = "roxette",
                artistSlot = 1,
                artistAffinityBeforePlay = 0.7f,
                featuresBeforePlay = null,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.LOCKED,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 4_000L,
                durationMs = 210_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = tc,
                isLikedBeforePlay = true,
            ),
            repulsionRing = SessionRepulsionRing(),
            autoplayStreakBefore = 0,
        )
        val unfamSkip = MicroAiLearner.processOutcome(
            localReplica = initialReplica,
            aggregated = agg,
            event = MicroAiTrainingEvent(
                artistKey = "unknown_artist",
                artistSlot = 2,
                artistAffinityBeforePlay = 0f,
                featuresBeforePlay = null,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.LOCKED,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 4_000L,
                durationMs = 210_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = tc,
            ),
            repulsionRing = SessionRepulsionRing(),
            autoplayStreakBefore = 0,
        )
        val favAddedNeg = (favSkip.updatedReplica.artistDeltas["roxette"]?.negW ?: 0f) - 0.5f
        val unfamAddedNeg = unfamSkip.updatedReplica.artistDeltas["unknown_artist"]?.negW ?: 0f
        assertEquals(0.10f, favAddedNeg, 1e-4f)
        assertEquals(0.50f, unfamAddedNeg, 1e-4f)
    }

    @Test
    fun `pairwise session learning amplifies separating feature delta over pointwise alone`() {
        val tc = LocalTimeContext(month = 12, dayOfMonth = 26, isWeekend = false, dayBucket = 3)
        val baseRep = MicroAiDeviceReplica()
        val agg = MicroAiCrdt.aggregate(emptyMap())
        val posFeat = FloatArray(MicroAiWeightSpec.FEATURE_COUNT).apply {
            this[MicroAiWeightSpec.IDX_COS_ACTIVE] = 0.85f
            this[MicroAiWeightSpec.IDX_ERA_PROXIMITY] = 0.90f
        }
        val negFeat = FloatArray(MicroAiWeightSpec.FEATURE_COUNT).apply {
            this[MicroAiWeightSpec.IDX_COS_ACTIVE] = 0.85f
            this[MicroAiWeightSpec.IDX_ERA_PROXIMITY] = 0.10f
        }
        val event = MicroAiTrainingEvent(
            artistKey = "enigma",
            artistSlot = 1,
            artistAffinityBeforePlay = 0.5f,
            featuresBeforePlay = posFeat,
            mode = OurWaveMode.PERSONAL,
            phaseAtStart = WaveMoodPhase.LOCKED,
            isFocusedArtist = false,
            endReason = PlaybackEndReason.NATURAL_END,
            listenedMs = 200_000L,
            durationMs = 200_000L,
            completed = true,
            liked = false,
            isForeground = true,
            seekBackCount = 0,
            seekForwardCount = 0,
            replayCount = 0,
            timeContext = tc,
        )
        val pointwise = MicroAiLearner.processOutcome(baseRep, agg, event, SessionRepulsionRing(), 0)
        val withPair = MicroAiLearner.processOutcome(
            localReplica = baseRep,
            aggregated = agg,
            event = event,
            repulsionRing = SessionRepulsionRing(),
            autoplayStreakBefore = 0,
            recentSessionOutcomes = listOf(
                SessionFeatureHistoryEntry(
                    features = negFeat,
                    isPositive = false,
                    mode = OurWaveMode.PERSONAL,
                    phase = WaveMoodPhase.LOCKED,
                    isFocusedArtist = false,
                    sampleWeight = 1.0f,
                )
            ),
        )
        val pwEra = pointwise.updatedReplica.deltaWeights[MicroAiWeightSpec.IDX_ERA_PROXIMITY]
        val pairEra = withPair.updatedReplica.deltaWeights[MicroAiWeightSpec.IDX_ERA_PROXIMITY]
        assertTrue(pairEra > pwEra, "Pairwise signal should boost separating era feature ($pairEra vs $pwEra)")
    }

    @Test
    fun `taste direction vector learns, protects favorite skips, clamps norm, and influences ranker`() {
        val map = loadBundledMap()
        val enigmaSlot = map.findSlotByName("Enigma")
        val nightwishSlot = map.findSlotByName("Nightwish")
        assertTrue(enigmaSlot >= 0 && nightwishSlot >= 0)
        val enigmaVec = map.decodeVector(enigmaSlot)!!
        val tc = LocalTimeContext(month = 12, dayOfMonth = 26, isWeekend = false, dayBucket = 3)

        var rep = MicroAiDeviceReplica()
        repeat(6) {
            val agg = MicroAiCrdt.aggregate(mapOf("d" to rep))
            rep = MicroAiLearner.processOutcome(
                localReplica = rep,
                aggregated = agg,
                event = MicroAiTrainingEvent(
                    artistKey = "enigma",
                    artistSlot = enigmaSlot,
                    artistAffinityBeforePlay = 0.5f,
                    featuresBeforePlay = null,
                    mode = OurWaveMode.PERSONAL,
                    phaseAtStart = WaveMoodPhase.LOCKED,
                    isFocusedArtist = false,
                    endReason = PlaybackEndReason.NATURAL_END,
                    listenedMs = 200_000L,
                    durationMs = 200_000L,
                    completed = true,
                    liked = true,
                    isForeground = true,
                    seekBackCount = 0,
                    seekForwardCount = 0,
                    replayCount = 0,
                    timeContext = tc,
                    itemVector = enigmaVec,
                    vectorEpoch = map.basisEpoch,
                ),
                repulsionRing = SessionRepulsionRing(),
                autoplayStreakBefore = 0,
            ).updatedReplica
        }
        val afterPosAgg = MicroAiCrdt.aggregate(mapOf("d" to rep))
        assertEquals(map.basisEpoch, afterPosAgg.tasteVectorEpoch)
        assertEquals(ArtistVectorMap.DIM, afterPosAgg.tasteVector.size)
        var normSq = 0.0
        for (v in afterPosAgg.tasteVector) normSq += v * v
        assertTrue(kotlin.math.sqrt(normSq) <= MicroAiCrdt.MAX_TASTE_VECTOR_NORM + 1e-4)

        // Skipping a liked/established favorite must NOT alter tasteVector negatively.
        val beforeSkipVec = rep.tasteVector.toList()
        val afterFavSkip = MicroAiLearner.processOutcome(
            localReplica = rep,
            aggregated = afterPosAgg,
            event = MicroAiTrainingEvent(
                artistKey = "enigma",
                artistSlot = enigmaSlot,
                artistAffinityBeforePlay = 0.8f,
                featuresBeforePlay = null,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.LOCKED,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 3_000L,
                durationMs = 200_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = tc,
                itemVector = enigmaVec,
                vectorEpoch = map.basisEpoch,
                isLikedBeforePlay = true,
            ),
            repulsionRing = SessionRepulsionRing(),
            autoplayStreakBefore = 0,
        ).updatedReplica
        assertEquals(beforeSkipVec, afterFavSkip.tasteVector)

        // Ranker scores track aligned with learned tasteVector positively, and prefers custom track vector when supplied.
        val oppositeVec = FloatArray(ArtistVectorMap.DIM) { i -> -enigmaVec[i] }
        val ctx = MicroAiRankingContext.build(
            map = map,
            aggregated = afterPosAgg,
            clusters = TasteClusterSnapshot.EMPTY,
            sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.LOCKED),
            repulsionRing = SessionRepulsionRing(),
            similarityGraph = ArtistSimilarityGraph.EMPTY,
            mode = OurWaveMode.PERSONAL,
            focusedArtist = null,
            recentArtistNames = emptyList(),
            timeContext = tc,
            resolveTrackVector = { id -> if (id == "opp") oppositeVec else null },
        )
        val alignedTrack = makeTrack("al", "Enigma", "Sadeness")
        val oppositeTrack = makeTrack("opp", "Enigma", "Opposite Mix")
        val bdAligned = MicroAiRanker.scoreCandidate(alignedTrack, ctx, 0f, 0f, false, false, false)
        val bdOpposite = MicroAiRanker.scoreCandidate(oppositeTrack, ctx, 0f, 0f, false, false, false)
        assertTrue(bdAligned.tasteDirAdj > 0.05f, "Aligned track must get positive tasteDirAdj: ${bdAligned.tasteDirAdj}")
        assertTrue(bdOpposite.tasteDirAdj < -0.05f, "Opposite track vector must get negative tasteDirAdj: ${bdOpposite.tasteDirAdj}")
    }

    @Test
    fun `skipping one or two tracks of active anchor skips only those tracks without cooling anchor or leaving wave`() {
        val mood = OurWaveSessionMood()
        val ring = SessionRepulsionRing()
        val g1 = makeTrack("g1", "Gregorian", "Sadness, Pt. 1", genre = "new age", year = 2011)
        val g2 = makeTrack("g2", "Gregorian", "Faded", genre = "new age", year = 2017)
        val g3 = makeTrack("g3", "Gregorian", "Another Skip", genre = "new age", year = 2019)
        val g4 = makeTrack("g4", "Gregorian", "Enjoy the Silence", genre = "new age", year = 2004)

        mood.onTrackOutcome(g1, 210_000L, 210_000L, completed = true, familyId = 7)
        mood.registerBatchOrigins(mapOf("g2" to "remote:art:gregorian", "g3" to "remote:art:gregorian"))
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)

        // 1st and 2nd track skips of active anchor Gregorian must NOT cool Gregorian, reject its origin, or enter repulsion ring.
        val skip1 = mood.onTrackOutcome(g2, 5_000L, 210_000L, completed = false, familyId = 7, isKnownFavorite = true)
        assertFalse(ring.recordSkip("Gregorian", artistSlot = 23, artistAffinity = 0.7f, isActiveAnchor = true))
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)
        assertFalse(skip1.shouldRebuildTail)
        assertNull(skip1.dropOriginSeedId)
        assertFalse("gregorian" in mood.snapshot().cooledArtists)
        assertFalse("new age" in mood.snapshot().cooledGenres)

        val skip2 = mood.onTrackOutcome(g3, 5_000L, 210_000L, completed = false, familyId = 7, isKnownFavorite = true)
        assertFalse(ring.recordSkip("Gregorian", artistSlot = 23, artistAffinity = 0.7f, isActiveAnchor = true))
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)
        assertFalse(skip2.shouldRebuildTail)
        assertNull(skip2.dropOriginSeedId)
        assertFalse("gregorian" in mood.snapshot().cooledArtists)
        assertFalse("new age" in mood.snapshot().cooledGenres)

        // Listening to another Gregorian track resets the anchor skip counter.
        mood.onTrackOutcome(g4, 210_000L, 210_000L, completed = true, familyId = 7)
        ring.onSessionStep(positiveArtistKey = "Gregorian")
        mood.onTrackOutcome(makeTrack("g5", "Gregorian", "Later Skip", genre = "new age"), 4_000L, 210_000L, completed = false, familyId = 7)
        assertFalse("gregorian" in mood.snapshot().cooledArtists)
        assertFalse(ring.recordSkip("Gregorian", artistSlot = 23, artistAffinity = 0.7f, isActiveAnchor = true))
    }

    @Test
    fun `remote wave skips update artist deltas and taste direction without drifting feature weights`() {
        val ring = SessionRepulsionRing()
        val timeCtx = LocalTimeContext(month = 12, dayOfMonth = 28, isWeekend = false, dayBucket = 1)
        val features = FloatArray(MicroAiWeightSpec.FEATURE_COUNT).apply {
            this[MicroAiWeightSpec.IDX_COS_ACTIVE] = 0.8f
            this[MicroAiWeightSpec.IDX_FAMILY_MATCH] = 1.0f
            this[MicroAiWeightSpec.IDX_ERA_PROXIMITY] = 0.9f
            this[MicroAiWeightSpec.IDX_SCRIPT_COMFORT] = 1.0f
        }
        val itemVec = FloatArray(ArtistVectorMap.DIM).apply { this[0] = 1.0f }
        var replica = MicroAiDeviceReplica()
        val agg0 = MicroAiCrdt.aggregate(mapOf("dev1" to replica))
        val resRemote = MicroAiLearner.processOutcome(
            localReplica = replica,
            aggregated = agg0,
            event = MicroAiTrainingEvent(
                artistKey = "migisi",
                artistSlot = 42,
                artistAffinityBeforePlay = 0f,
                featuresBeforePlay = features,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.LOCKED,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 2_000L,
                durationMs = 200_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = timeCtx,
                itemVector = itemVec,
                vectorEpoch = 2,
                updateFeatureWeights = false,
            ),
            repulsionRing = ring,
            autoplayStreakBefore = 0,
        )
        assertFalse(resRemote.trainedWeights)
        assertEquals(0f, resRemote.updatedReplica.deltaBias)
        assertTrue(resRemote.updatedReplica.deltaWeights.all { it == 0f })
        assertTrue((resRemote.updatedReplica.artistDeltas["migisi"]?.negW ?: 0f) > 0f)
        assertTrue(resRemote.updatedReplica.tasteVector.isNotEmpty() && resRemote.updatedReplica.tasteVector[0] < 0f)

        replica = resRemote.updatedReplica
        val agg1 = MicroAiCrdt.aggregate(mapOf("dev1" to replica))
        val resExploreSkip = MicroAiLearner.processOutcome(
            localReplica = replica,
            aggregated = agg1,
            event = MicroAiTrainingEvent(
                artistKey = "random_explore",
                artistSlot = 43,
                artistAffinityBeforePlay = 0f,
                featuresBeforePlay = features,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.EXPLORING,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 2_000L,
                durationMs = 200_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = timeCtx,
                updateFeatureWeights = true,
            ),
            repulsionRing = ring,
            autoplayStreakBefore = 0,
        )
        assertEquals(0f, resExploreSkip.updatedReplica.deltaWeights[MicroAiWeightSpec.IDX_FAMILY_MATCH])
        assertEquals(0f, resExploreSkip.updatedReplica.deltaWeights[MicroAiWeightSpec.IDX_ERA_PROXIMITY])
    }

    @Test
    fun `manual wave track focus locks from exploring and pivots across incompatible scenes without cooling prior artist`() {
        val mood = OurWaveSessionMood()
        val enigma = makeTrack("e1", "Enigma", "Sadeness", genre = "new age")
        val leps = makeTrack("l1", "Григорий Лепс", "Рюмка водки на столе", genre = "russian pop")
        val gregorian = makeTrack("g1", "Gregorian", "Moment of Peace", genre = "new age")

        // From EXPLORING: manual pick locks immediately and triggers tail rebuild.
        val fromExploring = mood.onManualTrackFocus(enigma, familyId = 7)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)
        assertTrue(fromExploring.shouldRebuildTail)
        assertTrue(mood.moodConfidence >= 0.75f)
        assertEquals(listOf("e1"), mood.snapshot().positiveAnchors.map { it.id })

        // Compatible manual pick keeps scene context and adds the new anchor.
        val sameScene = mood.onManualTrackFocus(gregorian, familyId = 7)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)
        assertTrue(sameScene.shouldRebuildTail)
        assertTrue("g1" in mood.snapshot().positiveAnchors.map { it.id })

        // Cross-scene manual pick (e.g. clicking Grigory Leps from Enigma) pivots cleanly without cooling Enigma.
        val crossScene = mood.onManualTrackFocus(leps, familyId = 14)
        assertEquals(WaveMoodPhase.LOCKED, mood.phase)
        assertTrue(crossScene.shouldRebuildTail)
        val snap = mood.snapshot()
        assertEquals(listOf("l1"), snap.positiveAnchors.map { it.id })
        assertFalse("enigma" in snap.cooledArtists, "Manual pivot should not cool the previous artist")
        assertFalse("gregorian" in snap.cooledArtists)
    }

    @Test
    fun `offline locked cone does not collapse to a single heavily represented anchor artist`() {
        val map = loadBundledMap()
        val tracks = buildList {
            repeat(15) { i ->
                add(makeTrack("local:/music/enigma_$i.mp3", "Enigma", "Enigma Track $i"))
            }
            add(makeTrack("local:/music/df_1.mp3", "Deep Forest", "Sweet Lullaby"))
            add(makeTrack("local:/music/era_1.mp3", "Era", "Ameno"))
            add(makeTrack("local:/music/greg_1.mp3", "Gregorian", "Moment of Peace"))
            add(makeTrack("local:/music/daft_1.mp3", "Daft Punk", "Around the World"))
            add(makeTrack("local:/music/kino_1.mp3", "Кино", "Группа крови"))
        }
        val plan = OfflineWaveEngine32d.buildOfflinePlan(
            eligibleTracks = tracks,
            localPlaylists = emptyList(),
            map = map,
            clusters = TasteClusterSnapshot.EMPTY,
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                positiveAnchors = listOf(tracks.first()),
            ),
            repulsionRing = SessionRepulsionRing(),
            random = Random(7),
        )
        val uniqueArtists = plan.candidates.map { it.artists.first().name }.toSet()
        assertTrue(
            uniqueArtists.size >= 3,
            "Locked library cone must include neighboring artists instead of collapsing to Enigma alone: $uniqueArtists",
        )
    }

    @Test
    fun `pre-audio and rapid exploring skips avoid taste poisoning and session repulsion`() {
        val tc = LocalTimeContext(month = 1, dayOfMonth = 2, isWeekend = false, dayBucket = 2)
        val baseRep = MicroAiDeviceReplica()
        val agg = MicroAiCrdt.aggregate(emptyMap())

        val ringPreAudio = SessionRepulsionRing()
        val preAudioRes = MicroAiLearner.processOutcome(
            localReplica = baseRep,
            aggregated = agg,
            event = MicroAiTrainingEvent(
                artistKey = "atb",
                artistSlot = 11,
                artistAffinityBeforePlay = 0f,
                featuresBeforePlay = null,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.EXPLORING,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 0L,
                durationMs = 210_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = tc,
                skippedBeforeAudio = true,
            ),
            repulsionRing = ringPreAudio,
            autoplayStreakBefore = 2,
        )
        assertEquals(baseRep, preAudioRes.updatedReplica)
        assertFalse(preAudioRes.enteredRepulsionRing)
        assertNull(preAudioRes.target)
        assertEquals(0, preAudioRes.autoplayStreakAfter)

        val ringSurf = SessionRepulsionRing()
        val exploreSurfRes = MicroAiLearner.processOutcome(
            localReplica = baseRep,
            aggregated = agg,
            event = MicroAiTrainingEvent(
                artistKey = "moby",
                artistSlot = 12,
                artistAffinityBeforePlay = 0f,
                featuresBeforePlay = null,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.EXPLORING,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 900L,
                durationMs = 200_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = tc,
            ),
            repulsionRing = ringSurf,
            autoplayStreakBefore = 0,
            rapidSkipBurstCount = 2,
        )
        assertFalse(exploreSurfRes.enteredRepulsionRing, "Sub-2s EXPLORING channel-surfing must not populate repulsion ring")
        val surfNegW = exploreSurfRes.updatedReplica.artistDeltas["moby"]?.negW ?: 0f
        assertTrue(surfNegW < 0.05f, "Burst sub-2s EXPLORING skip should add minimal negW, got $surfNegW")

        val ringLocked = SessionRepulsionRing()
        val lockedBurstRes = MicroAiLearner.processOutcome(
            localReplica = baseRep,
            aggregated = agg,
            event = MicroAiTrainingEvent(
                artistKey = "unknown_band",
                artistSlot = 13,
                artistAffinityBeforePlay = 0f,
                featuresBeforePlay = null,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.LOCKED,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 4_000L,
                durationMs = 200_000L,
                completed = false,
                liked = false,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = tc,
            ),
            repulsionRing = ringLocked,
            autoplayStreakBefore = 0,
            rapidSkipBurstCount = 3,
        )
        val lockedBurstNegW = lockedBurstRes.updatedReplica.artistDeltas["unknown_band"]?.negW ?: 0f
        assertTrue(lockedBurstNegW < 0.20f, "Rapid skip burst must dampen artist negW as well, got $lockedBurstNegW")
    }

    @Test
    fun `liked artist is protected from automatic dislikedSlots unless explicitly hidden`() {
        val map = loadBundledMap()
        val atbSlot = map.findSlotByName("ATB")
        val deepForestSlot = map.findSlotByName("Deep Forest")
        assertTrue(atbSlot >= 0 && deepForestSlot >= 0)

        val agg = MicroAiCrdt.aggregate(
            mapOf(
                "d" to MicroAiDeviceReplica(
                    seq = 20L,
                    artistDeltas = mapOf(
                        "atb" to MicroAiArtistDelta(posW = 0f, negW = 4.5f, beta = 6.0f),
                        "deep forest" to MicroAiArtistDelta(posW = 0f, negW = 2.0f, beta = 3.0f),
                    ),
                )
            )
        )
        val likes = listOf(
            LikedTrackEntry(key = "atb::9 pm", title = "9 PM (Till I Come)", artist = "ATB"),
        )
        val snap = MicroAiCrdt.rebuildClusters(map, agg, likes)
        assertFalse(atbSlot in snap.dislikedSlots, "Explicitly liked artist must not be auto-banned in dislikedSlots")
        assertTrue(deepForestSlot in snap.dislikedSlots, "Unliked persistently skipped artist should enter dislikedSlots")

        val snapHidden = MicroAiCrdt.rebuildClusters(map, agg, likes, hiddenArtistNames = setOf("ATB"))
        assertTrue(atbSlot in snapHidden.dislikedSlots, "Explicitly hidden artist must still enter dislikedSlots")
    }

    @Test
    fun `promotional album samplers and teasers are filtered out while regular releases pass`() {
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("s1", "Enya", "Dark Sky Island (Album Sampler)")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("s2", "GUNSHIP", "Dark All Day - Official Album Teaser")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("s3", "Artist", "New LP - Album Teaser #3")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("s4", "Artist", "Album Preview")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("s5", "Artist", "Official Teaser")))
        assertTrue(OurWaveRanker.isLowQualityUpload(makeTrack("s6", "Artist", "Single (Track Sampler)")))

        assertFalse(OurWaveRanker.isLowQualityUpload(makeTrack("ok1", "Enya", "Dark Sky Island")))
        assertFalse(OurWaveRanker.isLowQualityUpload(makeTrack("ok2", "Yello", "Teaser")))
        assertFalse(OurWaveRanker.isLowQualityUpload(makeTrack("ok3", "Enigma", "Enigma Megamix")))
    }
}

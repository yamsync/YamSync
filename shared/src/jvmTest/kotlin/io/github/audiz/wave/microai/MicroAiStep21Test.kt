package io.github.audiz.wave.microai

import io.github.audiz.addons.AiFilterMode
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackEndReason
import io.github.audiz.wave.ArtistSimilarityGraph
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.WaveMoodPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MicroAiStep21Test {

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
        albumTitle: String = "",
        year: Int? = null,
    ): FullTrackInfo = FullTrackInfo(
        id = id,
        title = title,
        artists = listOf(FullArtistInfo(id = artistId, name = artist)),
        albums = if (albumTitle.isNotEmpty() || year != null) {
            listOf(FullAlbumInfo(id = 1L, title = albumTitle, year = year))
        } else {
            emptyList()
        },
        durationMs = 210_000L,
        available = true,
    )

    @Test
    fun `weight spec enforces mode-aware invariants and clamps`() {
        // EXPLORING disables cos_active; LOCKED enforces >= +0.80.
        assertEquals(
            0f,
            MicroAiWeightSpec.effectiveWeight(
                index = MicroAiWeightSpec.IDX_COS_ACTIVE,
                mode = OurWaveMode.PERSONAL,
                phase = WaveMoodPhase.EXPLORING,
                isFocusedArtist = false,
                deltaW = 1.50f,
            ),
        )
        assertTrue(
            MicroAiWeightSpec.effectiveWeight(
                index = MicroAiWeightSpec.IDX_COS_ACTIVE,
                mode = OurWaveMode.PERSONAL,
                phase = WaveMoodPhase.LOCKED,
                isFocusedArtist = false,
                deltaW = -10.0f,
            ) >= 0.80f,
        )

        // Strict single-artist focus zeroes session_artist_cooldown; normal enforces <= -0.80.
        assertEquals(
            0f,
            MicroAiWeightSpec.effectiveWeight(
                index = MicroAiWeightSpec.IDX_SESSION_COOLDOWN,
                mode = OurWaveMode.AI_PROMPT,
                phase = WaveMoodPhase.LOCKED,
                isFocusedArtist = true,
                deltaW = -1.50f,
            ),
        )
        assertTrue(
            MicroAiWeightSpec.effectiveWeight(
                index = MicroAiWeightSpec.IDX_SESSION_COOLDOWN,
                mode = OurWaveMode.PERSONAL,
                phase = WaveMoodPhase.LOCKED,
                isFocusedArtist = false,
                deltaW = 10.0f,
            ) <= -0.80f,
        )

        // DISCOVER flips artist_affinity <= -0.20 for positive affinity, keeps >= +0.20 for negative affinity.
        val discoverKnown = MicroAiWeightSpec.effectiveWeight(
            index = MicroAiWeightSpec.IDX_ARTIST_AFFINITY,
            mode = OurWaveMode.DISCOVER,
            phase = WaveMoodPhase.EXPLORING,
            isFocusedArtist = false,
            deltaW = 1.50f,
            featureValue = 0.8f,
        )
        assertTrue(discoverKnown <= -0.20f, "Expected <= -0.20 in DISCOVER for positive affinity, got $discoverKnown")
        val personalKnown = MicroAiWeightSpec.effectiveWeight(
            index = MicroAiWeightSpec.IDX_ARTIST_AFFINITY,
            mode = OurWaveMode.PERSONAL,
            phase = WaveMoodPhase.EXPLORING,
            isFocusedArtist = false,
            deltaW = -1.50f,
            featureValue = 0.8f,
        )
        assertTrue(personalKnown >= 0.20f, "Expected >= +0.20 in PERSONAL, got $personalKnown")

        // Repulsion / dislike / freshness clamps never invert sign.
        assertTrue(
            MicroAiWeightSpec.effectiveWeight(MicroAiWeightSpec.IDX_REPULSION_TWIN, OurWaveMode.PERSONAL, WaveMoodPhase.LOCKED, false, 10f) <= -1.50f
        )
        assertTrue(
            MicroAiWeightSpec.effectiveWeight(MicroAiWeightSpec.IDX_REPULSION_SUBGENRE, OurWaveMode.PERSONAL, WaveMoodPhase.LOCKED, false, 10f) <= -0.80f
        )
        assertTrue(
            MicroAiWeightSpec.effectiveWeight(MicroAiWeightSpec.IDX_DISLIKE_SIM, OurWaveMode.PERSONAL, WaveMoodPhase.LOCKED, false, 10f) <= -1.00f
        )
        assertTrue(
            MicroAiWeightSpec.effectiveWeight(MicroAiWeightSpec.IDX_TRACK_FRESHNESS, OurWaveMode.PERSONAL, WaveMoodPhase.LOCKED, false, -10f) >= 0.60f
        )
    }

    @Test
    fun `CRDT vector G-counter merges commutatively without FedAvg dilution and prevents windup`() {
        val pcWeights = MutableList(MicroAiWeightSpec.FEATURE_COUNT) { 0f }.apply { this[0] = 0.40f }
        val pcReplica = MicroAiDeviceReplica(
            seq = 1000L,
            stepCount = 1000L,
            playCount = 1000L,
            skipCount = 300L,
            deltaBias = 0.10f,
            deltaWeights = pcWeights,
            artistDeltas = mapOf("enigma" to MicroAiArtistDelta(posW = 5f, alpha = 4f)),
        )
        val phoneWeights = MutableList(MicroAiWeightSpec.FEATURE_COUNT) { 0f }.apply { this[0] = 0.08f }
        val phoneReplica = MicroAiDeviceReplica(
            seq = 1L,
            stepCount = 1L,
            playCount = 1L,
            skipCount = 0L,
            deltaBias = 0.05f,
            deltaWeights = phoneWeights,
            artistDeltas = mapOf("enigma" to MicroAiArtistDelta(posW = 1f, alpha = 1f)),
        )

        // Commutativity and idempotency.
        val (ab, _) = MicroAiCrdt.mergeReplicas(mapOf("pc" to pcReplica), mapOf("phone" to phoneReplica))
        val (ba, _) = MicroAiCrdt.mergeReplicas(mapOf("phone" to phoneReplica), mapOf("pc" to pcReplica))
        val aggAB = MicroAiCrdt.aggregate(ab)
        val aggBA = MicroAiCrdt.aggregate(ba)
        assertEquals(aggAB.bias, aggBA.bias, 1e-6f)
        assertEquals(aggAB.deltaWeights[0], aggBA.deltaWeights[0], 1e-6f)

        // No 1000x dilution: phone's +0.08 step contributes in full on top of PC's +0.40!
        assertEquals(0.48f, aggAB.deltaWeights[0], 1e-5f)
        assertEquals(0.15f, aggAB.bias, 1e-5f)
        assertEquals(6f, aggAB.artistTaste["enigma"]?.posW ?: 0f, 1e-5f)

        // Older seq is ignored on merge.
        val stalePhone = phoneReplica.copy(seq = 0L, deltaBias = -2.0f)
        val (_, staleUpdates) = MicroAiCrdt.mergeReplicas(ab, mapOf("phone" to stalePhone))
        assertEquals(0, staleUpdates)

        // Anti-windup: pushing far beyond +MAX_DELTA_WEIGHT caps local delta without runaway accumulation.
        val activeAll = BooleanArray(MicroAiWeightSpec.FEATURE_COUNT) { true }
        var local = MicroAiDeviceReplica()
        repeat(20) {
            val curAgg = MicroAiCrdt.aggregate(mapOf("dev" to local))
            local = MicroAiCrdt.applyWeightStepWithAntiWindup(
                localReplica = local,
                aggregated = curAgg,
                stepBias = 0.5f,
                stepWeights = FloatArray(MicroAiWeightSpec.FEATURE_COUNT) { 0.5f },
                activeMask = activeAll,
            )
        }
        assertEquals(MicroAiWeightSpec.MAX_BIAS, local.deltaBias, 1e-4f)
        assertEquals(MicroAiWeightSpec.MAX_DELTA_WEIGHT, local.deltaWeights[0], 1e-4f)
        // A single negative step immediately moves off the ceiling (no windup lag).
        val curAgg = MicroAiCrdt.aggregate(mapOf("dev" to local))
        local = MicroAiCrdt.applyWeightStepWithAntiWindup(
            localReplica = local,
            aggregated = curAgg,
            stepBias = -0.10f,
            stepWeights = FloatArray(MicroAiWeightSpec.FEATURE_COUNT) { -0.10f },
            activeMask = activeAll,
        )
        assertTrue(local.deltaWeights[0] < MicroAiWeightSpec.MAX_DELTA_WEIGHT - 0.05f)
    }

    @Test
    fun `learner handles soft targets, EndReason filters, foreground, autoplay decay, quick-skip-like and 1st-skip guard`() {
        val dec25Evening = LocalTimeContext(month = 12, dayOfMonth = 25, isWeekend = false, dayBucket = 3)
        val features = FloatArray(MicroAiWeightSpec.FEATURE_COUNT) { 0f }.apply {
            this[MicroAiWeightSpec.IDX_COS_ACTIVE] = 0.8f
            this[MicroAiWeightSpec.IDX_TRACK_FRESHNESS] = 0.5f
        }

        // Non-training EndReasons produce zero weight update and never enter repulsion ring.
        for (ignoredReason in listOf(
            PlaybackEndReason.STREAM_ERROR,
            PlaybackEndReason.FOCUS_LOSS,
            PlaybackEndReason.STOPPED_OR_CLOSED,
            PlaybackEndReason.USER_PICKED_OTHER,
            PlaybackEndReason.NOT_IN_MOOD,
        )) {
            val ring = SessionRepulsionRing()
            val rep = MicroAiDeviceReplica()
            val res = MicroAiLearner.processOutcome(
                localReplica = rep,
                aggregated = MicroAiCrdt.aggregate(mapOf("d" to rep)),
                event = MicroAiTrainingEvent(
                    artistKey = "enigma",
                    artistSlot = 1,
                    artistAffinityBeforePlay = 0.1f,
                    featuresBeforePlay = features,
                    mode = OurWaveMode.PERSONAL,
                    phaseAtStart = WaveMoodPhase.LOCKED,
                    isFocusedArtist = false,
                    endReason = ignoredReason,
                    listenedMs = 5_000L,
                    durationMs = 200_000L,
                    completed = false,
                    liked = false,
                    isForeground = true,
                    seekBackCount = 0,
                    seekForwardCount = 0,
                    replayCount = 0,
                    timeContext = dec25Evening,
                ),
                repulsionRing = ring,
                autoplayStreakBefore = 0,
            )
            assertFalse(res.trainedWeights, "$ignoredReason must not train weights")
            assertFalse(res.enteredRepulsionRing, "$ignoredReason must not enter repulsion ring")
        }

        // Foreground vs background weighting and anti-autoplay decay (>10 -> 0.5, >15 -> 0.15).
        val fgTarget = MicroAiLearner.computeSoftTarget(
            listenedMs = 200_000L, durationMs = 200_000L, completed = true, liked = false,
            isForeground = true, seekBackCount = 0, seekForwardCount = 0, replayCount = 0,
            phase = WaveMoodPhase.LOCKED, userSkipRate = 0.35f, autoplayStreak = 0,
        )
        val bgTarget = MicroAiLearner.computeSoftTarget(
            listenedMs = 200_000L, durationMs = 200_000L, completed = true, liked = false,
            isForeground = false, seekBackCount = 0, seekForwardCount = 0, replayCount = 0,
            phase = WaveMoodPhase.LOCKED, userSkipRate = 0.35f, autoplayStreak = 0,
        )
        val streak12 = MicroAiLearner.computeSoftTarget(
            listenedMs = 200_000L, durationMs = 200_000L, completed = true, liked = false,
            isForeground = true, seekBackCount = 0, seekForwardCount = 0, replayCount = 0,
            phase = WaveMoodPhase.LOCKED, userSkipRate = 0.35f, autoplayStreak = 12,
        )
        val streak18 = MicroAiLearner.computeSoftTarget(
            listenedMs = 200_000L, durationMs = 200_000L, completed = true, liked = false,
            isForeground = true, seekBackCount = 0, seekForwardCount = 0, replayCount = 0,
            phase = WaveMoodPhase.LOCKED, userSkipRate = 0.35f, autoplayStreak = 18,
        )
        assertEquals(0.70f, bgTarget.sampleWeight / fgTarget.sampleWeight, 1e-4f)
        assertEquals(0.50f, streak12.sampleWeight / fgTarget.sampleWeight, 1e-4f)
        assertEquals(0.15f, streak18.sampleWeight / fgTarget.sampleWeight, 1e-4f)

        // Quick-skip-like edge case (< 15s skip after liking): updates artist taste positively, no repulsion, no skip training.
        val ringQuickLike = SessionRepulsionRing()
        val quickLikeRes = MicroAiLearner.processOutcome(
            localReplica = MicroAiDeviceReplica(),
            aggregated = MicroAiCrdt.aggregate(emptyMap()),
            event = MicroAiTrainingEvent(
                artistKey = "daft punk",
                artistSlot = 2,
                artistAffinityBeforePlay = 0.1f,
                featuresBeforePlay = features,
                mode = OurWaveMode.PERSONAL,
                phaseAtStart = WaveMoodPhase.LOCKED,
                isFocusedArtist = false,
                endReason = PlaybackEndReason.USER_SKIP,
                listenedMs = 8_000L,
                durationMs = 210_000L,
                completed = false,
                liked = true,
                isForeground = true,
                seekBackCount = 0,
                seekForwardCount = 0,
                replayCount = 0,
                timeContext = dec25Evening,
            ),
            repulsionRing = ringQuickLike,
            autoplayStreakBefore = 5,
        )
        assertFalse(quickLikeRes.trainedWeights)
        assertFalse(quickLikeRes.enteredRepulsionRing)
        assertEquals(0, quickLikeRes.autoplayStreakAfter)
        assertTrue((quickLikeRes.updatedReplica.artistDeltas["daft punk"]?.posW ?: 0f) >= 1.0f)

        // Familiar artist (affinity > 0.25) 1st skip does NOT enter ring; 2nd skip DOES; explicit not-in-mood bypasses guard.
        val ringGuard = SessionRepulsionRing()
        assertFalse(ringGuard.recordSkip("kino", 10, artistAffinity = 0.65f, explicitNotInMood = false))
        assertTrue(ringGuard.recordSkip("kino", 10, artistAffinity = 0.65f, explicitNotInMood = false))

        val ringExplicit = SessionRepulsionRing()
        assertTrue(ringExplicit.recordSkip("kino", 10, artistAffinity = 0.90f, explicitNotInMood = true))
    }

    @Test
    fun `seasonal holiday filter, local calendar and autonomous ai_level filter work accurately`() {
        // 2026-12-25 19:00 UTC (Friday, winter holiday season, evening bucket 3)
        val dec25UtcMs = 1_798_225_200_000L
        val decCtx = LocalTimeContext.fromEpochMs(dec25UtcMs, tzOffsetMs = 0L)
        assertEquals(12, decCtx.month)
        assertEquals(25, decCtx.dayOfMonth)
        assertFalse(decCtx.isWeekend)
        assertEquals(3, decCtx.dayBucket)
        assertTrue(decCtx.isWinterHolidaySeason)

        // 2026-07-18 10:00 UTC (Saturday, summer, morning bucket 1)
        val jul18UtcMs = 1_784_368_800_000L
        val julCtx = LocalTimeContext.fromEpochMs(jul18UtcMs, tzOffsetMs = 0L)
        assertEquals(7, julCtx.month)
        assertEquals(18, julCtx.dayOfMonth)
        assertTrue(julCtx.isWeekend)
        assertEquals(1, julCtx.dayBucket)
        assertFalse(julCtx.isWinterHolidaySeason)

        val xmasTrack = makeTrack("1", "Wham!", "Last Christmas")
        val ruNyTrack = makeTrack("2", "Дискотека Авария", "Новогодняя")
        val normalTrack = makeTrack("3", "Enigma", "Return to Innocence")
        assertEquals(-3.00f, MicroAiTextClassifier.seasonalAdjustment(xmasTrack, decCtx), 1e-5f)
        assertEquals(-3.00f, MicroAiTextClassifier.seasonalAdjustment(xmasTrack, julCtx), 1e-5f)
        assertEquals(-3.00f, MicroAiTextClassifier.seasonalAdjustment(ruNyTrack, julCtx), 1e-5f)
        assertEquals(0f, MicroAiTextClassifier.seasonalAdjustment(normalTrack, julCtx), 1e-5f)

        // Autonomous ai_level filter: blocks ai_level == 2 only in SKIP_IN_WAVE unless liked.
        assertTrue(MicroAiRanker.shouldBlockByAiLevel(2, AiFilterMode.SKIP_IN_WAVE, isTrackOrArtistLiked = false))
        assertFalse(MicroAiRanker.shouldBlockByAiLevel(2, AiFilterMode.SKIP_IN_WAVE, isTrackOrArtistLiked = true))
        assertFalse(MicroAiRanker.shouldBlockByAiLevel(1, AiFilterMode.SKIP_IN_WAVE, isTrackOrArtistLiked = false))
        assertFalse(MicroAiRanker.shouldBlockByAiLevel(2, AiFilterMode.LABELS, isTrackOrArtistLiked = false))
    }

    @Test
    fun `rebuilds medoid clusters M1-M8 on real 60k map, samples via Thompson Sampling and scores end-to-end`() {
        val map = loadBundledMap()
        val likes = listOf(
            LikedTrackEntry(key = "k1", artist = "Кино", title = "Группа крови", likedAt = 1_700_000_000_000L),
            LikedTrackEntry(key = "k2", artist = "Агата Кристи", title = "Как на войне", likedAt = 1_700_000_000_000L),
            LikedTrackEntry(key = "k3", artist = "Daft Punk", title = "Around the World", likedAt = 1_700_000_000_000L),
            LikedTrackEntry(key = "k4", artist = "Enigma", title = "Sadeness", likedAt = 1_700_000_000_000L),
            LikedTrackEntry(key = "k5", artist = "Within Temptation", title = "Ice Queen", likedAt = 1_700_000_000_000L),
        )
        val agg = MicroAiCrdt.aggregate(
            mapOf(
                "dev1" to MicroAiDeviceReplica(
                    seq = 2L,
                    artistDeltas = mapOf(
                        "daft punk" to MicroAiArtistDelta(posW = 4f, alpha = 15f, beta = 1f, hourHist = listOf(0f, 0f, 1f, 3f, 0f, 0f, 1f, 2f)),
                        "within temptation" to MicroAiArtistDelta(posW = 2f, alpha = 1f, beta = 12f),
                    ),
                )
            )
        )
        val snapshot = MicroAiCrdt.rebuildClusters(
            map = map,
            aggregated = agg,
            likes = likes,
            hiddenArtistNames = listOf("Скриптонит"),
            nowMs = 1_705_000_000_000L,
        )
        assertTrue(snapshot.clusters.size >= 3, "Expected >=3 distinct genre clusters, got ${snapshot.clusters.size}")
        assertTrue(snapshot.dislikedSlots.isNotEmpty(), "Hidden artist Скриптонит should enter dislikedSlots")
        assertEquals(map.basisEpoch, snapshot.basisEpoch)

        // Thompson Sampling strongly favors high-alpha Daft Punk cluster over high-beta Within Temptation cluster.
        val daftCluster = snapshot.clusters.firstOrNull { it.label.contains("Daft", ignoreCase = true) }
        val wtCluster = snapshot.clusters.firstOrNull { it.label.contains("Within", ignoreCase = true) }
        assertNotNull(daftCluster)
        assertNotNull(wtCluster)
        val rng = Random(42)
        var daftWins = 0
        repeat(200) {
            val pick = MicroAiCrdt.sampleExploreCluster(listOf(daftCluster, wtCluster), random = rng)
            if (pick?.cluster?.index == daftCluster.index) daftWins++
        }
        assertTrue(daftWins > 170, "Expected Daft Punk (high alpha) to dominate Thompson Sampling, got $daftWins/200")

        // End-to-end MicroAiRanker scoring: twin of skipped artist receives strong repulsion penalty vs clean peer.
        val ring = SessionRepulsionRing()
        val kinoSlot = map.findSlotByName("Кино")
        assertTrue(kinoSlot >= 0)
        ring.recordSkip("кино", kinoSlot, artistAffinity = 0.0f, explicitNotInMood = true)

        val ctx = MicroAiRankingContext.build(
            map = map,
            aggregated = agg,
            clusters = snapshot,
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                positiveAnchors = listOf(makeTrack("a1", "Enigma", "Sadeness", year = 1990)),
                lockedYears = listOf(1990),
            ),
            repulsionRing = ring,
            similarityGraph = ArtistSimilarityGraph.EMPTY,
            mode = OurWaveMode.PERSONAL,
            focusedArtist = null,
            recentArtistNames = emptyList(),
            timeContext = LocalTimeContext(month = 6, dayOfMonth = 15, isWeekend = false, dayBucket = 3),
        )
        val closeToAnchor = MicroAiRanker.scoreCandidate(
            track = makeTrack("c1", "Deep Forest", "Sweet Lullaby", year = 1992),
            context = ctx,
            rawArtistWeight = 0.5f,
            freshnessAdjustment = 0.8f,
            isAnchorOrigin = true,
            isLiked = false,
            isSoftLiked = false,
        )
        val repulsedKino = MicroAiRanker.scoreCandidate(
            track = makeTrack("c2", "Кино", "Кукушка", year = 1990),
            context = ctx,
            rawArtistWeight = 0.5f,
            freshnessAdjustment = 0.8f,
            isAnchorOrigin = false,
            isLiked = false,
            isSoftLiked = false,
        )
        assertTrue(
            closeToAnchor.logit > repulsedKino.logit + 3.0f,
            "Expected Enigma peer (${closeToAnchor.logit}) to strongly outrank repulsed Кино (${repulsedKino.logit})",
        )
        assertEquals(1f, repulsedKino.features[MicroAiWeightSpec.IDX_REPULSION_TWIN], 1e-5f)
    }

    @Test
    fun `TasteModelStore persists, updates app-wide taste without linear weights, and merges P2P replicas`() = runBlocking {
        val storage = HashMap<String, String>()
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val storeA = TasteModelStore(
                scope = scopeA,
                getMusicStoragePath = { "/mem" },
                readStorage = { storage[it] },
                writeStorage = { p, content -> storage[p] = content; true },
                debounceMs = 0L,
            )
            storeA.awaitLoaded()
            val ring = SessionRepulsionRing()
            val features = FloatArray(MicroAiWeightSpec.FEATURE_COUNT) { if (it == MicroAiWeightSpec.IDX_COS_ACTIVE) 0.9f else 0f }
            val learn = storeA.recordOutcome(
                event = MicroAiTrainingEvent(
                    artistKey = "enigma",
                    artistSlot = 5,
                    artistAffinityBeforePlay = 0.2f,
                    featuresBeforePlay = features,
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
                    timeContext = LocalTimeContext(month = 5, dayOfMonth = 10, isWeekend = true, dayBucket = 2),
                ),
                repulsionRing = ring,
            )
            assertTrue(learn.trainedWeights)
            val stepsBeforeAppWide = storeA.snapshotAggregated().totalSteps
            storeA.recordAppWidePositiveListen("kino", weight = 0.5f)
            assertEquals(stepsBeforeAppWide, storeA.snapshotAggregated().totalSteps)
            assertEquals(0.5f, storeA.snapshotAggregated().artistTaste["kino"]?.posW ?: 0f, 1e-5f)

            storeA.flushNowForTest()
            assertTrue(storage.containsKey("/mem/playlists/taste_model.json"))

            // Reload in a fresh store and verify identical aggregated weights + P2P merge.
            val storeB = TasteModelStore(
                scope = scopeB,
                getMusicStoragePath = { "/mem" },
                readStorage = { storage[it] },
                writeStorage = { p, content -> storage[p] = content; true },
                debounceMs = 0L,
            )
            storeB.awaitLoaded()
            val aggA = storeA.snapshotAggregated()
            val aggB = storeB.snapshotAggregated()
            assertEquals(aggA.totalSteps, aggB.totalSteps)
            assertEquals(aggA.bias, aggB.bias, 1e-5f)
            assertEquals(aggA.deltaWeights[0], aggB.deltaWeights[0], 1e-5f)
            assertEquals(0.5f, aggB.artistTaste["kino"]?.posW ?: 0f, 1e-5f)

            val remote = mapOf(
                "remote_phone" to MicroAiDeviceReplica(
                    seq = 3L,
                    stepCount = 3L,
                    playCount = 3L,
                    deltaBias = 0.25f,
                    deltaWeights = List(MicroAiWeightSpec.FEATURE_COUNT) { if (it == 1) 0.30f else 0f },
                    artistDeltas = mapOf("daft punk" to MicroAiArtistDelta(posW = 2.0f, alpha = 2.0f)),
                )
            )
            val mergedCount = storeB.mergeReplicas(remote)
            assertEquals(1, mergedCount)
            val afterMerge = storeB.snapshotAggregated()
            assertEquals(aggA.totalSteps + 3L, afterMerge.totalSteps)
            assertTrue(abs(afterMerge.deltaWeights[1] - 0.30f) < 1e-4f)
            assertEquals(2.0f, afterMerge.artistTaste["daft punk"]?.posW ?: 0f, 1e-5f)

            storeA.close()
            storeB.close()
        } finally {
            scopeA.cancel()
            scopeB.cancel()
        }
    }

    @Test
    fun `TasteModelStore folds pre-load startup deltas into existing disk deviceId without phantom replicas`() = runBlocking {
        val existingJson = """
            {
              "version": 1,
              "weightsEpoch": 3,
              "localDeviceId": "dev_existing_pc",
              "replicas": {
                "dev_existing_pc": {
                  "seq": 10,
                  "stepCount": 5,
                  "playCount": 10,
                  "skipCount": 2,
                  "deltaBias": 0.12,
                  "deltaWeights": [0.20, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0],
                  "artistDeltas": {
                    "enigma": { "posW": 3.0, "negW": 0.0, "alpha": 2.0, "beta": 0.0, "hourHist": [] }
                  }
                }
              }
            }
        """.trimIndent()
        val storage = HashMap<String, String>().apply {
            put("/mem/playlists/taste_model.json", existingJson)
        }
        var currentPath = ""
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = TasteModelStore(
                scope = scope,
                getMusicStoragePath = { currentPath },
                readStorage = { storage[it] },
                writeStorage = { p, content -> storage[p] = content; true },
                debounceMs = 0L,
            )
            // Simulate cold start while musicStoragePath is still blank.
            store.preload()
            store.recordAppWidePositiveListen("enigma", weight = 0.5f)
            store.recordAppWidePositiveListen("daft punk", weight = 0.5f)

            // Storage path resolves later; flush must load existing file first and fold deltas into dev_existing_pc.
            currentPath = "/mem"
            store.flushNowForTest()

            assertEquals("dev_existing_pc", store.localDeviceId())
            val replicas = store.exportReplicas()
            assertEquals(setOf("dev_existing_pc"), replicas.keys, "Must not fork a phantom dev_* replica")
            val mergedLocal = replicas.getValue("dev_existing_pc")
            assertEquals(12L, mergedLocal.seq)
            assertEquals(3.5f, mergedLocal.artistDeltas["enigma"]?.posW ?: 0f, 1e-4f)
            assertEquals(0.5f, mergedLocal.artistDeltas["daft punk"]?.posW ?: 0f, 1e-4f)
            assertEquals(0.20f, store.snapshotAggregated().deltaWeights[0], 1e-4f)
            store.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `audit regressions - invariant dead-zone projection, TRACK seed anchors, collab repulsion, comma names, holiday & time scaling`() {
        val map = loadBundledMap()

        // 1. Invariant dead-zone anti-windup: time_of_day_affinity (prior +0.30, floor 0.00) never winds below -0.30.
        var rep = MicroAiDeviceReplica()
        val ring = SessionRepulsionRing()
        val todFeatures = FloatArray(MicroAiWeightSpec.FEATURE_COUNT).apply {
            this[MicroAiWeightSpec.IDX_TIME_OF_DAY_AFFINITY] = 1.0f
        }
        val ctxTime = LocalTimeContext(month = 4, dayOfMonth = 10, isWeekend = false, dayBucket = 3)
        repeat(25) {
            val agg = MicroAiCrdt.aggregate(mapOf("d" to rep))
            rep = MicroAiLearner.processOutcome(
                localReplica = rep,
                aggregated = agg,
                event = MicroAiTrainingEvent(
                    artistKey = "test_artist_$it",
                    artistSlot = -1,
                    artistAffinityBeforePlay = 0f,
                    featuresBeforePlay = todFeatures,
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
                    timeContext = ctxTime,
                ),
                repulsionRing = ring,
                autoplayStreakBefore = 0,
            ).updatedReplica
        }
        val saturatedDelta = rep.deltaWeights[MicroAiWeightSpec.IDX_TIME_OF_DAY_AFFINITY]
        assertTrue(saturatedDelta >= -0.305f, "Expected no dead-zone windup below -0.30, got $saturatedDelta")

        // 2. Comma-containing artist names ("Tyler, The Creator", "Earth, Wind & Fire") match whole slot in rebuildClusters.
        val tylerSlot = map.findSlotByName("Tyler, The Creator")
        val ewfSlot = map.findSlotByName("Earth, Wind & Fire")
        if (tylerSlot >= 0 || ewfSlot >= 0) {
            val commaLikes = buildList {
                if (tylerSlot >= 0) add(LikedTrackEntry(key = "t1", artist = "Tyler, The Creator", title = "EARFQUAKE"))
                if (ewfSlot >= 0) add(LikedTrackEntry(key = "e1", artist = "Earth, Wind & Fire", title = "September"))
            }
            val warm = MicroAiCrdt.buildLikesWarmStart(map, commaLikes)
            val resolvedSlots = warm.slots.map { it.slot }.toSet()
            if (tylerSlot >= 0) assertTrue(tylerSlot in resolvedSlots, "Tyler, The Creator must resolve as single slot")
            if (ewfSlot >= 0) assertTrue(ewfSlot in resolvedSlots, "Earth, Wind & Fire must resolve as single slot")
        }

        // 3. Cross-genre collaboration featuring a rejected artist in 2nd slot triggers twin repulsion & 0ms prune.
        val daftSlot = map.findSlotByName("Daft Punk")
        val kinoSlot = map.findSlotByName("Кино")
        assertTrue(daftSlot >= 0 && kinoSlot >= 0)
        val collabWithRejected = FullTrackInfo(
            id = "collab1",
            title = "Cross-Scene Collab",
            artists = listOf(FullArtistInfo(id = 0L, name = "Daft Punk"), FullArtistInfo(id = 0L, name = "Кино")),
            durationMs = 200_000L,
            available = true,
        )
        val collabSlots = map.resolveTrackSlots(collabWithRejected.artists, "Daft Punk")
        val collabRing = SessionRepulsionRing()
        collabRing.recordSkip("Ёлка", -1, artistAffinity = 0f, explicitNotInMood = true)
        assertTrue(
            collabRing.isImmediateTwinOf(null, -1, "Ёлка", null, "елка - Topic"),
            "Normalized Unicode match ('Ёлка' vs 'елка - Topic') must match even when map is null",
        )
        collabRing.recordSkip("Кино", kinoSlot, artistAffinity = 0f, explicitNotInMood = true)
        assertTrue(
            collabRing.isImmediateTwinOf(map, kinoSlot, "Кино", collabSlots, "Daft Punk", listOf("Daft Punk", "Кино")),
            "Collaboration featuring rejected artist in 2nd slot must be pruned as immediate twin",
        )

        // 4. TRACK mode seedAnchorTracks activates cos_active (+3.10) in EXPLORING before positiveAnchors exist,
        // and time_of_day_affinity does not leak to unrelated genres.
        val aggEvening = MicroAiCrdt.aggregate(
            mapOf(
                "d" to MicroAiDeviceReplica(
                    seq = 1L,
                    artistDeltas = mapOf(
                        "enigma" to MicroAiArtistDelta(posW = 5f, alpha = 8f, hourHist = listOf(0f, 0f, 0f, 10f, 0f, 0f, 0f, 0f)),
                    ),
                )
            )
        )
        val eveningClusters = MicroAiCrdt.rebuildClusters(map, aggEvening, emptyList())
        val trackModeCtx = MicroAiRankingContext.build(
            map = map,
            aggregated = aggEvening,
            clusters = eveningClusters,
            sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.EXPLORING, positiveAnchors = emptyList()),
            repulsionRing = SessionRepulsionRing(),
            similarityGraph = ArtistSimilarityGraph.EMPTY,
            mode = OurWaveMode.TRACK,
            focusedArtist = null,
            recentArtistNames = emptyList(),
            timeContext = LocalTimeContext(month = 5, dayOfMonth = 12, isWeekend = false, dayBucket = 3),
            seedAnchorTracks = listOf(makeTrack("seed1", "Enigma", "Sadeness", year = 1990)),
        )
        val peerScore = MicroAiRanker.scoreCandidate(
            track = makeTrack("p1", "Deep Forest", "Sweet Lullaby", year = 1992),
            context = trackModeCtx,
            rawArtistWeight = 0f,
            freshnessAdjustment = 0f,
            isAnchorOrigin = false,
            isLiked = false,
            isSoftLiked = false,
        )
        val unrelatedScore = MicroAiRanker.scoreCandidate(
            track = makeTrack("u1", "Metallica", "Master of Puppets", year = 1986),
            context = trackModeCtx,
            rawArtistWeight = 0f,
            freshnessAdjustment = 0f,
            isAnchorOrigin = false,
            isLiked = false,
            isSoftLiked = false,
        )
        assertTrue(peerScore.features[MicroAiWeightSpec.IDX_COS_ACTIVE] > 0.15f, "TRACK seedAnchorTracks must populate cos_active on track #1")
        assertTrue(
            peerScore.features[MicroAiWeightSpec.IDX_TIME_OF_DAY_AFFINITY] >
                unrelatedScore.features[MicroAiWeightSpec.IDX_TIME_OF_DAY_AFFINITY] + 0.10f,
            "Unrelated genre must not inherit evening cluster's full time_of_day_affinity",
        )

        // 5. Holiday self-titled artist album guard ("Рождество") vs expanded English holiday classics ("Let It Snow").
        val summerCtx = LocalTimeContext(month = 7, dayOfMonth = 18, isWeekend = true, dayBucket = 2)
        val selfTitledBandTrack = makeTrack("r1", "Рождество", "Так хочется жить", albumTitle = "Рождество")
        val letItSnowTrack = makeTrack("h1", "Dean Martin", "Let It Snow! Let It Snow! Let It Snow!")
        assertEquals(0f, MicroAiTextClassifier.seasonalAdjustment(selfTitledBandTrack, summerCtx), 1e-5f)
        assertEquals(-3.00f, MicroAiTextClassifier.seasonalAdjustment(letItSnowTrack, summerCtx), 1e-5f)
    }
}

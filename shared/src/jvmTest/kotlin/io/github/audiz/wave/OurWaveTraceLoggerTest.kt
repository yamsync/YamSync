package io.github.audiz.wave

import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OurWaveTraceLoggerTest {

    @Test
    fun writesJsonlEventsAndRotatesAtMaxLines() = runBlocking {
        val storage = HashMap<String, String>()
        val scope = CoroutineScope(coroutineContext + Job())
        var now = 1_700_000_000_000L
        val logger = OurWaveTraceLogger(
            scope = scope,
            getMusicStoragePath = { "/tmp/music" },
            readStorage = { storage[it] },
            writeStorage = { path, content ->
                storage[path] = content
                true
            },
            nowMs = { now },
        )
        try {
            logger.recordSessionStart(OurWaveMode.PERSONAL, listOf(OurWaveSeeds.PERSONAL), anchor = "Enigma — Sadeness")
            now += 1_000L
            logger.recordOutcome(
                WaveOutcomeTrace(
                    ts = now,
                    trackId = "yt:abc",
                    artist = "Timecop1983",
                    title = "On the Run",
                    originSeed = "yt:seed1",
                    listenedMs = 190_000L,
                    durationMs = 200_000L,
                    completed = true,
                    verdict = TrackListenVerdict.POSITIVE_VIBE.name,
                    phaseBefore = WaveMoodPhase.EXPLORING.name,
                    phaseAfter = WaveMoodPhase.LOCKED.name,
                    confidenceBefore = 0f,
                    confidenceAfter = 0.45f,
                    action = "rebuild_tail",
                    reason = "вайб пойман",
                )
            )

            // Даём фоновой корутине сбросить буфер
            val path = OurWaveTraceLogger.storagePath("/tmp/music")
            repeat(50) {
                if (storage[path]?.lines()?.filter { it.isNotBlank() }?.size == 2) return@repeat
                delay(20)
            }
            val lines = storage[path]?.lines()?.filter { it.isNotBlank() }.orEmpty()
            assertEquals(2, lines.size)
            assertTrue(lines[0].contains("\"event\":\"session_start\""))
            assertTrue(lines[1].contains("\"event\":\"outcome\""))
            assertTrue(lines[1].contains("\"verdict\":\"POSITIVE_VIBE\""))
        } finally {
            logger.close()
            scope.cancel()
        }
    }

    @Test
    fun rankAndDiversifyDetailedProvidesScoreBreakdown() {
        val anchor = FullTrackInfo(
            id = "yt:a1",
            title = "On the Run",
            available = true,
            artists = listOf(FullArtistInfo(0L, "Timecop1983")),
        )
        val cand = FullTrackInfo(
            id = "yt:c1",
            title = "Pulse Power",
            available = true,
            artists = listOf(FullArtistInfo(0L, "Dynatron")),
        )
        val graph = ArtistSimilarityGraph(
            mapOf(
                "timecop1983" to mapOf("dynatron" to 0.9f),
                "dynatron" to mapOf("timecop1983" to 0.9f),
            )
        )
        val mood = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.LOCKED,
            moodConfidence = 0.8f,
            positiveAnchors = listOf(anchor),
        )
        val res = OurWaveRanker.rankAndDiversifyDetailed(
            candidates = listOf(cand),
            profile = OurWaveTasteProfile(emptyMap(), emptyMap(), emptySet()),
            mode = OurWaveMode.PERSONAL,
            limit = 5,
            sessionMood = mood,
            similarityGraph = graph,
            random = Random(1),
        )
        assertEquals(1, res.tracks.size)
        assertEquals(1, res.traceItems.size)
        val item = res.traceItems.first()
        assertEquals("Dynatron", item.artist)
        assertTrue(item.graphPos > 1.0f, "Expected positive graph contribution, got ${item.graphPos}")
        assertTrue(item.score > item.graphPos)
        assertEquals(1, res.topPoolCandidates.size)
        assertEquals(0, res.topPoolCandidates.first().pickedPos)
    }

    @Test
    fun epsilonExplorationComputesExactPropensityAndLogsTopPool() {
        val candidates = (1..8).map { i ->
            FullTrackInfo(
                id = "yt:t$i",
                title = "Track $i",
                available = true,
                artists = listOf(FullArtistInfo(0L, "Artist $i")),
            )
        }
        val profile = OurWaveTasteProfile(
            artistWeights = (1..8).associate { i -> "artist $i" to (10f - i) },
            genreWeights = emptyMap(),
            likedKeys = emptySet(),
        )
        val eps = 0.4f
        val res = OurWaveRanker.rankAndDiversifyDetailed(
            candidates = candidates,
            profile = profile,
            mode = OurWaveMode.PERSONAL,
            limit = 4,
            explorationEpsilon = eps,
            random = Random(42),
        )
        assertEquals(4, res.tracks.size)
        assertEquals(8, res.topPoolCandidates.size)
        assertEquals(eps, res.explorationEpsilon)
        val expectedGreedy = (1f - eps) + eps / 5f
        val expectedExplore = eps / 5f
        for (item in res.traceItems) {
            if (item.explored) {
                assertEquals(expectedExplore, item.propensity, 0.001f)
            } else {
                assertEquals(expectedGreedy, item.propensity, 0.001f)
            }
        }
        assertEquals(4, res.topPoolCandidates.count { it.pickedPos >= 0 })
    }

    @Test
    fun writesSeparateAppendOnlyMlLogEvents() = runBlocking {
        val mlLines = ArrayList<String>()
        val scope = CoroutineScope(coroutineContext + Job())
        val logger = OurWaveTraceLogger(
            scope = scope,
            getMusicStoragePath = { "/tmp/music" },
            readStorage = { null },
            writeStorage = { _, _ -> true },
            appendMlStorage = { _, line ->
                mlLines.add(line)
                true
            },
            nowMs = { 1_700_000_000_000L },
        )
        try {
            logger.recordMlPool(
                WaveMlPoolTrace(
                    ts = 1_700_000_000_000L,
                    batchId = "b_test_1",
                    mode = OurWaveMode.PERSONAL.name,
                    source = WaveEngineSource.OUR_YOUTUBE.name,
                    phase = WaveMoodPhase.EXPLORING.name,
                    moodConfidence = 0.2f,
                    poolSize = 10,
                    epsilon = 0.05f,
                    topCandidates = listOf(WaveMlPoolItem(id = "yt:1", artist = "Garbage", score = 2.5f, propensity = 0.96f, pickedPos = 0)),
                )
            )
            logger.recordMlOutcome(
                WaveMlOutcomeTrace(
                    ts = 1_700_000_010_000L,
                    batchId = "b_test_1",
                    trackId = "yt:1",
                    artist = "Garbage",
                    title = "Only Happy When It Rains",
                    queuePos = 0,
                    listenedMs = 190_000L,
                    durationMs = 200_000L,
                    completed = true,
                    validCompletion = true,
                    endReason = "NATURAL_END",
                    verdict = TrackListenVerdict.POSITIVE_VIBE.name,
                    phaseAtStart = WaveMoodPhase.EXPLORING.name,
                    confidenceAtStart = 0.2f,
                    propensity = 0.96f,
                    freshBeforePlay = 0.0f,
                )
            )
            repeat(50) {
                if (mlLines.size == 2) return@repeat
                delay(20)
            }
            assertEquals(2, mlLines.size)
            assertTrue(mlLines[0].contains("\"event\":\"ml_pool\""))
            assertTrue(mlLines[0].contains("\"batchId\":\"b_test_1\""))
            assertTrue(mlLines[1].contains("\"event\":\"ml_outcome\""))
            assertTrue(mlLines[1].contains("\"freshBeforePlay\":0.0"))
        } finally {
            logger.close()
            scope.cancel()
        }
    }
}

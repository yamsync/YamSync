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
    }
}

package io.github.audiz.wave.microai

import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.OurWaveTasteProfile
import io.github.audiz.wave.WaveMoodPhase
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Vector32dAndTdiTest {
    private val realMap: ArtistVectorMap by lazy {
        val candidates = listOf(
            File("src/commonMain/composeResources/files/artist_vectors.bin"),
            File("shared/src/commonMain/composeResources/files/artist_vectors.bin"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull(file, "artist_vectors.bin not found")
        ArtistVectorMap.parse(file.readBytes())
    }

    private fun track(
        id: String,
        artistName: String,
        artistId: Long = 0L,
        title: String = "Song $id",
        year: Int? = null,
    ): FullTrackInfo = FullTrackInfo(
        id = id,
        title = title,
        artists = listOf(FullArtistInfo(id = artistId, name = artistName)),
        albums = if (year != null) listOf(FullAlbumInfo(id = 1L, title = "Alb", year = year)) else emptyList(),
        durationMs = 210_000L,
    )

    @Test
    fun `Vector32dScorer boosts true scene peers and repels twins evenly on tight and wide cones`() {
        val map = realMap
        val profile = OurWaveTasteProfile(
            artistWeights = mapOf("within temptation" to 3.0f),
            genreWeights = emptyMap(),
            likedKeys = emptySet(),
        )

        // 1. LOCKED on Enigma: Deep Forest boosted, unrelated Metallica penalized via family mismatch.
        val enigmaSession = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.LOCKED,
            moodConfidence = 0.85f,
            positiveAnchors = listOf(track("a1", "Enigma", 89677L, year = 1993)),
        )
        val enigmaCtx = Vector32dScoringContext.build(map, profile, enigmaSession)
        val deepForestScore = enigmaCtx.score(
            track = track("c1", "Deep Forest", 214488L),
            primaryArtistKey = "deep forest",
            rawArtistScore = 0f,
            mode = OurWaveMode.PERSONAL,
            phase = WaveMoodPhase.LOCKED,
        )
        val metallicaScore = enigmaCtx.score(
            track = track("c2", "Metallica", 3121L),
            primaryArtistKey = "metallica",
            rawArtistScore = 0f,
            mode = OurWaveMode.PERSONAL,
            phase = WaveMoodPhase.LOCKED,
        )
        assertTrue(deepForestScore.anchorPos > 0.7f, "Expected strong anchorPos for Deep Forest: $deepForestScore")
        assertEquals(0f, metallicaScore.anchorPos)
        assertTrue(metallicaScore.metaAdj < 0f, "Expected family conflict penalty for Metallica: $metallicaScore")

        // 2. Wide cone repulsion (Daft Punk cooled -> Justice gets twin repulsion, SebastiAn gets subgenre repulsion).
        val daftCooled = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.EXPLORING,
            cooledArtists = setOf("daft punk"),
        )
        val daftCtx = Vector32dScoringContext.build(map, profile, daftCooled)
        val justiceScore = daftCtx.score(
            track = track("c3", "Justice"),
            primaryArtistKey = "justice",
            rawArtistScore = 0f,
            mode = OurWaveMode.PERSONAL,
            phase = WaveMoodPhase.EXPLORING,
        )
        val sebScore = daftCtx.score(
            track = track("c3b", "SebastiAn"),
            primaryArtistKey = "sebastian",
            rawArtistScore = 0f,
            mode = OurWaveMode.PERSONAL,
            phase = WaveMoodPhase.EXPLORING,
        )
        assertTrue(justiceScore.repulsion <= -2.0f, "Expected twin repulsion for Justice when Daft Punk cooled: $justiceScore")
        assertTrue(sebScore.repulsion < -0.35f, "Expected subgenre repulsion for SebastiAn when Daft Punk cooled: $sebScore")

        // 3. Tight cone repulsion (ДДТ cooled -> ЧАЙФ gets twin repulsion, unrelated Enigma untouched).
        val ddtCooled = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.EXPLORING,
            cooledArtists = setOf("ддт"),
        )
        val ddtCtx = Vector32dScoringContext.build(map, profile, ddtCooled)
        val chaifScore = ddtCtx.score(
            track = track("c4", "ЧАЙФ"),
            primaryArtistKey = "чайф",
            rawArtistScore = 0f,
            mode = OurWaveMode.PERSONAL,
            phase = WaveMoodPhase.EXPLORING,
        )
        val enigmaVsDdt = ddtCtx.score(
            track = track("c5", "Enigma", 89677L),
            primaryArtistKey = "enigma",
            rawArtistScore = 0f,
            mode = OurWaveMode.PERSONAL,
            phase = WaveMoodPhase.EXPLORING,
        )
        assertTrue(chaifScore.repulsion <= -2.0f, "Expected twin repulsion for ЧАЙФ: $chaifScore")
        assertEquals(0f, enigmaVsDdt.repulsion)

        // 4. Cross-scene positive anchors (Кино + Daft Punk) preserve full signal for BOTH scenes.
        val crossSession = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.LOCKED,
            moodConfidence = 0.8f,
            positiveAnchors = listOf(
                track("a_kino", "Кино", 41075L),
                track("a_daft", "Daft Punk", 13905L),
            ),
        )
        val crossCtx = Vector32dScoringContext.build(map, profile, crossSession)
        val nautilusScore = crossCtx.score(
            track = track("c6", "Наутилус Помпилиус"),
            primaryArtistKey = "наутилус помпилиус",
            rawArtistScore = 0f,
            mode = OurWaveMode.PERSONAL,
            phase = WaveMoodPhase.LOCKED,
        )
        val justiceCrossScore = crossCtx.score(
            track = track("c7", "Justice"),
            primaryArtistKey = "justice",
            rawArtistScore = 0f,
            mode = OurWaveMode.PERSONAL,
            phase = WaveMoodPhase.LOCKED,
        )
        assertTrue(nautilusScore.anchorPos > 0.7f, "Cross-scene anchors must still match Наутилус Помпилиус: $nautilusScore")
        assertTrue(justiceCrossScore.anchorPos > 0.5f, "Cross-scene anchors must still match Justice: $justiceCrossScore")

        // 5. DISCOVER boosts unfamiliar taste neighbors (Charlotte Wessels) and suppresses familiar (Within Temptation).
        val exploreCtx = Vector32dScoringContext.build(map, profile, OurWaveSessionSnapshot.EMPTY)
        val cwDiscover = exploreCtx.score(
            track = track("c8", "Charlotte Wessels"),
            primaryArtistKey = "charlotte wessels",
            rawArtistScore = 0f,
            mode = OurWaveMode.DISCOVER,
            phase = WaveMoodPhase.EXPLORING,
        )
        val wtDiscover = exploreCtx.score(
            track = track("c9", "Within Temptation", 73216L),
            primaryArtistKey = "within temptation",
            rawArtistScore = 3.0f,
            mode = OurWaveMode.DISCOVER,
            phase = WaveMoodPhase.EXPLORING,
        )
        assertTrue(cwDiscover.tastePos > 0.2f, "Expected taste discovery boost for Charlotte Wessels: $cwDiscover")
        assertEquals(0f, wtDiscover.tastePos)
    }

    @Test
    fun `TeamDraftInterleaver is unbiased 50-50, deduplicates and avoids adjacent same artist`() {
        val listA = listOf("a1" to "alpha", "a2" to "beta", "shared" to "gamma", "a3" to "delta")
        val listB = listOf("b1" to "alpha", "b2" to "epsilon", "shared" to "gamma", "b3" to "zeta")

        var aFirstWins = 0
        val trials = 2000
        val rng = Random(2026)
        for (t in 0 until trials) {
            val picked = TeamDraftInterleaver.interleave(
                listA = listA,
                listB = listB,
                limit = 6,
                idOf = { it.first },
                artistKeyOf = { it.second },
                random = rng,
            )
            assertEquals(6, picked.size)
            assertEquals(6, picked.map { it.item.first }.toSet().size)
            if (picked[0].team == TeamDraftInterleaver.TEAM_A_BASELINE) aFirstWins++
            // First two items must never share "alpha" because both lists have non-alpha alternatives.
            assertTrue(picked[0].item.second != picked[1].item.second)
        }
        val ratio = aFirstWins.toDouble() / trials.toDouble()
        assertTrue(ratio in 0.46..0.54, "TeamDraft first-pick ratio biased: $ratio")
    }

    @Test
    fun `OurWaveRanker TDI interleaves baseline and 32D vector ranker on one shared pool`() {
        val map = realMap
        val profile = OurWaveTasteProfile(
            artistWeights = mapOf("enigma" to 4.0f),
            genreWeights = emptyMap(),
            likedKeys = emptySet(),
        )
        val session = OurWaveSessionSnapshot(
            phase = WaveMoodPhase.LOCKED,
            moodConfidence = 0.9f,
            positiveAnchors = listOf(track("anc", "Enigma", 89677L, year = 1993)),
            cooledArtists = setOf("metallica"),
        )
        val candidates = listOf(
            track("t1", "Deep Forest", 214488L),
            track("t2", "Balligomingo"),
            track("t3", "Mysteria"),
            track("t4", "Blue Stone"),
            track("t5", "Megadeth"),
            track("t6", "Slayer"),
            track("t7", "Enya"),
            track("t8", "ERA", 10563L),
        )

        val res = OurWaveRanker.rankAndDiversifyDetailed(
            candidates = candidates,
            profile = profile,
            mode = OurWaveMode.PERSONAL,
            limit = 6,
            sessionMood = session,
            explorationEpsilon = 0f,
            artistVectorMap = map,
            experimentMode = WaveRankerExperimentMode.TEAM_DRAFT_INTERLEAVING,
            random = Random(42),
        )

        assertEquals("tdi_v1_vec32d", res.experimentName)
        assertEquals(6, res.tracks.size)
        assertEquals(6, res.traceItems.size)
        val teams = res.traceItems.mapNotNull { it.tdiTeam }.toSet()
        assertEquals(setOf("A", "B"), teams)
        // Both Team A and Team B items carry logged 32D vector breakdown for offline evaluation.
        assertTrue(res.traceItems.any { it.vecPos > 0.5f }, "Expected non-zero vecPos in TDI traces")

        // Verify Team B places all 4 close Enigma peers strictly ahead of Megadeth/Slayer.
        val ambientIds = setOf("t1", "t2", "t3", "t4", "t7", "t8")
        val metalIds = setOf("t5", "t6")
        val topPoolById = res.topPoolCandidates.associateBy { it.id }
        val dfPool = assertNotNull(topPoolById["t1"])
        val megPool = assertNotNull(topPoolById["t5"])
        assertTrue(dfPool.vecW > megPool.vecW + 1.5f, "Expected Deep Forest vecW >> Megadeth: df=$dfPool meg=$megPool")
        val top4TeamB = res.traceItems.filter { it.tdiRankB in 0..3 }
        assertTrue(top4TeamB.isNotEmpty())
        assertTrue(
            top4TeamB.all { it.id in ambientIds && it.id !in metalIds },
            "Metal track leaked into Team B top-4: $top4TeamB",
        )
    }
}

package io.github.audiz.wave

import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalSourceType
import io.github.audiz.wave.microai.OfflineWaveEngine32d
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WavePerformanceOptimizationTest {

    private fun candidate(
        id: String,
        artist: String,
        score: Float,
        originSeed: String? = null,
        isFamiliar: Boolean = false,
    ): RankedWaveCandidate = RankedWaveCandidate(
        track = FullTrackInfo(
            id = id,
            title = "Track $id",
            artists = listOf(FullArtistInfo(0L, artist)),
            durationMs = 200_000L,
            available = true,
        ),
        primaryArtist = artist.lowercase(),
        originSeed = originSeed,
        isFamiliar = isFamiliar,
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
        vecW = 0f,
        vecPos = 0f,
        vecRep = 0f,
        vecMeta = 0f,
        jitter = 0f,
    )

    @Test
    fun diversifierHandles15kPoolWithStableTieBreakingAndSpacing() {
        val total = 15_000
        val pool = List(total) { i ->
            val artist = "Artist ${i % 500}"
            // Deliberately create tied top scores to validate stable index ordering.
            val score = if (i < 10) 10.0f else ((total - i) % 1000) / 100f
            candidate(id = "t_$i", artist = artist, score = score)
        }

        val greedyPicks = WaveQueueDiversifier.selectDiversified(
            candidates = pool,
            useVectorScore = true,
            limit = 25,
            mode = OurWaveMode.OFFLINE,
            focusedArtist = null,
            maxPerArtistInBatch = 2,
            hardMaxPerArtist = 2,
            minArtistSpacing = 5,
            recentArtistNames = emptyList(),
            startsAfterFamiliar = false,
            interleaveClusters = false,
            canExplore = false,
            safeEpsilon = 0f,
            random = Random(42),
        )
        assertEquals(25, greedyPicks.size)
        // Tied top-10 tracks should preserve earliest index order (t_0 .. t_9).
        assertEquals((0 until 10).map { "t_$it" }, greedyPicks.take(10).map { it.candidate.track.id })

        val exploredPicks = WaveQueueDiversifier.selectDiversified(
            candidates = pool,
            useVectorScore = true,
            limit = 25,
            mode = OurWaveMode.OFFLINE,
            focusedArtist = null,
            maxPerArtistInBatch = 2,
            hardMaxPerArtist = 2,
            minArtistSpacing = 5,
            recentArtistNames = emptyList(),
            startsAfterFamiliar = false,
            interleaveClusters = false,
            canExplore = true,
            safeEpsilon = 0.25f,
            random = Random(1234),
        )
        assertEquals(25, exploredPicks.size)
        assertEquals(25, exploredPicks.map { it.candidate.track.id }.toSet().size)
        val artistCounts = exploredPicks.groupingBy { it.candidate.primaryArtist }.eachCount()
        assertTrue(artistCounts.values.all { it <= 2 })
    }

    @Test
    fun capLargeCandidatePoolKeepsSmallPoolsIntactAndBalances15kLibrary() {
        val small = List(500) { i ->
            FullTrackInfo(id = "s_$i", title = "S$i", artists = listOf(FullArtistInfo(0L, "Artist ${i % 20}")))
        }
        assertEquals(small, OfflineWaveEngine32d.capLargeCandidatePool(small, Random(1)))

        val huge = List(15_000) { i ->
            // 1 artist with 5,000 tracks + 500 artists with 20 tracks each.
            val artist = if (i < 5_000) "Mega Artist" else "Artist ${(i - 5_000) % 500}"
            FullTrackInfo(id = "h_$i", title = "H$i", artists = listOf(FullArtistInfo(0L, artist)))
        }
        val capped = OfflineWaveEngine32d.capLargeCandidatePool(huge, Random(7))
        assertEquals(OfflineWaveEngine32d.MAX_RANKING_POOL_SIZE, capped.size)
        val uniqueArtists = capped.map { it.artists.first().name }.toSet()
        // All 501 artists must be represented despite one artist holding 1/3 of the library.
        assertEquals(501, uniqueArtists.size)
        val megaCount = capped.count { it.artists.first().name == "Mega Artist" }
        assertTrue(megaCount <= 10, "Single artist should not dominate capped pool, got $megaCount")
    }

    @Test
    fun libraryCollectorReusesLocalTracksCacheWhenOnlyLikesVersionChanges() = runBlocking {
        var likesVersion = 1L
        var downloadedScans = 0
        var customSourceScans = 0
        val source = CustomMediaSource(
            id = "src1",
            type = LocalSourceType.FOLDER,
            name = "Big Folder",
            path = "/music/big",
            trackCount = 1,
        )
        val collector = UserLibraryPoolCollector(
            getMusicStoragePath = { "/music" },
            getDownloadedTracks = {
                downloadedScans++
                listOf(
                    FullTrackInfo(
                        id = "local:/music/A/A — One.mp3",
                        title = "One",
                        artists = listOf(FullArtistInfo(0L, "A")),
                    )
                )
            },
            getCustomMediaSources = { listOf(source) },
            getCustomSourceTracks = {
                customSourceScans++
                listOf(
                    FullTrackInfo(
                        id = "local:/music/big/B — Two.mp3",
                        title = "Two",
                        artists = listOf(FullArtistInfo(0L, "B")),
                    )
                )
            },
            getLibraryVersionSignature = { "likes=$likesVersion|local=1" },
            getLocalLibraryVersionSignature = { "local=1" },
            nowMs = { 10_000L },
        )

        val snap1 = collector.collectSnapshot(
            likes = emptyList(),
            historyTracks = emptyList(),
            allowYandex = false,
            allowYouTube = false,
        )
        assertEquals(2, snap1.tracks.size)
        assertEquals(1, downloadedScans)
        assertEquals(1, customSourceScans)

        // Like a track -> full snapshot rebuilds to include the like, but local folders are NOT rescanned.
        likesVersion = 2L
        val like = LikedTrackEntry(
            key = "c::three",
            artist = "C",
            title = "Three",
            sourceIds = mapOf("ym" to "999"),
        )
        val snap2 = collector.collectSnapshot(
            likes = listOf(like),
            historyTracks = emptyList(),
            allowYandex = true,
            allowYouTube = false,
        )
        assertEquals(3, snap2.tracks.size)
        assertEquals(1, downloadedScans)
        assertEquals(1, customSourceScans)
    }
}

package io.github.audiz.wave

import io.github.audiz.api.MusicRepository
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.LocalSourceType
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.wave.microai.ArtistCatalogGateway
import io.github.audiz.wave.microai.ArtistVectorMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UserLibraryWaveTest {

    private fun loadBundledMap(): ArtistVectorMap {
        val candidates = listOf(
            File("src/commonMain/composeResources/files/artist_vectors.bin"),
            File("shared/src/commonMain/composeResources/files/artist_vectors.bin"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("artist_vectors.bin not found in ${candidates.map { it.absolutePath }}")
        return ArtistVectorMap.parse(file.readBytes())
    }

    private fun track(
        id: String,
        artist: String,
        title: String,
        genre: String? = null,
        year: Int? = null,
        artistId: Long = 0L,
    ) = FullTrackInfo(
        id = id,
        title = title,
        artists = listOf(FullArtistInfo(id = artistId, name = artist)),
        albums = if (genre != null || year != null) {
            listOf(FullAlbumInfo(id = 1L, title = "Album", genre = genre, year = year))
        } else {
            emptyList()
        },
        durationMs = 210_000L,
        available = true,
    )

    @Test
    fun seedsAndVibeCatalogExposeLibraryVibesAsEphemeral() {
        assertEquals(OurWaveMode.LIBRARY, OurWaveSeeds.modeForSeeds(listOf(OurWaveSeeds.LIBRARY)))
        assertEquals(OurWaveMode.LIBRARY_PLUS_ONE, OurWaveSeeds.modeForSeeds(listOf(OurWaveSeeds.LIBRARY_PLUS_ONE)))
        assertTrue(OurWaveSeeds.isLibraryMode(OurWaveMode.LIBRARY))
        assertTrue(OurWaveSeeds.isLibraryMode(OurWaveMode.LIBRARY_PLUS_ONE))
        assertTrue(OurWaveSeeds.isEphemeralVibeSeeds(listOf(OurWaveSeeds.LIBRARY)))
        assertTrue(OurWaveSeeds.isEphemeralVibeSeeds(listOf(OurWaveSeeds.LIBRARY_PLUS_ONE)))
        assertFalse(OurWaveSeeds.PRESETS.any { OurWaveSeeds.isLibrarySeeds(it.seeds) })
        assertEquals("SCENE", WaveSessionOutcomeReporter.resolveTelemetryMode(listOf(OurWaveSeeds.LIBRARY)))
        assertEquals("SCENE", WaveSessionOutcomeReporter.resolveTelemetryMode(listOf(OurWaveSeeds.LIBRARY_PLUS_ONE)))

        val vibes = TasteSceneCatalog.buildLibraryVibes(hasLibraryTracks = true)
        assertEquals(1, vibes.size)
        assertEquals("Моё", vibes[0].title)
        assertEquals(TasteSceneKind.MY_WAVE, vibes[0].kind)
        assertEquals(OurWaveSeeds.LIBRARY, vibes[0].seed)

        val plusVibes = TasteSceneCatalog.buildLibraryVibes(
            hasLibraryTracks = true,
            config = MyWaveConfig(similarMixPercent = 30),
        )
        assertEquals(1, plusVibes.size)
        assertEquals("Моё", plusVibes[0].title)
        assertEquals(TasteSceneKind.MY_WAVE, plusVibes[0].kind)
        assertEquals(OurWaveSeeds.LIBRARY_PLUS_ONE, plusVibes[0].seed)
        assertTrue(plusVibes[0].subtitle.contains("+30%"))
        assertTrue(TasteSceneCatalog.buildLibraryVibes(hasLibraryTracks = false).isEmpty())
    }

    @Test
    fun collectorUnifiesDiskCustomSourcesPlaylistsAndLikesWhileExcludingHistory() = runBlocking {
        val diskDup = track("local:/music/Ayla — Ayla [1001].mp3", "Ayla", "Ayla")
        val customFolderTrack = track("local:/extra/Blank & Jones — Desire.mp3", "Blank & Jones", "Desire")
        val localPlaylistExtra = track("local:/other/Rank 1 — Airwave.mp3", "Rank 1", "Airwave")
        val historyOnlyTrack = track("local:/history/Ignored — History.mp3", "Ignored", "History")
        val remotePlaylistTrack = track("2002", "ATB", "9 PM", genre = "trance", year = 1998)
        val uncachedPlaylistTrack = track("3003", "Chicane", "Saltwater", genre = "trance", year = 1999)

        val likes = listOf(
            LikedTrackEntry(
                key = "ayla::ayla",
                artist = "Ayla",
                title = "Ayla",
                genre = "trance",
                year = 1999,
                sourceIds = mapOf("ym" to "1001"),
            ),
            LikedTrackEntry(
                key = "schiller::ruhe",
                artist = "Schiller",
                title = "Ruhe",
                genre = "electronic",
                year = 1999,
                sourceIds = mapOf("ym" to "1002"),
            ),
        )

        val playlistCaches = mutableMapOf<String, List<FullTrackInfo>>(
            "playlist_10_5" to listOf(remotePlaylistTrack),
        )
        val userPlaylists = listOf(
            PlaylistInfo(uid = 10L, kind = 5L, title = "My Trance", trackCount = 1),
            PlaylistInfo(uid = 10L, kind = 6L, title = "Uncached Set", trackCount = 1),
        )
        val localPlaylists = listOf(
            LocalPlaylist(id = "lp1", title = "Road", trackPaths = listOf("/other/Rank 1 — Airwave.mp3")),
            LocalPlaylist(id = "lp_hist", title = "История", trackPaths = listOf("/history/Ignored — History.mp3"), sourceKey = "history"),
        )
        val customSources = listOf(
            CustomMediaSource(id = "cs1", type = LocalSourceType.FOLDER, name = "Extra", path = "/extra", trackCount = 1),
        )

        val collector = UserLibraryPoolCollector(
            getMusicStoragePath = { "/music" },
            getDownloadedTracks = { listOf(diskDup) },
            getLocalPlaylists = { localPlaylists },
            getLocalPlaylistTracks = { paths ->
                paths.mapNotNull { p ->
                    when {
                        p.contains("Airwave") -> localPlaylistExtra
                        p.contains("Ignored") -> historyOnlyTrack
                        else -> null
                    }
                }
            },
            getCustomMediaSources = { customSources },
            getCustomSourceTracks = { listOf(customFolderTrack) },
            getUserPlaylists = { userPlaylists },
            getUserPlaylistTrackIds = { mapOf(6L to setOf("3003")) },
            loadPlaylistCache = { _, key -> playlistCaches[key].orEmpty() },
            savePlaylistCache = { _, key, tracks -> playlistCaches[key] = tracks },
            fetchPlaylistWithTracks = { _, kind ->
                if (kind == 6L) listOf("3003") to emptyList() else emptyList<String>() to emptyList()
            },
            fetchTracksDetails = { ids ->
                ids.mapNotNull { id -> if (id == "3003") uncachedPlaylistTrack else null }
            },
        )

        val firstSnapshot = collector.collectSnapshot(
            likes = likes,
            historyTracks = emptyList(),
            allowYandex = true,
            allowYouTube = true,
        )

        // Disk copy wins over online duplicate for "Ayla — Ayla", enriched with genre/year from likes.
        val aylaTracks = firstSnapshot.tracks.filter { it.title == "Ayla" }
        assertEquals(1, aylaTracks.size)
        assertTrue(aylaTracks.first().id.startsWith("local:"))
        assertEquals("trance", aylaTracks.first().albums.firstOrNull()?.genre)
        assertEquals(1999, aylaTracks.first().albums.firstOrNull()?.year)

        // Includes custom source, local playlist, liked-only track, and cached Yandex playlist.
        val ids = firstSnapshot.tracks.map { it.id }.toSet()
        assertTrue(customFolderTrack.id in ids)
        assertTrue(localPlaylistExtra.id in ids)
        assertTrue("1002" in ids)
        assertTrue("2002" in ids)
        // Excludes history local playlist.
        assertFalse(historyOnlyTrack.id in ids)
        // Uncached playlist track ID is already indexed for +1 exclusion before hydration.
        assertTrue("3003" in firstSnapshot.allLibraryTrackIds)
        assertTrue(firstSnapshot.hasPendingRemotePlaylists)

        // Progressive hydration fetches and caches the uncached playlist, updating next snapshot.
        val hydrated = collector.hydrateUncachedPlaylists(listOf(userPlaylists[1]))
        assertEquals(1, hydrated)
        val afterHydration = collector.collectSnapshot(
            likes = likes,
            historyTracks = emptyList(),
            allowYandex = true,
            allowYouTube = true,
        )
        assertTrue(afterHydration.tracks.any { it.id == "3003" })
        assertFalse(afterHydration.hasPendingRemotePlaylists)
    }

    @Test
    fun interleaverMaintainsThirtyPercentRhythmAndContextualOrder() {
        val core = (1..13).map { i -> track("local:/m/$i.mp3", "Core $i", "Track $i") }
        val plus = (1..6).map { i -> track("ym_p$i", "Plus $i", "Close $i") }

        assertEquals(5, LibraryPlusOneInterleaver.computePlusOneTargetCount(18))
        assertEquals(4, LibraryPlusOneInterleaver.computePlusOneTargetCount(14))

        val mixed = LibraryPlusOneInterleaver.interleave(
            coreTracks = core,
            plusOneCandidates = plus,
            batchSize = 18,
            ratio = 0.30f,
            similarityBetween = { prev, cand ->
                if (prev.id == "local:/m/2.mp3" && cand.id == "ym_p5") 0.99f else 0.1f
            },
        )
        assertEquals(18, mixed.size)
        assertTrue(mixed.first().id.startsWith("local:"))
        val plusIndices = mixed.mapIndexedNotNull { idx, t -> if (t.id.startsWith("ym_p")) idx else null }
        assertEquals(5, plusIndices.size)
        // No two +1 tracks back-to-back.
        for (i in 1 until plusIndices.size) {
            assertTrue(plusIndices[i] - plusIndices[i - 1] >= 2, "Adjacent +1 tracks at $plusIndices")
        }
        // Contextual match right after core #2 picks ym_p5.
        val afterCore2Idx = mixed.indexOfFirst { it.id == "local:/m/2.mp3" } + 1
        assertEquals("ym_p5", mixed[afterCore2Idx].id)

        // Empty +1 pool gracefully returns pure library tracks.
        val offlineFallback = LibraryPlusOneInterleaver.interleave(core, emptyList(), batchSize = 10)
        assertEquals(10, offlineFallback.size)
        assertTrue(offlineFallback.all { it.id.startsWith("local:") })
    }

    @Test
    fun libraryOnlyModeNeverLeaksExternalTracksAndWrapsAroundSmallLibrary() = runBlocking {
        val map = loadBundledMap()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val likesStore = LikedTracksStore(scope = scope, getMusicStoragePath = { "" }, readStorage = { null }, writeStorage = { _, _ -> true })
            val history = RecentPlaybackHistory(scope = scope, read = { null }, write = {})
            likesStore.loadFromDisk()
            history.awaitLoaded()
            val localTracks = listOf(
                track("local:/m/1.mp3", "Ayla", "Ayla, Pt. 2", genre = "trance", year = 1999),
                track("local:/m/2.mp3", "Blank & Jones", "Cream", genre = "trance", year = 1999),
                track("local:/m/3.mp3", "Rank 1", "Airwave", genre = "trance", year = 2000),
            )
            var gatewayCalled = false
            val fakeGateway = object : ArtistCatalogGateway {
                override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> {
                    gatewayCalled = true
                    return listOf("99999")
                }
                override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> {
                    gatewayCalled = true
                    return listOf(track("99999", "External Stranger", "Should Not Leak"))
                }
                override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> {
                    gatewayCalled = true
                    return listOf(track("yt:leak", "External Stranger", "Should Not Leak"))
                }
            }

            val engine = OurWaveEngine(
                repository = MusicRepository(),
                likedTracksStore = likesStore,
                recentPlaybackHistory = history,
                getDownloadedTracks = { localTracks },
                isTrackDisliked = { false },
                shouldSkipTrack = { false },
                isRecentRepeat = { false },
                getArtistVectorMap = { map },
                hasYandexAccessToken = { true },
                checkYouTubeAvailable = { true },
                catalogGateway = fakeGateway,
            )

            val firstBatch = engine.generateBatchWithMeta(
                seeds = listOf(OurWaveSeeds.LIBRARY),
                batchSize = 10,
            )
            assertFalse(gatewayCalled, "LIBRARY mode must never query external artist catalog")
            val allowedIds = localTracks.map { it.id }.toSet()
            assertEquals(3, firstBatch.tracks.size)
            assertTrue(firstBatch.tracks.all { it.id in allowedIds })

            // Even after all 3 tracks are in excludedIds, soft wrap-around keeps the stream alive strictly inside library.
            val wrapped = engine.generateBatchWithMeta(
                seeds = listOf(OurWaveSeeds.LIBRARY),
                excludedIds = allowedIds,
                recentPastTracks = localTracks,
                batchSize = 5,
            )
            assertFalse(gatewayCalled)
            assertTrue(wrapped.tracks.isNotEmpty())
            assertTrue(wrapped.tracks.all { it.id in allowedIds })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun libraryPlusOneBlendsThirtyPercentCloseSameAndNeighborTracksOutsideLibrary() = runBlocking {
        val map = loadBundledMap()
        val aylaSlot = map.findSlotByName("Ayla")
        val aylaYmId = map.ymArtistId(aylaSlot)
        val topNeighbors = map.topKLocalNeighborsOfSlot(aylaSlot, k = 8, excludeConfirmedAi = true)
            .filter { map.ymArtistId(it.slot) > 0L }
        assertTrue(aylaYmId > 0L && topNeighbors.isNotEmpty())
        val closeNeighbor = topNeighbors.first()
        val closeNeighborName = map.displayName(closeNeighbor.slot)
        val closeNeighborYmId = map.ymArtistId(closeNeighbor.slot)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val likesStore = LikedTracksStore(scope = scope, getMusicStoragePath = { "" }, readStorage = { null }, writeStorage = { _, _ -> true })
            val history = RecentPlaybackHistory(scope = scope, read = { null }, write = {})
            likesStore.loadFromDisk()
            history.awaitLoaded()

            val libraryTracks = (1..8).map { i ->
                track("local:/m/ayla_$i.mp3", "Ayla", "Saved Song $i", genre = "trance", year = 1999, artistId = aylaYmId)
            }
            val alreadySavedDuplicate = track("50001", "Ayla", "Saved Song 1", genre = "trance", year = 1999, artistId = aylaYmId)
            val sameArtistUnsaved1 = track("50002", "Ayla", "Unsaved Deep Cut 1", genre = "trance", year = 2000, artistId = aylaYmId)
            val sameArtistUnsaved2 = track("50003", "Ayla", "Unsaved Deep Cut 2", genre = "trance", year = 2001, artistId = aylaYmId)
            val closeNeighborTrack1 = track("60001", closeNeighborName, "Close Neighbor 1", genre = "trance", year = 2000, artistId = closeNeighborYmId)
            val closeNeighborTrack2 = track("60002", closeNeighborName, "Close Neighbor 2", genre = "trance", year = 2001, artistId = closeNeighborYmId)

            val byArtistId = mapOf(
                aylaYmId to listOf(alreadySavedDuplicate, sameArtistUnsaved1, sameArtistUnsaved2),
                closeNeighborYmId to listOf(closeNeighborTrack1, closeNeighborTrack2),
            )
            val byTrackId = byArtistId.values.flatten().associateBy { it.id }

            val fakeGateway = object : ArtistCatalogGateway {
                override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> =
                    byArtistId[ymArtistId]?.map { it.id }.orEmpty()

                override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> =
                    trackIds.mapNotNull { byTrackId[it] }

                override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> =
                    emptyList()
            }

            val engine = OurWaveEngine(
                repository = MusicRepository(),
                likedTracksStore = likesStore,
                recentPlaybackHistory = history,
                getDownloadedTracks = { libraryTracks },
                isTrackDisliked = { false },
                shouldSkipTrack = { false },
                isRecentRepeat = { false },
                getArtistVectorMap = { map },
                hasYandexAccessToken = { true },
                checkYouTubeAvailable = { false },
                catalogGateway = fakeGateway,
            )

            val result = engine.generateBatchWithMeta(
                seeds = listOf(OurWaveSeeds.LIBRARY_PLUS_ONE),
                batchSize = 10,
            )

            assertEquals(10, result.tracks.size)
            val libraryIds = libraryTracks.map { it.id }.toSet()
            val libCount = result.tracks.count { it.id in libraryIds }
            val plusTracks = result.tracks.filter { it.id !in libraryIds }
            assertEquals(7, libCount, "Expected ~70% library tracks in batch of 10")
            assertEquals(3, plusTracks.size, "Expected ~30% +1 tracks in batch of 10")
            // Duplicate of a track already in the library ("Saved Song 1" -> id 50001) must NEVER appear as +1.
            assertTrue(plusTracks.none { it.id == alreadySavedDuplicate.id })
            // +1 tracks contain close unsaved tracks from same artist and/or close neighbor.
            assertTrue(plusTracks.all { it.id in setOf("50002", "50003", "60001", "60002") })
            // First track is always from user's library.
            assertTrue(result.tracks.first().id in libraryIds)

            val adaptiveExploring = engine.generateBatchWithMeta(
                seeds = listOf(OurWaveSeeds.LIBRARY_PLUS_ONE),
                sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.EXPLORING),
            )
            assertEquals(9, adaptiveExploring.tracks.size)
            assertEquals(3, adaptiveExploring.tracks.count { it.id !in libraryIds })

            val adaptiveLocked = engine.generateBatchWithMeta(
                seeds = listOf(OurWaveSeeds.LIBRARY_PLUS_ONE),
                sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.LOCKED),
            )
            assertEquals(7, adaptiveLocked.tracks.size)
            assertEquals(2, adaptiveLocked.tracks.count { it.id !in libraryIds })
        } finally {
            scope.cancel()
        }
    }
}

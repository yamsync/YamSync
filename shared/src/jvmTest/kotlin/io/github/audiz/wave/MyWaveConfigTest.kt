package io.github.audiz.wave

import io.github.audiz.api.MusicRepository
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedArtistEntry
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.LocalSourceType
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.player.TrackPlayStatEntry
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.microai.ArtistCatalogGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MyWaveConfigTest {

    private fun track(
        id: String,
        artist: String,
        title: String,
        artistId: Long = 0L,
        genre: String? = null,
    ): FullTrackInfo = FullTrackInfo(
        id = id,
        title = title,
        artists = listOf(FullArtistInfo(id = artistId, name = artist)),
        albums = listOfNotNull(genre?.let { FullAlbumInfo(id = 1L, title = "Album", genre = it) }),
        durationMs = 200_000L,
        available = true,
    )

    @Test
    fun sanitizedRestoresDefaultsWhenEmptyAndSnapsMixPercents() {
        val allOff = MyWaveConfig(
            includeLikedTracks = false,
            includeLikedArtists = false,
            includePlaylists = false,
            includeDisk = false,
            similarMixPercent = 27,
            artistFilterMode = MyWaveArtistFilterMode.INCLUDE_ONLY,
            selectedArtistKeys = emptySet(),
        ).sanitized()

        assertTrue(allOff.includeLikedTracks)
        assertTrue(allOff.includePlaylists)
        assertTrue(allOff.includeDisk)
        assertEquals(30, allOff.similarMixPercent)
        assertEquals(MyWaveArtistFilterMode.ALL, allOff.artistFilterMode)
        assertTrue(allOff.compactSubtitle().contains("+30%"))

        val customSubtitle = MyWaveConfig(
            includeLikedTracks = false,
            includeLikedArtists = true,
            likedArtistsMode = MyWaveLikedArtistsMode.LIKED_ONLY,
            includePlaylists = false,
            includeDisk = true,
            selectedDiskSourceIds = setOf("folder_1"),
            similarMixPercent = 15,
            mixSource = MyWaveMixSource.SAME_ARTISTS,
            rotationMode = MyWaveRotationMode.FORGOTTEN,
            artistFilterMode = MyWaveArtistFilterMode.EXCLUDE,
            selectedArtistKeys = setOf("Enigma"),
        ).compactSubtitle()

        assertTrue(customSubtitle.contains("Артисты (лайки)"))
        assertTrue(customSubtitle.contains("Папки (1)"))
        assertTrue(customSubtitle.contains("без 1 арт."))
        assertTrue(customSubtitle.contains("забытое"))
        assertTrue(customSubtitle.contains("+15% тех же арт."))
    }

    @Test
    fun collectorTracksProvenanceAndSeparatesYandexLikesKindFromPlaylists() = runBlocking {
        val downloadedAndLiked = track("local:/music/Enigma — Return [1001].mp3", "Enigma", "Return", genre = "newage")
        val folderTrack = track("local:/folders/rock/Muse — Hysteria.mp3", "Muse", "Hysteria", genre = "rock")
        val localPlTrack = track("local:/extra/ATB — Ecstasy.mp3", "ATB", "Ecstasy", genre = "trance")
        val remotePlTrack = track("2002", "Schiller", "Ruhe", genre = "ambient")
        val ymLikesDuplicate = track("1001", "Enigma", "Return", genre = "newage")

        val likes = listOf(
            LikedTrackEntry(
                key = "enigma::return",
                artist = "Enigma",
                title = "Return",
                genre = "newage",
                sourceIds = mapOf("ym" to "1001"),
            ),
        )
        val likesPlaylist = PlaylistInfo(uid = 1L, kind = 3L, title = "Мне нравится", trackCount = 1)
        val eveningPlaylist = PlaylistInfo(uid = 1L, kind = 1005L, title = "Вечер", trackCount = 1)
        val likesCacheKey = UserLibraryPoolCollector.userPlaylistCacheKey(likesPlaylist)
        val eveningCacheKey = UserLibraryPoolCollector.userPlaylistCacheKey(eveningPlaylist)
        val collector = UserLibraryPoolCollector(
            getMusicStoragePath = { "/music" },
            getDownloadedTracks = { listOf(downloadedAndLiked) },
            getLocalPlaylists = {
                listOf(
                    LocalPlaylist(id = "lp_chill", title = "Chill", trackPaths = listOf("/extra/ATB — Ecstasy.mp3")),
                )
            },
            getLocalPlaylistTracks = { paths ->
                paths.mapNotNull { if (it.contains("Ecstasy")) localPlTrack else null }
            },
            getCustomMediaSources = {
                listOf(
                    CustomMediaSource(
                        id = "src_rock",
                        type = LocalSourceType.FOLDER,
                        name = "Rock Folder",
                        path = "/folders/rock",
                        trackCount = 1,
                    ),
                )
            },
            getCustomSourceTracks = { src -> if (src.id == "src_rock") listOf(folderTrack) else emptyList() },
            getUserPlaylists = { listOf(likesPlaylist, eveningPlaylist) },
            loadPlaylistCache = { _, key ->
                when (key) {
                    likesCacheKey -> listOf(ymLikesDuplicate)
                    eveningCacheKey -> listOf(remotePlTrack)
                    else -> emptyList()
                }
            },
        )

        val snapshot = collector.collectSnapshot(
            likes = likes,
            historyTracks = emptyList(),
            allowYandex = true,
            allowYouTube = false,
        )

        val enigmaProv = snapshot.provenanceByTrackId[normalizeCanonicalTrackId(downloadedAndLiked.id)]
        assertTrue(enigmaProv != null)
        assertTrue(enigmaProv.inDownloaded)
        assertTrue(enigmaProv.inLikedTracks)
        assertTrue(enigmaProv.playlistKeys.isEmpty(), "Yandex Likes (kind=3) must stay inLikedTracks, not playlistKeys")

        val museProv = snapshot.provenanceByTrackId[normalizeCanonicalTrackId(folderTrack.id)]
        assertTrue(museProv != null && "src_rock" in museProv.customSourceIds && !museProv.inDownloaded)

        val atbProv = snapshot.provenanceByTrackId[normalizeCanonicalTrackId(localPlTrack.id)]
        assertTrue(atbProv != null && UserLibraryPoolCollector.localPlaylistSourceKey("lp_chill") in atbProv.playlistKeys)

        val schillerProv = snapshot.provenanceByTrackId[normalizeCanonicalTrackId(remotePlTrack.id)]
        assertTrue(schillerProv != null && UserLibraryPoolCollector.remotePlaylistSourceKey(eveningCacheKey) in schillerProv.playlistKeys)

        val onlyRockFolder = MyWaveFilterEngine.filterLibraryTracks(
            snapshot = snapshot,
            config = MyWaveConfig(
                includeLikedTracks = false,
                includeLikedArtists = false,
                includePlaylists = false,
                includeDisk = true,
                selectedDiskSourceIds = setOf("src_rock"),
            ),
            likedArtists = emptyList(),
            vectorMap = null,
        )
        assertEquals(listOf(folderTrack.id), onlyRockFolder.map { it.id })

        val onlyEveningPl = MyWaveFilterEngine.filterLibraryTracks(
            snapshot = snapshot,
            config = MyWaveConfig(
                includeLikedTracks = false,
                includeLikedArtists = false,
                includePlaylists = true,
                selectedPlaylistKeys = setOf(UserLibraryPoolCollector.remotePlaylistSourceKey(eveningCacheKey)),
                includeDisk = false,
            ),
            likedArtists = emptyList(),
            vectorMap = null,
        )
        assertEquals(listOf(remotePlTrack.id), onlyEveningPl.map { it.id })
    }

    @Test
    fun likedArtistsModeDistinguishesAllTracksVsLikedOnlyAndAppliesFilters() {
        val likedEnigma = track("101", "Enigma", "Sadeness", artistId = 700L, genre = "newage")
        val diskEnigmaUnliked = track("local:/music/Enigma — TNT.mp3", "Enigma", "TNT", artistId = 700L, genre = "newage")
        val likedMuse = track("102", "Muse", "Starlight", artistId = 800L, genre = "rock")

        val snapshot = UserLibrarySnapshot(
            tracks = listOf(likedEnigma, diskEnigmaUnliked, likedMuse),
            allLibraryTrackIds = setOf("101", normalizeCanonicalTrackId(diskEnigmaUnliked.id), "102"),
            allLibraryTasteKeys = emptySet(),
            libraryArtistKeys = setOf("enigma", "muse"),
            playlistCoOccurrenceEdges = emptyMap(),
            provenanceByTrackId = mapOf(
                "101" to LibraryTrackProvenance(inLikedTracks = true),
                normalizeCanonicalTrackId(diskEnigmaUnliked.id) to LibraryTrackProvenance(inDownloaded = true),
                "102" to LibraryTrackProvenance(inLikedTracks = true),
            ),
        )
        val likedArtists = listOf(LikedArtistEntry(id = 700L, name = "Enigma", genres = listOf("newage")))

        val likedOnly = MyWaveFilterEngine.filterLibraryTracks(
            snapshot = snapshot,
            config = MyWaveConfig(
                includeLikedTracks = false,
                includeLikedArtists = true,
                likedArtistsMode = MyWaveLikedArtistsMode.LIKED_ONLY,
                includePlaylists = false,
                includeDisk = false,
            ),
            likedArtists = likedArtists,
            vectorMap = null,
        )
        assertEquals(listOf("101"), likedOnly.map { it.id })

        val allTracksOfLikedArtist = MyWaveFilterEngine.filterLibraryTracks(
            snapshot = snapshot,
            config = MyWaveConfig(
                includeLikedTracks = false,
                includeLikedArtists = true,
                likedArtistsMode = MyWaveLikedArtistsMode.ALL_TRACKS,
                includePlaylists = false,
                includeDisk = false,
            ),
            likedArtists = likedArtists,
            vectorMap = null,
        )
        assertEquals(setOf("101", diskEnigmaUnliked.id), allTracksOfLikedArtist.map { it.id }.toSet())

        val excludeEnigma = MyWaveFilterEngine.filterLibraryTracks(
            snapshot = snapshot,
            config = MyWaveConfig(
                includeLikedTracks = true,
                includePlaylists = false,
                includeDisk = true,
                artistFilterMode = MyWaveArtistFilterMode.EXCLUDE,
                selectedArtistKeys = setOf(normalizeTrackTastePart("Enigma")),
            ),
            likedArtists = likedArtists,
            vectorMap = null,
        )
        assertEquals(listOf("102"), excludeEnigma.map { it.id })

        val rockOnly = MyWaveFilterEngine.filterLibraryTracks(
            snapshot = snapshot,
            config = MyWaveConfig(
                includeLikedTracks = true,
                includePlaylists = false,
                includeDisk = true,
                selectedGenreFamilies = setOf(4),
            ),
            likedArtists = likedArtists,
            vectorMap = null,
        )
        assertEquals(listOf("102"), rockOnly.map { it.id })
    }

    @Test
    fun rotationOffsetsBoostForgottenAndFavoritesAsExpected() {
        val now = 1_800_000_000_000L
        val neverPlayed = track("1", "Artist A", "Never Played")
        val oldTrack = track("2", "Artist B", "Old Favorite")
        val recentHit = track("3", "Artist C", "Recent Hit")

        val stats = TrackPlayStatsView(
            byKey = mapOf(
                OurWaveRanker.trackTasteKeys(oldTrack).first() to TrackPlayStatEntry(
                    key = OurWaveRanker.trackTasteKeys(oldTrack).first(),
                    trackId = oldTrack.id,
                    playCount = 2,
                    completedCount = 2,
                    skipCount = 0,
                    lastPlayedAt = now - 45L * 86_400_000L,
                ),
                OurWaveRanker.trackTasteKeys(recentHit).first() to TrackPlayStatEntry(
                    key = OurWaveRanker.trackTasteKeys(recentHit).first(),
                    trackId = recentHit.id,
                    playCount = 6,
                    completedCount = 6,
                    skipCount = 0,
                    lastPlayedAt = now - 1L * 86_400_000L,
                ),
            ),
        )

        val forgottenNever = MyWaveFilterEngine.rotationScoreOffset(neverPlayed, MyWaveRotationMode.FORGOTTEN, stats, emptyMap(), now)
        val forgottenOld = MyWaveFilterEngine.rotationScoreOffset(oldTrack, MyWaveRotationMode.FORGOTTEN, stats, emptyMap(), now)
        val forgottenRecent = MyWaveFilterEngine.rotationScoreOffset(recentHit, MyWaveRotationMode.FORGOTTEN, stats, emptyMap(), now)
        assertTrue(forgottenNever > 0.5f && forgottenOld > 0.5f)
        assertTrue(forgottenRecent < -0.5f)

        val favHit = MyWaveFilterEngine.rotationScoreOffset(recentHit, MyWaveRotationMode.FAVORITES, stats, emptyMap(), now)
        val favNever = MyWaveFilterEngine.rotationScoreOffset(neverPlayed, MyWaveRotationMode.FAVORITES, stats, emptyMap(), now)
        assertTrue(favHit > favNever + 0.8f)
    }

    @Test
    fun engineFetchesOnlineCatalogForLikedArtistsAllTracksMode() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val likesStore = LikedTracksStore(
                scope = scope,
                getMusicStoragePath = { "" },
                readStorage = { null },
                writeStorage = { _, _ -> true },
            )
            likesStore.loadFromDisk()
            val history = RecentPlaybackHistory(
                scope = scope,
                read = { null },
                write = {},
            )
            history.awaitLoaded()

            val unlikedCatalogTracks = (1..6).map { i ->
                track("9000$i", "Delerium", "Catalog Song $i", artistId = 900L, genre = "newage")
            }
            val fakeGateway = object : ArtistCatalogGateway {
                override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> =
                    if (ymArtistId == 900L) unlikedCatalogTracks.map { it.id } else emptyList()

                override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> =
                    unlikedCatalogTracks.filter { it.id in trackIds }

                override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> =
                    emptyList()
            }

            val config = MyWaveConfig(
                includeLikedTracks = false,
                includeLikedArtists = true,
                likedArtistsMode = MyWaveLikedArtistsMode.ALL_TRACKS,
                includePlaylists = false,
                includeDisk = false,
                similarMixPercent = 0,
            )
            val engine = OurWaveEngine(
                repository = MusicRepository(),
                likedTracksStore = likesStore,
                recentPlaybackHistory = history,
                getDownloadedTracks = { emptyList() },
                isTrackDisliked = { false },
                shouldSkipTrack = { false },
                isRecentRepeat = { false },
                hasYandexAccessToken = { true },
                checkYouTubeAvailable = { false },
                catalogGateway = fakeGateway,
                getMyWaveConfig = { config },
                getLikedArtists = { listOf(LikedArtistEntry(id = 900L, name = "Delerium", genres = listOf("newage"))) },
            )

            val result = engine.generateBatchWithMeta(
                seeds = listOf(OurWaveSeeds.LIBRARY),
                batchSize = 6,
            )

            assertFalse(result.tracks.isEmpty(), "Expected catalog tracks of liked artist even with 0 liked tracks")
            assertTrue(result.tracks.all { it.artists.first().name == "Delerium" })
            assertTrue(result.tracks.size >= 4)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun engineAppliesCustomMixPercentAndSameArtistsSource() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val likesStore = LikedTracksStore(
                scope = scope,
                getMusicStoragePath = { "" },
                readStorage = { null },
                writeStorage = { _, _ -> true },
            )
            likesStore.loadFromDisk()
            val history = RecentPlaybackHistory(
                scope = scope,
                read = { null },
                write = {},
            )
            history.awaitLoaded()

            val libraryTracks = (1..8).map { i ->
                track("local:/music/Enigma — Saved $i.mp3", "Enigma", "Saved $i", artistId = 700L, genre = "newage")
            }
            val unsavedSameArtist = (1..6).map { i ->
                track("7000$i", "Enigma", "Deep Cut $i", artistId = 700L, genre = "newage")
            }
            val fakeGateway = object : ArtistCatalogGateway {
                override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> =
                    if (ymArtistId == 700L) unsavedSameArtist.map { it.id } else emptyList()
                override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> =
                    unsavedSameArtist.filter { it.id in trackIds }
                override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> =
                    emptyList()
            }

            val config = MyWaveConfig(
                includeLikedTracks = false,
                includeLikedArtists = false,
                includePlaylists = false,
                includeDisk = true,
                similarMixPercent = 50,
                mixSource = MyWaveMixSource.SAME_ARTISTS,
            )
            val engine = OurWaveEngine(
                repository = MusicRepository(),
                likedTracksStore = likesStore,
                recentPlaybackHistory = history,
                getDownloadedTracks = { libraryTracks },
                isTrackDisliked = { false },
                shouldSkipTrack = { false },
                isRecentRepeat = { false },
                hasYandexAccessToken = { true },
                checkYouTubeAvailable = { false },
                catalogGateway = fakeGateway,
                getMyWaveConfig = { config },
            )

            val result = engine.generateBatchWithMeta(
                seeds = listOf(OurWaveSeeds.LIBRARY_PLUS_ONE),
                batchSize = 10,
            )

            val libraryIds = libraryTracks.map { it.id }.toSet()
            val libCount = result.tracks.count { it.id in libraryIds }
            val plusCount = result.tracks.count { it.id !in libraryIds }
            assertEquals(10, result.tracks.size)
            assertEquals(5, libCount)
            assertEquals(5, plusCount)
            assertTrue(result.tracks.filter { it.id !in libraryIds }.all { it.id in unsavedSameArtist.map { t -> t.id }.toSet() })
        } finally {
            scope.cancel()
        }
    }
}

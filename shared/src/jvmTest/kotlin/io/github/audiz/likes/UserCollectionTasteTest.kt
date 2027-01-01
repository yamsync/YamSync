package io.github.audiz.likes

import io.github.audiz.api.MusicRepository
import io.github.audiz.api.UserCollectionParsers
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.ArtistSimilarityGraph
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker
import io.github.audiz.wave.OurWaveSeedPlanner
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.RemoteWaveRequestBuilder
import io.github.audiz.wave.TasteSceneCatalog
import io.github.audiz.wave.TasteStatisticsBuilder
import io.github.audiz.wave.WaveMoodPhase
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.MicroAiArtistDelta
import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.MicroAiDeviceReplica
import io.github.audiz.wave.microai.ScriptClass
import io.github.audiz.wave.microai.TasteModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UserCollectionTasteTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private fun loadBundledMap(): ArtistVectorMap {
        val candidates = listOf(
            File("src/commonMain/composeResources/files/artist_vectors.bin"),
            File("shared/src/commonMain/composeResources/files/artist_vectors.bin"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("artist_vectors.bin not found in ${candidates.map { it.absolutePath }}")
        return ArtistVectorMap.parse(file.readBytes())
    }

    @Test
    fun `parseIso8601EpochMs parses utc offsets fractional seconds and rejects invalid input`() {
        assertEquals(1_709_251_200_000L, UserCollectionParsers.parseIso8601EpochMs("2024-03-01T00:00:00Z"))
        assertEquals(1_709_251_200_000L, UserCollectionParsers.parseIso8601EpochMs("2024-03-01T03:00:00+03:00"))
        assertEquals(1_709_251_200_123L, UserCollectionParsers.parseIso8601EpochMs("2024-03-01T00:00:00.123456Z"))
        assertEquals(1_709_251_200_000L, UserCollectionParsers.parseIso8601EpochMs("2024-02-29T18:30:00-05:30"))
        assertEquals(1_709_251_200_000L, UserCollectionParsers.parseIso8601EpochMs("2024-03-01"))
        assertEquals(0L, UserCollectionParsers.parseIso8601EpochMs(""))
        assertEquals(0L, UserCollectionParsers.parseIso8601EpochMs("not-a-date"))
    }

    @Test
    fun `parsers decode liked artists albums dislikes and recent history models`() {
        val artistsRaw = """
            {
              "result": [
                {
                  "timestamp": "2026-05-14T12:00:00+03:00",
                  "artist": {
                    "id": 41052,
                    "name": "Linkin Park",
                    "genres": ["alternative", "rock"],
                    "available": true
                  }
                },
                {
                  "id": 99001,
                  "name": "Кино",
                  "genres": ["rusrock"],
                  "available": true
                }
              ]
            }
        """.trimIndent()
        val artists = UserCollectionParsers.parseLikedArtists(artistsRaw, json)
        assertNotNull(artists)
        assertEquals(2, artists.size)
        assertEquals(41052L, artists[0].id)
        assertEquals("Linkin Park", artists[0].name)
        assertEquals(listOf("alternative", "rock"), artists[0].genres)
        assertTrue(artists[0].likedAtMs > 0L)
        assertEquals("Кино", artists[1].name)

        val albumsRaw = """
            {
              "result": [
                {
                  "timestamp": "2026-04-01T10:00:00Z",
                  "album": {
                    "id": 5001,
                    "title": "Hybrid Theory",
                    "genre": "alternative",
                    "year": 2000,
                    "trackCount": 12,
                    "artists": [{"id": 41052, "name": "Linkin Park"}]
                  }
                },
                {
                  "album": {
                    "id": 5002,
                    "title": "Top Hits 2026",
                    "metaType": "compilation",
                    "artists": [{"id": 171, "name": "Various Artists", "various": true}]
                  }
                }
              ]
            }
        """.trimIndent()
        val albums = UserCollectionParsers.parseLikedAlbums(albumsRaw, json)
        assertNotNull(albums)
        assertEquals(2, albums.size)
        assertFalse(albums[0].isCompilation)
        assertEquals(2000, albums[0].year)
        assertTrue(albums[1].isCompilation)

        val historyRaw = """
            {
              "result": {
                "historyTabs": [
                  {
                    "items": [
                      {
                        "tracks": [
                          {
                            "data": {
                              "itemId": {"trackId": "77701"},
                              "fullModel": {
                                "id": "77701",
                                "title": "Numb",
                                "durationMs": 185000,
                                "artists": [{"id": 41052, "name": "Linkin Park"}],
                                "albums": [{"id": 5001, "title": "Meteora", "year": 2003, "genre": "alternative"}]
                              }
                            }
                          }
                        ]
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
        val history = UserCollectionParsers.parseRecentHistoryTracks(historyRaw, json, limit = 10)
        assertEquals(1, history.size)
        assertEquals("77701", history[0].id)
        assertEquals("Linkin Park", history[0].artists.first().name)
    }

    @Test
    fun `220 liked artists without liked tracks build rich profile without regressing track-heavy users`() {
        val now = 1_780_000_000_000L
        val likedArtists = (1..220).map { i ->
            LikedArtistEntry(
                id = 100_000L + i,
                name = if (i <= 120) "Артист $i" else "Artist $i",
                genres = listOf(if (i % 2 == 0) "rock" else "electronics"),
                likedAtMs = now - i * 86_400_000L,
            )
        }
        val snapshot = UserCollectionSnapshot(
            syncedAtMs = now,
            likedArtists = likedArtists,
            likedAlbums = listOf(
                LikedAlbumEntry(
                    id = 1L,
                    title = "Album 1",
                    artists = listOf(LikedArtistRef(100_001L, "Артист 1")),
                    genre = "rusrock",
                    year = 2019,
                    likedAtMs = now - 86_400_000L,
                ),
                LikedAlbumEntry(
                    id = 2L,
                    title = "Compilation",
                    artists = emptyList(),
                    isCompilation = true,
                ),
            ),
            dislikedArtists = listOf(DislikedArtistEntry(100_010L, "Артист 10")),
        )

        val bundle = UserCollectionTasteBuilder.build(snapshot = snapshot, likedTracksCount = 0, nowMs = now)
        assertEquals(219, bundle.artistSignals.size)
        assertFalse("артист 10" in bundle.artistSignalByNorm)
        assertTrue("Артист 10" in bundle.dislikedArtistNames)
        assertEquals("Артист 1", bundle.artistSignals.first().displayName)
        assertTrue(bundle.protectedArtistKeys.contains("артист 1"))
        assertEquals(100_001L, bundle.yandexArtistIdByNorm["артист 1"])

        val zeroLikesProfile = OurWaveRanker.buildTasteProfile(
            likes = emptyList(),
            implicitArtistScores = emptyMap(),
            nowMs = now,
            collectionSignals = bundle,
        )
        assertTrue(zeroLikesProfile.artistWeights.size >= 219)
        assertTrue((zeroLikesProfile.artistWeights["артист 1"] ?: 0f) > (zeroLikesProfile.artistWeights["artist 220"] ?: 0f))

        val (cyrRatio, _) = OurWaveRanker.computeScriptRatios(
            likes = emptyList(),
            fallbackArtistNames = bundle.artistSignals.map { it.displayName },
        )
        assertTrue(cyrRatio > 0.5f, "Cyrillic ratio should reflect liked Russian artists, got $cyrRatio")

        val heavyLikes = (1..12).map { idx ->
            LikedTrackEntry(
                key = "favorite band::song $idx",
                artist = "Favorite Band",
                title = "Song $idx",
                likedAt = now - idx * 86_400_000L,
            )
        }
        val hybridProfile = OurWaveRanker.buildTasteProfile(
            likes = heavyLikes,
            implicitArtistScores = emptyMap(),
            nowMs = now,
            collectionSignals = bundle,
        )
        val trackLikedWeight = hybridProfile.artistWeights["favorite band"] ?: 0f
        val collectionOnlyWeight = hybridProfile.artistWeights["артист 1"] ?: 0f
        assertTrue(
            trackLikedWeight > collectionOnlyWeight * 2.5f,
            "12 liked tracks ($trackLikedWeight) must clearly outrank a 0-track liked artist ($collectionOnlyWeight)",
        )
    }

    @Test
    fun `zero liked tracks with liked artists produce clusters daily scenes and invalidate cache`() {
        val map = loadBundledMap()
        val now = 1_780_000_000_000L
        val seedNames = listOf(
            "Linkin Park", "Breaking Benjamin", "Three Days Grace", "Skillet", "Starset",
            "Blank & Jones", "Ayla", "ATB", "Paul van Dyk", "Armin van Buuren",
            "Кино", "Сплин", "Би-2", "Наутилус Помпилиус", "Агата Кристи",
            "Eminem", "50 Cent", "Dr. Dre", "Snoop Dogg", "Kendrick Lamar",
        )
        val likedArtists = seedNames.mapIndexedNotNull { idx, name ->
            val slot = map.findSlotByName(name)
            if (slot < 0) return@mapIndexedNotNull null
            LikedArtistEntry(
                id = map.ymArtistId(slot).takeIf { it > 0L } ?: (500_000L + idx),
                name = map.displayName(slot),
                likedAtMs = now - idx * 86_400_000L,
            )
        }
        assertTrue(likedArtists.size >= 16, "Expected real artists from bundled catalog, got ${likedArtists.size}")

        val bundle = UserCollectionTasteBuilder.build(
            snapshot = UserCollectionSnapshot(syncedAtMs = now, likedArtists = likedArtists),
            likedTracksCount = 0,
            nowMs = now,
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = TasteModelStore(
                scope = scope,
                getMusicStoragePath = { "" },
                readStorage = { null },
                writeStorage = { _, _ -> true },
                nowMs = { now },
            )
            val emptyClusters = store.clustersFor(
                map = map,
                likesVersion = 1L,
                getLikes = { emptyList() },
                hiddenVersion = 0L,
                getHiddenArtists = { emptyList() },
                collectionVersion = 0L,
                getCollectionSignals = { UserCollectionTasteBundle.EMPTY },
            )
            assertTrue(emptyClusters.clusters.isEmpty())

            val populated = store.clustersFor(
                map = map,
                likesVersion = 1L,
                getLikes = { emptyList() },
                hiddenVersion = 0L,
                getHiddenArtists = { emptyList() },
                collectionVersion = 1L,
                getCollectionSignals = { bundle },
            )
            assertTrue(populated.clusters.size >= 3, "Expected multi-scene clusters, got ${populated.clusters.size}")
            assertTrue(
                populated.clusters.any { it.likesCount >= MicroAiCrdt.CORE_CLUSTER_MIN_LIKES },
                "Expected core clusters with likesCount >= 2",
            )
            assertTrue(
                (populated.scriptComfortByClass[ScriptClass.CYRILLIC] ?: 0f) > 0f,
                "Expected positive Cyrillic script comfort from liked Russian artists",
            )

            val scenes = TasteSceneCatalog.buildDailyScenes(
                map = map,
                clusters = populated,
                timeContext = LocalTimeContext.fromEpochMs(now, 0L),
                limit = 4,
            )
            assertTrue(scenes.size >= 3, "Expected daily taste scenes from liked artists, got ${scenes.size}")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `remote request builder stratifies 200+ liked artists across clusters and protects them from bans`() {
        val map = loadBundledMap()
        val now = 1_780_000_000_000L

        val byFamily = LinkedHashMap<Int, MutableList<Int>>()
        for (slot in 0 until map.artistCount) {
            if (map.aiLevel(slot) >= 2) continue
            val fam = map.familyId(slot)
            if (fam <= 0) continue
            val list = byFamily.getOrPut(fam) { ArrayList() }
            if (list.size < 45) list.add(slot)
            if (byFamily.size >= 6 && byFamily.values.all { it.size >= 38 }) break
        }
        val selectedSlots = byFamily.values.flatten().take(220)
        assertTrue(selectedSlots.size >= 180)

        // Give one family slightly higher timestamps so naive top-50 would pick ONLY that family.
        val firstFamily = byFamily.keys.first()
        val likedArtists = selectedSlots.mapIndexed { idx, slot ->
            val fam = map.familyId(slot)
            val ageDays = if (fam == firstFamily) 1L + idx % 10 else 180L + idx
            LikedArtistEntry(
                id = map.ymArtistId(slot).takeIf { it > 0L } ?: (900_000L + idx),
                name = map.displayName(slot),
                likedAtMs = now - ageDays * 86_400_000L,
            )
        }
        val customUnmappedArtist = LikedArtistEntry(
            id = 77_654_321L,
            name = "Unmapped Boutique Artist XYZ",
            likedAtMs = now,
        )
        val bundle = UserCollectionTasteBuilder.build(
            snapshot = UserCollectionSnapshot(
                syncedAtMs = now,
                likedArtists = listOf(customUnmappedArtist) + likedArtists,
            ),
            likedTracksCount = 0,
            nowMs = now,
        )
        val profile = OurWaveRanker.buildTasteProfile(
            likes = emptyList(),
            implicitArtistScores = emptyMap(),
            nowMs = now,
            collectionSignals = bundle,
        )
        val skippedLikedName = map.displayName(selectedSlots.first())
        val skippedLikedNorm = normalizeTrackTastePart(skippedLikedName)
        val aggTaste = MicroAiCrdt.aggregate(
            mapOf(
                "dev1" to MicroAiDeviceReplica(
                    artistDeltas = mapOf(
                        skippedLikedNorm to MicroAiArtistDelta(posW = 0f, negW = 4.5f),
                    ),
                ),
            ),
        )
        val clusters = MicroAiCrdt.rebuildClusters(
            map = map,
            aggregated = aggTaste,
            likes = emptyList(),
            nowMs = now,
            collectionSignals = bundle,
        )
        val remoteTaste = RemoteWaveRequestBuilder.buildRemoteTasteArtists(
            profile = profile,
            likes = emptyList(),
            aggTaste = aggTaste,
            sessionMood = OurWaveSessionSnapshot.EMPTY,
            vectorMap = map,
            limit = 50,
            clusters = clusters,
            collectionSignals = bundle,
        )
        assertEquals(50, remoteTaste.size)
        val representedFamilies = remoteTaste.mapNotNull { item ->
            val slot = map.findSlotByName(item.artist)
            if (slot >= 0) map.familyId(slot).takeIf { it > 0 } else null
        }.toSet()
        assertTrue(
            representedFamilies.size >= 3,
            "Stratified top-50 must span multiple musical families, got $representedFamilies",
        )
        val unmappedRemote = remoteTaste.firstOrNull { it.artist == customUnmappedArtist.name }
        assertNotNull(unmappedRemote, "Top recent unmapped liked artist should be included")
        assertEquals(77_654_321, unmappedRemote.yandexArtistId)

        val suppression = RemoteWaveRequestBuilder.buildSuppressionLists(
            hiddenArtists = emptySet(),
            likes = emptyList(),
            profile = profile,
            aggTaste = aggTaste,
            sessionMood = OurWaveSessionSnapshot.EMPTY,
            vectorMap = map,
            collectionSignals = bundle,
        )
        val dislikedLower = suppression.dislikedArtists.map { it.lowercase() }.toSet()
        assertFalse(
            skippedLikedName.lowercase() in dislikedLower,
            "Explicitly liked artist without liked tracks must not be placed into dislikedArtists",
        )
    }

    @Test
    fun `seed planner uses collection fallbacks and calibration skips synthetic artist seeds`() {
        val now = 1_780_000_000_000L
        val bundle = UserCollectionTasteBuilder.build(
            snapshot = UserCollectionSnapshot(
                syncedAtMs = now,
                likedArtists = listOf(
                    LikedArtistEntry(id = 10L, name = "Muse", likedAtMs = now),
                    LikedArtistEntry(id = 11L, name = "Placebo", likedAtMs = now),
                ),
            ),
            likedTracksCount = 0,
            nowMs = now,
        )
        val profile = OurWaveRanker.buildTasteProfile(
            likes = emptyList(),
            implicitArtistScores = emptyMap(),
            nowMs = now,
            collectionSignals = bundle,
        )
        val seeds = OurWaveSeedPlanner.selectSeedTracks(
            mode = OurWaveMode.PERSONAL,
            anchorTrack = null,
            likes = emptyList(),
            historyTracks = emptyList(),
            downloaded = emptyList(),
            softLikedEntries = emptyList(),
            profile = profile,
            recentPastTracks = emptyList(),
            sessionMood = OurWaveSessionSnapshot.EMPTY,
            similarityGraph = ArtistSimilarityGraph.EMPTY,
            isTrackDisliked = { false },
            now = now,
            collectionSignals = bundle,
        )
        assertEquals(2, seeds.size)
        assertTrue(seeds.all { it.id.startsWith("artist_seed:") })

        val anchors = OurWaveRanker.buildCalibrationAnchors(
            seedTracks = seeds,
            resolvedVideoIdsBySeedId = seeds.associate { it.id to "dQw4w9WgXcQ" },
            mode = OurWaveMode.PERSONAL,
            sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.EXPLORING),
            excludedNormalizedIds = emptySet(),
            excludedTasteKeys = emptySet(),
        )
        assertTrue(anchors.isEmpty(), "Synthetic empty-title artist seeds must never enter playback queue")
    }

    @Test
    fun `collection store persists restores and clears on account switch`() = runBlocking {
        val now = 1_780_000_000_000L
        val storage = HashMap<String, String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val saved = UserCollectionSnapshot(
                version = 1,
                syncedAtMs = now,
                likedArtists = listOf(LikedArtistEntry(id = 42L, name = "Daft Punk", likedAtMs = now)),
                dislikedArtists = listOf(DislikedArtistEntry(id = 99L, name = "Spam Band")),
            )
            storage["/music/user_collection.json"] = json.encodeToString(UserCollectionSnapshot.serializer(), saved)

            val store = UserCollectionStore(
                scope = scope,
                repository = MusicRepository(),
                getMusicStoragePath = { "/music" },
                getAccessToken = { "" },
                readStorage = { path -> storage[path] },
                writeStorage = { path, content ->
                    storage[path] = content
                    true
                },
                loadPlaylistCache = { _, _ -> emptyList() },
                nowMs = { now },
            )
            assertNull(store.likedArtistIdsOrNull())
            store.loadFromDisk()
            assertEquals(setOf(42L), store.likedArtistIdsOrNull())
            assertTrue(store.isArtistDisliked("Spam Band"))
            assertEquals(1, store.tasteBundle().artistSignals.size)

            store.clearForAccountChange()
            assertNull(store.likedArtistIdsOrNull())
            assertFalse(store.isArtistDisliked("Spam Band"))
            assertTrue(store.tasteBundle().isEmpty)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `taste statistics reflects liked artists and albums when liked tracks are empty`() {
        val likedArtists = (1..205).map { i ->
            LikedArtistEntry(id = i.toLong(), name = "Artist $i", genres = listOf("indie"))
        }
        val likedAlbums = listOf(
            LikedAlbumEntry(
                id = 10L,
                title = "Debut",
                artists = listOf(LikedArtistRef(1L, "Artist 1")),
                genre = "alternative",
                year = 2015,
            ),
        )
        val snap = TasteStatisticsBuilder.build(
            likes = emptyList(),
            trackStats = emptyList(),
            graphEdges = mapOf("artist 1" to mapOf("artist 2" to 0.8f)),
            likedArtists = likedArtists,
            likedAlbums = likedAlbums,
        )
        assertEquals(0, snap.likesCount)
        assertEquals(205, snap.likedCollectionArtistsCount)
        assertEquals(1, snap.likedCollectionAlbumsCount)
        assertEquals(205, snap.likedArtistsTotal)
        assertEquals(1, snap.likedArtistsCovered)
        assertTrue(snap.topGenres.isNotEmpty())
        assertTrue(snap.decades.any { it.decade == 2010 })
        assertEquals("Artist 1", snap.topArtists.first().name)
        assertTrue(snap.topArtists.first().isFavoriteArtist)
        assertEquals(1, snap.topArtists.first().likedAlbumsCount)
    }
}

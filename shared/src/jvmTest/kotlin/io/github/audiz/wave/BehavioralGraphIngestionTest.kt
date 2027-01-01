package io.github.audiz.wave

import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatsStore
import io.github.audiz.wave.microai.ArtistNameNormalizer
import io.github.audiz.wave.microai.TasteModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BehavioralGraphIngestionTest {

    private fun track(id: String, artist: String, title: String, genre: String? = null): FullTrackInfo = FullTrackInfo(
        id = id,
        title = title,
        available = true,
        durationMs = 210_000L,
        artists = listOf(FullArtistInfo(id = id.hashCode().toLong(), name = artist)),
        albums = genre?.let { listOf(FullAlbumInfo(id = 1L, title = "Album", genre = it)) } ?: emptyList(),
    )

    @Test
    fun ingestsPlaylistsAndHistoryIdempotentlyWithGenreFamilyDampening() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val storage = HashMap<String, String>()
            val likesStore = LikedTracksStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/test-music" },
                readStorage = { storage[it] },
                writeStorage = { p, c -> storage[p] = c; true },
            )
            val statsStore = TrackPlayStatsStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/test-music" },
                readStorage = { storage[it] },
                writeStorage = { p, c -> storage[p] = c; true },
            )
            val similarityStore = ArtistSimilarityStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/test-music" },
                readStorage = { storage[it] },
                writeStorage = { p, c -> storage[p] = c; true },
            )
            similarityStore.loadFromDisk()
            val helper = WaveTasteGraphHelper(
                likedTracksStore = likesStore,
                trackPlayStatsStore = statsStore,
                artistSimilarityStore = similarityStore,
            )

            val oversizedPlaylist = (1..65).map { "OversizedArtist$it" }.toSet()
            val focusedPlaylist = setOf("Timecop1983", "The Midnight", "FM-84")
            val ymHistory = listOf(
                track("1", "Carpenter Brut", "Turbo Killer", genre = "electronics"),
                track("2", "Perturbator", "Future Club", genre = "electronics"),
                track("3", "Enigma", "Sadeness", genre = "newage"),
            )
            val localPairs = listOf(
                "Enigma" to "Deep Forest",
                "Enigma" to "Deep Forest",
            )

            val firstAdded = helper.ingestBehavioralSources(
                playlistArtistGroups = listOf(oversizedPlaylist, focusedPlaylist),
                yandexHistoryTracks = ymHistory,
                localHistoryPairs = localPairs,
            )
            assertTrue(firstAdded > 0)

            val graph = similarityStore.snapshotGraph()
            val synthEdge = graph.similarity("Timecop1983", "The Midnight")
            assertTrue(synthEdge > 0.35f, "Focused playlist should create strong edge, got $synthEdge")
            assertEquals(0f, graph.similarity("OversizedArtist1", "OversizedArtist2"))

            val sameFamilyHist = graph.similarity("Carpenter Brut", "Perturbator")
            val crossFamilyHist = graph.similarity("Perturbator", "Enigma")
            assertTrue(sameFamilyHist >= 0.13f, "Same-family history pair should be present, got $sameFamilyHist")
            assertTrue(
                crossFamilyHist < sameFamilyHist,
                "Cross-family history transition ($crossFamilyHist) must be weaker than same-family ($sameFamilyHist)",
            )

            val repeatedLocal = graph.similarity("Enigma", "Deep Forest")
            assertTrue(repeatedLocal >= 0.23f, "Repeated local co-listening should scale weight, got $repeatedLocal")

            val secondAdded = helper.ingestBehavioralSources(
                playlistArtistGroups = listOf(oversizedPlaylist, focusedPlaylist),
                yandexHistoryTracks = ymHistory,
                localHistoryPairs = localPairs,
            )
            assertEquals(0, secondAdded, "Repeated ingestion must be idempotent without inflating weights")
            assertEquals(synthEdge, similarityStore.snapshotGraph().similarity("Timecop1983", "The Midnight"))
            assertEquals(repeatedLocal, similarityStore.snapshotGraph().similarity("Enigma", "Deep Forest"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun coListenTransitionsReinforceDampenCrossFamilyAndWeakenOnSkip() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val storage = HashMap<String, String>()
            val likesStore = LikedTracksStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/test-music" },
                readStorage = { storage[it] },
                writeStorage = { p, c -> storage[p] = c; true },
            )
            val statsStore = TrackPlayStatsStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/test-music" },
                readStorage = { storage[it] },
                writeStorage = { p, c -> storage[p] = c; true },
            )
            val similarityStore = ArtistSimilarityStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/test-music" },
                readStorage = { storage[it] },
                writeStorage = { p, c -> storage[p] = c; true },
            )
            similarityStore.loadFromDisk()
            val helper = WaveTasteGraphHelper(
                likedTracksStore = likesStore,
                trackPlayStatsStore = statsStore,
                artistSimilarityStore = similarityStore,
            )

            helper.recordCoListenTransition(
                prevArtist = "Kavinsky",
                prevGenre = "electronics",
                targetArtist = "Perturbator",
                targetGenre = "electronics",
                liked = false,
            )
            helper.recordCoListenTransition(
                prevArtist = "Kavinsky",
                prevGenre = "electronics",
                targetArtist = "Metallica",
                targetGenre = "metal",
                liked = false,
            )

            val sameW = similarityStore.snapshotGraph().similarity("Kavinsky", "Perturbator")
            val crossW = similarityStore.snapshotGraph().similarity("Kavinsky", "Metallica")
            assertTrue(sameW >= 0.08f, "Co-listening same family should create edge, got $sameW")
            assertTrue(crossW < sameW, "Cross-family co-listening ($crossW) must be dampened vs same-family ($sameW)")

            helper.recordCoListenTransition(
                prevArtist = "Kavinsky",
                prevGenre = "electronics",
                targetArtist = "Perturbator",
                targetGenre = "electronics",
                liked = true,
            )
            val boostedW = similarityStore.snapshotGraph().similarity("Kavinsky", "Perturbator")
            assertTrue(boostedW > sameW)

            helper.weakenCoListenTransition("Kavinsky", "Perturbator")
            val weakenedW = similarityStore.snapshotGraph().similarity("Kavinsky", "Perturbator")
            assertTrue(weakenedW < boostedW, "Quick skip should weaken co-listening edge ($weakenedW < $boostedW)")

            similarityStore.recordStationBatch(listOf("Unconfirmed A", "Unconfirmed B"))
            assertTrue(similarityStore.snapshotGraph().similarity("Unconfirmed A", "Unconfirmed B") >= 0.09f)
            helper.weakenCoListenTransition("Unconfirmed A", "Unconfirmed B")
            assertEquals(
                0f,
                similarityStore.snapshotGraph().similarity("Unconfirmed A", "Unconfirmed B"),
                "Single quick skip should drop an unconfirmed station edge below threshold",
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun tasteModelRecordsWavePositiveAndSkipSignalsAndReloadsWhenStoragePathConfigured() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val storage = HashMap<String, String>()
            var currentPath = "/tmp/saved-music"
            val writerStore = TasteModelStore(
                scope = scope,
                getMusicStoragePath = { currentPath },
                readStorage = { storage[it] },
                writeStorage = { p, c -> storage[p] = c; true },
                debounceMs = 0L,
            )
            val artistKey = ArtistNameNormalizer.normalizeArtistMatchKey("The Midnight")
            val skippedKey = ArtistNameNormalizer.normalizeArtistMatchKey("Random Noise")

            writerStore.recordAppWidePositiveListen(artistKey, weight = 0.75f)
            writerStore.recordAppWidePositiveListen(skippedKey, weight = 0.45f)
            writerStore.recordAppWideNegativeSkip(skippedKey, weight = 0.35f)
            writerStore.flushNowForTest()

            val agg = writerStore.snapshotAggregated()
            val posEntry = agg.artistTaste[artistKey]
            assertTrue(posEntry != null && posEntry.posW >= 0.45f && posEntry.posW > posEntry.negW * 1.5f)
            val skippedEntry = agg.artistTaste[skippedKey]
            assertTrue(skippedEntry != null && skippedEntry.negW >= 0.34f)
            assertTrue(skippedEntry.posW <= skippedEntry.negW * 1.5f)

            var lazyPath = ""
            val readerStore = TasteModelStore(
                scope = scope,
                getMusicStoragePath = { lazyPath },
                readStorage = { storage[it] },
                writeStorage = { p, c -> storage[p] = c; true },
                debounceMs = 0L,
            )
            readerStore.awaitLoaded()
            assertTrue(readerStore.snapshotAggregated().artistTaste.isEmpty())

            lazyPath = "/tmp/saved-music"
            readerStore.reloadFromDisk()
            val reloaded = readerStore.snapshotAggregated().artistTaste[artistKey]
            assertTrue(reloaded != null && reloaded.posW >= 0.74f)
        } finally {
            scope.cancel()
        }
    }
}

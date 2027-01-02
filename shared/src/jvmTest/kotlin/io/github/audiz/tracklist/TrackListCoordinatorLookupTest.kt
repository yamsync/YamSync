package io.github.audiz.tracklist

import io.github.audiz.TrackPlaySource
import io.github.audiz.api.MusicRepository
import io.github.audiz.download.DownloadManager
import io.github.audiz.local.LocalMediaManager
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackManager
import io.github.audiz.player.PlaybackSessionManager
import io.github.audiz.playlist.PlaylistManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class TrackListCoordinatorLookupTest {

    @Test
    fun trackIndicesAndImmutableSnapshotStayConsistentAcrossMutations() = runBlocking {
        val dir = Files.createTempDirectory("tracklist-lookup").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val repository = MusicRepository()
        val sessionManager = PlaybackSessionManager()
        val playback = PlaybackManager(
            scope = scope,
            repository = repository,
            getMusicStoragePath = { dir.absolutePath },
            getSelectedQuality = { "1" },
            isRecordToDisk = { false },
            getLoadedTracks = { emptyList() },
        )
        val downloadManager = DownloadManager(
            scope = scope,
            repository = repository,
            getMusicStoragePath = { dir.absolutePath },
            getSelectedQuality = { "1" },
            getPlayingTrackId = { null },
            getPlayingTrackTitle = { "" },
            getPlayingArtistName = { "" },
            getPlayingFilePath = { null },
        )
        val playlists = PlaylistManager(
            scope = scope,
            repository = repository,
            getMusicStoragePath = { dir.absolutePath },
            getAccessToken = { "" },
            downloadManager = downloadManager,
        )
        val coordinator = TrackListCoordinator(
            scope = scope,
            repository = repository,
            playbackManager = playback,
            playbackSessionManager = sessionManager,
            playlistManager = playlists,
            localMediaManager = LocalMediaManager(),
            getMusicStoragePath = { dir.absolutePath },
            hasActiveSearch = { false },
            onPlayTrack = { _: String, _: String, _: String, _: Long?, _: Boolean, _: Boolean, _: TrackPlaySource -> },
            onSetTracksListVisible = {},
            onLoadingChanged = {},
            onError = {},
        )

        try {
            withContext(Dispatchers.Main) {
                val tracks = List(200) { i ->
                    FullTrackInfo(
                        id = "local:/music/a_$i.mp3",
                        realId = "/music/a_$i.mp3",
                        title = "Track $i",
                        artists = listOf(FullArtistInfo(0L, "Artist ${i % 10}")),
                    )
                }
                coordinator.setLocalTrackList(tracks)
                val snap1 = coordinator.loadedTracksSnapshot
                assertSame(snap1, coordinator.loadedTracksSnapshot)
                assertEquals(200, snap1.size)

                // Lookup by local: id, clean id, and realId.
                assertEquals("Track 150", coordinator.findTrackById("local:/music/a_150.mp3")?.title)
                assertEquals("Track 150", coordinator.findTrackById("/music/a_150.mp3")?.title)
                assertEquals(150, coordinator.findTrackIndexById("local:/music/a_150.mp3"))
                assertEquals(150, coordinator.findTrackIndexById("/music/a_150.mp3"))

                // Prepend shifts indices cleanly.
                val prepended = FullTrackInfo(id = "yt:abc", title = "Prepended")
                coordinator.prependTrackIfMissing(prepended)
                assertEquals(0, coordinator.findTrackIndexById("yt:abc"))
                assertEquals(151, coordinator.findTrackIndexById("/music/a_150.mp3"))

                // Replace updates lookup entry.
                val replacement = FullTrackInfo(id = "local:/music/replaced.mp3", realId = "/music/replaced.mp3", title = "Replaced")
                coordinator.replaceTrackById("local:/music/a_150.mp3", replacement)
                assertNull(coordinator.findTrackById("local:/music/a_150.mp3"))
                assertEquals("Replaced", coordinator.findTrackById("/music/replaced.mp3")?.title)
                assertEquals(151, coordinator.findTrackIndexById("local:/music/replaced.mp3"))

                // Remove drops entry and reindexes subsequent tracks.
                coordinator.removeTrack("yt:abc")
                assertNull(coordinator.findTrackById("yt:abc"))
                assertEquals(-1, coordinator.findTrackIndexById("yt:abc"))
                assertEquals(150, coordinator.findTrackIndexById("/music/replaced.mp3"))

                // Clear resets snapshot and indices.
                coordinator.clearAll()
                assertEquals(0, coordinator.loadedTracksSnapshot.size)
                assertNull(coordinator.findTrackById("/music/replaced.mp3"))
                assertEquals(-1, coordinator.findTrackIndexById("/music/replaced.mp3"))
            }
        } finally {
            withContext(Dispatchers.Main) {
                coordinator.dispose()
                playback.release()
                scope.cancel()
            }
            dir.deleteRecursively()
        }
    }
}

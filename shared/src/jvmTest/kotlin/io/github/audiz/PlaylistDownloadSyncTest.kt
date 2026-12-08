package io.github.audiz

import io.github.audiz.api.MusicRepository
import io.github.audiz.download.DownloadManager
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.playlist.PlaylistManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PlaylistDownloadSyncTest {

    private fun createFixture(): Triple<File, DownloadManager, PlaylistManager> {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val tempDir = java.nio.file.Files.createTempDirectory("playlist_download_sync_test").toFile()
        val repo = MusicRepository()
        val downloadManager = DownloadManager(
            scope = scope,
            repository = repo,
            getMusicStoragePath = { tempDir.absolutePath },
            getSelectedQuality = { "2" },
            getPlayingTrackId = { null },
            getPlayingTrackTitle = { "" },
            getPlayingArtistName = { "" },
            getPlayingFilePath = { null }
        )
        val playlistManager = PlaylistManager(
            scope = scope,
            repository = repo,
            getMusicStoragePath = { tempDir.absolutePath },
            getAccessToken = { "" },
            downloadManager = downloadManager
        )
        return Triple(tempDir, downloadManager, playlistManager)
    }

    private suspend fun waitForDownloadFinish(pm: PlaylistManager) {
        var attempts = 0
        while (pm.activeDownloadProgress != null && attempts < 100) {
            delay(20)
            attempts++
        }
    }

    @Test
    fun reusesSameLocalPlaylistWithoutOverwritingOrDuplicatingTracks() = runBlocking {
        val (tempDir, dm, pm) = createFixture()
        try {
            val hqArtistDir = File(tempDir, "HQ/ArtistA").apply { mkdirs() }
            val file1 = File(hqArtistDir, "ArtistA — Song One.mp3").apply {
                writeBytes("original_content_1".toByteArray())
            }
            val file2 = File(hqArtistDir, "ArtistA — Song Two.mp3").apply {
                writeBytes("original_content_2".toByteArray())
            }
            dm.localTrackResolver.invalidateCache()

            val track1 = FullTrackInfo(
                id = "101",
                title = "Song One",
                artists = listOf(FullArtistInfo(1L, "ArtistA"))
            )
            val track2 = FullTrackInfo(
                id = "102",
                title = "Song Two",
                artists = listOf(FullArtistInfo(1L, "ArtistA"))
            )

            // 1. Первое скачивание «Мне нравится» с 1 треком
            pm.downloadTrackListToLocal(
                title = "Мне нравится",
                trackIds = listOf("101"),
                knownTracks = listOf(track1),
                sourceKey = "likes"
            )
            waitForDownloadFinish(pm)

            assertEquals(1, pm.localPlaylists.size)
            val created = pm.localPlaylists.first()
            assertEquals("Мне нравится", created.title)
            assertEquals("likes", created.sourceKey)
            assertEquals(listOf(file1.absolutePath), created.trackPaths)
            assertEquals("original_content_1", file1.readText())

            // 2. Переименовываем локальный плейлист и повторно скачиваем «Мне нравится» с 2 треками
            pm.renameLocalPlaylist(created.id, "Мои сохранённые лайки")
            pm.downloadTrackListToLocal(
                title = "Мне нравится",
                trackIds = listOf("101", "102"),
                knownTracks = listOf(track1, track2),
                sourceKey = "likes"
            )
            waitForDownloadFinish(pm)

            // Должен обновиться тот же плейлист, без дубликата плейлиста и без дубликата треков
            assertEquals(1, pm.localPlaylists.size)
            val updated = pm.localPlaylists.first()
            assertEquals(created.id, updated.id)
            assertEquals("Мои сохранённые лайки", updated.title)
            assertEquals(listOf(file1.absolutePath, file2.absolutePath), updated.trackPaths)
            assertEquals("original_content_1", file1.readText())
            assertEquals("original_content_2", file2.readText())

            // 3. Пользователь удаляет локальный плейлист (без удаления файлов) и снова скачивает
            pm.deleteLocalPlaylist(updated.id, deleteDownloadedTracks = false)
            assertTrue(pm.localPlaylists.isEmpty())

            pm.downloadTrackListToLocal(
                title = "Мне нравится",
                trackIds = listOf("101", "102"),
                knownTracks = listOf(track1, track2),
                sourceKey = "likes"
            )
            waitForDownloadFinish(pm)

            assertEquals(1, pm.localPlaylists.size)
            val recreated = pm.localPlaylists.first()
            assertNotEquals(created.id, recreated.id)
            assertEquals("Мне нравится", recreated.title)
            assertEquals("likes", recreated.sourceKey)
            assertEquals(listOf(file1.absolutePath, file2.absolutePath), recreated.trackPaths)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}

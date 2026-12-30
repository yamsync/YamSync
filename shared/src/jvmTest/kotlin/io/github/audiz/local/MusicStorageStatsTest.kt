package io.github.audiz.local

import io.github.audiz.collectMusicStorageStats
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MusicStorageStatsTest {

    @Test
    fun aggregatesCategoriesWithoutDeduplicationAndSeparatesServiceFiles() {
        val acc = MusicStorageStatsAccumulator()
        acc.addFile("LQ/Artist/Track.m4a", 6_000_000L)
        acc.addFile("HQ/Artist/Track.flac", 24_000_000L)
        acc.addFile("YamSync\\Other\\Song.mp3", 4_000_000L)
        acc.addFile("YouTube/Band/Clip.opus", 3_000_000L)
        acc.addFile("SoundCloud/DJ/Mix.m4a", 2_000_000L)
        acc.addFile("CustomFolder/Bonus.wav", 1_000_000L)
        acc.addFile("playlists/local_playlists.json", 50_000L)
        acc.addFile("playlists_cache/liked.json", 150_000L)
        acc.addFile(".covers_cache/cover_1.jpg", 300_000L)
        acc.addFile("addons/bundle.json", 20_000L)
        acc.addFile("yamusic.log", 1_000_000L)
        acc.addFile("_logs/yamusic.log.1", 500_000L)
        acc.addFile("_service_mirror/playlists/state.json", 80_000L)

        val stats = acc.build(freeDiskBytes = 100_000_000_000L)
        assertEquals(40_000_000L, stats.totalMusicBytes)
        assertEquals(6, stats.totalTrackCount)
        assertEquals(40_000_000L / 6, stats.averageTrackBytes)
        assertEquals(2_100_000L, stats.cacheAndLogsBytes)
        assertEquals(100_000_000_000L, stats.freeDiskBytes)

        assertEquals(
            listOf(
                MusicStorageCategory.YANDEX_HQ,
                MusicStorageCategory.YANDEX_LQ,
                MusicStorageCategory.YAMSYNC,
                MusicStorageCategory.YOUTUBE,
                MusicStorageCategory.SOUNDCLOUD,
                MusicStorageCategory.OTHER,
            ),
            stats.categories.map { it.category },
        )
        assertEquals(0.6f, stats.categories.first().share, 0.0001f)
    }

    @Test
    fun formatsStorageBytesAcrossUnitsAndBoundaries() {
        assertEquals("0 Б", formatStorageBytes(0L))
        assertEquals("0 Б", formatStorageBytes(-10L))
        assertEquals("512 Б", formatStorageBytes(512L))
        assertEquals("1 КБ", formatStorageBytes(1024L))
        assertEquals("636 КБ", formatStorageBytes(636L * 1024L))
        assertEquals("1 МБ", formatStorageBytes(1024L * 1024L - 1L))
        assertEquals("4 МБ", formatStorageBytes(4L * 1024L * 1024L))
        assertEquals("7,1 МБ", formatStorageBytes(7_444_889L))
        assertEquals("10 МБ", formatStorageBytes(10L * 1024L * 1024L - 10_000L))
        assertEquals("305 МБ", formatStorageBytes(305L * 1024L * 1024L))
        assertEquals("1 ГБ", formatStorageBytes(1024L * 1024L * 1024L - 1L))
        assertEquals("2,5 ГБ", formatStorageBytes((2.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("84 ГБ", formatStorageBytes(84L * 1024L * 1024L * 1024L))
        assertEquals("256 ГБ", formatStorageBytes(256L * 1024L * 1024L * 1024L))
        assertEquals("1 ТБ", formatStorageBytes(1024L * 1024L * 1024L * 1024L - 1L))
        assertEquals("1,5 ТБ", formatStorageBytes((1.5 * 1024 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun formatsRussianTrackCountPlurals() {
        assertEquals("0 треков", formatTracksCount(0))
        assertEquals("1 трек", formatTracksCount(1))
        assertEquals("2 трека", formatTracksCount(2))
        assertEquals("4 трека", formatTracksCount(4))
        assertEquals("5 треков", formatTracksCount(5))
        assertEquals("11 треков", formatTracksCount(11))
        assertEquals("14 треков", formatTracksCount(14))
        assertEquals("21 трек", formatTracksCount(21))
        assertEquals("22 трека", formatTracksCount(22))
        assertEquals("111 треков", formatTracksCount(111))
    }

    @Test
    fun collectsStatsFromRealDirectory() {
        val tempDir = Files.createTempDirectory("music_storage_stats_test").toFile()
        try {
            File(tempDir, "LQ/Band").apply { mkdirs() }.let { dir ->
                File(dir, "Band — Track.m4a").writeBytes(ByteArray(4096))
            }
            File(tempDir, "YouTube/Creator").apply { mkdirs() }.let { dir ->
                File(dir, "Creator — Video.opus").writeBytes(ByteArray(2048))
            }
            File(tempDir, "playlists_cache").apply { mkdirs() }.let { dir ->
                File(dir, "cache.json").writeBytes(ByteArray(1024))
            }

            val stats = collectMusicStorageStats(tempDir.absolutePath)
            assertEquals(6144L, stats.totalMusicBytes)
            assertEquals(2, stats.totalTrackCount)
            assertTrue(stats.cacheAndLogsBytes >= 1024L)
            assertNotNull(stats.freeDiskBytes)
            assertTrue(stats.freeDiskBytes!! > 0L)
            assertEquals(
                listOf(MusicStorageCategory.YANDEX_LQ, MusicStorageCategory.YOUTUBE),
                stats.categories.map { it.category },
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }
}

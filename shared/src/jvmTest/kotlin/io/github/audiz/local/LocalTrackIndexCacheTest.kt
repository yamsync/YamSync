package io.github.audiz.local

import io.github.audiz.hasDownloadedTracks
import io.github.audiz.invalidateLocalTrackScanCache
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.saveTrackFile
import io.github.audiz.scanDownloadedTracks
import io.github.audiz.util.AudioHeaderParser
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalTrackIndexCacheTest {

    @Test
    fun storeReusesParsedMetadataAcrossScansAndRestartsAndReparsesOnlyModifiedFiles() {
        val persistedFiles = HashMap<String, String>()
        var clockMs = 1_000L
        fun newStore() = LocalTrackIndexStore(
            cacheDirProvider = { "/cache_root" },
            readText = { persistedFiles[it] },
            writeText = { path, text -> persistedFiles[path] = text; true },
            nowMs = { clockMs },
            folderTtlMs = 10_000L,
        )

        val stats = listOf(
            AudioFileStat("/music/A/Track 1.mp3", "/music/A/Track 1.mp3", sizeBytes = 1000L, lastModifiedMs = 500L),
            AudioFileStat("/music/B/Tab\tTitle\\Line\n2.flac", "/music/B/Tab\tTitle\\Line\n2.flac", sizeBytes = 2000L, lastModifiedMs = 600L),
        )

        val store1 = newStore()
        var parseCount = 0
        val res1 = store1.resolveBatch("/music", stats) { stat ->
            parseCount++
            CachedAudioMeta(
                sizeBytes = stat.sizeBytes,
                lastModifiedMs = stat.lastModifiedMs,
                title = "Title\t\\$parseCount",
                artist = "Artist\n$parseCount",
                album = "Album $parseCount",
                durationMs = 180_000L + parseCount,
            )
        }
        assertEquals(2, parseCount)
        assertEquals(1, persistedFiles.size)
        assertEquals(180_001L, res1["/music/A/Track 1.mp3"]?.durationMs)

        // Second batch in same process with identical stat -> zero parses.
        parseCount = 0
        store1.resolveBatch("/music", stats) {
            parseCount++
            error("Should not re-parse unchanged files")
        }
        assertEquals(0, parseCount)

        // Simulated restart with fresh store reading persisted TSV -> zero parses and exact escaped values.
        val store2 = newStore()
        val res2 = store2.resolveBatch("/music", stats) {
            parseCount++
            error("Restart should hit persistent disk TSV cache")
        }
        assertEquals(0, parseCount)
        assertEquals("Title\t\\2", res2["/music/B/Tab\tTitle\\Line\n2.flac"]?.title)
        assertEquals("Artist\n2", res2["/music/B/Tab\tTitle\\Line\n2.flac"]?.artist)

        // Modify 1 file's mtime and remove the other -> only the modified file is re-parsed.
        val updatedStats = listOf(
            AudioFileStat("/music/A/Track 1.mp3", "/music/A/Track 1.mp3", sizeBytes = 1000L, lastModifiedMs = 999L),
        )
        val res3 = store2.resolveBatch("/music", updatedStats) { stat ->
            parseCount++
            CachedAudioMeta(stat.sizeBytes, stat.lastModifiedMs, "Updated", "Artist", "", 210_000L)
        }
        assertEquals(1, parseCount)
        assertEquals(210_000L, res3["/music/A/Track 1.mp3"]?.durationMs)

        // Persisted TSV should have pruned the removed file.
        val store3 = newStore()
        val singleLookup = store3.resolveBatch("/music", updatedStats) {
            error("Should hit updated persisted entry")
        }
        assertEquals(1, singleLookup.size)
        assertEquals("Updated", singleLookup["/music/A/Track 1.mp3"]?.title)
    }

    @Test
    fun invalidateFolderSnapshotsClearsTtlWhileKeepingPerFileMetadata() {
        var clockMs = 1_000L
        val store = LocalTrackIndexStore(
            cacheDirProvider = { "" },
            readText = { null },
            writeText = { _, _ -> false },
            nowMs = { clockMs },
            folderTtlMs = 15_000L,
        )
        val sampleTrack = FullTrackInfo(id = "local:/lib/a.mp3", title = "A")
        store.putCachedFolderTracks("/lib", listOf(sampleTrack))
        assertEquals(1, store.getCachedFolderTracks("/lib")?.size)
        assertEquals(true, store.getCachedHasTracks("/lib"))

        val stat = AudioFileStat("/lib/a.mp3", "/lib/a.mp3", 123L, 456L)
        var parses = 0
        store.resolveBatch("/lib", listOf(stat)) {
            parses++
            CachedAudioMeta(123L, 456L, "A", "Art", "", 100_000L)
        }
        assertEquals(1, parses)

        store.invalidateFolderSnapshots("/lib")
        assertEquals(null, store.getCachedFolderTracks("/lib"))
        assertEquals(null, store.getCachedHasTracks("/lib"))

        // File metadata itself is still cached.
        store.resolveBatch("/lib", listOf(stat)) {
            parses++
            error("Unchanged file metadata must survive folder snapshot invalidation")
        }
        assertEquals(1, parses)

        // TTL expiry also drops folder snapshot.
        store.putCachedFolderTracks("/lib", listOf(sampleTrack))
        clockMs += 20_000L
        assertEquals(null, store.getCachedFolderTracks("/lib"))
    }

    @Test
    fun hasDownloadedTracksAndSinglePassParserAndIncrementalResolverWorkEndToEnd() {
        val tempDir = Files.createTempDirectory("local_index_e2e").toFile()
        try {
            assertFalse(hasDownloadedTracks(tempDir.absolutePath))

            // Write a valid minimal WAV file (duration = 1000ms: 16000 bytes / 16000 bytesPerSec).
            val wavFile = File(File(tempDir, "Artist One"), "Artist One — Sample.wav").apply {
                parentFile.mkdirs()
                val payloadSize = 16_000
                val wav = ByteBuffer.allocate(44 + payloadSize).order(ByteOrder.LITTLE_ENDIAN)
                wav.put("RIFF".toByteArray()).putInt(36 + payloadSize).put("WAVEfmt ".toByteArray())
                wav.putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
                wav.put("data".toByteArray()).putInt(payloadSize)
                writeBytes(wav.array())
            }

            // Write a synthetic ID3v2.3 MP3 with TIT2, TPE1, TALB, TLEN.
            val mp3Bytes = buildSyntheticId3Mp3(
                title = "Night Drive",
                artist = "Synthwave Band",
                album = "Midnight",
                tlenMs = 245_000L,
            )
            val mp3File = File(File(tempDir, "Synthwave Band"), "track_raw.mp3").apply {
                parentFile.mkdirs()
                writeBytes(mp3Bytes)
            }

            invalidateLocalTrackScanCache(tempDir.absolutePath)
            assertTrue(hasDownloadedTracks(tempDir.absolutePath))

            val parsedMp3 = AudioHeaderParser.extractAudioMetadata(mp3File)
            assertEquals("Night Drive", parsedMp3.title)
            assertEquals("Synthwave Band", parsedMp3.artist)
            assertEquals("Midnight", parsedMp3.album)
            assertEquals(245_000L, parsedMp3.durationMs)

            val parsedWav = AudioHeaderParser.extractAudioMetadata(wavFile)
            assertEquals(1_000L, parsedWav.durationMs)

            val scanned = scanDownloadedTracks(tempDir.absolutePath)
            assertEquals(2, scanned.size)
            assertEquals(245_000L, scanned.first { it.title == "Night Drive" }.durationMs)
            assertEquals(1_000L, scanned.first { it.title == "Sample" }.durationMs)

            // Test incremental LocalTrackResolver update via saveTrackFile.
            val resolver = LocalTrackResolver { tempDir.absolutePath }
            assertEquals(wavFile.absolutePath, resolver.getDownloadedTrackPath("Artist One", "Sample"))
            assertEquals(null, resolver.getDownloadedTrackPath("New Artist", "Brand New Song"))

            saveTrackFile(
                basePath = tempDir.absolutePath,
                artist = "New Artist",
                fileName = "New Artist — Brand New Song [987654].mp3",
                bytes = mp3Bytes,
            )
            val resolvedById = resolver.getDownloadedTrackPathById("987654")
            assertTrue(resolvedById != null && resolvedById.endsWith("New Artist — Brand New Song [987654].mp3"))
            assertEquals(resolvedById, resolver.findLocalTrackFile("987654", "New Artist", "Brand New Song"))

            saveTrackFile(
                basePath = tempDir.absolutePath,
                artist = "Another Artist",
                fileName = "Another Artist — Plain Track.mp3",
                bytes = mp3Bytes,
            )
            val resolvedByName = resolver.getDownloadedTrackPath("Another Artist", "Plain Track")
            assertTrue(resolvedByName != null && resolvedByName.endsWith("Another Artist — Plain Track.mp3"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun buildSyntheticId3Mp3(
        title: String,
        artist: String,
        album: String,
        tlenMs: Long,
    ): ByteArray {
        fun textFrame(id: String, value: String): ByteArray {
            val payload = byteArrayOf(3) + value.toByteArray(Charsets.UTF_8) // 3 = UTF-8
            val out = ByteArray(10 + payload.size)
            System.arraycopy(id.toByteArray(Charsets.ISO_8859_1), 0, out, 0, 4)
            out[4] = ((payload.size ushr 24) and 0xFF).toByte()
            out[5] = ((payload.size ushr 16) and 0xFF).toByte()
            out[6] = ((payload.size ushr 8) and 0xFF).toByte()
            out[7] = (payload.size and 0xFF).toByte()
            System.arraycopy(payload, 0, out, 10, payload.size)
            return out
        }

        val frames = textFrame("TIT2", title) +
            textFrame("TPE1", artist) +
            textFrame("TALB", album) +
            textFrame("TLEN", tlenMs.toString())
        val tagSize = frames.size
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = 3 // ID3v2.3
        header[6] = ((tagSize ushr 21) and 0x7F).toByte()
        header[7] = ((tagSize ushr 14) and 0x7F).toByte()
        header[8] = ((tagSize ushr 7) and 0x7F).toByte()
        header[9] = (tagSize and 0x7F).toByte()
        return header + frames + ByteArray(256)
    }
}

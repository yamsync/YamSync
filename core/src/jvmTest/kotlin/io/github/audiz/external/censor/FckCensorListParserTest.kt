package io.github.audiz.external.censor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FckCensorListParserTest {

    @Test
    fun parsesListV2StoragesAndMetadata() {
        val raw = """
            {
              "sources": [
                {
                  "tracks": {
                    "100": {
                      "title": "Clean Title",
                      "version": "Original",
                      "coverUri": "avatars.yandex.net/get-music-content/1/2/%%",
                      "durationMs": 215000,
                      "artists": [{"id": 42, "name": "Artist One"}]
                    }
                  },
                  "tracksStorages": [
                    {
                      "urlTemplate": "raw.githubusercontent.com/example/repo/main/tracks/%%",
                      "trackIds": [100, {"id": 200, "durationMs": 180000, "v": 2}],
                      "tracks": {
                        "300": "custom/300.mp3",
                        "400": {"url": "https://cdn.example.org/400.m4a", "v": "5", "durationMs": 95000}
                      }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val catalog = FckCensorListParser.parse(raw)
        assertEquals(4, catalog.audioCount)
        assertEquals("https://raw.githubusercontent.com/example/repo/main/tracks/100", catalog.audioUrlFor("100:999"))
        assertEquals("https://raw.githubusercontent.com/example/repo/main/tracks/200?v=2", catalog.audioUrlFor("200"))
        assertEquals("https://raw.githubusercontent.com/example/repo/main/tracks/custom/300.mp3", catalog.audioUrlFor("300"))
        assertEquals("https://cdn.example.org/400.m4a?v=5", catalog.audioUrlFor("400"))

        val meta100 = catalog.metaFor("100")
        assertEquals("Clean Title", meta100?.title)
        assertEquals("Original", meta100?.version)
        assertEquals(215000L, meta100?.durationMs)
        assertEquals(listOf(TrackOverrideArtist(42L, "Artist One")), meta100?.artists)
        assertEquals(180000L, catalog.metaFor("200")?.durationMs)
        assertEquals(95000L, catalog.metaFor("400")?.durationMs)
    }

    @Test
    fun mergesCatalogsKeepingFirstPriority() {
        val first = FckCensorListParser.parse(
            """{"tracks":{"10":"https://primary.example.com/10.mp3"}}"""
        )
        val second = FckCensorListParser.parse(
            """{"tracks":{"10":"https://secondary.example.com/10.mp3","20":"https://secondary.example.com/20.mp3"}}"""
        )

        val merged = FckCensorListParser.merge(listOf(first, second))
        assertEquals("https://primary.example.com/10.mp3", merged.audioUrlFor("10"))
        assertEquals("https://secondary.example.com/20.mp3", merged.audioUrlFor("20"))
    }

    @Test
    fun rejectsUnsafeOrLocalUrls() {
        assertNull(FckCensorListParser.sanitizeExternalHttpsUrl("http://example.com/1.mp3"))
        assertNull(FckCensorListParser.sanitizeExternalHttpsUrl("file:///etc/passwd"))
        assertNull(FckCensorListParser.sanitizeExternalHttpsUrl("https://localhost/1.mp3"))
        assertNull(FckCensorListParser.sanitizeExternalHttpsUrl("https://127.0.0.1/1.mp3"))
        assertNull(FckCensorListParser.sanitizeExternalHttpsUrl("https://192.168.1.10/1.mp3"))
        assertNull(FckCensorListParser.sanitizeExternalHttpsUrl("https://10.0.0.1/1.mp3"))
        assertNull(FckCensorListParser.sanitizeExternalHttpsUrl("https://user:pass@example.com/1.mp3"))
        assertEquals(
            "https://raw.githubusercontent.com/org/repo/main/list_v2.json",
            FckCensorListParser.sanitizeExternalHttpsUrl("raw.githubusercontent.com/org/repo/main/list_v2.json"),
        )
    }

    @Test
    fun detectsAudioContainerFormats() {
        assertEquals(
            DetectedAudioFormat("mp3", false),
            detectAudioContainerFromHeader("ID3\u0003\u0000\u0000".encodeToByteArray()),
        )
        assertEquals(
            DetectedAudioFormat("mp3", false),
            detectAudioContainerFromHeader(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)),
        )
        assertEquals(
            DetectedAudioFormat("flac", false),
            detectAudioContainerFromHeader("fLaC\u0000\u0000\u0000".encodeToByteArray()),
        )
        assertEquals(
            DetectedAudioFormat("m4a", true),
            detectAudioContainerFromHeader(byteArrayOf(0, 0, 0, 24) + "ftypdash".encodeToByteArray()),
        )
        val regularM4a = detectAudioContainerFromHeader(byteArrayOf(0, 0, 0, 24) + "ftypM4A ".encodeToByteArray())
        assertEquals("m4a", regularM4a.codec)
        assertFalse(regularM4a.isFragmentedMp4)
        assertTrue(detectAudioContainerFromHeader("stypmsdh".encodeToByteArray()).isFragmentedMp4)
    }
}

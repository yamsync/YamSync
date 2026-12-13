package io.github.audiz.external.soundcloud

import io.github.audiz.external.extractSoundCloudTrackId
import io.github.audiz.external.isExternalMediaUrl
import io.github.audiz.external.isSoundCloudTrackId
import io.github.audiz.util.AudioHeaderParser
import io.ktor.client.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SoundCloudClientTest {

    @Test
    fun parsesSearchResponseAndPlacesFullTracksBeforePreviews() {
        val sampleJson = """
            {
              "collection": [
                {
                  "id": 111,
                  "title": "Preview Only",
                  "duration": 30000,
                  "full_duration": 240000,
                  "policy": "SNIP",
                  "artwork_url": "https://i1.sndcdn.com/artworks-1-large.jpg",
                  "user": { "username": "Artist A" },
                  "media": {
                    "transcodings": [
                      {
                        "url": "https://api-v2.soundcloud.com/media/111/stream/progressive",
                        "format": { "protocol": "progressive", "mime_type": "audio/mpeg" }
                      }
                    ]
                  }
                },
                {
                  "id": 222,
                  "title": "Nobody",
                  "duration": 320000,
                  "full_duration": 320000,
                  "policy": "ALLOW",
                  "genre": "Electronic",
                  "artwork_url": "https://i1.sndcdn.com/artworks-2-large.jpg",
                  "user": { "username": "Keep Shelly In Athens" },
                  "media": {
                    "transcodings": [
                      {
                        "url": "https://api-v2.soundcloud.com/media/222/stream/progressive",
                        "format": { "protocol": "progressive", "mime_type": "audio/mpeg" }
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val client = SoundCloudClient { HttpClient() }
        val tracks = client.parseSearchResponse(sampleJson)

        assertEquals(2, tracks.size)
        assertEquals("sc:222", tracks[0].id)
        assertEquals("Nobody", tracks[0].title)
        assertEquals("Keep Shelly In Athens", tracks[0].artists.first().name)
        assertEquals(320_000L, tracks[0].durationMs)
        assertEquals("https://i1.sndcdn.com/artworks-2-t500x500.jpg", tracks[0].coverUri)

        assertEquals("sc:111", tracks[1].id)
        assertEquals("Preview Only (превью)", tracks[1].title)
    }

    @Test
    fun extractsClientIdAndRecognizesSoundCloudIds() {
        assertEquals(
            "a1b2c3d4e5f6g7h8i9j0k1l2m3n4o5p6",
            SoundCloudClient.extractClientIdFromText("""foo({client_id:"a1b2c3d4e5f6g7h8i9j0k1l2m3n4o5p6",bar:1})""")
        )
        assertTrue(isSoundCloudTrackId("sc:222"))
        assertFalse(isSoundCloudTrackId("yt:abc"))
        assertEquals("222", extractSoundCloudTrackId("sc:222"))
        assertNull(extractSoundCloudTrackId("12345"))
        assertTrue(isExternalMediaUrl("https://cf-media.sndcdn.com/abc.mp3"))
        assertTrue(isExternalMediaUrl("sc-hls:222"))
    }

    @Test
    fun parsesManifestDurationPatchesMvhdAndReadsFragmentedMp4Duration() {
        val client = SoundCloudClient { HttpClient() }
        val m3u8 = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXTINF:10.007800,
            https://example.com/data000.m4s
            #EXTINF:5.500000,
            https://example.com/data001.m4s
        """.trimIndent()
        assertEquals(15_507L, client.parseManifestDurationMs(m3u8))

        fun mp4Box(type: String, payload: ByteArray): ByteArray {
            val baos = ByteArrayOutputStream()
            val dos = DataOutputStream(baos)
            dos.writeInt(8 + payload.size)
            dos.writeBytes(type)
            dos.write(payload)
            return baos.toByteArray()
        }

        val ftyp = mp4Box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A ".encodeToByteArray())
        val mvhdPayload = ByteArrayOutputStream().apply {
            val dos = DataOutputStream(this)
            dos.writeInt(0) // version 0 + flags
            dos.writeInt(0) // creation
            dos.writeInt(0) // modification
            dos.writeInt(1000) // timescale = 1000
            dos.writeInt(0) // duration = 0 (fragmented MP4)
            dos.write(ByteArray(80))
        }.toByteArray()
        val mdhdPayload = ByteArrayOutputStream().apply {
            val dos = DataOutputStream(this)
            dos.writeInt(0) // version 0 + flags
            dos.writeInt(0)
            dos.writeInt(0)
            dos.writeInt(44100) // timescale = 44100
            dos.writeInt(0) // duration = 0
            dos.writeInt(0)
        }.toByteArray()
        val trak = mp4Box("trak", mp4Box("mdia", mp4Box("mdhd", mdhdPayload)))
        val moov = mp4Box("moov", mp4Box("mvhd", mvhdPayload) + trak)

        // Fragment 1: tfdt = 0, duration = 441000 samples (10.0s)
        val moof1 = mp4Box(
            "moof",
            mp4Box(
                "traf",
                mp4Box("tfdt", ByteArrayOutputStream().apply {
                    DataOutputStream(this).apply { writeInt(0); writeInt(0) }
                }.toByteArray()) +
                    mp4Box("trun", ByteArrayOutputStream().apply {
                        DataOutputStream(this).apply { writeInt(0x000100); writeInt(1); writeInt(441000) }
                    }.toByteArray())
            )
        )
        // Fragment 2: tfdt = 441000 (10.0s), duration = 242550 samples (5.5s) -> total 15.5s = 15500ms
        val tfdtPayload = ByteArrayOutputStream().apply {
            val dos = DataOutputStream(this)
            dos.writeInt(0) // version 0
            dos.writeInt(441000) // 10s
        }.toByteArray()
        val trunPayload = ByteArrayOutputStream().apply {
            val dos = DataOutputStream(this)
            dos.writeInt(0x000100) // sample_duration_present
            dos.writeInt(2) // 2 samples
            dos.writeInt(121275)
            dos.writeInt(121275)
        }.toByteArray()
        val moof2 = mp4Box("moof", mp4Box("traf", mp4Box("tfdt", tfdtPayload) + mp4Box("trun", trunPayload)))
        val mdat = mp4Box("mdat", ByteArray(16))

        val fmp4Bytes = ftyp + moov + moof1 + mdat + moof2 + mdat
        val tempFile = File.createTempFile("sc_fmp4_test", ".m4a")
        try {
            tempFile.writeBytes(fmp4Bytes)
            assertEquals(15_500L, AudioHeaderParser.getExactM4aDurationMs(tempFile))

            val patched = fmp4Bytes.copyOf()
            client.patchEmptyMp4MvhdDuration(patched, 15_507L)
            tempFile.writeBytes(patched)
            assertEquals(15_507L, AudioHeaderParser.getExactM4aDurationMs(tempFile))
        } finally {
            tempFile.delete()
        }
    }
}

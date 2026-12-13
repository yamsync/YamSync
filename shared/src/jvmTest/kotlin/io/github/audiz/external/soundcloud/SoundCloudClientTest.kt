package io.github.audiz.external.soundcloud

import io.github.audiz.external.extractSoundCloudTrackId
import io.github.audiz.external.isExternalMediaUrl
import io.github.audiz.external.isSoundCloudTrackId
import io.ktor.client.*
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
}

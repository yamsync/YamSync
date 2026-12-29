package io.github.audiz.external.youtube

import io.github.audiz.external.defaultYouTubeCoverUrl
import io.github.audiz.external.resolveTrackCoverUri
import io.github.audiz.network.ProxySettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YouTubeGatewayClientTest {

    @Test
    fun gatewayRoutesMetaRangeSearchRadioAndReleasesWithBearerAuth() = runBlocking {
        val seenAuthHeaders = mutableListOf<String?>()
        val seenRangeHeaders = mutableListOf<String?>()

        val mockEngine = MockEngine { req ->
            seenAuthHeaders.add(req.headers[HttpHeaders.Authorization])
            val path = req.url.encodedPath
            when {
                path == "/api/yt/health" -> respond(
                    content = """{"ok":true,"protocol_version":1,"play_ready":4,"api_ready":3,"total_slots":7}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                path == "/api/yt/meta/Ztk59Jn624M" -> respond(
                    content = """{"video_id":"Ztk59Jn624M","title":"Push It","total_size":4096000,"content_type":"audio/mp4","codec":"aac","bitrate_kbps":128,"duration_ms":242000,"loudness_db":-2.4,"etag":"\"Ztk59Jn624M-140-4096000\""}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                path == "/api/yt/stream/Ztk59Jn624M" -> {
                    seenRangeHeaders.add(req.headers[HttpHeaders.Range])
                    respond(
                        content = byteArrayOf(1, 2, 3, 4),
                        status = HttpStatusCode.PartialContent,
                        headers = headersOf(
                            HttpHeaders.ContentType to listOf("audio/mp4"),
                            HttpHeaders.ContentRange to listOf("bytes 0-3/4096000"),
                        ),
                    )
                }
                path == "/api/yt/search" -> respond(
                    content = """{"query":"Garbage","artists":[{"browse_id":"UCgarbage123456","name":"Garbage","subtitle":"Artist"}],"collections":[{"browse_id":"MPREb_v20","title":"Version 2.0","subtitle":"Album • 1998","release_type":"album","year":1998}],"tracks":[{"video_id":"Ztk59Jn624M","title":"Push It","artists":[{"browse_id":"UCgarbage123456","name":"Garbage"}],"album_title":"Version 2.0","duration_ms":242000,"cover_url":"https://lh3.googleusercontent.com/cover=w600-h600-l90-rj"}]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                path == "/api/yt/radio" -> respond(
                    content = """{"seed_video_id":"Ztk59Jn624M","tracks":[{"video_id":"abc12345678","title":"Stupid Girl","artists":[{"browse_id":"UCgarbage123456","name":"Garbage"}],"duration_ms":258000}]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                path == "/api/yt/artist/UCgarbage123456/releases" -> respond(
                    content = """{"browse_id":"UCgarbage123456","artist_name":"Garbage","releases":[{"browse_id":"MPREb_ngnm","title":"No Gods No Masters","release_type":"album","year":2021,"artists":["Garbage"]}],"similar_artists":[{"browse_id":"UCcardigans123","name":"The Cardigans"}]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
                else -> respond("not found", HttpStatusCode.NotFound)
            }
        }

        val mockHttp = HttpClient(mockEngine)
        val settings = ProxySettings(
            youtubeGatewayUrl = "127.0.0.1:20810/",
            youtubeGatewayToken = "tok-secret",
        )
        assertEquals("http://127.0.0.1:20810", settings.normalizedGatewayUrl())

        val client = YouTubeMusicClient(
            getHttpClient = { error("external proxy client must not be used when gateway is configured") },
            getProxySettings = { settings },
            gatewayHttpClient = { mockHttp },
        )

        assertTrue(client.probeReachable())
        val meta = client.getTrackStreamMeta("yt:Ztk59Jn624M")
        assertEquals("http://127.0.0.1:20810/api/yt/stream/Ztk59Jn624M", meta.directUrl)
        assertEquals(4096000L, meta.totalSizeBytes)
        assertEquals("aac", meta.codec)
        assertEquals<Double?>(-2.4, meta.loudnessDb)
        assertTrue(client.isGatewayStreamUrl(meta.directUrl))

        val chunk = client.fetchGatewayRange(meta.directUrl, 0L, 3L)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), chunk)
        assertEquals<List<String?>>(listOf("bytes=0-3"), seenRangeHeaders)

        val catalog = client.searchCatalog("Garbage")
        assertEquals(3, catalog.items.size)
        assertEquals("artist", catalog.items[0].type)
        assertEquals("playlist", catalog.items[1].type)
        assertEquals("track", catalog.items[2].type)

        val radio = client.getRadioTracks("Ztk59Jn624M", limit = 10)
        assertEquals(1, radio.size)
        assertEquals("yt:abc12345678", radio[0].id)

        val releases = client.getArtistReleases("yt:artist:UCgarbage123456", "Garbage", 2020)
        assertEquals(1, releases.releases.size)
        assertEquals("No Gods No Masters", releases.releases[0].title)
        assertEquals(listOf("The Cardigans" to "UCcardigans123"), releases.similarArtists)

        assertTrue(seenAuthHeaders.all { it == "Bearer tok-secret" })
        mockHttp.close()
    }

    @Test
    fun parsesYtDlpSingleJsonOutput() {
        val sample = """
            {
              "url": "https://rr1.googlevideo.com/videoplayback?itag=140",
              "ext": "m4a",
              "acodec": "mp4a.40.2",
              "abr": 129.4,
              "filesize": 3456789,
              "duration": 215.5,
              "http_headers": {
                "User-Agent": "Mozilla/5.0 TestAgent"
              }
            }
        """.trimIndent()
        val parsed = YtDlpOutputParser.parseJson(sample)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=140", parsed.url)
        assertEquals("aac", parsed.codec)
        assertEquals(129, parsed.bitrateKbps)
        assertEquals(3456789L, parsed.contentLengthBytes)
        assertEquals(215_500L, parsed.durationMs)
        assertEquals("Mozilla/5.0 TestAgent", parsed.userAgent)
    }

    @Test
    fun resolvesDefaultYouTubeCoverUrlOnlyForValidTrackIds() {
        assertEquals(
            "https://i.ytimg.com/vi/PJC0mHMC5fI/mqdefault.jpg",
            defaultYouTubeCoverUrl("yt:PJC0mHMC5fI"),
        )
        assertEquals(
            "https://i.ytimg.com/vi/-0OhRQCx2f0/mqdefault.jpg",
            defaultYouTubeCoverUrl("yt:-0OhRQCx2f0:extra"),
        )
        assertNull(defaultYouTubeCoverUrl("yt:artist:UC123456"))
        assertNull(defaultYouTubeCoverUrl("yt:browse:MPREb_123"))
        assertNull(defaultYouTubeCoverUrl("12345678"))
        assertNull(defaultYouTubeCoverUrl("local:/music/a.mp3"))
        assertNull(defaultYouTubeCoverUrl("sc:987654"))
        assertNull(defaultYouTubeCoverUrl(null))

        assertEquals(
            "https://yt3.googleusercontent.com/custom=w600-h600-l90-rj",
            resolveTrackCoverUri("https://yt3.googleusercontent.com/custom=w600-h600-l90-rj", "yt:PJC0mHMC5fI"),
        )
        assertEquals(
            "https://i.ytimg.com/vi/PJC0mHMC5fI/mqdefault.jpg",
            resolveTrackCoverUri("   ", "yt:PJC0mHMC5fI"),
        )
    }
}

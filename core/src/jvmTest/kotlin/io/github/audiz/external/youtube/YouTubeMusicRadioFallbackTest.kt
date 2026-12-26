package io.github.audiz.external.youtube

import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class YouTubeMusicRadioFallbackTest {

    @Test
    fun radioUsesOnlyWebRemixOmitsVisitorDataAndRetriesOnceOn403() = runBlocking {
        val sampleTrackJson = """
            {
              "responseContext": { "visitorData": "stale-visitor-token" },
              "contents": {
                "playlistPanelVideoRenderer": {
                  "videoId": "abc12345678",
                  "title": { "simpleText": "Next Song" },
                  "longBylineText": { "runs": [ { "text": "Artist Name" } ] },
                  "lengthText": { "simpleText": "3:00" }
                }
              }
            }
        """.trimIndent()
        val calls = mutableListOf<String>()
        val sawVisitorHeader = mutableListOf<Boolean>()
        val sawVisitorBody = mutableListOf<Boolean>()
        var failFirstCallWith403 = true
        var returnEmpty = false
        var rotatedCount = 0

        val httpClient = HttpClient(OkHttp) {
            engine {
                config {
                    addInterceptor { chain ->
                        val req = chain.request()
                        val clientNum = req.header("X-YouTube-Client-Name").orEmpty()
                        calls.add(clientNum)
                        sawVisitorHeader.add(req.header("X-Goog-Visitor-Id") != null)
                        val bodyBuf = Buffer()
                        req.body?.writeTo(bodyBuf)
                        sawVisitorBody.add("visitorData" in bodyBuf.readUtf8())

                        val (code, body) = when {
                            returnEmpty -> 200 to """{"responseContext":{},"contents":{}}"""
                            failFirstCallWith403 -> {
                                failFirstCallWith403 = false
                                403 to "<title>Sorry...</title>"
                            }
                            else -> 200 to sampleTrackJson
                        }
                        val contentType = if (body.startsWith("{")) "application/json" else "text/html"
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(code)
                            .message(if (code == 200) "OK" else "Forbidden")
                            .body(body.toResponseBody(contentType.toMediaType()))
                            .build()
                    }
                }
            }
        }

        try {
            val client = YouTubeMusicClient(
                getHttpClient = { httpClient },
                onRotatePlaybackConnection = { rotatedCount++ },
            )
            assertEquals(
                listOf(YouTubeMusicClient.RadioClientKind.WEB_REMIX),
                client.currentRadioClientOrder(),
            )

            val first = client.getRadioTracks("seed0000001", limit = 5)
            assertEquals(1, first.size)
            assertEquals(listOf("67", "67"), calls)
            assertEquals(1, rotatedCount)
            assertTrue(sawVisitorHeader.none { it })
            assertTrue(sawVisitorBody.none { it })

            calls.clear()
            returnEmpty = true
            val error = assertFailsWith<Exception> {
                client.getRadioTracks("seed0000002", limit = 5)
            }
            val msg = error.message.orEmpty()
            assertEquals(listOf("67"), calls)
            assertTrue("WEB_REMIX: HTTP 200 (0 треков" in msg, "Expected WEB_REMIX empty-200 detail in: $msg")
            assertTrue("WEB:" !in msg && "IOS:" !in msg, "Unexpected WEB/IOS fallback in: $msg")
        } finally {
            httpClient.close()
        }
    }
}

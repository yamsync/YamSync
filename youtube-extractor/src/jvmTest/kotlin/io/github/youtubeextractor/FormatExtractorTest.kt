package io.github.youtubeextractor

import io.github.youtubeextractor.api.AudioCodec
import io.github.youtubeextractor.api.StreamProtocol
import io.github.youtubeextractor.innertube.FormatExtractor
import io.github.youtubeextractor.innertube.UrlQueryUtils
import io.github.youtubeextractor.innertube.YouTubeClientProfiles
import io.github.youtubeextractor.jsc.ChallengeSolveResult
import io.github.youtubeextractor.jsc.JsChallengeSolver
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FormatExtractorTest {

    @Test
    fun parsesAndUpdatesQueryAndManifestUrls() {
        val parsed = UrlQueryUtils.parseFormUrlEncoded("s=ab%2Bc&sp=sig&url=https%3A%2F%2Fexample.com%2Fwatch%3Fn%3DoldN%26itag%3D140")
        assertEquals("ab+c", parsed["s"]?.firstOrNull())
        assertEquals("sig", parsed["sp"]?.firstOrNull())
        assertEquals("https://example.com/watch?n=oldN&itag=140", parsed["url"]?.firstOrNull())

        val updated = UrlQueryUtils.upsertQueryParam("https://example.com/videoplayback?n=oldN&itag=140", "n", "newN/1")
        assertEquals("oldN", UrlQueryUtils.extractQueryParam("https://example.com/videoplayback?n=oldN&itag=140", "n"))
        assertEquals("newN/1", UrlQueryUtils.extractQueryParam(updated, "n"))
        assertEquals("140", UrlQueryUtils.extractQueryParam(updated, "itag"))

        val manifest = "https://manifest.googlevideo.com/api/manifest/hls_variant/n/oldNVal/itag/0/file/index.m3u8"
        assertEquals("oldNVal", UrlQueryUtils.extractManifestNChallenge(manifest))
        assertEquals(
            "https://manifest.googlevideo.com/api/manifest/hls_variant/n/newNVal/itag/0/file/index.m3u8",
            UrlQueryUtils.replaceManifestNChallenge(manifest, "newNVal"),
        )
        assertNull(UrlQueryUtils.extractManifestNChallenge("https://example.com/index.m3u8"))
    }

    @Test
    fun extractsCipheredAndDirectFormatsAndAppliesSolvedParams() = runBlocking {
        val fakeSolver = object : JsChallengeSolver {
            override suspend fun solve(
                playerUrl: String,
                loadPlayerCode: suspend () -> String,
                nChallenges: Collection<String>,
                sigChallenges: Collection<String>,
            ): ChallengeSolveResult {
                return ChallengeSolveResult(
                    nSolutions = nChallenges.associateWith { "SOLVED_$it" },
                    sigSolutions = sigChallenges.associateWith { it.reversed() },
                )
            }

            override fun close() = Unit
        }

        val playerJson = """
            {
              "videoDetails": {
                "title": "Test Track",
                "lengthSeconds": "215"
              },
              "playerConfig": {
                "audioConfig": {
                  "loudnessDb": 4.25
                }
              },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "itag": 140,
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 128000,
                    "contentLength": "3456789",
                    "signatureCipher": "s=ABCD123&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fn%3DnRaw1%26itag%3D140"
                  },
                  {
                    "itag": 251,
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "bitrate": 160000,
                    "contentLength": "4000000",
                    "url": "https://rr1.googlevideo.com/videoplayback?n=nRaw2&itag=251"
                  },
                  {
                    "itag": 137,
                    "mimeType": "video/mp4; codecs=\"avc1.640028\"",
                    "bitrate": 2500000,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=137"
                  }
                ]
              }
            }
        """.trimIndent()

        val root = Json.parseToJsonElement(playerJson).jsonObject
        val extractor = FormatExtractor(fakeSolver)
        val details = extractor.extractVideoDetails(root)
        assertEquals("Test Track", details.title)
        assertEquals(215_000L, details.durationMs)
        assertEquals(4.25, details.loudnessDb)

        val streams = extractor.extractAudioStreams(
            playerResponse = root,
            profile = YouTubeClientProfiles.all.getValue("tv_samsung"),
            playerUrl = "https://www.youtube.com/s/player/12345678/player_ias.vflset/en_US/base.js",
            loadPlayerCode = { "" },
            poToken = "TEST_POT",
        )

        assertEquals(2, streams.size)
        val aac = streams.first { it.itag == 140 }
        assertEquals(AudioCodec.AAC, aac.codec)
        assertEquals(128, aac.bitrateKbps)
        assertEquals(3456789L, aac.contentLengthBytes)
        assertEquals(StreamProtocol.HTTPS, aac.protocol)
        assertEquals("321DCBA", UrlQueryUtils.extractQueryParam(aac.url, "sig"))
        assertEquals("SOLVED_nRaw1", UrlQueryUtils.extractQueryParam(aac.url, "n"))
        assertEquals("TEST_POT", UrlQueryUtils.extractQueryParam(aac.url, "pot"))
        assertTrue(aac.poTokenApplied)
        assertEquals(4.25, aac.loudnessDb)

        val opus = streams.first { it.itag == 251 }
        assertEquals(AudioCodec.OPUS, opus.codec)
        assertEquals("SOLVED_nRaw2", UrlQueryUtils.extractQueryParam(opus.url, "n"))
    }

    @Test
    fun convertsAbsoluteVisionOsLoudnessToRelativeAndPrefersFormatLoudness() = runBlocking {
        val fakeSolver = object : JsChallengeSolver {
            override suspend fun solve(
                playerUrl: String,
                loadPlayerCode: suspend () -> String,
                nChallenges: Collection<String>,
                sigChallenges: Collection<String>,
            ): ChallengeSolveResult = ChallengeSolveResult(emptyMap(), emptyMap())

            override fun close() = Unit
        }

        val playerJson = """
            {
              "videoDetails": {
                "title": "It Must Have Been Love",
                "lengthSeconds": "258"
              },
              "playerConfig": {
                "audioConfig": {
                  "perceptualLoudnessDb": -10.8,
                  "enablePerFormatLoudness": true,
                  "trackAbsoluteLoudnessLkfs": -10.8,
                  "loudnessTargetLkfs": -14
                }
              },
              "streamingData": {
                "adaptiveFormats": [
                  {
                    "itag": 140,
                    "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"",
                    "averageBitrate": 129000,
                    "contentLength": "4100000",
                    "loudnessDb": 3.2,
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=140"
                  },
                  {
                    "itag": 251,
                    "mimeType": "audio/webm; codecs=\"opus\"",
                    "averageBitrate": 160000,
                    "contentLength": "5000000",
                    "url": "https://rr1.googlevideo.com/videoplayback?itag=251"
                  }
                ]
              }
            }
        """.trimIndent()

        val root = Json.parseToJsonElement(playerJson).jsonObject
        val extractor = FormatExtractor(fakeSolver)
        val details = extractor.extractVideoDetails(root)
        assertTrue(kotlin.math.abs((details.loudnessDb ?: 0.0) - 3.2) < 0.001)

        val streams = extractor.extractAudioStreams(
            playerResponse = root,
            profile = YouTubeClientProfiles.all.getValue("visionos"),
            playerUrl = null,
            loadPlayerCode = { "" },
            poToken = null,
        )

        val aac = streams.first { it.itag == 140 }
        assertTrue(kotlin.math.abs((aac.loudnessDb ?: 0.0) - 3.2) < 0.001)

        val opus = streams.first { it.itag == 251 }
        assertTrue(kotlin.math.abs((opus.loudnessDb ?: 0.0) - 3.2) < 0.001)
    }
}

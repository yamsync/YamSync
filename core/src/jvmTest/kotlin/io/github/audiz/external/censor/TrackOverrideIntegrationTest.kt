package io.github.audiz.external.censor

import io.github.audiz.api.ApiSessionContext
import io.github.audiz.api.MediaStreamClient
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrackOverrideIntegrationTest {

    private class FakeOverrideProvider(
        override var isEnabled: Boolean,
        private val catalog: TrackOverrideCatalog,
    ) : TrackOverrideProvider {
        private val knownUrls = catalog.audioUrls.values.toHashSet()

        override fun resolveAudioUrl(trackId: String): String? =
            if (isEnabled) catalog.audioUrlFor(trackId) else null

        override fun resolveTrackMeta(trackId: String): TrackOverrideMeta? =
            if (isEnabled) catalog.metaFor(trackId) else null

        override fun isKnownOverrideUrl(url: String): Boolean =
            isEnabled && url in knownUrls
    }

    @Test
    fun streamMetaRangeAndDownloadUseExternalClientWithoutYandexAuthHeaders() = runBlocking {
        val fakeMp3 = ByteArray(4096) { i -> (i and 0xFF).toByte() }.apply {
            this[0] = 'I'.code.toByte()
            this[1] = 'D'.code.toByte()
            this[2] = '3'.code.toByte()
            this[3] = 3
        }
        val overrideUrl = "https://cdn.example.org/tracks/777"
        val externalRequests = mutableListOf<Pair<String, Headers>>()

        val externalClient = HttpClient(MockEngine { request ->
            externalRequests.add(request.url.toString() to request.headers)
            val range = request.headers[HttpHeaders.Range]
            if (range != null && range.startsWith("bytes=")) {
                val parts = range.removePrefix("bytes=").split("-")
                val start = parts[0].toInt()
                val end = parts[1].toInt().coerceAtMost(fakeMp3.lastIndex)
                val slice = fakeMp3.copyOfRange(start, end + 1)
                respond(
                    content = slice,
                    status = HttpStatusCode.PartialContent,
                    headers = headersOf(
                        HttpHeaders.ContentRange, "bytes $start-$end/${fakeMp3.size}",
                    ),
                )
            } else {
                respond(
                    content = fakeMp3,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentLength, fakeMp3.size.toString()),
                )
            }
        })

        val context = ApiSessionContext().apply { updateAccessToken("secret_yandex_token") }
        val mediaClient = MediaStreamClient(
            context = context,
            getExternalClient = { externalClient },
        )
        val catalog = TrackOverrideCatalog(audioUrls = mapOf("777" to overrideUrl))
        val provider = FakeOverrideProvider(isEnabled = true, catalog = catalog)
        mediaClient.updateTrackOverrideProvider(provider)

        val meta = mediaClient.getTrackStreamMeta("777:99999", quality = "2")
        assertEquals(overrideUrl, meta.directUrl)
        assertEquals("mp3", meta.codec)
        assertEquals(fakeMp3.size.toLong(), meta.totalSizeBytes)
        assertEquals(0, meta.aesKey.size)
        assertTrue(meta.isExternalOverride)

        val chunk = mediaClient.fetchEncryptedRange(meta.directUrl, 100L, 199L)
        assertContentEquals(fakeMp3.copyOfRange(100, 200), chunk)

        val downloaded = mediaClient.downloadTrackAudio("777:99999", quality = "2")
        assertEquals("mp3", downloaded.codec)
        assertTrue(downloaded.isExternalOverride)
        assertContentEquals(fakeMp3, downloaded.result)

        val batch = mediaClient.getBatchTrackDownloadInfo(listOf("777:99999"), quality = "1")
        val batchInfo = batch["777"]!!
        assertEquals(overrideUrl, batchInfo.url)
        assertEquals("", batchInfo.key)
        val batchAudio = mediaClient.downloadTrackAudioFromInfo(batchInfo)
        assertEquals("mp3", batchAudio.codec)
        assertContentEquals(fakeMp3, batchAudio.result)

        assertTrue(externalRequests.size >= 4)
        for ((url, headers) in externalRequests) {
            assertEquals(overrideUrl, url)
            assertFalse(headers.contains(HttpHeaders.Authorization))
            assertFalse(headers.contains(HttpHeaders.Cookie))
        }

        externalClient.close()
    }

    @Test
    fun disabledProviderDoesNotCallExternalClient() = runBlocking {
        var externalCalls = 0
        var standardClientCalls = 0
        val externalClient = HttpClient(MockEngine {
            externalCalls++
            respond("ok", HttpStatusCode.OK)
        })
        val standardClient = HttpClient(MockEngine {
            standardClientCalls++
            respond("Unauthorized", HttpStatusCode.Unauthorized)
        })
        val mediaClient = MediaStreamClient(
            context = ApiSessionContext(initialClient = standardClient),
            getExternalClient = { externalClient },
        )
        val catalog = TrackOverrideCatalog(audioUrls = mapOf("777" to "https://cdn.example.org/tracks/777"))
        mediaClient.updateTrackOverrideProvider(FakeOverrideProvider(isEnabled = false, catalog = catalog))

        assertFalse(mediaClient.hasTrackOverride("777"))
        assertFails {
            mediaClient.getTrackStreamMeta("777")
        }
        assertEquals(0, externalCalls)
        assertTrue(standardClientCalls <= 1)
        externalClient.close()
        standardClient.close()
    }

    @Test
    fun failedOverrideFallsBackWithoutReturningCorruptMeta() = runBlocking {
        var externalCalls = 0
        val externalClient = HttpClient(MockEngine {
            externalCalls++
            respond("Not Found", HttpStatusCode.NotFound)
        })
        val standardClient = HttpClient(MockEngine {
            respond("Unauthorized", HttpStatusCode.Unauthorized)
        })
        val mediaClient = MediaStreamClient(
            context = ApiSessionContext(initialClient = standardClient),
            getExternalClient = { externalClient },
        )
        val catalog = TrackOverrideCatalog(audioUrls = mapOf("777" to "https://cdn.example.org/tracks/777"))
        mediaClient.updateTrackOverrideProvider(FakeOverrideProvider(isEnabled = true, catalog = catalog))

        assertFails {
            mediaClient.getTrackStreamMeta("777")
        }
        assertEquals(1, externalCalls)
        externalClient.close()
        standardClient.close()
    }

    @Test
    fun applyTrackOverrideRevivesUnavailableTrackAndIgnoresExternalOrLocalIds() {
        val catalog = TrackOverrideCatalog(
            audioUrls = mapOf("555" to "https://cdn.example.org/555"),
            trackMeta = mapOf(
                "555" to TrackOverrideMeta(
                    title = "Uncensored Title",
                    version = "Explicit",
                    artists = listOf(TrackOverrideArtist(10L, "Real Artist")),
                    coverUri = "avatars.yandex.net/get-music-content/1/2/%%",
                    durationMs = 200_000L,
                )
            ),
        )
        val enabledProvider = FakeOverrideProvider(isEnabled = true, catalog = catalog)
        val disabledProvider = FakeOverrideProvider(isEnabled = false, catalog = catalog)

        val unavailableTrack = FullTrackInfo(
            id = "555:1234",
            title = "Censored ***",
            available = false,
            durationMs = 190_000L,
            artists = listOf(FullArtistInfo(id = 1L, name = "Old Artist")),
        )

        val unchanged = unavailableTrack.applyTrackOverride(disabledProvider)
        assertFalse(unchanged.available)
        assertEquals("Censored ***", unchanged.title)

        val updated = unavailableTrack.applyTrackOverride(enabledProvider)
        assertTrue(updated.available)
        assertEquals("Uncensored Title", updated.title)
        assertEquals("Explicit", updated.version)
        assertEquals(200_000L, updated.durationMs)
        assertEquals("Real Artist", updated.artists.single().name)
        assertEquals("avatars.yandex.net/get-music-content/1/2/%%", updated.coverUri)

        val localTrack = FullTrackInfo(id = "local:/music/555.mp3", title = "Local", available = true)
        assertEquals(localTrack, localTrack.applyTrackOverride(enabledProvider))

        val ytTrack = FullTrackInfo(id = "yt:555", title = "YT", available = true)
        assertEquals(ytTrack, ytTrack.applyTrackOverride(enabledProvider))
    }
}

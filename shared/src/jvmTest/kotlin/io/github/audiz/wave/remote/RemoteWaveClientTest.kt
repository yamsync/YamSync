package io.github.audiz.wave.remote

import com.sun.net.httpserver.HttpServer
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackEndReason
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.sync.RecSysActivationTicket
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.RemoteTrackMetadataEnricher
import io.github.audiz.wave.microai.ArtistCatalogGateway
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.LocalTrackCatalog
import io.github.audiz.wave.microai.PersonalPack
import io.github.audiz.wave.microai.PersonalPackStore
import io.github.audiz.wave.microai.SeedCatalog
import io.github.audiz.wave.microai.WavePoolArm
import io.github.audiz.wave.microai.WaveSwitchbackController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteWaveClientTest {

    private fun resolveResourceFile(name: String): File {
        val candidates = listOf(
            File("src/commonMain/composeResources/files/$name"),
            File("shared/src/commonMain/composeResources/files/$name"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("$name not found in ${candidates.map { it.absolutePath }}")
    }

    private fun rawDeflate(input: ByteArray): ByteArray {
        if (input.isEmpty()) return ByteArray(0)
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }

    private fun buildSyntheticPersonalPack(
        version: Int = 2,
        basisEpoch: Int = 2,
        artistName: String = "Enigma",
        artistYmId: Int = 142,
        trackTitle: String = "Return to Innocence",
        trackYmId: Int = 777123,
        trackYtId: String = "Rk_sAHh9s08",
    ): ByteArray {
        val stringsRaw = "$artistName\n$trackTitle".encodeToByteArray()
        val stringsDeflated = rawDeflate(stringsRaw)
        val total = 36 + 6 + 51 + stringsDeflated.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('Y'.code.toByte())
        buf.put('P'.code.toByte())
        buf.put('P'.code.toByte())
        buf.put(1.toByte())
        buf.putInt(version)
        buf.putInt(basisEpoch)
        buf.putInt(1)
        buf.putInt(1)
        buf.putInt(0)
        buf.putInt(stringsRaw.size)
        buf.putInt(stringsDeflated.size)
        buf.putInt(0)

        buf.putInt(artistYmId)
        buf.put(3.toByte())
        buf.put(90.toByte())

        buf.putShort(0)
        buf.putInt(trackYmId)
        buf.put(SeedCatalog.packYtVideoId9b(trackYtId))
        buf.putShort(257)
        buf.put(93.toByte())
        val flags = PersonalPack.FLAG_HAS_YM or PersonalPack.FLAG_HAS_YT or PersonalPack.FLAG_YM_AVAILABLE
        buf.put(flags.toByte())
        val vec = ByteArray(32) { i -> if (i == 0) 120 else if (i == 1) 40 else 0 }
        buf.put(vec)
        buf.put(stringsDeflated)
        return buf.array()
    }

    @Test
    fun `activation ticket parses deep-link and bare payload while rejecting invalid schemes`() {
        val payload = """{"e":"https://edge.example.com/","c":"code_abc_123"}""".encodeToByteArray()
        val encoded = RemoteBase64.encodeUrlNoPad(payload)
        val uri = "yamsync://recsys?t=$encoded"

        val parsedUri = RecSysActivationTicket.parse(uri)
        assertNotNull(parsedUri)
        assertEquals("https://edge.example.com", parsedUri.apiBaseUrl)
        assertEquals("code_abc_123", parsedUri.oneTimeCode)
        assertEquals(uri, parsedUri.toUri())

        val parsedBare = RecSysActivationTicket.parse(" `$encoded` ")
        assertNotNull(parsedBare)
        assertEquals("https://edge.example.com", parsedBare.apiBaseUrl)
        assertEquals("code_abc_123", parsedBare.oneTimeCode)

        val badScheme = RemoteBase64.encodeUrlNoPad("""{"e":"javascript:alert(1)","c":"abc"}""".encodeToByteArray())
        assertNull(RecSysActivationTicket.parse("yamsync://recsys?t=$badScheme"))
        assertNull(RecSysActivationTicket.parse("not-a-valid-ticket"))
    }

    @Test
    fun `personal pack binary parses cleanly, decodes normalized track vector and integrates with LocalTrackCatalog`() {
        val map = ArtistVectorMap.parse(resolveResourceFile("artist_vectors.bin").readBytes())
        val packBytes = buildSyntheticPersonalPack(basisEpoch = map.basisEpoch)
        val pack = PersonalPack.parse(packBytes)

        assertEquals(map.basisEpoch, pack.basisEpoch)
        assertEquals(1, pack.trackCount)
        assertEquals(1, pack.artistCount)

        val entry = pack.entryAt(0)
        assertEquals("Enigma", entry.artistName)
        assertEquals("Return to Innocence", entry.title)
        assertEquals(777123L, entry.ymTrackId)
        assertEquals("Rk_sAHh9s08", entry.ytVideoId)
        assertEquals(1993, entry.year)

        val vec = pack.decodeTrackVectorById("777123")
        assertNotNull(vec)
        assertEquals(32, vec.size)
        val norm = sqrt(vec.sumOf { (it * it).toDouble() }.toFloat())
        assertTrue(abs(norm - 1f) < 1e-4f)

        val enigmaSlot = map.findSlotByName("Enigma")
        assertTrue(enigmaSlot >= 0)
        val catalog = LocalTrackCatalog(
            map = map,
            seedCatalog = null,
            downloadedTracks = emptyList(),
            likes = emptyList(),
            trackStats = TrackPlayStatsView.EMPTY,
            personalPack = pack,
        )
        val ymTracks = catalog.tracksForArtistSlot(
            artistSlot = enigmaSlot,
            mode = OurWaveMode.DISCOVER,
            preferYandex = true,
            allowYandex = true,
            allowYouTube = false,
        )
        assertEquals(1, ymTracks.size)
        assertEquals("777123", ymTracks[0].id)
        assertNull(ymTracks[0].realId)

        val ytTracks = catalog.tracksForArtistSlot(
            artistSlot = enigmaSlot,
            mode = OurWaveMode.PERSONAL,
            preferYandex = false,
            allowYandex = false,
            allowYouTube = true,
        )
        assertEquals(1, ytTracks.size)
        assertEquals("yt:Rk_sAHh9s08", ytTracks[0].id)
        assertNull(ytTracks[0].realId)
    }

    @Test
    fun `exclude bloom encoder builds 64k-bit filter matching server base64 size`() {
        val bloom = ExcludeBloomEncoder()
        bloom.insertTrackId("1234567")
        bloom.insertTrackId("yt:Rk_sAHh9s08")
        bloom.insertSong("Кино", "Группа крови")
        assertEquals(3, bloom.insertedKeys)

        val b64 = bloom.toBase64Url()
        val decoded = RemoteBase64.decode(b64)
        assertNotNull(decoded)
        assertEquals(ExcludeBloomEncoder.BYTES_64K, decoded.size)
        assertTrue(decoded.any { it.toInt() != 0 })

        val compactBloom = ExcludeBloomEncoder(byteSize = ExcludeBloomEncoder.BYTES_32K)
        compactBloom.insertTrackId("33355230")
        compactBloom.insertSong("Gregorian", "Missing")
        val decodedCompact = RemoteBase64.decode(compactBloom.toBase64Url())
        assertNotNull(decodedCompact)
        assertEquals(ExcludeBloomEncoder.BYTES_32K, decodedCompact.size)
        assertTrue(decodedCompact.any { it.toInt() != 0 })
    }

    @Test
    fun `pool selector alternates remote_server and local catalog when remote server is active`() {
        val ctrl = WaveSwitchbackController(blockSize = 2, random = Random(42))
        val a1 = ctrl.currentAssignment(OurWaveMode.PERSONAL, mapAvailable = true, remoteServerAvailable = true)
        assertEquals(WaveSwitchbackController.SERVER_EXPERIMENT_NAME, a1.experimentName)
        assertTrue(a1.arm == WavePoolArm.REMOTE_SERVER || a1.arm == WavePoolArm.VECTOR_CATALOG)

        ctrl.onEvaluatedOutcome(a1.arm.id)
        ctrl.onEvaluatedOutcome(a1.arm.id)
        val a2 = ctrl.currentAssignment(OurWaveMode.PERSONAL, mapAvailable = true, remoteServerAvailable = true)
        assertTrue(a2.arm != a1.arm, "Second block in pair must flip between remote_server and vector_catalog")
        assertTrue(a2.arm == WavePoolArm.REMOTE_SERVER || a2.arm == WavePoolArm.VECTOR_CATALOG)
    }

    @Test
    fun `A-B test is disabled by default so remote server is used directly unless opted in`() {
        val ctrl = WaveSwitchbackController(blockSize = 2, random = Random(42))
        repeat(6) {
            val a = ctrl.currentAssignment(
                mode = OurWaveMode.PERSONAL,
                mapAvailable = true,
                remoteServerAvailable = true,
                remoteAbTestEnabled = false,
            )
            assertEquals(WavePoolArm.REMOTE_SERVER, a.arm)
            assertNull(a.experimentName)
            assertNull(a.blockId)
        }

        val store = HashMap<String, String>()
        val client1 = RecSysWaveClient(
            loadConfig = { store[it] },
            saveConfig = { k, v -> store[k] = v },
        )
        assertFalse(client1.isAbTestEnabled())
        client1.setAbTestEnabled(true)
        assertTrue(client1.isAbTestEnabled())
        client1.disconnect()
        assertTrue(client1.isAbTestEnabled())

        val client2 = RecSysWaveClient(
            loadConfig = { store[it] },
            saveConfig = { k, v -> store[k] = v },
        )
        assertTrue(client2.isAbTestEnabled())
    }

    @Test
    fun `client and coordinator complete activate, auto-refresh, redirect, next, pack sync, feedback and soft fallback`() = runBlocking {
        val map = ArtistVectorMap.parse(resolveResourceFile("artist_vectors.bin").readBytes())
        val packBytes = buildSyntheticPersonalPack(basisEpoch = map.basisEpoch)
        val nextAttempts = AtomicInteger(0)
        val refreshCalls = AtomicInteger(0)
        val feedbackCalls = AtomicInteger(0)
        var forceServerFail = false

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/api/recsys/activate") { ex ->
            val resp = """
                {
                  "access_token": "tok_initial",
                  "refresh_token": "ref_secret_1",
                  "api_base_url": "$baseUrl",
                  "expires_at": 4102444800,
                  "devices_used": 1,
                  "devices_limit": 3
                }
            """.trimIndent().encodeToByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api/recsys/refresh") { ex ->
            refreshCalls.incrementAndGet()
            val resp = """{"access_token":"tok_refreshed","expires_at":4102444800}""".encodeToByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api/recsys/next") { ex ->
            if (forceServerFail) {
                val err = """{"error":"server_busy"}""".encodeToByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(503, err.size.toLong())
                ex.responseBody.use { it.write(err) }
                return@createContext
            }
            val auth = ex.requestHeaders.getFirst("Authorization")
            if (nextAttempts.incrementAndGet() == 1 && auth == "Bearer tok_initial") {
                val err = """{"error":"access_token_expired"}""".encodeToByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(401, err.size.toLong())
                ex.responseBody.use { it.write(err) }
                return@createContext
            }
            val vecB64 = RemoteBase64.encodeUrlNoPad(ByteArray(32) { i -> if (i == 0) 127 else 0 })
            val resp = """
                {
                  "model_version": 2,
                  "server_basis_epoch": ${map.basisEpoch},
                  "ota_update_available": false,
                  "cold_start": false,
                  "tracks": [
                    {
                      "artist": "Enigma",
                      "yandex_artist_id": 142,
                      "title": "Sadeness",
                      "duration_ms": 255000,
                      "genre": "ambient",
                      "family": "ambient_newage",
                      "year": 1990,
                      "yt_video_id": "4F9DxYhqmKw",
                      "yandex_track_id": 555001,
                      "yandex_album_id": 1001,
                      "ai_flag": 0,
                      "popularity_bucket": 3,
                      "reason_code": "session_vibe",
                      "v32_b64": "$vecB64"
                    }
                  ]
                }
            """.trimIndent().encodeToByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api/recsys/personal-pack") { ex ->
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.sendResponseHeaders(200, packBytes.size.toLong())
            ex.responseBody.use { it.write(packBytes) }
        }
        server.createContext("/api/recsys/feedback") { ex ->
            feedbackCalls.incrementAndGet()
            ex.sendResponseHeaders(204, -1)
            ex.responseBody.close()
        }
        server.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val configMap = HashMap<String, String>()
        val binaryFiles = HashMap<String, ByteArray>()
        var fakeNow = 1_800_000_000_000L

        try {
            val client = RecSysWaveClient(
                loadConfig = { k -> configMap[k] },
                saveConfig = { k, v -> configMap[k] = v },
                nowMs = { fakeNow },
                generateDeviceId = { "test-device-43" },
            )
            val packStore = PersonalPackStore(
                getMusicStoragePath = { "/virtual" },
                readBytes = { p -> binaryFiles[p] },
                writeBytes = { p, b -> binaryFiles[p] = b; true },
            )
            val coordinator = RemoteWaveCoordinator(
                scope = scope,
                client = client,
                personalPackStore = packStore,
                nowMs = { fakeNow },
                deviceNameProvider = { "Test PC" },
                platformNameProvider = { "jvm-linux" },
            )

            // 1. Activate with deep-link ticket
            val ticketPayload = """{"e":"$baseUrl","c":"otc_xyz"}""".encodeToByteArray()
            val deepLink = "yamsync://recsys?t=${RemoteBase64.encodeUrlNoPad(ticketPayload)}"
            val actRes = coordinator.activateWithTicket(deepLink)
            assertIs<RemoteActivationResult.Success>(actRes)
            assertTrue(coordinator.uiState.isConnected)
            assertEquals(1, coordinator.uiState.devicesUsed)

            // 2. Request `/next`: 1st attempt returns 401 -> auto-refreshes -> 2nd attempt succeeds & caches track vector!
            val nextPair = coordinator.requestNextBatch(
                request = RemoteNextRequest(sessionId = "s1", requestId = "r1", clientBasisEpoch = map.basisEpoch),
                isBackgroundPrefetch = false,
                allowYandex = true,
                allowYouTube = false,
                preferYandex = true,
                isDeadTrackId = { false },
                clientBasisEpoch = map.basisEpoch,
            )
            assertNotNull(nextPair)
            assertEquals(1, refreshCalls.get())
            assertEquals(1, nextPair.first.size)
            assertEquals("555001", nextPair.first[0].id)
            assertNull(nextPair.first[0].realId, "Yandex-only mode must strip yt backup ID")
            assertNotNull(coordinator.trackVectorFor("555001"), "Track vector must be decoded and cached")

            // 3. Record outcome + run background maintenance -> syncs personal_pack.bin + opt-in feedback!
            coordinator.toggleFeedbackOptIn(true)
            coordinator.recordSessionEvent(
                track = nextPair.first[0],
                endReason = PlaybackEndReason.NATURAL_END,
                isForeground = true,
                listenedMs = 250_000L,
                durationMs = 255_000L,
                replays = 0,
                seekBack = 0,
                seekForward = 0,
                liked = true,
                phase = "LOCKED",
            )
            val synced = coordinator.runBackgroundMaintenance(
                vectorMap = map,
                tasteArtists = listOf(RemoteTasteArtist("Enigma", 142, 8f)),
                clusterAnchors = emptyList(),
                dislikedArtists = emptyList(),
                allowedSources = listOf("yandex"),
                aiFilterMode = AiFilterMode.SKIP_IN_WAVE,
                allowedAiArtistIds = emptyList(),
                forcePersonalPack = true,
            )
            assertTrue(synced)
            assertEquals(1, coordinator.currentPersonalPack()?.trackCount)
            assertEquals(1, coordinator.uiState.personalPackTracks)
            assertEquals(1, feedbackCalls.get())

            // 4. Byte-cap guard keeps huge `/next` payloads strictly <= 32 KB
            val hugeReq = RemoteNextRequest(
                sessionId = "s_big",
                requestId = "r_big",
                excludeTrackIds = List(400) { "ym:${10_000_000 + it}" },
                dislikedArtists = List(150) { "Very Long Disliked Artist Name Number $it" },
                excludeBloomB64 = ExcludeBloomEncoder().toBase64Url(),
            )
            val fitted = client.fitNextRequestUnderByteCap(hugeReq)
            assertTrue(fitted.encodeToByteArray().size <= RecSysWaveClient.MAX_NEXT_BODY_BYTES)

            // 5. Circuit breaker opens after 3 consecutive 5xx failures -> clean soft fallback
            forceServerFail = true
            repeat(3) { idx ->
                val res = client.fetchNext(
                    RemoteNextRequest(sessionId = "s_err", requestId = "err_$idx"),
                    isBackgroundPrefetch = false,
                )
                assertIs<RemoteNextCallResult.Fallback>(res)
            }
            assertFalse(client.isReadyForRequests(), "Circuit breaker must open after 3 consecutive 5xx errors")
            fakeNow += 120_000L
            assertTrue(client.isReadyForRequests(), "Circuit breaker must close again after cooldown")

            // 6. Stale session events older than 90 minutes are pruned before sending to server
            val oldTrack = FullTrackInfo(
                id = "990001",
                title = "Old Play",
                artists = listOf(FullArtistInfo(id = 1L, name = "Old Artist")),
                durationMs = 200_000L,
            )
            val freshTrack = FullTrackInfo(
                id = "990002",
                title = "Fresh Play",
                artists = listOf(FullArtistInfo(id = 2L, name = "Fresh Artist")),
                durationMs = 200_000L,
            )
            coordinator.resetSessionEvents()
            coordinator.recordSessionEvent(
                track = oldTrack,
                endReason = PlaybackEndReason.NATURAL_END,
                isForeground = true,
                listenedMs = 200_000L,
                durationMs = 200_000L,
                replays = 0,
                seekBack = 0,
                seekForward = 0,
                liked = false,
                phase = "LOCKED",
            )
            fakeNow += RemoteWaveCoordinator.SESSION_EVENT_MAX_AGE_MS + 60_000L
            coordinator.recordSessionEvent(
                track = freshTrack,
                endReason = PlaybackEndReason.NATURAL_END,
                isForeground = true,
                listenedMs = 200_000L,
                durationMs = 200_000L,
                replays = 0,
                seekBack = 0,
                seekForward = 0,
                liked = false,
                phase = "LOCKED",
            )
            val exported = coordinator.exportSessionEvents(fakeNow)
            assertEquals(listOf("Fresh Artist"), exported.map { it.artist })
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `remote wave and enricher populate YouTube fallback cover URLs`() = runBlocking {
        val ytDto = RemoteTrackDto(
            artist = "Artist YT",
            title = "YouTube Only Track",
            durationMs = 200_000L,
            ytVideoId = "PJC0mHMC5fI",
        )
        val ytTrack = RemoteWaveCoordinator.toPlayableTrack(
            dto = ytDto,
            allowYandex = true,
            allowYouTube = true,
            preferYandex = true,
            isDeadTrackId = { false },
        )
        assertNotNull(ytTrack)
        assertEquals("yt:PJC0mHMC5fI", ytTrack.id)
        assertEquals("https://i.ytimg.com/vi/PJC0mHMC5fI/mqdefault.jpg", ytTrack.coverUri)

        val ymDto = RemoteTrackDto(
            artist = "Artist Dual",
            title = "Dual Track",
            durationMs = 210_000L,
            yandexTrackId = 1001L,
            ytVideoId = "LqD43IgIT1Q",
        )
        val ymTrack = RemoteWaveCoordinator.toPlayableTrack(
            dto = ymDto,
            allowYandex = true,
            allowYouTube = true,
            preferYandex = true,
            isDeadTrackId = { false },
        )
        assertNotNull(ymTrack)
        assertEquals("1001", ymTrack.id)
        assertNull(ymTrack.coverUri)

        val ymNoDetail = FullTrackInfo(
            id = "1002",
            realId = "yt:-0OhRQCx2f0",
            title = "Region Locked Without Cover",
            artists = listOf(FullArtistInfo(id = 2L, name = "Artist Dual")),
        )
        val fakeGateway = object : ArtistCatalogGateway {
            override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> = emptyList()
            override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> = listOf(
                FullTrackInfo(
                    id = "1001",
                    title = "Dual Track",
                    artists = listOf(FullArtistInfo(id = 1L, name = "Artist Dual")),
                    coverUri = "avatars.yandex.net/get-music-content/1/cover/%%",
                    available = false,
                )
            )
            override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> = emptyList()
        }

        val enricher = RemoteTrackMetadataEnricher(catalogGateway = fakeGateway)
        val enriched = enricher.enrich(
            rawTracks = listOf(
                ytTrack.copy(coverUri = null),
                ymTrack,
                ymNoDetail,
            ),
            allowYandex = true,
            allowYouTube = true,
        )

        assertEquals(3, enriched.size)
        assertEquals("yt:PJC0mHMC5fI", enriched[0].id)
        assertEquals("https://i.ytimg.com/vi/PJC0mHMC5fI/mqdefault.jpg", enriched[0].coverUri)

        assertEquals("yt:LqD43IgIT1Q", enriched[1].id)
        assertEquals("avatars.yandex.net/get-music-content/1/cover/%%", enriched[1].coverUri)

        assertEquals("yt:-0OhRQCx2f0", enriched[2].id)
        assertEquals("https://i.ytimg.com/vi/-0OhRQCx2f0/mqdefault.jpg", enriched[2].coverUri)
    }

    @Test
    fun `personal pack HTTP 429 reports rate limit details instead of generic failure`() = runBlocking {
        val map = ArtistVectorMap.parse(resolveResourceFile("artist_vectors.bin").readBytes())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/api/recsys/activate") { ex ->
            val resp = """
                {
                  "access_token": "tok_rl",
                  "refresh_token": "ref_rl",
                  "api_base_url": "$baseUrl",
                  "expires_at": 4102444800,
                  "devices_used": 1,
                  "devices_limit": 3
                }
            """.trimIndent().encodeToByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api/recsys/personal-pack") { ex ->
            val err = """{"error":"rate_limited"}""".encodeToByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.responseHeaders.add("Retry-After", "900")
            ex.sendResponseHeaders(429, err.size.toLong())
            ex.responseBody.use { it.write(err) }
        }
        server.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val configMap = HashMap<String, String>()
        try {
            val client = RecSysWaveClient(
                loadConfig = { configMap[it] },
                saveConfig = { k, v -> configMap[k] = v },
                generateDeviceId = { "dev-rl-1" },
            )
            val coordinator = RemoteWaveCoordinator(
                scope = scope,
                client = client,
                personalPackStore = PersonalPackStore(
                    getMusicStoragePath = { "/virtual" },
                    readBytes = { null },
                    writeBytes = { _, _ -> true },
                ),
            )
            val ticket = "yamsync://recsys?t=${RemoteBase64.encodeUrlNoPad("""{"e":"$baseUrl","c":"otc_rl"}""".encodeToByteArray())}"
            assertIs<RemoteActivationResult.Success>(coordinator.activateWithTicket(ticket))

            val directRes = client.fetchPersonalPack(
                RemotePersonalPackRequest(clientBasisEpoch = map.basisEpoch, allowedSources = listOf("yandex"))
            )
            val rateLimited = assertIs<RemotePackCallResult.RateLimited>(directRes)
            assertEquals(900L, rateLimited.retryAfterSec)

            val synced = coordinator.runBackgroundMaintenance(
                vectorMap = map,
                tasteArtists = listOf(RemoteTasteArtist("Enigma", 142, 5f)),
                clusterAnchors = emptyList(),
                dislikedArtists = emptyList(),
                allowedSources = listOf("yandex"),
                aiFilterMode = AiFilterMode.LABELS,
                allowedAiArtistIds = emptyList(),
                forcePersonalPack = true,
            )
            assertFalse(synced)
            val msg = coordinator.uiState.errorMessage.orEmpty()
            assertTrue("15 мин" in msg, "Expected rate-limit hint in UI error message, got: $msg")
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `managed youtube gateway auth handles temporary grant, 401 refresh, manual priority and 403 expiry`() = runBlocking {
        assertEquals("01.01.1970", formatUnixDateDdMmYyyy(0L))
        assertEquals("17.04.2026", formatUnixDateDdMmYyyy(1_776_384_000L))

        val nowSec = 1_800_000_000L
        val ytExpSec = nowSec + 14 * 86_400L
        val healthCalls = AtomicInteger(0)
        val refreshCalls = AtomicInteger(0)
        val manualHits = AtomicInteger(0)
        val forceGatewayExpired = java.util.concurrent.atomic.AtomicBoolean(false)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/api/recsys/activate") { ex ->
            val resp = """
                {
                  "access_token": "tok_v1_initial",
                  "refresh_token": "ref_yt",
                  "api_base_url": "$baseUrl",
                  "expires_at": ${nowSec + 7200},
                  "devices_used": 1,
                  "devices_limit": 3,
                  "yt_expires_at": $ytExpSec
                }
            """.trimIndent().encodeToByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api/recsys/refresh") { ex ->
            refreshCalls.incrementAndGet()
            val resp = """
                {
                  "access_token": "tok_v1_refreshed",
                  "expires_at": ${nowSec + 7200},
                  "yt_expires_at": $ytExpSec
                }
            """.trimIndent().encodeToByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api/yt/health") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            val dev = ex.requestHeaders.getFirst("X-Device-Id")
            val call = healthCalls.incrementAndGet()
            when {
                auth == "Bearer manual-secret" -> {
                    manualHits.incrementAndGet()
                    val ok = """{"ok":true,"total_slots":2}""".encodeToByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, ok.size.toLong())
                    ex.responseBody.use { it.write(ok) }
                }
                forceGatewayExpired.get() -> {
                    val err = """{"ok":false,"error":"yt_access_expired"}""".encodeToByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(403, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                }
                call == 1 && auth == "Bearer tok_v1_initial" -> {
                    val err = """{"ok":false,"error":"access_token_expired"}""".encodeToByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(401, err.size.toLong())
                    ex.responseBody.use { it.write(err) }
                }
                auth == "Bearer tok_v1_refreshed" && dev == "dev-yt-1" -> {
                    val ok = """{"ok":true,"total_slots":5}""".encodeToByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, ok.size.toLong())
                    ex.responseBody.use { it.write(ok) }
                }
                else -> {
                    ex.sendResponseHeaders(401, -1)
                }
            }
        }
        server.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val configMap = HashMap<String, String>()
        val accessEvents = mutableListOf<Pair<Boolean, Boolean>>()
        var proxySettings = io.github.audiz.network.ProxySettings()
        val ytHttpClient = io.ktor.client.HttpClient()
        try {
            val client = RecSysWaveClient(
                loadConfig = { configMap[it] },
                saveConfig = { k, v -> configMap[k] = v },
                nowMs = { nowSec * 1_000L },
                generateDeviceId = { "dev-yt-1" },
            )
            val coordinator = RemoteWaveCoordinator(
                scope = scope,
                client = client,
                personalPackStore = PersonalPackStore(
                    getMusicStoragePath = { "/virtual" },
                    readBytes = { null },
                    writeBytes = { _, _ -> true },
                ),
                onManagedYouTubeAccessChanged = { active, autoEnable ->
                    accessEvents.add(active to autoEnable)
                },
                nowMs = { nowSec * 1_000L },
            )
            val ytClient = io.github.audiz.external.youtube.YouTubeMusicClient(
                getHttpClient = { ytHttpClient },
                getProxySettings = { proxySettings },
                gatewayHttpClient = { ytHttpClient },
            )
            ytClient.setManagedGatewayAuthProvider(coordinator.createManagedYouTubeAuthProvider())

            assertFalse(ytClient.isGatewayConfigured)

            val ticket = "yamsync://recsys?t=${RemoteBase64.encodeUrlNoPad("""{"e":"$baseUrl","c":"otc_yt"}""".encodeToByteArray())}"
            assertIs<RemoteActivationResult.Success>(coordinator.activateWithTicket(ticket))
            assertTrue(coordinator.uiState.managedYouTubeActive)
            assertEquals(ytExpSec, coordinator.uiState.managedYouTubeExpiresAtSec)
            assertEquals(listOf(true to true), accessEvents)
            coordinator.markManagedYouTubeAutoEnabledApplied()
            assertTrue(ytClient.isGatewayConfigured)

            // Managed health probe gets 401 on initial token -> refreshes -> succeeds with X-Device-Id
            assertTrue(ytClient.probeReachable(timeoutMs = 5_000L))
            assertEquals(1, refreshCalls.get())

            // Manual URL takes precedence when configured
            proxySettings = io.github.audiz.network.ProxySettings(
                youtubeGatewayUrl = baseUrl,
                youtubeGatewayToken = "manual-secret",
            )
            assertTrue(ytClient.probeReachable(timeoutMs = 5_000L))
            assertEquals(1, manualHits.get())

            // Clear manual URL -> back to managed; simulate expiry 403 -> transitions UI to expired
            proxySettings = io.github.audiz.network.ProxySettings()
            forceGatewayExpired.set(true)
            assertFalse(ytClient.probeReachable(timeoutMs = 5_000L))
            assertFalse(coordinator.uiState.managedYouTubeActive)
            assertTrue(coordinator.uiState.managedYouTubeExpired)
            assertFalse(ytClient.isGatewayConfigured)
            assertEquals(false to false, accessEvents.last())
        } finally {
            ytHttpClient.close()
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `onboarding starter artist search and cold-start taste profile work without likes`() {
        val map = ArtistVectorMap.parse(resolveResourceFile("artist_vectors.bin").readBytes())

        val starters = map.starterOnboardingArtists(listOf("Кино", "Linkin Park", "Enigma", "Coldplay"), limit = 12)
        assertTrue(starters.size >= 4, "Expected starter list populated from catalog, got $starters")
        assertTrue(starters.any { it.equals("Enigma", ignoreCase = true) })

        val matches = map.searchArtistsByName("linkin", limit = 10)
        assertTrue(matches.any { it.equals("Linkin Park", ignoreCase = true) }, "Expected Linkin Park in $matches")

        val profile = io.github.audiz.wave.OurWaveRanker.buildTasteProfile(
            likes = emptyList(),
            implicitArtistScores = emptyMap(),
            nowMs = 1_800_000_000_000L,
            explicitPositiveArtists = mapOf("linkin park" to 3.0f, "enigma" to 3.0f),
        )
        assertEquals(3.0f, profile.artistWeights["linkin park"])
        assertEquals(3.0f, profile.artistWeights["enigma"])

        val remoteTaste = io.github.audiz.wave.RemoteWaveRequestBuilder.buildRemoteTasteArtists(
            profile = profile,
            likes = emptyList(),
            aggTaste = io.github.audiz.wave.microai.MicroAiCrdt.aggregate(emptyMap()),
            sessionMood = io.github.audiz.wave.OurWaveSessionSnapshot.EMPTY,
            vectorMap = map,
            limit = 10,
        )
        assertTrue(remoteTaste.any { it.artist.equals("Enigma", ignoreCase = true) })
        assertTrue(remoteTaste.any { it.artist.equals("Linkin Park", ignoreCase = true) })
    }

    @Test
    fun `auto register solves pow connects respects disconnect opt-out and upgrades on ticket`() = runBlocking {
        val autoRegHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/api/recsys/telemetry/challenge") { ex ->
            val body = """{"ts_hour":500000,"bits":8,"token":"tok_auto_test"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/api/recsys/auto-register") { ex ->
            val reqBytes = ex.requestBody.readBytes()
            val powTok = ex.requestHeaders.getFirst("X-Telemetry-Pow-Token").orEmpty()
            val powNonce = ex.requestHeaders.getFirst("X-Telemetry-Pow-Nonce").orEmpty()
            val digestHex = io.github.audiz.wave.microai.Sha256.hex(reqBytes)
            val powDigest = io.github.audiz.wave.microai.Sha256.digest("$powTok:$digestHex:$powNonce".encodeToByteArray())
            val validPow = powTok == "tok_auto_test" &&
                io.github.audiz.wave.telemetry.WaveTelemetryUploader.countLeadingZeroBits(powDigest) >= 8
            if (!validPow) {
                val err = """{"error":"invalid_pow"}""".toByteArray()
                ex.sendResponseHeaders(401, err.size.toLong())
                ex.responseBody.use { it.write(err) }
                return@createContext
            }
            autoRegHits.incrementAndGet()
            val resp = """
                {
                  "access_token":"v1.auto_tok.sig",
                  "refresh_token":"ref_auto_1",
                  "api_base_url":"$baseUrl",
                  "expires_at":1900000000,
                  "devices_used":1,
                  "devices_limit":1
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api/recsys/activate") { ex ->
            val resp = """
                {
                  "access_token":"v1.user_tok.sig",
                  "refresh_token":"ref_user_1",
                  "api_base_url":"$baseUrl",
                  "expires_at":1900000000,
                  "devices_used":1,
                  "devices_limit":3,
                  "yt_expires_at":1900500000
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.start()

        try {
            val store = LinkedHashMap<String, String>()
            var clockMs = 1_800_000_000_000L
            val client = RecSysWaveClient(
                loadConfig = { store[it] },
                saveConfig = { k, v -> store[k] = v },
                nowMs = { clockMs },
                generateDeviceId = { "0123456789abcdef0123456789abcdef" },
                defaultApiBaseUrlProvider = { baseUrl },
            )

            // 1. Fresh install auto-registers cleanly without YouTube access
            val first = client.autoRegisterIfNeeded(deviceName = "Pixel", platform = "Android", force = false)
            assertIs<RemoteActivationResult.Success>(first)
            val creds1 = client.snapshotCredentials()
            assertTrue(creds1.isConnected)
            assertTrue(creds1.isAutoProvisioned)
            assertFalse(creds1.autoConnectOptOut)
            assertNull(creds1.ytExpiresAtSec)
            assertEquals(1, autoRegHits.get())

            // 2. Subsequent background call is a no-op when already connected
            assertNull(client.autoRegisterIfNeeded(deviceName = "Pixel", platform = "Android", force = false))
            assertEquals(1, autoRegHits.get())

            // 3. Explicit disconnect opts out of silent background auto-connect
            client.disconnect()
            assertTrue(client.snapshotCredentials().autoConnectOptOut)
            clockMs += 10 * 60_000L
            assertNull(client.autoRegisterIfNeeded(deviceName = "Pixel", platform = "Android", force = false))
            assertEquals(1, autoRegHits.get())

            // 4. Explicit manual auto-connect (force = true) clears opt-out and reconnects
            val forced = client.autoRegisterIfNeeded(deviceName = "Pixel", platform = "Android", force = true)
            assertIs<RemoteActivationResult.Success>(forced)
            assertTrue(client.snapshotCredentials().isAutoProvisioned)
            assertFalse(client.snapshotCredentials().autoConnectOptOut)
            assertEquals(2, autoRegHits.get())

            // 5. Activating a ticket upgrades auto-provisioned device to full account with YouTube
            val ticketPayload = RemoteBase64.encodeUrlNoPad("""{"e":"$baseUrl","c":"code_upgrade"}""".encodeToByteArray())
            val upgraded = client.activateWithTicket("yamsync://recsys?t=$ticketPayload", "Pixel", "Android")
            assertIs<RemoteActivationResult.Success>(upgraded)
            val credsUp = client.snapshotCredentials()
            assertTrue(credsUp.isConnected)
            assertFalse(credsUp.isAutoProvisioned)
            assertEquals(1900500000L, credsUp.ytExpiresAtSec)
            assertEquals(3, credsUp.devicesLimit)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `remote audio stream resolver handles prefer mode range streaming and dead url refresh`() = runBlocking {
        val resolveHits = AtomicInteger(0)
        val deadReports = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val audioPayload = ByteArray(64) { (it + 1).toByte() }

        server.createContext("/api/recsys/activate") { ex ->
            val resp = """
                {
                  "access_token":"v1.fb_tok.sig",
                  "refresh_token":"ref_fb_1",
                  "api_base_url":"$baseUrl",
                  "expires_at":1900000000,
                  "devices_used":1,
                  "devices_limit":3,
                  "fallback_audio_mode":2
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api/recsys/resolve-stream/report-dead") { ex ->
            deadReports.incrementAndGet()
            ex.sendResponseHeaders(204, -1)
            ex.responseBody.close()
        }
        server.createContext("/api/recsys/resolve-stream") { ex ->
            val reqText = ex.requestBody.readBytes().decodeToString()
            val n = resolveHits.incrementAndGet()
            val targetUrl = if ("\"force_refresh\":true" in reqText || n >= 2) {
                "$baseUrl/cdn/fresh.mp3"
            } else {
                "$baseUrl/cdn/stale.mp3"
            }
            val resp = """
                {
                  "status":"ok",
                  "stream_url":"$targetUrl",
                  "cover_url":"$baseUrl/cdn/cover.jpg",
                  "codec":"mp3",
                  "bitrate_kbps":320,
                  "content_length":${audioPayload.size},
                  "provider":"h",
                  "cached":false
                }
            """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/cdn/stale.mp3") { ex ->
            val err = "expired".toByteArray()
            ex.sendResponseHeaders(403, err.size.toLong())
            ex.responseBody.use { it.write(err) }
        }
        server.createContext("/cdn/fresh.mp3") { ex ->
            ex.responseHeaders.add("Content-Type", "audio/mpeg")
            ex.responseHeaders.add("Content-Range", "bytes 0-15/${audioPayload.size}")
            val slice = audioPayload.copyOfRange(0, 16)
            ex.sendResponseHeaders(206, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }
        val coverPayload = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        server.createContext("/cdn/cover.jpg") { ex ->
            ex.responseHeaders.add("Content-Type", "image/jpeg")
            ex.sendResponseHeaders(200, coverPayload.size.toLong())
            ex.responseBody.use { it.write(coverPayload) }
        }
        server.start()

        try {
            val store = LinkedHashMap<String, String>()
            val client = RecSysWaveClient(
                loadConfig = { store[it] },
                saveConfig = { k, v -> store[k] = v },
                nowMs = { 1_800_000_000_000L },
                generateDeviceId = { "0123456789abcdef0123456789abcdef" },
            )
            val ticketPayload = RemoteBase64.encodeUrlNoPad("""{"e":"$baseUrl","c":"code_fb"}""".encodeToByteArray())
            val activated = client.activateWithTicket("yamsync://recsys?t=$ticketPayload", "Desktop", "Linux")
            assertIs<RemoteActivationResult.Success>(activated)
            assertEquals(2, client.currentFallbackAudioMode())

            val coordinator = RemoteWaveCoordinator(
                scope = this,
                client = client,
                personalPackStore = PersonalPackStore(
                    getMusicStoragePath = { "/virtual" },
                    readBytes = { null },
                    writeBytes = { _, _ -> true },
                ),
            )
            val mediaClient = io.github.audiz.api.MediaStreamClient(
                context = io.github.audiz.api.ApiSessionContext(),
            )
            mediaClient.updateExternalSources(youtubeEnabled = true, soundCloudEnabled = false)
            mediaClient.setRemoteAudioStreamResolver(coordinator.createRemoteAudioStreamResolver())

            // In PREFER mode, yt: track resolves through server directly without hitting YouTube
            val meta = mediaClient.getTrackStreamMeta("yt:kXYiU_JCYtU")
            assertEquals("$baseUrl/cdn/stale.mp3", meta.directUrl)
            assertEquals("mp3", meta.codec)
            assertEquals(320, meta.bitrate)
            assertEquals(audioPayload.size.toLong(), meta.totalSizeBytes)
            assertTrue(meta.aesKey.isEmpty())
            assertFalse(meta.isExternalOverride)
            assertTrue(meta.isRemoteAudioFallback)
            assertEquals("$baseUrl/cdn/cover.jpg", meta.resolvedCoverUrl)

            // Studio cover from resolver is preferred over YouTube thumbnail even when YouTube is enabled
            val fetchedCover = mediaClient.fetchImageBytes("https://i.ytimg.com/vi/kXYiU_JCYtU/hqdefault.jpg")
            assertNotNull(fetchedCover)
            assertEquals(coverPayload.toList(), fetchedCover.toList())

            // RemoteTrackDto.coverUrl replaces default YouTube thumbnail on yt: tracks
            val playable = RemoteWaveCoordinator.toPlayableTrack(
                dto = RemoteTrackDto(
                    artist = "Linkin Park",
                    title = "Numb",
                    ytVideoId = "kXYiU_JCYtU",
                    coverUrl = "$baseUrl/cdn/cover.jpg",
                ),
                allowYandex = false,
                allowYouTube = true,
                preferYandex = false,
                isDeadTrackId = { false },
            )
            assertNotNull(playable)
            assertEquals("$baseUrl/cdn/cover.jpg", playable.coverUri)

            // Range fetch hits 403 on stale URL -> reports dead -> force-refreshes -> succeeds with 206 bytes
            val chunk = mediaClient.fetchEncryptedRange(meta.directUrl, 0L, 15L)
            assertEquals(16, chunk.size)
            assertEquals(1.toByte(), chunk[0])
            assertEquals(16.toByte(), chunk[15])
            assertEquals(1, deadReports.get())
            assertEquals(2, resolveHits.get())

            // Resolved fallback cover allows YouTube thumbnail key even when YouTube is disabled
            mediaClient.updateExternalSources(youtubeEnabled = false, soundCloudEnabled = false)
            assertTrue(mediaClient.isImageUrlAllowed("https://i.ytimg.com/vi/kXYiU_JCYtU/hqdefault.jpg"))
            assertFalse(mediaClient.isImageUrlAllowed("https://i.ytimg.com/vi/otherVideo11/hqdefault.jpg"))
        } finally {
            server.stop(0)
        }
    }
}

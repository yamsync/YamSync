package io.github.audiz.wave.telemetry

import com.sun.net.httpserver.HttpServer
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.WaveEngineSource
import io.github.audiz.wave.microai.Sha256
import io.github.audiz.wave.remote.RecSysWaveClient
import io.github.audiz.wave.remote.RemoteWaveCredentials
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaveTelemetryTest {

    private fun gunzip(bytes: ByteArray): ByteArray =
        GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }

    private fun sampleFeatures(): List<Float> = List(16) { idx ->
        ((idx + 1) * 0.05f)
    }

    private fun sampleTrack(
        id: String = "102483912",
        realId: String? = "yt:Rk_sAHh9s08",
        artistId: Long = 41114L,
        artistName: String = "Secret Artist Name",
        title: String = "Private Song Title",
    ): FullTrackInfo = FullTrackInfo(
        id = id,
        realId = realId,
        title = title,
        artists = listOf(FullArtistInfo(id = artistId, name = artistName)),
        albums = listOf(FullAlbumInfo(id = 999L, title = "Private Album", year = 2019, genre = "electronic")),
        durationMs = 210_000L,
        available = true,
    )

    private fun sampleOutcome(
        track: FullTrackInfo = sampleTrack(),
        mode: String = "PERSONAL",
        source: String = WaveEngineSource.OUR_SERVER.name,
        endReason: String = "NATURAL_END",
        verdict: String = "POS",
        itemVerifyToken: ULong? = 987654321012345678uL,
    ): WaveTelemetryOutcomeInput = WaveTelemetryOutcomeInput(
        track = track,
        mode = mode,
        source = source,
        phase = "LOCKED",
        shiftRatio = 0.25f,
        reasonCode = "anchor_neighbor",
        listenedMs = 195_000L,
        durationMs = 210_000L,
        endReason = endReason,
        verdict = verdict,
        liked = true,
        isForeground = true,
        likedBefore = false,
        softLikedBefore = true,
        activeAnchorArtist = true,
        seekBack = 1,
        seekForward = 0,
        replays = 1,
        audioFeatures = TrackAudioFeatures(
            energy = 0.7123f,
            crestDb = 10.25f,
            bassRatio = 0.35f,
            midRatio = 0.42f,
            highRatio = 0.23f,
            analyzedSeconds = 60f,
        ),
        itemVerifyToken = itemVerifyToken,
        frozenFeatures = sampleFeatures(),
        priorScore = 1.4321f,
        personalOffset = -0.2154f,
        propensity = 0.96f,
        explored = false,
        queuePos = 2,
        acousticOffset = 0.1234f,
        experimentName = "exp_v2",
        experimentArm = "remote",
        basisEpoch = 2,
        weightsEpoch = 5,
        modelVer = 2,
    )

    @Test
    fun `rfc1952 gzip round trips empty and json payloads with standard GZIPInputStream`() {
        val emptyCompressed = WaveTelemetryGzip.compress(ByteArray(0))
        assertEquals(0x1F.toByte(), emptyCompressed[0])
        assertEquals(0x8B.toByte(), emptyCompressed[1])
        assertEquals(0x08.toByte(), emptyCompressed[2])
        assertContentEquals(ByteArray(0), gunzip(emptyCompressed))

        val text = """{"v":1,"sid":"abc","events":[{"seq":0,"ms":123456}]}""".repeat(12)
        val raw = text.encodeToByteArray()
        val compressed = WaveTelemetryGzip.compress(raw)
        assertTrue(compressed.size < raw.size, "Expected gzip output to be smaller than raw payload")
        assertContentEquals(raw, gunzip(compressed))
    }

    @Test
    fun `filters unrecognized local tracks and strips all artist title strings from json`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = HashMap<String, String>()
            var sidCounter = 0
            val store = WaveTelemetryQueueStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/telemetry-test" },
                isOptInEnabled = { true },
                getArtistVectorMap = { null },
                platformNameProvider = { "Java 21" },
                appVersionProvider = { "1.4.9-dev+abc" },
                readStorage = { files[it] },
                writeStorage = { path, text ->
                    files[path] = text
                    true
                },
                deleteStorage = { files.remove(it) != null },
                nowMs = { 1_760_000_000_000L },
                tzOffsetMs = { 0L },
                generateSid = { "a".repeat(31) + (++sidCounter) },
                debounceMs = 0L,
            )

            val unknownLocal = sampleTrack(
                id = "local:/home/user/Music/PrivateArtist/PrivateTrack.mp3",
                realId = null,
                artistId = 0L,
                artistName = "Private Local Artist",
                title = "Secret Demo Tape",
            )
            assertFalse(store.recordOutcome(sampleOutcome(track = unknownLocal)))
            assertEquals(0, store.queuedEventsCount)

            val catalogTrack = sampleTrack(
                id = "102483912",
                realId = "yt:Rk_sAHh9s08",
                artistId = 41114L,
                artistName = "Daft Punk Secret",
                title = "Around The World Private",
            )
            assertTrue(store.recordOutcome(sampleOutcome(track = catalogTrack, mode = "SCENE")))
            assertEquals(1, store.queuedEventsCount)

            val lease = store.peekNextBatch(
                modelDeltaInput = WaveTelemetryModelDeltaInput(
                    weightsEpoch = 5,
                    deltaWeights = List(16) { 0.1f },
                    deltaBias = -0.25f,
                    totalSteps = 140L,
                ),
            )
            assertNotNull(lease)
            assertEquals("desktop", lease.batch.plat)
            assertEquals("1.4", lease.batch.appVer)
            assertEquals("SCENE", lease.batch.events.single().mode)
            assertEquals(102483912u, lease.batch.events.single().ymTid)
            assertEquals("Rk_sAHh9s08", lease.batch.events.single().ytVid)
            assertEquals(41114, lease.batch.events.single().ymAid)
            assertNotNull(lease.batch.events.single().artH64)
            assertNotNull(lease.batch.events.single().songH64)
            assertEquals(987654321012345678uL, lease.batch.events.single().vtag)
            assertEquals(16, lease.batch.impressions.single().x.size)
            assertEquals(1.4321f, lease.batch.impressions.single().priorLogit)
            assertEquals(-0.2154f, lease.batch.impressions.single().personalAdj)
            assertEquals(100, lease.batch.modelDelta?.stepBucket)

            val wireJson = WaveTelemetrySchema.wireJson.encodeToString(
                WaveTelemetryBatchRequest.serializer(),
                lease.batch,
            )
            assertFalse(wireJson.contains("Daft Punk", ignoreCase = true))
            assertFalse(wireJson.contains("Around The World", ignoreCase = true))
            assertFalse(wireJson.contains("Private", ignoreCase = true))
            assertFalse(wireJson.contains("Secret", ignoreCase = true))
            assertFalse(wireJson.contains("/home/user", ignoreCase = true))

            store.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `disabling opt in immediately clears in memory and persisted queue`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = HashMap<String, String>()
            var optIn = false
            val store = WaveTelemetryQueueStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/telemetry-clear" },
                isOptInEnabled = { optIn },
                readStorage = { files[it] },
                writeStorage = { path, text ->
                    files[path] = text
                    true
                },
                deleteStorage = { files.remove(it) != null },
                nowMs = { 1_760_000_000_000L },
                tzOffsetMs = { 0L },
                generateSid = { "1234567890abcdef1234567890abcdef" },
                debounceMs = 0L,
            )

            assertFalse(store.recordOutcome(sampleOutcome()))
            assertEquals(0, store.queuedEventsCount)

            optIn = true
            assertTrue(store.recordOutcome(sampleOutcome()))
            store.flushNowForTest()
            val expectedPath = WaveTelemetryQueueStore.storagePath("/tmp/telemetry-clear")
            assertTrue(files.containsKey(expectedPath))
            assertEquals(1, store.queuedEventsCount)

            optIn = false
            store.clearImmediatelyAndAwait()
            assertEquals(0, store.queuedEventsCount)
            assertFalse(files.containsKey(expectedPath))
            assertNull(store.peekNextBatch())

            store.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `separates different sessions across batches and preserves one sid per post`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = HashMap<String, String>()
            var now = 1_760_000_000_000L
            var sidIdx = 0
            val store = WaveTelemetryQueueStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/telemetry-sids" },
                isOptInEnabled = { true },
                readStorage = { files[it] },
                writeStorage = { path, text ->
                    files[path] = text
                    true
                },
                deleteStorage = { files.remove(it) != null },
                nowMs = { now },
                tzOffsetMs = { 0L },
                generateSid = { "f".repeat(31) + (++sidIdx) },
                debounceMs = 0L,
            )

            assertTrue(store.recordOutcome(sampleOutcome(track = sampleTrack(id = "1001", realId = null))))
            now += 15_000L
            assertTrue(store.recordOutcome(sampleOutcome(track = sampleTrack(id = "1002", realId = null))))

            store.startNewSession()
            now += 10_000L
            assertTrue(store.recordOutcome(sampleOutcome(track = sampleTrack(id = "2001", realId = null))))

            // Roll over to next calendar day -> must create a 3rd session automatically.
            now += 86_400_000L
            assertTrue(store.recordOutcome(sampleOutcome(track = sampleTrack(id = "3001", realId = null))))

            assertEquals(4, store.queuedEventsCount)

            val first = store.peekNextBatch()
            assertNotNull(first)
            assertEquals(2, first.batch.events.size)
            assertEquals(listOf(0, 1), first.batch.events.map { it.seq })
            assertEquals(15, first.batch.events[1].dt)
            store.acknowledgeBatch(first)

            val second = store.peekNextBatch()
            assertNotNull(second)
            assertNotEquals(first.sid, second.sid)
            assertEquals(1, second.batch.events.size)
            assertEquals(0, second.batch.events.single().seq)
            store.acknowledgeBatch(second)

            val third = store.peekNextBatch()
            assertNotNull(third)
            assertNotEquals(second.sid, third.sid)
            assertEquals(1, third.batch.events.size)
            assertEquals(0, third.batch.events.single().seq)
            store.acknowledgeBatch(third)

            assertNull(store.peekNextBatch())
            assertEquals(0, store.queuedEventsCount)

            store.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `solves 16 bit micro pow bound to body sha256 and rejects excessive difficulty`() = runBlocking {
        val bodyHex = Sha256.hex("""{"v":1,"events":[]}""".encodeToByteArray())
        val token = "tok_test_2026"

        val solved = WaveTelemetryUploader.solveMicroPow(
            token = token,
            bodySha256Hex = bodyHex,
            bits = 16,
            maxBudgetMs = 15_000L,
        )
        assertNotNull(solved)
        assertEquals(token, solved.token)
        val digest = Sha256.digest("$token:$bodyHex:${solved.nonce}".encodeToByteArray())
        assertTrue(
            WaveTelemetryUploader.countLeadingZeroBits(digest) >= 16,
            "Expected at least 16 leading zero bits",
        )

        val rejected = WaveTelemetryUploader.solveMicroPow(
            token = token,
            bodySha256Hex = bodyHex,
            bits = 21,
            maxBudgetMs = 250L,
        )
        assertNull(rejected)
    }

    @Test
    fun `uploader sends anonymous gzipped batches separately per sid with pow and handles redirect`() = runBlocking {
        val receivedBatches = CopyOnWriteArrayList<WaveTelemetryBatchRequest>()
        val challengeCount = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val redirectedUrl = "https://telemetry.example.invalid"

        server.createContext(WaveTelemetryUploader.CHALLENGE_PATH) { ex ->
            challengeCount.incrementAndGet()
            val body = """{"ts_hour":1760000000,"bits":12,"token":"chal_${challengeCount.get()}"}""".encodeToByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext(WaveTelemetryUploader.TELEMETRY_PATH) { ex ->
            val enc = ex.requestHeaders.getFirst("Content-Encoding")
            val tok = ex.requestHeaders.getFirst(WaveTelemetryUploader.HEADER_POW_TOKEN).orEmpty()
            val nonce = ex.requestHeaders.getFirst(WaveTelemetryUploader.HEADER_POW_NONCE).orEmpty()
            val rawCompressed = ex.requestBody.use { it.readBytes() }
            val bodyHashHex = Sha256.hex(rawCompressed)
            val digest = Sha256.digest("$tok:$bodyHashHex:$nonce".encodeToByteArray())
            val powOk = WaveTelemetryUploader.countLeadingZeroBits(digest) >= 12
            if (enc != "gzip" || !powOk) {
                ex.sendResponseHeaders(400, -1)
                ex.close()
                return@createContext
            }
            val decoded = gunzip(rawCompressed).decodeToString()
            val parsed = WaveTelemetrySchema.wireJson.decodeFromString(WaveTelemetryBatchRequest.serializer(), decoded)
            receivedBatches.add(parsed)
            if (receivedBatches.size == 2) {
                ex.responseHeaders.add("X-RecSys-Redirect", redirectedUrl)
            }
            ex.sendResponseHeaders(204, -1)
            ex.close()
        }
        server.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = HashMap<String, String>()
            var sidIdx = 0
            val store = WaveTelemetryQueueStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/telemetry-upload-anon" },
                isOptInEnabled = { true },
                readStorage = { files[it] },
                writeStorage = { p, t -> files[p] = t; true },
                deleteStorage = { files.remove(it) != null },
                nowMs = { 1_760_000_000_000L },
                tzOffsetMs = { 0L },
                generateSid = { "b".repeat(31) + (++sidIdx) },
                debounceMs = 0L,
            )
            store.recordOutcome(sampleOutcome(track = sampleTrack(id = "5001", realId = null)))
            store.startNewSession()
            store.recordOutcome(sampleOutcome(track = sampleTrack(id = "5002", realId = null), endReason = "DISLIKE", verdict = "SKIP"))

            val uploader = WaveTelemetryUploader(
                scope = scope,
                queueStore = store,
                isOptInEnabled = { true },
                recSysClient = null,
                fallbackBaseUrlProvider = { baseUrl },
                interBatchDelayMsProvider = { 0L },
                powBudgetMs = 5_000L,
            )

            val sent = uploader.flushPendingBatches()
            assertEquals(2, sent)
            assertEquals(2, receivedBatches.size)
            assertNotEquals(receivedBatches[0].sid, receivedBatches[1].sid)
            assertEquals("DISLIKE", receivedBatches[1].events.single().end)
            assertEquals(0, store.queuedEventsCount)
            assertEquals(redirectedUrl, store.currentRedirectBaseUrl())

            uploader.close()
            store.close()
        } finally {
            server.stop(0)
            scope.cancel()
        }
    }

    @Test
    fun `uploader sends authenticated batch with bearer token without pow challenge`() = runBlocking {
        val seenAuth = CopyOnWriteArrayList<String>()
        val seenDevice = CopyOnWriteArrayList<String>()
        val challengeHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext(WaveTelemetryUploader.CHALLENGE_PATH) { ex ->
            challengeHits.incrementAndGet()
            ex.sendResponseHeaders(500, -1)
            ex.close()
        }
        server.createContext(WaveTelemetryUploader.TELEMETRY_PATH) { ex ->
            seenAuth.add(ex.requestHeaders.getFirst("Authorization").orEmpty())
            seenDevice.add(ex.requestHeaders.getFirst("X-Device-Id").orEmpty())
            val compressed = ex.requestBody.use { it.readBytes() }
            val text = gunzip(compressed).decodeToString()
            val batch = WaveTelemetrySchema.wireJson.decodeFromString(WaveTelemetryBatchRequest.serializer(), text)
            assertEquals(1, batch.events.size)
            ex.sendResponseHeaders(204, -1)
            ex.close()
        }
        server.start()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val now = 1_760_000_000_000L
            val creds = RemoteWaveCredentials(
                apiBaseUrl = baseUrl,
                accessToken = "tok_live_123",
                refreshToken = "ref_123",
                expiresAtSec = (now / 1_000L) + 3600L,
                deviceId = "dev_test_01",
                enabled = true,
            )
            val cfg = HashMap<String, String>()
            cfg[io.github.audiz.AppConfigKeys.WAVE_SERVER_CREDENTIALS] =
                RecSysWaveClient.json.encodeToString(RemoteWaveCredentials.serializer(), creds)
            val recSysClient = RecSysWaveClient(
                loadConfig = { cfg[it] },
                saveConfig = { k, v -> cfg[k] = v },
                nowMs = { now },
            )
            val store = WaveTelemetryQueueStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/telemetry-upload-auth" },
                isOptInEnabled = { true },
                readStorage = { null },
                writeStorage = { _, _ -> true },
                deleteStorage = { true },
                nowMs = { now },
                tzOffsetMs = { 0L },
                generateSid = { "c".repeat(32) },
                debounceMs = 0L,
            )
            store.recordOutcome(sampleOutcome())

            val uploader = WaveTelemetryUploader(
                scope = scope,
                queueStore = store,
                isOptInEnabled = { true },
                recSysClient = recSysClient,
                nowMs = { now },
                interBatchDelayMsProvider = { 0L },
            )

            val sent = uploader.flushPendingBatches()
            assertEquals(1, sent)
            assertEquals(0, challengeHits.get())
            assertEquals(listOf("Bearer tok_live_123"), seenAuth)
            assertEquals(listOf("dev_test_01"), seenDevice)
            assertEquals(0, store.queuedEventsCount)

            uploader.close()
            store.close()
        } finally {
            server.stop(0)
            scope.cancel()
        }
    }

    @Test
    fun `never falls back to external proxy for cleartext http or loopback endpoints`() = runBlocking {
        assertFalse(WaveTelemetryUploader.isProxyFallbackAllowed("http://127.0.0.1:8787"))
        assertFalse(WaveTelemetryUploader.isProxyFallbackAllowed("http://telemetry.example.com"))
        assertFalse(WaveTelemetryUploader.isProxyFallbackAllowed("https://127.0.0.1:8787"))
        assertFalse(WaveTelemetryUploader.isProxyFallbackAllowed("https://localhost:8443"))
        assertFalse(WaveTelemetryUploader.isProxyFallbackAllowed("https://[::1]:8443"))
        assertFalse(WaveTelemetryUploader.isProxyFallbackAllowed("https://10.66.66.2:8787"))
        assertFalse(WaveTelemetryUploader.isProxyFallbackAllowed("https://192.168.1.50:8443"))
        assertFalse(WaveTelemetryUploader.isProxyFallbackAllowed("https://172.20.0.5:8443"))
        assertTrue(WaveTelemetryUploader.isProxyFallbackAllowed("https://edge.example.com"))
        assertTrue(WaveTelemetryUploader.isProxyFallbackAllowed("https://fcn-edge.example.com:8443"))

        val closedLocalSocket = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val deadPort = closedLocalSocket.address.port
        closedLocalSocket.stop(0)
        val deadLocalUrl = "http://127.0.0.1:$deadPort"

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val now = 1_760_000_000_000L
            val creds = RemoteWaveCredentials(
                apiBaseUrl = deadLocalUrl,
                accessToken = "tok_local_secret",
                refreshToken = "ref_local_secret",
                expiresAtSec = (now / 1_000L) + 3600L,
                deviceId = "dev_local_01",
                enabled = true,
            )
            val cfg = HashMap<String, String>()
            cfg[io.github.audiz.AppConfigKeys.WAVE_SERVER_CREDENTIALS] =
                RecSysWaveClient.json.encodeToString(RemoteWaveCredentials.serializer(), creds)
            val recSysClient = RecSysWaveClient(
                loadConfig = { cfg[it] },
                saveConfig = { k, v -> cfg[k] = v },
                nowMs = { now },
            )
            val store = WaveTelemetryQueueStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/telemetry-no-proxy-leak" },
                isOptInEnabled = { true },
                readStorage = { null },
                writeStorage = { _, _ -> true },
                deleteStorage = { true },
                nowMs = { now },
                tzOffsetMs = { 0L },
                generateSid = { "d".repeat(32) },
                debounceMs = 0L,
            )
            store.recordOutcome(sampleOutcome())

            val proxyInvocations = AtomicInteger(0)
            val uploader = WaveTelemetryUploader(
                scope = scope,
                queueStore = store,
                isOptInEnabled = { true },
                recSysClient = recSysClient,
                proxyHttpClientProvider = {
                    proxyInvocations.incrementAndGet()
                    error("External proxy must never be queried for local http endpoint")
                },
                nowMs = { now },
                interBatchDelayMsProvider = { 0L },
            )

            val sent = uploader.flushPendingBatches()
            assertEquals(0, sent)
            assertEquals(0, proxyInvocations.get())
            assertEquals(1, store.queuedEventsCount)

            uploader.close()
            store.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `persisted reload and multi hour idle gap rotate sid without gluing sessions`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = HashMap<String, String>()
            var now = 1_760_000_000_000L
            var sidIdx = 0

            val firstRunStore = WaveTelemetryQueueStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/telemetry-restart" },
                isOptInEnabled = { true },
                readStorage = { files[it] },
                writeStorage = { p, t -> files[p] = t; true },
                deleteStorage = { files.remove(it) != null },
                nowMs = { now },
                tzOffsetMs = { 0L },
                generateSid = { "e".repeat(31) + (++sidIdx) },
                debounceMs = 0L,
            )
            assertTrue(firstRunStore.recordOutcome(sampleOutcome(track = sampleTrack(id = "7001", realId = null))))
            firstRunStore.flushNowForTest()
            firstRunStore.close()

            now += 600_000L
            val secondRunStore = WaveTelemetryQueueStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/telemetry-restart" },
                isOptInEnabled = { true },
                readStorage = { files[it] },
                writeStorage = { p, t -> files[p] = t; true },
                deleteStorage = { files.remove(it) != null },
                nowMs = { now },
                tzOffsetMs = { 0L },
                generateSid = { "e".repeat(31) + (++sidIdx) },
                debounceMs = 0L,
            )
            secondRunStore.startNewSession()
            secondRunStore.awaitLoaded()
            assertTrue(secondRunStore.recordOutcome(sampleOutcome(track = sampleTrack(id = "7002", realId = null))))

            now += WaveTelemetryQueueStore.MAX_SESSION_IDLE_MS + 5_000L
            assertTrue(secondRunStore.recordOutcome(sampleOutcome(track = sampleTrack(id = "7003", realId = null))))

            assertEquals(3, secondRunStore.queuedEventsCount)

            val b1 = assertNotNull(secondRunStore.peekNextBatch())
            assertEquals("e".repeat(31) + "1", b1.sid)
            assertEquals(1, b1.batch.events.size)
            secondRunStore.acknowledgeBatch(b1)

            val b2 = assertNotNull(secondRunStore.peekNextBatch())
            assertEquals("e".repeat(31) + "2", b2.sid)
            assertEquals(1, b2.batch.events.size)
            assertEquals(0, b2.batch.events.single().seq)
            secondRunStore.acknowledgeBatch(b2)

            val b3 = assertNotNull(secondRunStore.peekNextBatch())
            assertEquals("e".repeat(31) + "3", b3.sid)
            assertEquals(1, b3.batch.events.size)
            assertEquals(0, b3.batch.events.single().seq)
            assertEquals(0, b3.batch.events.single().dt)
            secondRunStore.acknowledgeBatch(b3)

            assertNull(secondRunStore.peekNextBatch())
            secondRunStore.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `telemetry batch encodes library bucket source mask and skip before audio flag`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            assertEquals(0, WaveTelemetrySchema.libraryBucketForCount(0))
            assertEquals(1, WaveTelemetrySchema.libraryBucketForCount(15))
            assertEquals(2, WaveTelemetrySchema.libraryBucketForCount(80))
            assertEquals(3, WaveTelemetrySchema.libraryBucketForCount(320))
            assertEquals(4, WaveTelemetrySchema.libraryBucketForCount(1_200))
            assertEquals(
                WaveTelemetrySchema.SOURCE_MASK_YANDEX or WaveTelemetrySchema.SOURCE_MASK_YOUTUBE,
                WaveTelemetrySchema.buildSourceMask(hasYandex = true, hasYouTube = true, hasLocal = false),
            )

            val store = WaveTelemetryQueueStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/telemetry-ctx" },
                isOptInEnabled = { true },
                libraryBucketProvider = { 2 },
                sourceMaskProvider = { WaveTelemetrySchema.SOURCE_MASK_YANDEX or WaveTelemetrySchema.SOURCE_MASK_LOCAL },
                readStorage = { null },
                writeStorage = { _, _ -> true },
                deleteStorage = { true },
                nowMs = { 1_800_000_000_000L },
                tzOffsetMs = { 0L },
                generateSid = { "f".repeat(32) },
                debounceMs = 0L,
            )
            store.awaitLoaded()
            assertTrue(
                store.recordOutcome(
                    sampleOutcome(
                        endReason = "USER_SKIP",
                        verdict = "SKIP",
                    ).copy(
                        listenedMs = 0L,
                        skippedBeforeAudio = true,
                    )
                )
            )
            val lease = assertNotNull(store.peekNextBatch())
            assertEquals(2, lease.batch.libraryBucket)
            assertEquals(5, lease.batch.sourceMask)
            val ev = lease.batch.events.single()
            assertTrue((ev.flags and WaveTelemetrySchema.FLAG_SKIP_BEFORE_AUDIO) != 0)
            store.close()
        } finally {
            scope.cancel()
        }
    }
}

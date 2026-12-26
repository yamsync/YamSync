package io.github.audiz.wave.telemetry

import io.github.audiz.DispatcherIO
import io.github.audiz.core.BuildInfo
import io.github.audiz.currentTimeMillis
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.Sha256
import io.github.audiz.wave.remote.RecSysWaveClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.random.Random

internal data class WaveTelemetryPowSolution(
    val token: String,
    val nonce: Long,
)

internal class WaveTelemetryUploader(
    private val scope: CoroutineScope,
    private val queueStore: WaveTelemetryQueueStore,
    private val isOptInEnabled: () -> Boolean,
    private val recSysClient: RecSysWaveClient? = null,
    private val modelDeltaProvider: () -> WaveTelemetryModelDeltaInput? = { null },
    private val fallbackBaseUrlProvider: () -> String = { BuildInfo.TELEMETRY_BASE_URL },
    private val directHttpClientProvider: () -> HttpClient = ::defaultDirectHttpClient,
    private val proxyHttpClientProvider: () -> HttpClient? = { null },
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val interBatchDelayMsProvider: () -> Long = { Random.nextLong(3_000L, 8_001L) },
    private val startupDelayMsProvider: () -> Long = { Random.nextLong(25_000L, 55_001L) },
    private val pauseDelayMs: Long = PAUSE_TRIGGER_DELAY_MS,
    private val powBudgetMs: Long = MAX_POW_BUDGET_MS,
) {
    private val stateLock = Any()
    private val uploadMutex = Mutex()
    private val directClientLazy = lazy { directHttpClientProvider() }

    private var lastThresholdTriggerAtMs: Long = 0L
    private var backoffUntilMs: Long = 0L
    private var consecutiveFailures: Int = 0
    private var wasWavePlaying: Boolean = false
    private var pauseFlushJob: Job? = null
    private var startupFlushJob: Job? = null
    private var activeFlushJob: Job? = null

    fun scheduleStartupFlush() {
        synchronized(stateLock) {
            if (startupFlushJob != null) return
            startupFlushJob = scope.launch(DispatcherIO) {
                val waitMs = startupDelayMsProvider().coerceAtLeast(0L)
                if (waitMs > 0L) delay(waitMs)
                if (!isOptInEnabled()) return@launch
                queueStore.awaitLoaded()
                if (queueStore.queuedEventsCount > 0) {
                    flushPendingBatches()
                }
            }
        }
    }

    fun onEventRecorded(queuedCount: Int) {
        if (!isOptInEnabled() || queuedCount < THRESHOLD_EVENT_COUNT) return
        val now = nowMs()
        val shouldLaunch = synchronized(stateLock) {
            if (now < backoffUntilMs) return@synchronized false
            if (lastThresholdTriggerAtMs > 0L && now - lastThresholdTriggerAtMs < THRESHOLD_INTERVAL_MS) {
                return@synchronized false
            }
            if (activeFlushJob?.isActive == true) return@synchronized false
            lastThresholdTriggerAtMs = now
            true
        }
        if (shouldLaunch) {
            launchFlush()
        }
    }

    fun onWavePlaybackActiveChanged(isWavePlaying: Boolean) {
        synchronized(stateLock) {
            val prev = wasWavePlaying
            wasWavePlaying = isWavePlaying
            if (isWavePlaying) {
                pauseFlushJob?.cancel()
                pauseFlushJob = null
                return
            }
            if (!prev || !isOptInEnabled()) return
            pauseFlushJob?.cancel()
            pauseFlushJob = scope.launch(DispatcherIO) {
                if (pauseDelayMs > 0L) delay(pauseDelayMs)
                if (!isOptInEnabled()) return@launch
                val stillIdle = synchronized(stateLock) { !wasWavePlaying }
                if (!stillIdle) return@launch
                queueStore.awaitLoaded()
                if (queueStore.queuedEventsCount > 0) {
                    flushPendingBatches()
                }
            }
        }
    }

    fun onOptInChanged(enabled: Boolean) {
        synchronized(stateLock) {
            if (!enabled) {
                pauseFlushJob?.cancel()
                pauseFlushJob = null
                activeFlushJob?.cancel()
                activeFlushJob = null
                consecutiveFailures = 0
                backoffUntilMs = 0L
            }
        }
    }

    fun close() {
        synchronized(stateLock) {
            pauseFlushJob?.cancel()
            startupFlushJob?.cancel()
            activeFlushJob?.cancel()
        }
        if (directClientLazy.isInitialized()) {
            runCatching { directClientLazy.value.close() }
        }
    }

    private fun launchFlush() {
        synchronized(stateLock) {
            if (activeFlushJob?.isActive == true) return
            activeFlushJob = scope.launch(DispatcherIO) {
                flushPendingBatches()
            }
        }
    }

    internal suspend fun flushPendingBatches(maxBatches: Int = MAX_BATCHES_PER_FLUSH): Int =
        withContext(DispatcherIO) {
            uploadMutex.withLock {
                if (!isOptInEnabled()) return@withLock 0
                if (nowMs() < synchronized(stateLock) { backoffUntilMs }) return@withLock 0
                queueStore.awaitLoaded()

                var sentCount = 0
                while (sentCount < maxBatches) {
                    if (!isOptInEnabled()) break
                    val prepared = prepareSizedBatch() ?: break
                    val (lease, gzipBytes) = prepared
                    val outcome = sendSingleBatch(gzipBytes)
                    when (outcome) {
                        is SingleBatchOutcome.Accepted -> {
                            queueStore.acknowledgeBatch(lease, markModelDeltaSent = lease.includesModelDelta)
                            recordSuccess()
                            sentCount++
                            if (queueStore.queuedEventsCount <= 0) break
                            val pauseMs = interBatchDelayMsProvider().coerceAtLeast(0L)
                            if (pauseMs > 0L && sentCount < maxBatches) {
                                delay(pauseMs)
                            }
                        }
                        is SingleBatchOutcome.DropInvalid -> {
                            queueStore.acknowledgeBatch(lease, markModelDeltaSent = false)
                            break
                        }
                        is SingleBatchOutcome.RateLimited -> {
                            applyBackoff(outcome.retryAfterMs)
                            break
                        }
                        is SingleBatchOutcome.RetryLater -> {
                            recordFailure()
                            break
                        }
                        is SingleBatchOutcome.NoEndpoint -> {
                            break
                        }
                    }
                }
                sentCount
            }
        }

    private fun prepareSizedBatch(): Pair<WaveTelemetryBatchLease, ByteArray>? {
        val deltaInput = modelDeltaProvider()
        var limit = WaveTelemetrySchema.MAX_EVENTS_PER_BATCH
        while (limit >= 1) {
            val lease = queueStore.peekNextBatch(maxEvents = limit, modelDeltaInput = deltaInput)
                ?: return null
            val rawBytes = WaveTelemetrySchema.wireJson
                .encodeToString(WaveTelemetryBatchRequest.serializer(), lease.batch)
                .encodeToByteArray()
            if (rawBytes.size <= MAX_RAW_BODY_BYTES) {
                val gzipBytes = WaveTelemetryGzip.compress(rawBytes)
                if (gzipBytes.size <= MAX_COMPRESSED_BODY_BYTES) {
                    return lease to gzipBytes
                }
            }
            if (lease.batch.events.size <= 1) {
                return null
            }
            limit = (lease.batch.events.size / 2).coerceAtLeast(1)
        }
        return null
    }

    private sealed interface SingleBatchOutcome {
        data object Accepted : SingleBatchOutcome
        data object DropInvalid : SingleBatchOutcome
        data class RateLimited(val retryAfterMs: Long) : SingleBatchOutcome
        data object RetryLater : SingleBatchOutcome
        data object NoEndpoint : SingleBatchOutcome
    }

    private data class EndpointTarget(
        val baseUrl: String,
        val authenticated: Boolean,
        val deviceId: String = "",
    )

    private fun resolveEndpointTarget(): EndpointTarget? {
        val creds = recSysClient?.snapshotCredentials()
        if (creds != null && creds.isConnected && !creds.authInvalidated) {
            val url = creds.apiBaseUrl.trim().trimEnd('/')
            if (isAllowedEndpointUrl(url)) {
                return EndpointTarget(
                    baseUrl = url,
                    authenticated = true,
                    deviceId = creds.deviceId,
                )
            }
        }
        val anonUrl = queueStore.currentRedirectBaseUrl()
            .ifBlank { fallbackBaseUrlProvider().trim().trimEnd('/') }
        if (!isAllowedEndpointUrl(anonUrl)) return null
        return EndpointTarget(
            baseUrl = anonUrl,
            authenticated = false,
        )
    }

    private suspend fun sendSingleBatch(gzipBytes: ByteArray): SingleBatchOutcome {
        val target = resolveEndpointTarget() ?: return SingleBatchOutcome.NoEndpoint
        return if (target.authenticated) {
            sendAuthenticatedBatch(target, gzipBytes)
        } else {
            sendAnonymousBatch(target, gzipBytes)
        }
    }

    private suspend fun sendAuthenticatedBatch(
        target: EndpointTarget,
        gzipBytes: ByteArray,
    ): SingleBatchOutcome {
        val client = recSysClient ?: return SingleBatchOutcome.NoEndpoint
        var attempt = 0
        while (attempt < 2) {
            val token = client.ensureValidAccessToken(forceRefresh = attempt > 0)
                ?: return SingleBatchOutcome.RetryLater
            val activeCreds = client.snapshotCredentials()
            val baseUrl = activeCreds.apiBaseUrl.trim().trimEnd('/').ifBlank { target.baseUrl }
            val result = executeWithProxyFallback(baseUrl) { http ->
                http.post("$baseUrl$TELEMETRY_PATH") {
                    timeout {
                        requestTimeoutMillis = REQUEST_TIMEOUT_MS
                        connectTimeoutMillis = CONNECT_TIMEOUT_MS
                        socketTimeoutMillis = REQUEST_TIMEOUT_MS
                    }
                    header(HttpHeaders.Authorization, "Bearer $token")
                    header(HEADER_DEVICE_ID, activeCreds.deviceId)
                    header(HttpHeaders.ContentEncoding, "gzip")
                    contentType(ContentType.Application.Json)
                    setBody(gzipBytes)
                }
            } ?: return SingleBatchOutcome.RetryLater

            val response = result.first
            if (response.status == HttpStatusCode.Unauthorized && attempt == 0) {
                attempt++
                continue
            }
            if (isSuccessStatus(response.status)) {
                client.applyRedirectBaseUrl(response.headers[HEADER_REDIRECT], baseUrl)
                return SingleBatchOutcome.Accepted
            }
            return mapErrorStatus(response)
        }
        return SingleBatchOutcome.RetryLater
    }

    private suspend fun sendAnonymousBatch(
        target: EndpointTarget,
        gzipBytes: ByteArray,
    ): SingleBatchOutcome {
        val challengeCall = executeWithProxyFallback(target.baseUrl) { http ->
            http.get("${target.baseUrl}$CHALLENGE_PATH") {
                timeout {
                    requestTimeoutMillis = CHALLENGE_TIMEOUT_MS
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = CHALLENGE_TIMEOUT_MS
                }
            }
        } ?: return SingleBatchOutcome.RetryLater

        val (challengeResp, usedProxy) = challengeCall
        if (challengeResp.status == HttpStatusCode.ServiceUnavailable) {
            return SingleBatchOutcome.RateLimited(ANON_DISABLED_BACKOFF_MS)
        }
        if (challengeResp.status == HttpStatusCode.TooManyRequests) {
            return mapErrorStatus(challengeResp)
        }
        if (challengeResp.status != HttpStatusCode.OK) {
            return SingleBatchOutcome.RetryLater
        }
        maybeApplyAnonRedirect(challengeResp, target.baseUrl)
        val challenge = try {
            WaveTelemetrySchema.wireJson.decodeFromString(
                WaveTelemetryChallengeResponse.serializer(),
                challengeResp.bodyAsText(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return SingleBatchOutcome.RetryLater
        }

        val powSolution = if (challenge.bits > 0) {
            val bodyHashHex = Sha256.hex(gzipBytes)
            solveMicroPow(
                token = challenge.token,
                bodySha256Hex = bodyHashHex,
                bits = challenge.bits,
                maxBudgetMs = powBudgetMs,
                nowMs = nowMs,
            ) ?: return SingleBatchOutcome.RetryLater
        } else {
            null
        }

        val effectiveUrl = queueStore.currentRedirectBaseUrl().ifBlank { target.baseUrl }
        val postCall = executeWithPreferredClient(effectiveUrl, preferProxy = usedProxy) { http ->
            http.post("$effectiveUrl$TELEMETRY_PATH") {
                timeout {
                    requestTimeoutMillis = REQUEST_TIMEOUT_MS
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = REQUEST_TIMEOUT_MS
                }
                header(HttpHeaders.ContentEncoding, "gzip")
                if (powSolution != null) {
                    header(HEADER_POW_TOKEN, powSolution.token)
                    header(HEADER_POW_NONCE, powSolution.nonce.toString())
                }
                contentType(ContentType.Application.Json)
                setBody(gzipBytes)
            }
        } ?: return SingleBatchOutcome.RetryLater

        if (isSuccessStatus(postCall.status)) {
            maybeApplyAnonRedirect(postCall, effectiveUrl)
            return SingleBatchOutcome.Accepted
        }
        return mapErrorStatus(postCall)
    }

    private suspend fun executeWithProxyFallback(
        baseUrl: String,
        request: suspend (HttpClient) -> HttpResponse,
    ): Pair<HttpResponse, Boolean>? {
        try {
            return request(directClientLazy.value) to false
        } catch (e: CancellationException) {
            throw e
        } catch (directErr: Throwable) {
            if (!isProxyFallbackAllowed(baseUrl)) {
                AppLogger.d(TAG, "Не удалось отправить телеметрию напрямую: ${directErr.message}")
                return null
            }
            val proxyClient = proxyHttpClientProvider()
            if (proxyClient == null || proxyClient === directClientLazy.value) {
                AppLogger.d(TAG, "Не удалось отправить телеметрию напрямую: ${directErr.message}")
                return null
            }
            return try {
                request(proxyClient) to true
            } catch (e: CancellationException) {
                throw e
            } catch (proxyErr: Throwable) {
                AppLogger.d(TAG, "Не удалось отправить телеметрию через прокси: ${proxyErr.message}")
                null
            }
        }
    }

    private suspend fun executeWithPreferredClient(
        baseUrl: String,
        preferProxy: Boolean,
        request: suspend (HttpClient) -> HttpResponse,
    ): HttpResponse? {
        if (preferProxy && isProxyFallbackAllowed(baseUrl)) {
            val proxyClient = proxyHttpClientProvider()
            if (proxyClient != null) {
                return try {
                    request(proxyClient)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }
        }
        return executeWithProxyFallback(baseUrl, request)?.first
    }

    private fun maybeApplyAnonRedirect(response: HttpResponse, currentBaseUrl: String) {
        val raw = response.headers[HEADER_REDIRECT]?.trim()?.trimEnd('/').orEmpty()
        if (raw.isEmpty() || raw == currentBaseUrl) return
        val isHttps = raw.startsWith("https://", ignoreCase = true)
        val allowHttp = currentBaseUrl.startsWith("http://", ignoreCase = true) &&
            raw.startsWith("http://", ignoreCase = true)
        if (isHttps || allowHttp) {
            queueStore.setRedirectBaseUrl(raw)
        }
    }

    private fun isSuccessStatus(status: HttpStatusCode): Boolean =
        status == HttpStatusCode.OK ||
            status == HttpStatusCode.Accepted ||
            status == HttpStatusCode.NoContent

    private fun mapErrorStatus(response: HttpResponse): SingleBatchOutcome = when (response.status) {
        HttpStatusCode.BadRequest,
        HttpStatusCode.PayloadTooLarge,
        -> SingleBatchOutcome.DropInvalid
        HttpStatusCode.TooManyRequests -> {
            val retrySec = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
            val retryMs = ((retrySec ?: 900L).coerceIn(60L, 3_600L)) * 1_000L
            SingleBatchOutcome.RateLimited(retryMs)
        }
        else -> SingleBatchOutcome.RetryLater
    }

    private fun recordSuccess() = synchronized(stateLock) {
        consecutiveFailures = 0
        backoffUntilMs = 0L
    }

    private fun recordFailure() = synchronized(stateLock) {
        consecutiveFailures++
        val delayMs = when (consecutiveFailures) {
            1 -> 2L * 60_000L
            2 -> 10L * 60_000L
            else -> 30L * 60_000L
        }
        backoffUntilMs = nowMs() + delayMs
    }

    private fun applyBackoff(delayMs: Long) = synchronized(stateLock) {
        backoffUntilMs = maxOf(backoffUntilMs, nowMs() + delayMs.coerceAtLeast(60_000L))
    }

    private fun isAllowedEndpointUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("http://", ignoreCase = true)

    companion object {
        private const val TAG = "WaveTelemetryUploader"
        internal const val TELEMETRY_PATH: String = "/api/recsys/telemetry"
        internal const val CHALLENGE_PATH: String = "/api/recsys/telemetry/challenge"

        private const val HEADER_DEVICE_ID: String = "X-Device-Id"
        private const val HEADER_REDIRECT: String = "X-RecSys-Redirect"
        internal const val HEADER_POW_TOKEN: String = "X-Telemetry-Pow-Token"
        internal const val HEADER_POW_NONCE: String = "X-Telemetry-Pow-Nonce"

        internal const val MAX_COMPRESSED_BODY_BYTES: Int = 32 * 1024
        internal const val MAX_RAW_BODY_BYTES: Int = 96 * 1024
        internal const val MAX_POW_BITS: Int = 20
        internal const val MAX_POW_BUDGET_MS: Long = 250L

        internal const val THRESHOLD_EVENT_COUNT: Int = 15
        internal const val THRESHOLD_INTERVAL_MS: Long = 30L * 60_000L
        internal const val PAUSE_TRIGGER_DELAY_MS: Long = 90_000L
        private const val ANON_DISABLED_BACKOFF_MS: Long = 30L * 60_000L
        private const val MAX_BATCHES_PER_FLUSH: Int = 4

        private const val CONNECT_TIMEOUT_MS: Long = 4_000L
        private const val CHALLENGE_TIMEOUT_MS: Long = 5_000L
        private const val REQUEST_TIMEOUT_MS: Long = 12_000L

        internal fun isProxyFallbackAllowed(baseUrl: String): Boolean {
            val trimmed = baseUrl.trim()
            if (!trimmed.startsWith("https://", ignoreCase = true)) return false
            val authority = trimmed.substringAfter("://", "")
                .substringBefore('/')
                .substringBefore('?')
                .substringAfterLast('@')
                .trim()
            if (authority.isEmpty()) return false
            val isBracketedIpv6 = authority.startsWith("[")
            val host = if (isBracketedIpv6) {
                if (!authority.contains(']')) return false
                authority.substringAfter('[').substringBefore(']').trim().lowercase()
            } else {
                authority.substringBefore(':').trim().lowercase()
            }
            if (host.isEmpty()) return false
            if (isBracketedIpv6 || ':' in host) {
                return !(
                    host == "::1" ||
                        host == "::" ||
                        host == "0:0:0:0:0:0:0:1" ||
                        host.startsWith("fe80:") ||
                        host.startsWith("fc") ||
                        host.startsWith("fd") ||
                        host.startsWith("::ffff:127.") ||
                        host.startsWith("::ffff:10.") ||
                        host.startsWith("::ffff:192.168.")
                    )
            }
            if (host == "localhost" ||
                host.endsWith(".localhost") ||
                host.endsWith(".local") ||
                host == "0.0.0.0" ||
                host.startsWith("127.") ||
                host.startsWith("10.") ||
                host.startsWith("192.168.") ||
                host.startsWith("169.254.")
            ) {
                return false
            }
            if (host.startsWith("172.")) {
                val parts = host.split('.')
                val secondOctet = if (parts.size == 4 && parts.all { it.isNotEmpty() && it.all(Char::isDigit) }) {
                    parts[1].toIntOrNull()
                } else {
                    null
                }
                if (secondOctet != null && secondOctet in 16..31) return false
            }
            return true
        }

        internal suspend fun solveMicroPow(
            token: String,
            bodySha256Hex: String,
            bits: Int,
            maxBudgetMs: Long = MAX_POW_BUDGET_MS,
            nowMs: () -> Long = ::currentTimeMillis,
        ): WaveTelemetryPowSolution? {
            if (bits <= 0) return WaveTelemetryPowSolution(token = token, nonce = 0L)
            if (bits > MAX_POW_BITS || token.isBlank() || bodySha256Hex.isBlank()) return null
            val prefix = "$token:$bodySha256Hex:".encodeToByteArray()
            val startMs = nowMs()
            val digitsBuf = ByteArray(20)
            var nonce = 0L
            while (nonce < Long.MAX_VALUE) {
                if ((nonce and 0xFFL) == 0L && nonce > 0L && nowMs() - startMs > maxBudgetMs) {
                    return null
                }
                if ((nonce and 0x3FFL) == 0L && nonce > 0L) {
                    yield()
                }
                val digitLen = writeUnsignedDecimal(nonce, digitsBuf)
                val input = ByteArray(prefix.size + digitLen)
                prefix.copyInto(input)
                digitsBuf.copyInto(
                    destination = input,
                    destinationOffset = prefix.size,
                    startIndex = digitsBuf.size - digitLen,
                    endIndex = digitsBuf.size,
                )
                val digest = Sha256.digest(input)
                if (countLeadingZeroBits(digest) >= bits) {
                    return WaveTelemetryPowSolution(token = token, nonce = nonce)
                }
                nonce++
            }
            return null
        }

        internal fun countLeadingZeroBits(bytes: ByteArray): Int {
            var total = 0
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                if (v == 0) {
                    total += 8
                } else {
                    total += v.countLeadingZeroBits() - 24
                    break
                }
            }
            return total
        }

        private fun writeUnsignedDecimal(value: Long, dst: ByteArray): Int {
            var v = value
            var pos = dst.size
            do {
                pos--
                dst[pos] = ('0'.code + (v % 10L).toInt()).toByte()
                v /= 10L
            } while (v > 0L)
            return dst.size - pos
        }

        private fun defaultDirectHttpClient(): HttpClient = HttpClient {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                socketTimeoutMillis = REQUEST_TIMEOUT_MS
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
            }
        }
    }
}

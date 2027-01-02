package io.github.audiz.wave.remote

import io.github.audiz.AppConfigKeys
import io.github.audiz.core.BuildInfo
import io.github.audiz.currentTimeMillis
import io.github.audiz.loadAppConfig
import io.github.audiz.saveAppConfig
import io.github.audiz.sync.RecSysActivationTicket
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.Sha256
import io.github.audiz.wave.microai.generateRandomHex128
import io.github.audiz.wave.telemetry.WaveTelemetryChallengeResponse
import io.github.audiz.wave.telemetry.WaveTelemetryUploader
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

internal sealed interface RemoteActivationResult {
    data class Success(val devicesUsed: Int, val devicesLimit: Int) : RemoteActivationResult
    data class Failure(val userMessage: String, val devicesUsed: Int? = null, val devicesLimit: Int? = null) : RemoteActivationResult
}

internal sealed interface RemoteNextCallResult {
    data class Success(val response: RemoteNextResponse) : RemoteNextCallResult
    data class Fallback(val reason: String, val authInvalidated: Boolean = false) : RemoteNextCallResult
}

internal sealed interface RemotePackCallResult {
    data class Success(val bytes: ByteArray) : RemotePackCallResult
    data class EpochMismatch(val serverBasisEpoch: Int) : RemotePackCallResult
    data class RateLimited(val retryAfterSec: Long? = null) : RemotePackCallResult
    data class Fallback(val reason: String, val authInvalidated: Boolean = false) : RemotePackCallResult
}

internal data class DownloadedRemoteAssets(
    val version: Int,
    val basisEpoch: Int,
    val vectorsBytes: ByteArray,
    val vectorsSha256: String,
    val catalogBytes: ByteArray?,
    val catalogSha256: String,
)

internal data class ManagedYouTubeSyncDelta(
    val changed: Boolean,
    val isActiveNow: Boolean,
    val needsTokenRefresh: Boolean,
    val shouldAutoEnableYouTube: Boolean,
)

internal class RecSysWaveClient(
    private val httpClientProvider: () -> HttpClient = ::defaultRecSysHttpClient,
    private val loadConfig: (String) -> String? = ::loadAppConfig,
    private val saveConfig: (String, String) -> Unit = ::saveAppConfig,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val generateDeviceId: () -> String = ::generateRandomHex128,
    private val defaultApiBaseUrlProvider: () -> String = { BuildInfo.TELEMETRY_BASE_URL },
) {
    private val credLock = Any()
    private val refreshMutex = Mutex()
    private val autoRegisterMutex = Mutex()

    private var credentials: RemoteWaveCredentials = loadInitialCredentials()
    private var consecutiveFailures: Int = 0
    private var circuitOpenUntilMs: Long = 0L
    private var lastAutoRegisterAttemptMs: Long = 0L

    private val client: HttpClient by lazy { httpClientProvider() }

    private fun loadInitialCredentials(): RemoteWaveCredentials {
        val raw = loadConfig(AppConfigKeys.WAVE_SERVER_CREDENTIALS)?.trim().orEmpty()
        if (raw.isEmpty()) return RemoteWaveCredentials()
        return try {
            json.decodeFromString(RemoteWaveCredentials.serializer(), raw)
        } catch (_: Throwable) {
            RemoteWaveCredentials()
        }
    }

    private fun persistCredentialsLocked(updated: RemoteWaveCredentials) {
        credentials = updated
        runCatching {
            saveConfig(
                AppConfigKeys.WAVE_SERVER_CREDENTIALS,
                json.encodeToString(RemoteWaveCredentials.serializer(), updated),
            )
        }
    }

    fun snapshotCredentials(): RemoteWaveCredentials = synchronized(credLock) { credentials }

    fun isReadyForRequests(): Boolean = synchronized(credLock) {
        val c = credentials
        if (!c.isConnected || !c.enabled || c.authInvalidated) return@synchronized false
        nowMs() >= circuitOpenUntilMs
    }

    fun isConnectedAndEnabled(): Boolean = synchronized(credLock) {
        credentials.isConnected && credentials.enabled && !credentials.authInvalidated
    }

    fun isAbTestEnabled(): Boolean = synchronized(credLock) {
        credentials.abTestEnabled
    }

    fun currentFallbackAudioMode(): Int = synchronized(credLock) {
        val c = credentials
        if (!c.isConnected || !c.enabled || c.authInvalidated) return@synchronized 0
        c.fallbackAudioMode.coerceIn(0, 2)
    }

    fun syncFallbackAudioMode(serverMode: Int): Boolean = synchronized(credLock) {
        val clamped = serverMode.coerceIn(0, 2)
        if (credentials.fallbackAudioMode == clamped) return@synchronized false
        persistCredentialsLocked(credentials.copy(fallbackAudioMode = clamped))
        true
    }

    fun resetCircuitBreaker() = synchronized(credLock) {
        consecutiveFailures = 0
        circuitOpenUntilMs = 0L
    }

    fun setEnabled(enabled: Boolean): RemoteWaveCredentials = synchronized(credLock) {
        val updated = credentials.copy(enabled = enabled)
        persistCredentialsLocked(updated)
        if (enabled) {
            consecutiveFailures = 0
            circuitOpenUntilMs = 0L
        }
        updated
    }

    fun setAbTestEnabled(enabled: Boolean): RemoteWaveCredentials = synchronized(credLock) {
        val updated = credentials.copy(abTestEnabled = enabled)
        persistCredentialsLocked(updated)
        updated
    }

    fun setFeedbackOptIn(optIn: Boolean): RemoteWaveCredentials = synchronized(credLock) {
        val updated = credentials.copy(feedbackOptIn = optIn)
        persistCredentialsLocked(updated)
        updated
    }

    fun recordPersonalPackSynced(atMs: Long = nowMs()): RemoteWaveCredentials = synchronized(credLock) {
        val updated = credentials.copy(lastPersonalPackAtMs = atMs)
        persistCredentialsLocked(updated)
        updated
    }

    fun recordFeedbackSent(atMs: Long = nowMs()): RemoteWaveCredentials = synchronized(credLock) {
        val updated = credentials.copy(lastFeedbackAtMs = atMs)
        persistCredentialsLocked(updated)
        updated
    }

    fun markManagedYouTubeAutoEnabledApplied(): RemoteWaveCredentials = synchronized(credLock) {
        if (credentials.ytAutoEnabledApplied) return@synchronized credentials
        val updated = credentials.copy(ytAutoEnabledApplied = true)
        persistCredentialsLocked(updated)
        updated
    }

    fun syncManagedYouTubeExpiry(serverYtExpiresAt: Long?): ManagedYouTubeSyncDelta = synchronized(credLock) {
        val nowSec = nowMs() / 1_000L
        val prev = credentials.ytExpiresAtSec
        val wasNaturallyExpired = prev != null && prev > 0L && prev <= nowSec
        val resolvedNext = if (serverYtExpiresAt == null && wasNaturallyExpired) prev else serverYtExpiresAt
        val wasActive = credentials.isManagedYouTubeActive(nowSec)
        val changed = prev != resolvedNext
        val updated = if (changed) {
            val nextActive = credentials.copy(ytExpiresAtSec = resolvedNext).isManagedYouTubeActive(nowSec)
            val next = credentials.copy(
                ytExpiresAtSec = resolvedNext,
                ytAutoEnabledApplied = if (nextActive) credentials.ytAutoEnabledApplied else false,
            )
            persistCredentialsLocked(next)
            next
        } else {
            credentials
        }
        val isActiveNow = updated.isManagedYouTubeActive(nowSec)
        ManagedYouTubeSyncDelta(
            changed = changed || (wasActive != isActiveNow),
            isActiveNow = isActiveNow,
            needsTokenRefresh = changed,
            shouldAutoEnableYouTube = isActiveNow && !updated.ytAutoEnabledApplied,
        )
    }

    fun markManagedYouTubeRejected(errorCode: String?): Boolean = synchronized(credLock) {
        val nowSec = nowMs() / 1_000L
        val prev = credentials.ytExpiresAtSec
        when (errorCode) {
            "yt_access_expired" -> {
                val clamped = if (prev != null && prev > 0L) minOf(prev, nowSec) else nowSec
                if (prev == clamped && !credentials.ytAutoEnabledApplied) return@synchronized false
                persistCredentialsLocked(
                    credentials.copy(
                        ytExpiresAtSec = clamped,
                        ytAutoEnabledApplied = false,
                    )
                )
                true
            }
            "yt_access_denied", "yt_abuse_revoked" -> {
                if (prev == null && !credentials.ytAutoEnabledApplied) return@synchronized false
                persistCredentialsLocked(
                    credentials.copy(
                        ytExpiresAtSec = null,
                        ytAutoEnabledApplied = false,
                    )
                )
                true
            }
            else -> false
        }
    }

    fun hasDefaultEndpoint(): Boolean =
        isAllowedEndpointUrl(defaultApiBaseUrlProvider().trim().trimEnd('/'))

    fun disconnect(): RemoteWaveCredentials = synchronized(credLock) {
        val preservedDeviceId = credentials.deviceId
        val cleared = RemoteWaveCredentials(
            deviceId = preservedDeviceId,
            enabled = true,
            abTestEnabled = credentials.abTestEnabled,
            feedbackOptIn = credentials.feedbackOptIn,
            isAutoProvisioned = false,
            autoConnectOptOut = true,
        )
        persistCredentialsLocked(cleared)
        consecutiveFailures = 0
        circuitOpenUntilMs = 0L
        cleared
    }

    suspend fun activateWithTicket(
        rawInput: String,
        deviceName: String,
        platform: String,
    ): RemoteActivationResult {
        val ticket = RecSysActivationTicket.parse(rawInput)
            ?: return RemoteActivationResult.Failure(
                "Некорректный код подключения. Скопируйте ссылку или код целиком из Telegram-бота.",
            )
        val deviceId = synchronized(credLock) {
            credentials.deviceId.ifBlank {
                val created = generateDeviceId()
                persistCredentialsLocked(credentials.copy(deviceId = created))
                created
            }
        }
        val reqBody = json.encodeToString(
            RemoteActivateRequest.serializer(),
            RemoteActivateRequest(
                oneTimeCode = ticket.oneTimeCode,
                deviceId = deviceId,
                deviceName = deviceName.trim().ifEmpty { "YamSync" }.take(64),
                platform = platform.trim().ifEmpty { "unknown" }.take(32),
            ),
        )
        val response = try {
            client.post("${ticket.apiBaseUrl}/api/recsys/activate") {
                timeout {
                    requestTimeoutMillis = ACTIVATE_TIMEOUT_MS
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = ACTIVATE_TIMEOUT_MS
                }
                contentType(ContentType.Application.Json)
                setBody(reqBody)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return RemoteActivationResult.Failure(
                "Не удалось связаться с сервером рекомендаций. Проверьте подключение к сети.",
            )
        }

        if (response.status == HttpStatusCode.OK) {
            val parsed = try {
                json.decodeFromString(RemoteActivateResponse.serializer(), response.bodyAsText())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return RemoteActivationResult.Failure("Сервер вернул некорректный ответ при активации.")
            }
            val effectiveBaseUrl = extractRedirectBaseUrl(response, parsed.apiBaseUrl.ifBlank { ticket.apiBaseUrl })
            synchronized(credLock) {
                persistCredentialsLocked(
                    credentials.copy(
                        apiBaseUrl = effectiveBaseUrl,
                        accessToken = parsed.accessToken,
                        refreshToken = parsed.refreshToken,
                        expiresAtSec = parsed.expiresAt,
                        deviceId = deviceId,
                        devicesUsed = parsed.devicesUsed,
                        devicesLimit = parsed.devicesLimit,
                        enabled = true,
                        authInvalidated = false,
                        ytExpiresAtSec = parsed.ytExpiresAt,
                        ytAutoEnabledApplied = false,
                        fallbackAudioMode = parsed.fallbackAudioMode.coerceIn(0, 2),
                        isAutoProvisioned = false,
                        autoConnectOptOut = false,
                    )
                )
                consecutiveFailures = 0
                circuitOpenUntilMs = 0L
            }
            return RemoteActivationResult.Success(
                devicesUsed = parsed.devicesUsed,
                devicesLimit = parsed.devicesLimit,
            )
        }

        val errBody = parseErrorBody(response)
        val userMsg = when (errBody?.error) {
            "device_limit_reached" -> {
                val used = errBody.devicesUsed ?: 3
                val limit = errBody.devicesLimit ?: 3
                "Достигнут лимит устройств ($used/$limit). Отвяжите старое устройство командой /devices в боте и повторите — код не сгорел."
            }
            "invalid_or_expired_ticket" ->
                "Код подключения устарел (действует 10 минут) или уже использован. Получите новый через /connect в боте."
            "quota_revoked_or_expired", "quota_not_found" ->
                "Доступ к серверу рекомендаций не активен или истёк. Проверьте статус через /status в боте."
            else -> when (response.status) {
                HttpStatusCode.TooManyRequests -> "Слишком много попыток подключения. Попробуйте через минуту."
                else -> "Не удалось активировать устройство (код ${response.status.value})."
            }
        }
        return RemoteActivationResult.Failure(
            userMessage = userMsg,
            devicesUsed = errBody?.devicesUsed,
            devicesLimit = errBody?.devicesLimit,
        )
    }

    suspend fun autoRegisterIfNeeded(
        deviceName: String,
        platform: String,
        force: Boolean = false,
    ): RemoteActivationResult? {
        val baseUrl = defaultApiBaseUrlProvider().trim().trimEnd('/')
        if (!isAllowedEndpointUrl(baseUrl)) return null

        val shouldProceed = synchronized(credLock) {
            val c = credentials
            if (c.isConnected && !c.authInvalidated) return@synchronized false
            if (!force && c.authInvalidated && !c.isAutoProvisioned) return@synchronized false
            if (!force && c.autoConnectOptOut) return@synchronized false
            if (!force && lastAutoRegisterAttemptMs > 0L && nowMs() - lastAutoRegisterAttemptMs < AUTO_REGISTER_RETRY_COOLDOWN_MS) {
                return@synchronized false
            }
            true
        }
        if (!shouldProceed) return null

        return autoRegisterMutex.withLock {
            val recheck = synchronized(credLock) {
                val c = credentials
                if (c.isConnected && !c.authInvalidated) return@synchronized false
                if (!force && c.authInvalidated && !c.isAutoProvisioned) return@synchronized false
                if (!force && c.autoConnectOptOut) return@synchronized false
                if (!force && lastAutoRegisterAttemptMs > 0L && nowMs() - lastAutoRegisterAttemptMs < AUTO_REGISTER_RETRY_COOLDOWN_MS) {
                    return@synchronized false
                }
                lastAutoRegisterAttemptMs = nowMs()
                true
            }
            if (!recheck) return@withLock null

            val deviceId = synchronized(credLock) {
                credentials.deviceId.ifBlank {
                    val created = generateDeviceId()
                    persistCredentialsLocked(credentials.copy(deviceId = created))
                    created
                }
            }

            val challengeResp = try {
                client.get("$baseUrl${WaveTelemetryUploader.CHALLENGE_PATH}") {
                    timeout {
                        requestTimeoutMillis = ACTIVATE_TIMEOUT_MS
                        connectTimeoutMillis = CONNECT_TIMEOUT_MS
                        socketTimeoutMillis = ACTIVATE_TIMEOUT_MS
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return@withLock RemoteActivationResult.Failure(
                    "Не удалось связаться с сервером рекомендаций. Проверьте подключение к сети.",
                )
            }

            if (challengeResp.status == HttpStatusCode.ServiceUnavailable) {
                return@withLock RemoteActivationResult.Failure(
                    "Автоматическое подключение временно отключено сервером.",
                )
            }
            if (challengeResp.status != HttpStatusCode.OK) {
                return@withLock RemoteActivationResult.Failure(
                    "Не удалось подготовить подключение (код ${challengeResp.status.value}).",
                )
            }
            val challenge = try {
                json.decodeFromString(WaveTelemetryChallengeResponse.serializer(), challengeResp.bodyAsText())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return@withLock RemoteActivationResult.Failure(
                    "Сервер вернул некорректный ответ при подготовке подключения.",
                )
            }

            val effectiveChallengeUrl = extractRedirectBaseUrl(challengeResp, baseUrl)
            val bodyBytes = json.encodeToString(
                RemoteAutoRegisterRequest.serializer(),
                RemoteAutoRegisterRequest(
                    deviceId = deviceId,
                    deviceName = deviceName.trim().ifEmpty { "YamSync" }.take(64),
                    platform = platform.trim().ifEmpty { "unknown" }.take(32),
                ),
            ).encodeToByteArray()

            val powSolution = if (challenge.bits > 0) {
                WaveTelemetryUploader.solveMicroPow(
                    token = challenge.token,
                    bodySha256Hex = Sha256.hex(bodyBytes),
                    bits = challenge.bits,
                    maxBudgetMs = AUTO_REGISTER_POW_BUDGET_MS,
                    nowMs = nowMs,
                ) ?: return@withLock RemoteActivationResult.Failure(
                    "Не удалось завершить проверку подключения — попробуйте чуть позже.",
                )
            } else {
                null
            }

            val response = try {
                client.post("$effectiveChallengeUrl/api/recsys/auto-register") {
                    timeout {
                        requestTimeoutMillis = ACTIVATE_TIMEOUT_MS
                        connectTimeoutMillis = CONNECT_TIMEOUT_MS
                        socketTimeoutMillis = ACTIVATE_TIMEOUT_MS
                    }
                    if (powSolution != null) {
                        header(WaveTelemetryUploader.HEADER_POW_TOKEN, powSolution.token)
                        header(WaveTelemetryUploader.HEADER_POW_NONCE, powSolution.nonce.toString())
                    }
                    contentType(ContentType.Application.Json)
                    setBody(bodyBytes)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return@withLock RemoteActivationResult.Failure(
                    "Не удалось связаться с сервером рекомендаций. Проверьте подключение к сети.",
                )
            }

            if (response.status == HttpStatusCode.OK) {
                val parsed = try {
                    json.decodeFromString(RemoteActivateResponse.serializer(), response.bodyAsText())
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    return@withLock RemoteActivationResult.Failure(
                        "Сервер вернул некорректный ответ при подключении.",
                    )
                }
                val finalBaseUrl = extractRedirectBaseUrl(response, parsed.apiBaseUrl.ifBlank { effectiveChallengeUrl })
                synchronized(credLock) {
                    // Guard against racing with manual ticket activation that completed while we waited.
                    if (credentials.isConnected && !credentials.authInvalidated && !credentials.isAutoProvisioned) {
                        return@withLock null
                    }
                    persistCredentialsLocked(
                        credentials.copy(
                            apiBaseUrl = finalBaseUrl,
                            accessToken = parsed.accessToken,
                            refreshToken = parsed.refreshToken,
                            expiresAtSec = parsed.expiresAt,
                            deviceId = deviceId,
                            devicesUsed = parsed.devicesUsed,
                            devicesLimit = parsed.devicesLimit,
                            enabled = true,
                            authInvalidated = false,
                            ytExpiresAtSec = parsed.ytExpiresAt,
                            ytAutoEnabledApplied = false,
                            fallbackAudioMode = parsed.fallbackAudioMode.coerceIn(0, 2),
                            isAutoProvisioned = true,
                            autoConnectOptOut = false,
                        )
                    )
                    consecutiveFailures = 0
                    circuitOpenUntilMs = 0L
                }
                return@withLock RemoteActivationResult.Success(
                    devicesUsed = parsed.devicesUsed,
                    devicesLimit = parsed.devicesLimit,
                )
            }

            val errBody = parseErrorBody(response)
            val userMsg = when (errBody?.error) {
                "auto_register_disabled" -> "Автоматическое подключение временно отключено."
                "auto_register_capacity_reached" -> "Свободные слоты автоподключения заполнены — получите код в @YamSync_bot."
                "quota_revoked_or_expired" -> "Доступ для этого устройства ограничен."
                else -> when (response.status) {
                    HttpStatusCode.TooManyRequests -> "Слишком много попыток подключения. Попробуйте позже."
                    else -> "Не удалось подключиться автоматически (код ${response.status.value})."
                }
            }
            RemoteActivationResult.Failure(userMessage = userMsg)
        }
    }

    private fun isAllowedEndpointUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("http://", ignoreCase = true)

    suspend fun fetchNext(
        request: RemoteNextRequest,
        isBackgroundPrefetch: Boolean,
    ): RemoteNextCallResult {
        if (!isReadyForRequests()) {
            return RemoteNextCallResult.Fallback("unavailable_or_circuit_open")
        }
        val payload = fitNextRequestUnderByteCap(request)
        val timeoutMs = if (isBackgroundPrefetch) NEXT_PREFETCH_TIMEOUT_MS else NEXT_URGENT_TIMEOUT_MS

        var attempt = 0
        while (attempt < 2) {
            val token = ensureValidAccessToken(forceRefresh = attempt > 0)
                ?: return RemoteNextCallResult.Fallback("auth_unavailable", authInvalidated = snapshotCredentials().authInvalidated)
            val creds = snapshotCredentials()
            val response = try {
                client.post("${creds.apiBaseUrl}/api/recsys/next") {
                    timeout {
                        requestTimeoutMillis = timeoutMs
                        connectTimeoutMillis = minOf(timeoutMs, CONNECT_TIMEOUT_MS)
                        socketTimeoutMillis = timeoutMs
                    }
                    header(HttpHeaders.Authorization, "Bearer $token")
                    header(HEADER_DEVICE_ID, creds.deviceId)
                    contentType(ContentType.Application.Json)
                    setBody(payload)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                recordNetworkFailure()
                return RemoteNextCallResult.Fallback("network_error: ${e.message ?: "timeout"}")
            }

            if (response.status == HttpStatusCode.Unauthorized && attempt == 0) {
                attempt++
                continue
            }

            return when (response.status) {
                HttpStatusCode.OK -> {
                    maybeApplyRedirectHeader(response, creds.apiBaseUrl)
                    recordSuccess()
                    try {
                        val parsed = json.decodeFromString(RemoteNextResponse.serializer(), response.bodyAsText())
                        RemoteNextCallResult.Success(parsed)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        RemoteNextCallResult.Fallback("decode_error")
                    }
                }
                HttpStatusCode.Unauthorized,
                HttpStatusCode.Forbidden,
                HttpStatusCode.PaymentRequired,
                -> {
                    val err = parseErrorBody(response)
                    if (response.status == HttpStatusCode.Forbidden &&
                        (err?.error == "quota_revoked" || err?.error == "quota_expired")
                    ) {
                        markAuthInvalidated()
                        RemoteNextCallResult.Fallback(err.error, authInvalidated = true)
                    } else if (response.status == HttpStatusCode.Unauthorized && err?.error == "device_revoked") {
                        markAuthInvalidated()
                        RemoteNextCallResult.Fallback("device_revoked", authInvalidated = true)
                    } else {
                        RemoteNextCallResult.Fallback("http_${response.status.value}")
                    }
                }
                HttpStatusCode.TooManyRequests -> RemoteNextCallResult.Fallback("rate_limited")
                HttpStatusCode.PayloadTooLarge -> RemoteNextCallResult.Fallback("payload_too_large")
                else -> {
                    if (response.status.value >= 500) {
                        recordNetworkFailure()
                    }
                    RemoteNextCallResult.Fallback("http_${response.status.value}")
                }
            }
        }
        return RemoteNextCallResult.Fallback("auth_retry_exhausted")
    }

    suspend fun fetchPersonalPack(request: RemotePersonalPackRequest): RemotePackCallResult {
        if (!isConnectedAndEnabled()) {
            return RemotePackCallResult.Fallback("not_connected")
        }
        val body = json.encodeToString(RemotePersonalPackRequest.serializer(), request)
        if (body.encodeToByteArray().size > MAX_NEXT_BODY_BYTES) {
            return RemotePackCallResult.Fallback("payload_too_large")
        }
        var attempt = 0
        while (attempt < 2) {
            val token = ensureValidAccessToken(forceRefresh = attempt > 0)
                ?: return RemotePackCallResult.Fallback("auth_unavailable")
            val creds = snapshotCredentials()
            val response = try {
                client.post("${creds.apiBaseUrl}/api/recsys/personal-pack") {
                    timeout {
                        requestTimeoutMillis = PACK_TIMEOUT_MS
                        connectTimeoutMillis = CONNECT_TIMEOUT_MS
                        socketTimeoutMillis = PACK_TIMEOUT_MS
                    }
                    header(HttpHeaders.Authorization, "Bearer $token")
                    header(HEADER_DEVICE_ID, creds.deviceId)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Ошибка сети при обновлении персонального кэша: ${e.message}")
                return RemotePackCallResult.Fallback("network_error")
            }

            if (response.status == HttpStatusCode.Unauthorized && attempt == 0) {
                attempt++
                continue
            }
            return when (response.status) {
                HttpStatusCode.OK -> {
                    maybeApplyRedirectHeader(response, creds.apiBaseUrl)
                    RemotePackCallResult.Success(response.bodyAsBytes())
                }
                HttpStatusCode.Conflict -> {
                    val err = parseErrorBody(response)
                    val srvEpoch = err?.serverBasisEpoch ?: 0
                    if (srvEpoch > 0) {
                        RemotePackCallResult.EpochMismatch(srvEpoch)
                    } else {
                        RemotePackCallResult.Fallback("epoch_mismatch")
                    }
                }
                HttpStatusCode.TooManyRequests -> {
                    val retryAfterSec = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
                    RemotePackCallResult.RateLimited(retryAfterSec)
                }
                HttpStatusCode.Unauthorized,
                HttpStatusCode.Forbidden,
                -> {
                    val err = parseErrorBody(response)
                    val revoked = (response.status == HttpStatusCode.Forbidden &&
                        (err?.error == "quota_revoked" || err?.error == "quota_expired")) ||
                        (response.status == HttpStatusCode.Unauthorized && err?.error == "device_revoked")
                    if (revoked) {
                        markAuthInvalidated()
                        RemotePackCallResult.Fallback(err?.error ?: "auth_invalidated", authInvalidated = true)
                    } else {
                        RemotePackCallResult.Fallback("http_${response.status.value}")
                    }
                }
                else -> RemotePackCallResult.Fallback("http_${response.status.value}")
            }
        }
        return RemotePackCallResult.Fallback("auth_retry_exhausted")
    }

    suspend fun fetchAssetUpdates(): DownloadedRemoteAssets? {
        if (!isConnectedAndEnabled()) return null
        val token = ensureValidAccessToken(forceRefresh = false) ?: return null
        val creds = snapshotCredentials()

        val manifestResp = try {
            client.get("${creds.apiBaseUrl}/api/recsys/ota/manifest") {
                timeout {
                    requestTimeoutMillis = ASSET_TIMEOUT_MS
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = ASSET_TIMEOUT_MS
                }
                header(HttpHeaders.Authorization, "Bearer $token")
                header(HEADER_DEVICE_ID, creds.deviceId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }
        if (manifestResp.status != HttpStatusCode.OK) return null
        maybeApplyRedirectHeader(manifestResp, creds.apiBaseUrl)

        val manifest = try {
            json.decodeFromString(RemoteAssetsManifest.serializer(), manifestResp.bodyAsText())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }
        val vecMeta = manifest.files.firstOrNull { it.filename == "artist_vectors.bin" } ?: return null
        val vecBytes = downloadAssetFile(creds.apiBaseUrl, token, creds.deviceId, "artist_vectors.bin")
            ?: return null

        val catMeta = manifest.files.firstOrNull { it.filename == "seed_catalog.bin" }
        val catBytes = if (catMeta != null) {
            downloadAssetFile(creds.apiBaseUrl, token, creds.deviceId, "seed_catalog.bin")
        } else {
            null
        }
        return DownloadedRemoteAssets(
            version = manifest.version,
            basisEpoch = manifest.basisEpoch,
            vectorsBytes = vecBytes,
            vectorsSha256 = vecMeta.sha256,
            catalogBytes = catBytes,
            catalogSha256 = catMeta?.sha256.orEmpty(),
        )
    }

    private suspend fun downloadAssetFile(
        baseUrl: String,
        token: String,
        deviceId: String,
        filename: String,
    ): ByteArray? {
        return try {
            val resp = client.get("$baseUrl/api/recsys/ota/$filename") {
                timeout {
                    requestTimeoutMillis = ASSET_TIMEOUT_MS
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = ASSET_TIMEOUT_MS
                }
                header(HttpHeaders.Authorization, "Bearer $token")
                header(HEADER_DEVICE_ID, deviceId)
            }
            if (resp.status == HttpStatusCode.OK) resp.bodyAsBytes() else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun sendDailyFeedback(request: RemoteFeedbackRequest): Boolean {
        val creds = snapshotCredentials()
        if (!creds.isConnected || !creds.enabled || !creds.feedbackOptIn || creds.authInvalidated) return false
        if (request.statsByReason.isEmpty()) return false
        val token = ensureValidAccessToken(forceRefresh = false) ?: return false
        val body = json.encodeToString(RemoteFeedbackRequest.serializer(), request)
        val resp = try {
            client.post("${creds.apiBaseUrl}/api/recsys/feedback") {
                timeout {
                    requestTimeoutMillis = FEEDBACK_TIMEOUT_MS
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = FEEDBACK_TIMEOUT_MS
                }
                header(HttpHeaders.Authorization, "Bearer $token")
                header(HEADER_DEVICE_ID, creds.deviceId)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return false
        }
        return if (resp.status == HttpStatusCode.NoContent || resp.status == HttpStatusCode.OK) {
            maybeApplyRedirectHeader(resp, creds.apiBaseUrl)
            recordFeedbackSent()
            true
        } else {
            false
        }
    }

    suspend fun resolveAudioStream(request: RemoteResolveStreamRequest): RemoteResolveStreamResponse? {
        if (currentFallbackAudioMode() == 0) return null
        val body = json.encodeToString(RemoteResolveStreamRequest.serializer(), request)

        var attempt = 0
        while (attempt < 2) {
            val token = ensureValidAccessToken(forceRefresh = attempt > 0) ?: return null
            val creds = snapshotCredentials()
            val response = try {
                client.post("${creds.apiBaseUrl}/api/recsys/resolve-stream") {
                    timeout {
                        requestTimeoutMillis = RESOLVE_STREAM_TIMEOUT_MS
                        connectTimeoutMillis = CONNECT_TIMEOUT_MS
                        socketTimeoutMillis = RESOLVE_STREAM_TIMEOUT_MS
                    }
                    header(HttpHeaders.Authorization, "Bearer $token")
                    header(HEADER_DEVICE_ID, creds.deviceId)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Ошибка запроса удалённого аудиопотока: ${e.message}")
                return null
            }

            if (response.status == HttpStatusCode.Unauthorized && attempt == 0) {
                attempt++
                continue
            }

            return when (response.status) {
                HttpStatusCode.OK -> {
                    maybeApplyRedirectHeader(response, creds.apiBaseUrl)
                    try {
                        json.decodeFromString(RemoteResolveStreamResponse.serializer(), response.bodyAsText())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                }
                HttpStatusCode.Forbidden -> {
                    val err = parseErrorBody(response)
                    if (err?.error == "fallback_audio_disabled") {
                        syncFallbackAudioMode(0)
                    }
                    null
                }
                else -> null
            }
        }
        return null
    }

    suspend fun reportDeadAudioStream(request: RemoteReportDeadStreamRequest) {
        if (currentFallbackAudioMode() == 0) return
        val token = ensureValidAccessToken(forceRefresh = false) ?: return
        val creds = snapshotCredentials()
        val body = json.encodeToString(RemoteReportDeadStreamRequest.serializer(), request)
        try {
            client.post("${creds.apiBaseUrl}/api/recsys/resolve-stream/report-dead") {
                timeout {
                    requestTimeoutMillis = FEEDBACK_TIMEOUT_MS
                    connectTimeoutMillis = CONNECT_TIMEOUT_MS
                    socketTimeoutMillis = FEEDBACK_TIMEOUT_MS
                }
                header(HttpHeaders.Authorization, "Bearer $token")
                header(HEADER_DEVICE_ID, creds.deviceId)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    internal suspend fun ensureValidAccessToken(forceRefresh: Boolean): String? {
        val nowSec = nowMs() / 1_000L
        val current = snapshotCredentials()
        if (!current.isConnected || current.authInvalidated) return null
        if (!forceRefresh && current.accessToken.isNotBlank() && current.expiresAtSec - nowSec > REFRESH_MARGIN_SEC) {
            return current.accessToken
        }
        return refreshMutex.withLock {
            val fresh = snapshotCredentials()
            if (!fresh.isConnected || fresh.authInvalidated) return@withLock null
            if (!forceRefresh && fresh.accessToken.isNotBlank() && fresh.expiresAtSec - (nowMs() / 1_000L) > REFRESH_MARGIN_SEC) {
                return@withLock fresh.accessToken
            }
            val body = json.encodeToString(
                RemoteRefreshRequest.serializer(),
                RemoteRefreshRequest(
                    refreshToken = fresh.refreshToken,
                    deviceId = fresh.deviceId,
                ),
            )
            val resp = try {
                client.post("${fresh.apiBaseUrl}/api/recsys/refresh") {
                    timeout {
                        requestTimeoutMillis = REFRESH_TIMEOUT_MS
                        connectTimeoutMillis = CONNECT_TIMEOUT_MS
                        socketTimeoutMillis = REFRESH_TIMEOUT_MS
                    }
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                recordNetworkFailure()
                return@withLock null
            }

            when (resp.status) {
                HttpStatusCode.OK -> {
                    val parsed = try {
                        json.decodeFromString(RemoteRefreshResponse.serializer(), resp.bodyAsText())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        return@withLock null
                    }
                    val nextUrl = extractRedirectBaseUrl(resp, fresh.apiBaseUrl)
                    synchronized(credLock) {
                        val refreshNowSec = nowMs() / 1_000L
                        val prevYt = credentials.ytExpiresAtSec
                        val wasExpired = prevYt != null && prevYt > 0L && prevYt <= refreshNowSec
                        val resolvedYt = if (parsed.ytExpiresAt == null && wasExpired) prevYt else parsed.ytExpiresAt
                        val nextActive = credentials.copy(
                            apiBaseUrl = nextUrl,
                            authInvalidated = false,
                            ytExpiresAtSec = resolvedYt,
                        ).isManagedYouTubeActive(refreshNowSec)
                        persistCredentialsLocked(
                            credentials.copy(
                                apiBaseUrl = nextUrl,
                                accessToken = parsed.accessToken,
                                expiresAtSec = parsed.expiresAt,
                                authInvalidated = false,
                                ytExpiresAtSec = resolvedYt,
                                ytAutoEnabledApplied = if (nextActive) credentials.ytAutoEnabledApplied else false,
                                fallbackAudioMode = parsed.fallbackAudioMode.coerceIn(0, 2),
                            )
                        )
                    }
                    parsed.accessToken
                }
                HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden -> {
                    markAuthInvalidated()
                    AppLogger.w(TAG, "Сессия сервера рекомендаций истекла или отозвана — переход на локальный подбор")
                    null
                }
                else -> {
                    if (resp.status.value >= 500) recordNetworkFailure()
                    null
                }
            }
        }
    }

    private fun markAuthInvalidated() = synchronized(credLock) {
        if (!credentials.authInvalidated) {
            persistCredentialsLocked(credentials.copy(accessToken = "", authInvalidated = true))
        }
    }

    private fun recordSuccess() = synchronized(credLock) {
        consecutiveFailures = 0
        circuitOpenUntilMs = 0L
    }

    private fun recordNetworkFailure() = synchronized(credLock) {
        consecutiveFailures++
        if (consecutiveFailures >= CIRCUIT_FAILURE_THRESHOLD) {
            val exponent = (consecutiveFailures - CIRCUIT_FAILURE_THRESHOLD).coerceIn(0, 3)
            val cooldown = (CIRCUIT_BASE_COOLDOWN_MS shl exponent).coerceAtMost(CIRCUIT_MAX_COOLDOWN_MS)
            circuitOpenUntilMs = nowMs() + cooldown
        }
    }

    internal fun applyRedirectBaseUrl(rawRedirect: String?, currentBaseUrl: String) {
        val nextUrl = resolveRedirectBaseUrl(rawRedirect, currentBaseUrl)
        if (nextUrl != currentBaseUrl) {
            synchronized(credLock) {
                if (credentials.apiBaseUrl == currentBaseUrl) {
                    persistCredentialsLocked(credentials.copy(apiBaseUrl = nextUrl))
                }
            }
        }
    }

    private fun maybeApplyRedirectHeader(response: HttpResponse, currentBaseUrl: String) {
        applyRedirectBaseUrl(response.headers[HEADER_REDIRECT], currentBaseUrl)
    }

    private fun extractRedirectBaseUrl(response: HttpResponse, currentBaseUrl: String): String =
        resolveRedirectBaseUrl(response.headers[HEADER_REDIRECT], currentBaseUrl)

    private fun resolveRedirectBaseUrl(rawRedirect: String?, currentBaseUrl: String): String {
        val raw = rawRedirect?.trim()?.trimEnd('/').orEmpty()
        if (raw.isEmpty()) return currentBaseUrl
        val isHttps = raw.startsWith("https://", ignoreCase = true)
        val allowHttp = currentBaseUrl.startsWith("http://", ignoreCase = true) && raw.startsWith("http://", ignoreCase = true)
        return if (isHttps || allowHttp) raw else currentBaseUrl
    }

    private suspend fun parseErrorBody(response: HttpResponse): RemoteApiError? {
        val text = try {
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }
        if (text.isBlank()) return null
        return try {
            json.decodeFromString(RemoteApiError.serializer(), text)
        } catch (_: Throwable) {
            null
        }
    }

    internal fun fitNextRequestUnderByteCap(request: RemoteNextRequest): String {
        var trimmed = request.copy(
            events = request.events.takeLast(MAX_EVENTS),
            tasteArtists = request.tasteArtists.take(MAX_TASTE_ARTISTS),
            dislikedArtists = request.dislikedArtists.take(MAX_DISLIKED_ARTISTS),
            cooledArtists = request.cooledArtists.take(MAX_COOLED_ARTISTS),
            excludeTrackIds = request.excludeTrackIds.take(MAX_EXCLUDE_TRACK_IDS),
            unplayableTrackIds = request.unplayableTrackIds.take(MAX_UNPLAYABLE_TRACK_IDS),
            limit = request.limit.coerceIn(1, MAX_NEXT_LIMIT),
        )
        var serialized = json.encodeToString(RemoteNextRequest.serializer(), trimmed)
        if (serialized.encodeToByteArray().size <= SAFE_NEXT_BODY_BYTES) return serialized

        trimmed = trimmed.copy(
            excludeTrackIds = trimmed.excludeTrackIds.take(120),
            cooledArtists = trimmed.cooledArtists.take(40),
        )
        serialized = json.encodeToString(RemoteNextRequest.serializer(), trimmed)
        if (serialized.encodeToByteArray().size <= SAFE_NEXT_BODY_BYTES) return serialized

        trimmed = trimmed.copy(
            excludeTrackIds = trimmed.excludeTrackIds.take(50),
            events = trimmed.events.takeLast(12),
            dislikedArtists = trimmed.dislikedArtists.take(40),
            cooledArtists = trimmed.cooledArtists.take(16),
        )
        serialized = json.encodeToString(RemoteNextRequest.serializer(), trimmed)
        if (serialized.encodeToByteArray().size <= SAFE_NEXT_BODY_BYTES) return serialized

        trimmed = trimmed.copy(
            excludeBloomB64 = null,
            excludeTrackIds = trimmed.excludeTrackIds.take(30),
        )
        return json.encodeToString(RemoteNextRequest.serializer(), trimmed)
    }

    companion object {
        private const val TAG = "RecSysWaveClient"
        private const val HEADER_DEVICE_ID = "X-Device-Id"
        private const val HEADER_REDIRECT = "X-RecSys-Redirect"

        const val MAX_NEXT_BODY_BYTES: Int = 32 * 1024
        private const val SAFE_NEXT_BODY_BYTES: Int = 31 * 1024
        const val MAX_EVENTS: Int = 30
        const val MAX_TASTE_ARTISTS: Int = 50
        const val MAX_DISLIKED_ARTISTS: Int = 100
        const val MAX_COOLED_ARTISTS: Int = 80
        const val MAX_EXCLUDE_TRACK_IDS: Int = 300
        const val MAX_UNPLAYABLE_TRACK_IDS: Int = 30
        const val MAX_NEXT_LIMIT: Int = 25

        private const val CONNECT_TIMEOUT_MS: Long = 2_000L
        private const val NEXT_URGENT_TIMEOUT_MS: Long = 1_500L
        private const val NEXT_PREFETCH_TIMEOUT_MS: Long = 3_500L
        private const val ACTIVATE_TIMEOUT_MS: Long = 8_000L
        private const val REFRESH_TIMEOUT_MS: Long = 3_500L
        private const val PACK_TIMEOUT_MS: Long = 15_000L
        private const val ASSET_TIMEOUT_MS: Long = 30_000L
        private const val FEEDBACK_TIMEOUT_MS: Long = 4_000L
        private const val RESOLVE_STREAM_TIMEOUT_MS: Long = 12_000L

        private const val REFRESH_MARGIN_SEC: Long = 5 * 60L
        private const val AUTO_REGISTER_RETRY_COOLDOWN_MS: Long = 5 * 60_000L
        private const val AUTO_REGISTER_POW_BUDGET_MS: Long = 1_500L
        private const val CIRCUIT_FAILURE_THRESHOLD: Int = 3
        private const val CIRCUIT_BASE_COOLDOWN_MS: Long = 60_000L
        private const val CIRCUIT_MAX_COOLDOWN_MS: Long = 5 * 60_000L

        internal val json: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
            explicitNulls = false
        }

        private fun defaultRecSysHttpClient(): HttpClient = HttpClient {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                socketTimeoutMillis = ASSET_TIMEOUT_MS
            }
        }
    }
}

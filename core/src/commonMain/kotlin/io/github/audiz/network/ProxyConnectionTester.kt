package io.github.audiz.network

import io.github.audiz.core.CoreLogger
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import kotlin.time.TimeSource

sealed interface ProxyTestResult {
    data class Success(
        val latencyMs: Long,
        val viaProxy: Boolean,
        val detail: String? = null,
    ) : ProxyTestResult
    data class Failure(val message: String) : ProxyTestResult
}

object ProxyConnectionTester {
    private const val TAG = "ProxyConnectionTester"
    private const val TEST_URL = "https://soundcloud.com/"

    suspend fun test(settings: ProxySettings): ProxyTestResult {
        val normalized = settings.normalized()
        if (normalized.enabled && normalized.host.isBlank()) {
            return ProxyTestResult.Failure("Укажите адрес прокси-сервера")
        }
        val activeProxy = normalized.takeIf { it.isConfigured }
        val route = formatProxyRoute(activeProxy)
        val client = createPlatformHttpClient(activeProxy) {
            followRedirects = false
            expectSuccess = false
            install(HttpTimeout) {
                requestTimeoutMillis = 10_000
                connectTimeoutMillis = 8_000
                socketTimeoutMillis = 10_000
            }
        }
        return try {
            val mark = TimeSource.Monotonic.markNow()
            val response = client.head(TEST_URL)
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            val result = when (response.status.value) {
                in 200..399 -> ProxyTestResult.Success(latencyMs = elapsedMs, viaProxy = activeProxy != null)
                HttpStatusCode.ProxyAuthenticationRequired.value ->
                    ProxyTestResult.Failure("Прокси требует авторизацию (407)")
                else -> ProxyTestResult.Failure("Ответ сервера: HTTP ${response.status.value}")
            }
            when (result) {
                is ProxyTestResult.Success ->
                    CoreLogger.i(TAG, "Проверка SoundCloud ($route): OK HTTP ${response.status.value} (${elapsedMs} мс)")
                is ProxyTestResult.Failure ->
                    CoreLogger.w(TAG, "Проверка SoundCloud ($route): FAIL ${result.message} (${elapsedMs} мс)")
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = formatProxyError(e)
            CoreLogger.w(TAG, "Проверка SoundCloud ($route): FAIL $message")
            ProxyTestResult.Failure(message)
        } finally {
            client.close()
        }
    }

    suspend fun testYouTubeGateway(settings: ProxySettings): ProxyTestResult {
        val normalized = settings.normalized()
        val baseUrl = normalized.normalizedGatewayUrl()
        if (baseUrl.isEmpty()) {
            return ProxyTestResult.Failure("Укажите адрес YouTube Gateway (например, http://127.0.0.1:20810)")
        }
        val client = createPlatformHttpClient(proxy = null) {
            followRedirects = true
            expectSuccess = false
            install(HttpTimeout) {
                requestTimeoutMillis = 8_000
                connectTimeoutMillis = 5_000
                socketTimeoutMillis = 8_000
            }
        }
        return try {
            val mark = TimeSource.Monotonic.markNow()
            val response = client.get("$baseUrl/api/yt/health") {
                if (normalized.youtubeGatewayToken.isNotBlank()) {
                    header(HttpHeaders.Authorization, "Bearer ${normalized.youtubeGatewayToken}")
                }
            }
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            val result = when {
                response.status == HttpStatusCode.Unauthorized ->
                    ProxyTestResult.Failure("Неверный токен доступа к шлюзу (401)")
                response.status.isSuccess() -> {
                    val body = response.bodyAsText()
                    val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
                    val playReady = root?.get("play_ready")?.jsonPrimitive?.intOrNull ?: 0
                    val apiReady = root?.get("api_ready")?.jsonPrimitive?.intOrNull ?: 0
                    val totalSlots = root?.get("total_slots")?.jsonPrimitive?.intOrNull ?: 0
                    val detail = "Play: $playReady · API: $apiReady · всего: $totalSlots"
                    if (playReady > 0 || apiReady > 0 || totalSlots > 0) {
                        ProxyTestResult.Success(latencyMs = elapsedMs, viaProxy = false, detail = detail)
                    } else {
                        ProxyTestResult.Failure("Шлюз отвечает, но активных слотов нет ($detail)")
                    }
                }
                else -> ProxyTestResult.Failure("Шлюз вернул HTTP ${response.status.value}")
            }
            when (result) {
                is ProxyTestResult.Success ->
                    CoreLogger.i(TAG, "Проверка YouTube Gateway ($baseUrl): OK (${elapsedMs} мс, ${result.detail})")
                is ProxyTestResult.Failure ->
                    CoreLogger.w(TAG, "Проверка YouTube Gateway ($baseUrl): FAIL ${result.message}")
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = formatProxyError(e)
            CoreLogger.w(TAG, "Проверка YouTube Gateway ($baseUrl): FAIL $message")
            ProxyTestResult.Failure(message)
        } finally {
            client.close()
        }
    }

    private fun formatProxyRoute(proxy: ProxySettings?): String =
        if (proxy == null) "напрямую" else "${proxy.type.name.lowercase()}://${proxy.host}:${proxy.port}"

    private fun formatProxyError(e: Exception, maxLength: Int = 140): String {
        val msg = e.message?.trim().orEmpty()
        val lower = msg.lowercase()
        return when {
            "407" in lower || "proxy authentication" in lower -> "Неверный логин или пароль прокси (407)"
            "timeout" in lower || "timed out" in lower -> "Превышено время ожидания соединения"
            "refused" in lower -> "Прокси отклонил подключение (проверьте адрес и порт)"
            "unknownhost" in lower || "unable to resolve" in lower || "nodename" in lower ->
                "Не удалось разрешить адрес хоста"
            "socks" in lower -> "Ошибка SOCKS5-прокси: ${msg.take(120)}"
            msg.isNotEmpty() -> msg.take(maxLength)
            else -> e::class.simpleName ?: "Не удалось подключиться"
        }
    }
}

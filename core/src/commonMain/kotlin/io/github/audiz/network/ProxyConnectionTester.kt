package io.github.audiz.network

import io.github.audiz.core.CoreLogger
import io.github.audiz.external.youtube.YouTubeMusicClient
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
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
    // Rotate across varied music tracks so repeated proxy checks don't hammer one videoId.
    private val YOUTUBE_RADIO_TEST_VIDEO_IDS = listOf(
        "kJQP7kiw5Fk",
        "fJ9rUzIMcZQ",
        "4fndeDfaWCg",
        "Zi_XLOBDo_Y",
        "hTWKbfoikeg",
        "YQHsXMglC9A",
        "uelHwf8o7_U",
        "RgKAFK5djSk",
    )
    @kotlin.concurrent.Volatile
    private var nextTestVideoIdx: Int = 0

    private fun pickTestVideoId(): String {
        val idx = nextTestVideoIdx
        nextTestVideoIdx = (idx + 1) % YOUTUBE_RADIO_TEST_VIDEO_IDS.size
        return YOUTUBE_RADIO_TEST_VIDEO_IDS[idx]
    }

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

    suspend fun testYouTubeRadio(settings: ProxySettings): ProxyTestResult {
        val normalized = settings.normalized()
        if (normalized.enabled && normalized.host.isBlank()) {
            return ProxyTestResult.Failure("Укажите адрес прокси-сервера")
        }
        val apiSettings = normalized.forYouTubeApi()
        val activeProxy = apiSettings.takeIf { it.isConfigured }
        val route = formatProxyRoute(activeProxy)
        var client = createExternalHttpClient(activeProxy)
        val ytClient = YouTubeMusicClient(
            getHttpClient = { client },
            getProxySettings = { apiSettings },
            onRotateApiConnection = {
                client.close()
                client = createExternalHttpClient(activeProxy)
            },
        )
        return try {
            val mark = TimeSource.Monotonic.markNow()
            val tracks = ytClient.getRadioTracks(pickTestVideoId(), limit = 10)
            val elapsedMs = mark.elapsedNow().inWholeMilliseconds
            if (tracks.isNotEmpty()) {
                CoreLogger.i(TAG, "Проверка YouTube Radio ($route): OK ${tracks.size} треков (${elapsedMs} мс)")
                ProxyTestResult.Success(
                    latencyMs = elapsedMs,
                    viaProxy = activeProxy != null,
                    detail = "${tracks.size} треков",
                )
            } else {
                val message = "YouTube Radio вернул пустой список треков"
                CoreLogger.w(TAG, "Проверка YouTube Radio ($route): FAIL $message (${elapsedMs} мс)")
                ProxyTestResult.Failure(message)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = formatProxyError(e, maxLength = 220)
            CoreLogger.w(TAG, "Проверка YouTube Radio ($route): FAIL $message")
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

package io.github.audiz.external.youtube

import io.github.audiz.core.CoreLogger
import io.github.audiz.network.createPlatformHttpClient
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.time.TimeSource

data class PoTokenResult(
    val poToken: String,
    val contentBinding: String?,
)

class PoTokenClient {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mutex = Mutex()

    private data class CachedToken(
        val baseUrl: String,
        val result: PoTokenResult,
        val fetchedAt: TimeSource.Monotonic.ValueTimeMark,
    )

    private var cached: CachedToken? = null

    suspend fun getPoToken(providerBaseUrl: String, contentBinding: String? = null): PoTokenResult? {
        val baseUrl = providerBaseUrl.trim().trimEnd('/')
        if (baseUrl.isBlank()) return null

        return mutex.withLock {
            val existing = cached
            if (existing != null &&
                existing.baseUrl == baseUrl &&
                existing.fetchedAt.elapsedNow().inWholeMinutes < CACHE_TTL_MINUTES
            ) {
                return@withLock existing.result
            }

            val client = createPlatformHttpClient(proxy = null) {
                expectSuccess = false
                install(HttpTimeout) {
                    requestTimeoutMillis = 8_000
                    connectTimeoutMillis = 5_000
                    socketTimeoutMillis = 8_000
                }
            }
            try {
                val body = buildJsonObject {
                    contentBinding?.takeIf { it.isNotBlank() }?.let { put("content_binding", it) }
                }
                val response = client.post("$baseUrl/get_pot") {
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                }
                if (!response.status.isSuccess()) {
                    CoreLogger.w("PoTokenClient", "PO Token сервер вернул HTTP ${response.status.value}")
                    return@withLock null
                }
                val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
                val token = root["poToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: root["po_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@withLock null
                val binding = root["contentBinding"]?.jsonPrimitive?.contentOrNull
                    ?: root["content_binding"]?.jsonPrimitive?.contentOrNull
                    ?: contentBinding

                val result = PoTokenResult(poToken = token, contentBinding = binding)
                cached = CachedToken(baseUrl = baseUrl, result = result, fetchedAt = TimeSource.Monotonic.markNow())
                CoreLogger.i("PoTokenClient", "Получен PO Token от $baseUrl")
                result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CoreLogger.w("PoTokenClient", "Не удалось получить PO Token от $baseUrl: ${e.message}")
                null
            } finally {
                client.close()
            }
        }
    }

    companion object {
        private const val CACHE_TTL_MINUTES = 25L
    }
}

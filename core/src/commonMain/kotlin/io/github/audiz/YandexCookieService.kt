package io.github.audiz

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.github.audiz.core.CoreLogger
import kotlinx.coroutines.CancellationException

class YandexCookieService {

    companion object {
        const val OAUTH_AUTH_URL = "https://oauth.yandex.ru/authorize?response_type=token&client_id=23cabbbdc6cd418abb4b39c32c41195d"
        const val MUSIC_CLIENT_HEADER = "YandexMusicAndroid/24023621"
        const val AUTH_FINISH_URL = "https://passport.yandex.ru/auth/finish/"

        fun extractAccessToken(input: String): String {
            val trimmed = input.trim().trim('"', '\'', '`').trim()
            if (trimmed.contains("access_token=")) {
                return trimmed.substringAfter("access_token=")
                    .substringBefore("&")
                    .substringBefore("#")
                    .takeWhile { !it.isWhitespace() }
                    .trim()
            }
            if (trimmed.startsWith("OAuth ", ignoreCase = true)) {
                return trimmed.substring(6).trim()
            }
            if (trimmed.startsWith("Session_id=", ignoreCase = true)) {
                return trimmed.substring(11).trim()
            }
            return trimmed
        }

        fun extractValidatedAccessToken(input: String): String? {
            val trimmed = input.trim().trim('"', '\'', '`').trim()
            if (trimmed.isEmpty()) return null
            val hasExplicitPrefix = trimmed.contains("access_token=") ||
                trimmed.startsWith("OAuth ", ignoreCase = true) ||
                trimmed.startsWith("Session_id=", ignoreCase = true)
            if (!hasExplicitPrefix && trimmed.contains("://")) return null
            val token = extractAccessToken(trimmed)
            if (token.length !in 16..512) return null
            if (token.contains("://")) return null
            if (token.any { it !in '!'..'~' }) return null
            return token
        }

        fun maskAccessToken(token: String): String {
            val clean = extractAccessToken(token)
            if (clean.isEmpty()) return ""
            if (clean.length <= 10) return "••••"
            return "${clean.take(6)}••••••${clean.takeLast(4)}"
        }
    }

    fun extractAccessToken(input: String): String = Companion.extractAccessToken(input)

    suspend fun getSessionCookieFromToken(rawTokenOrUrl: String): String? {
        val token = extractAccessToken(rawTokenOrUrl)
        if (token.isBlank()) return null

        val client = HttpClient {
            followRedirects = false
            expectSuccess = false
        }

        try {
            val response: HttpResponse = client.get(AUTH_FINISH_URL) {
                parameter("token", token)
                parameter("retpath", "https://music.yandex.ru")
                header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
            }

            val setCookieHeaders = response.headers.getAll(HttpHeaders.SetCookie) ?: emptyList()

            for (header in setCookieHeaders) {
                try {
                    val parsed = parseServerSetCookieHeader(header)
                    if (parsed.name == "Session_id" && parsed.value.isNotBlank()) {
                        return "Session_id=${parsed.value}"
                    }
                } catch (e: Exception) { if (e is CancellationException) throw e }
            }

            for (header in setCookieHeaders) {
                val parts = header.split(";")
                for (part in parts) {
                    val trimmed = part.trim()
                    if (trimmed.startsWith("Session_id=")) {
                        val value = trimmed.substringAfter("Session_id=")
                        if (value.isNotBlank()) {
                            return "Session_id=$value"
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            CoreLogger.w("YandexCookieService", "Ошибка получения Session_id: ${e.message}")
        } finally {
            client.close()
        }
        return null
    }
}

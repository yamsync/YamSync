package io.github.youtubeextractor.network

import io.github.youtubeextractor.api.YouTubeProxyConfig
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout

internal expect fun createStandaloneHttpClient(
    proxy: YouTubeProxyConfig?,
    requestTimeoutMs: Long,
): HttpClient

internal fun HttpClient.applyDefaultTimeouts(requestTimeoutMs: Long): HttpClient = this

internal fun io.ktor.client.HttpClientConfig<*>.configureStandaloneDefaults(requestTimeoutMs: Long) {
    expectSuccess = false
    install(HttpTimeout) {
        requestTimeoutMillis = requestTimeoutMs
        connectTimeoutMillis = minOf(requestTimeoutMs, 10_000L)
        socketTimeoutMillis = requestTimeoutMs
    }
}

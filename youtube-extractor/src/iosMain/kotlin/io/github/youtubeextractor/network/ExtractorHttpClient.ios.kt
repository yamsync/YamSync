package io.github.youtubeextractor.network

import io.github.youtubeextractor.api.YouTubeProxyConfig
import io.github.youtubeextractor.api.YouTubeProxyType
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin

internal actual fun createStandaloneHttpClient(
    proxy: YouTubeProxyConfig?,
    requestTimeoutMs: Long,
): HttpClient {
    val active = proxy?.takeIf { it.host.isNotBlank() && it.port in 1..65535 }
    return HttpClient(Darwin) {
        engine {
            if (active != null) {
                configureSession {
                    connectionProxyDictionary = buildDarwinProxyDictionary(active)
                }
            }
        }
        configureStandaloneDefaults(requestTimeoutMs)
    }
}

private fun buildDarwinProxyDictionary(proxy: YouTubeProxyConfig): Map<Any?, Any?> {
    val map = mutableMapOf<Any?, Any?>()
    when (proxy.type) {
        YouTubeProxyType.HTTP -> {
            map["HTTPEnable"] = 1
            map["HTTPProxy"] = proxy.host.trim()
            map["HTTPPort"] = proxy.port
            map["HTTPSEnable"] = 1
            map["HTTPSProxy"] = proxy.host.trim()
            map["HTTPSPort"] = proxy.port
            if (proxy.username.isNotBlank()) {
                map["HTTPUser"] = proxy.username.trim()
                map["HTTPPassword"] = proxy.password
                map["HTTPSUser"] = proxy.username.trim()
                map["HTTPSPassword"] = proxy.password
            }
        }
        YouTubeProxyType.SOCKS5 -> {
            map["SOCKSEnable"] = 1
            map["SOCKSProxy"] = proxy.host.trim()
            map["SOCKSPort"] = proxy.port
            if (proxy.username.isNotBlank()) {
                map["SOCKSUser"] = proxy.username.trim()
                map["SOCKSPassword"] = proxy.password
            }
        }
    }
    return map
}

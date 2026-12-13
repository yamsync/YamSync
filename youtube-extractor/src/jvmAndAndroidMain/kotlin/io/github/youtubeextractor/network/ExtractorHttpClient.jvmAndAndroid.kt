package io.github.youtubeextractor.network

import io.github.youtubeextractor.api.YouTubeProxyConfig
import io.github.youtubeextractor.api.YouTubeProxyType
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Credentials
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap

private object ExtractorSocksAuth {
    private val credentials = ConcurrentHashMap<Pair<String, Int>, PasswordAuthentication>()

    @Volatile
    private var installed = false

    fun register(host: String, port: Int, username: String, password: String) {
        credentials[host.lowercase() to port] = PasswordAuthentication(username, password.toCharArray())
        if (!installed) {
            synchronized(this) {
                if (!installed) {
                    Authenticator.setDefault(object : Authenticator() {
                        override fun getPasswordAuthentication(): PasswordAuthentication? {
                            val reqHost = requestingHost?.lowercase() ?: return null
                            return credentials[reqHost to requestingPort]
                        }
                    })
                    installed = true
                }
            }
        }
    }
}

internal actual fun createStandaloneHttpClient(
    proxy: YouTubeProxyConfig?,
    requestTimeoutMs: Long,
): HttpClient {
    val active = proxy?.takeIf { it.host.isNotBlank() && it.port in 1..65535 }
    return HttpClient(OkHttp) {
        engine {
            config {
                if (active != null) {
                    val javaType = when (active.type) {
                        YouTubeProxyType.HTTP -> Proxy.Type.HTTP
                        YouTubeProxyType.SOCKS5 -> Proxy.Type.SOCKS
                    }
                    val address = InetSocketAddress.createUnresolved(active.host.trim(), active.port)
                    proxy(Proxy(javaType, address))
                    if (active.username.isNotBlank()) {
                        when (active.type) {
                            YouTubeProxyType.HTTP -> {
                                val basic = Credentials.basic(active.username.trim(), active.password)
                                proxyAuthenticator { _, response ->
                                    if (response.request.header("Proxy-Authorization") != null) {
                                        null
                                    } else {
                                        response.request.newBuilder()
                                            .header("Proxy-Authorization", basic)
                                            .build()
                                    }
                                }
                            }
                            YouTubeProxyType.SOCKS5 -> {
                                ExtractorSocksAuth.register(
                                    host = active.host.trim(),
                                    port = active.port,
                                    username = active.username.trim(),
                                    password = active.password,
                                )
                            }
                        }
                    }
                }
            }
        }
        configureStandaloneDefaults(requestTimeoutMs)
    }
}

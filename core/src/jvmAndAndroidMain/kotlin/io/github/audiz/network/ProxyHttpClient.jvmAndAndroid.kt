package io.github.audiz.network

import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import okhttp3.Credentials
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap

private object SocksCredentialsRegistry {
    private val credentials = ConcurrentHashMap<Pair<String, Int>, PasswordAuthentication>()

    @Volatile
    private var installed = false

    fun register(host: String, port: Int, username: String, password: String) {
        credentials[host.lowercase() to port] = PasswordAuthentication(username, password.toCharArray())
        if (!installed) {
            synchronized(this) {
                if (!installed) {
                    // JVM SOCKS5 authentication only reads credentials from the global Authenticator.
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

actual fun createPlatformHttpClient(
    proxy: ProxySettings?,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient {
    val active = proxy?.normalized()?.takeIf { it.isConfigured }
    return HttpClient(OkHttp) {
        engine {
            config {
                if (active != null) {
                    val javaType = when (active.type) {
                        ProxyType.HTTP -> Proxy.Type.HTTP
                        ProxyType.SOCKS5 -> Proxy.Type.SOCKS
                    }
                    // createUnresolved lets the proxy resolve hostnames remotely instead of leaking DNS locally.
                    val address = InetSocketAddress.createUnresolved(active.host, active.port)
                    proxy(Proxy(javaType, address))

                    if (active.username.isNotEmpty()) {
                        when (active.type) {
                            ProxyType.HTTP -> {
                                val basic = Credentials.basic(active.username, active.password)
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
                            ProxyType.SOCKS5 -> {
                                SocksCredentialsRegistry.register(
                                    host = active.host,
                                    port = active.port,
                                    username = active.username,
                                    password = active.password,
                                )
                            }
                        }
                    }
                }
            }
        }
        configure()
    }
}

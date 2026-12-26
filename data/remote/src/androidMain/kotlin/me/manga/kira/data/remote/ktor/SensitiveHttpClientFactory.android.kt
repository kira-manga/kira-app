package me.manga.kira.data.remote.ktor

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.Authenticator
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.EventListener

private const val SENSITIVE_CONNECT_TIMEOUT_MS = 30_000L
private const val SENSITIVE_SOCKET_TIMEOUT_MS = 60_000L

actual fun createSensitiveHttpClient(): HttpClient =
    HttpClient(OkHttp) {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = SENSITIVE_CONNECT_TIMEOUT_MS
            socketTimeoutMillis = SENSITIVE_SOCKET_TIMEOUT_MS
        }
        engine {
            config {
                retryOnConnectionFailure(false)
                followRedirects(false)
                followSslRedirects(false)
                cache(null)
                cookieJar(CookieJar.NO_COOKIES)
                authenticator(Authenticator.NONE)
                proxyAuthenticator(Authenticator.NONE)
                eventListener(EventListener.NONE)
                connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                interceptors().clear()
                networkInterceptors().clear()
            }
        }
    }

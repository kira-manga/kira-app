package me.manga.kira.data.remote.ktor

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData

private const val SENSITIVE_CONNECT_TIMEOUT_MS = 30_000L
private const val SENSITIVE_SOCKET_TIMEOUT_MS = 60_000L

@OptIn(ExperimentalForeignApi::class)
actual fun createSensitiveHttpClient(): HttpClient =
    HttpClient(Darwin) {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = SENSITIVE_CONNECT_TIMEOUT_MS
            socketTimeoutMillis = SENSITIVE_SOCKET_TIMEOUT_MS
        }
        engine {
            configureSession {
                URLCache = null
                URLCredentialStorage = null
                HTTPCookieStorage = null
                HTTPShouldSetCookies = false
                requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
            }
        }
    }

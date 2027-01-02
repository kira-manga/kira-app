package me.manga.kira.data.remote.ktor

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout

private const val SENSITIVE_CONNECT_TIMEOUT_MS = 30_000L
private const val SENSITIVE_SOCKET_TIMEOUT_MS = 60_000L

actual fun createSensitiveHttpClient(): HttpClient =
    HttpClient(CIO) {
        followRedirects = false
        engine {
            requestTimeout = 0
        }
        install(HttpTimeout) {
            connectTimeoutMillis = SENSITIVE_CONNECT_TIMEOUT_MS
            socketTimeoutMillis = SENSITIVE_SOCKET_TIMEOUT_MS
        }
    }

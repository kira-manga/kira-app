package me.manga.kira.presentation.common.componants.images

import coil3.network.NetworkFetcher
import coil3.network.ktor3.asNetworkClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import me.manga.kira.sources.runtime.ConfigHostTrust

/** Keep the existing Ktor engine/timeouts, disable auto-redirects, and sanitize headers per hop. */
actual fun platformNetworkFetcherFactory(hostTrust: ConfigHostTrust?): NetworkFetcher.Factory? {
    val client =
        HttpClient {
            followRedirects = false
            // Parity with HttpClientFactory.desktop.kt: 30s connect / 60s socket, and NO
            // requestTimeoutMillis — leaving it unset overrides CIO's 15s whole-request default so a
            // slow-but-progressing tall manga page is not aborted mid-stream.
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MILLIS
                socketTimeoutMillis = SOCKET_TIMEOUT_MILLIS
            }
        }
    return NetworkFetcher.Factory(networkClient = { wrapCoilNetworkClient(client.asNetworkClient(), hostTrust) })
}

actual fun platformCoilMemoryCacheMaxBytes(): Long? = null

private const val CONNECT_TIMEOUT_MILLIS = 30_000L
private const val SOCKET_TIMEOUT_MILLIS = 60_000L

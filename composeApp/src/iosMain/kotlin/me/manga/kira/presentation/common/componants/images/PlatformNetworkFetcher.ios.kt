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
            // Parity with HttpClientFactory.ios.kt: 30s connect / 60s socket, and NO
            // requestTimeoutMillis — a slow-but-progressing tall manga page must not be aborted
            // mid-stream as long as each read stays under the socket timeout.
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MILLIS
                socketTimeoutMillis = SOCKET_TIMEOUT_MILLIS
            }
        }
    return NetworkFetcher.Factory(networkClient = { wrapCoilNetworkClient(client.asNetworkClient(), hostTrust) })
}

actual fun platformCoilMemoryCacheMaxBytes(): Long? = IOS_COIL_MEMORY_CACHE_MAX_BYTES

private const val CONNECT_TIMEOUT_MILLIS = 30_000L
private const val SOCKET_TIMEOUT_MILLIS = 60_000L
private const val IOS_COIL_MEMORY_CACHE_MAX_BYTES = 48L * 1024L * 1024L

package me.manga.kira.data.sources

import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import me.manga.kira.core.error.AppError
import me.manga.kira.core.error.TransportErrorMessages
import me.manga.kira.sources.contracts.ExternalRepoFetchResult
import me.manga.kira.sources.contracts.ExternalRepoFetcher
import me.manga.kira.sources.contracts.OpenSourceNamespace

/**
 * Isolated HTTPS-only [ExternalRepoFetcher] built on a dedicated Ktor [HttpClient] configured
 * with `cacheResponses = false` and `followRedirects = false` (zero ambient cookies/credentials).
 *
 * Security invariants enforced on every fetch:
 * - Initial URL and EVERY manual redirect hop (max [MAX_REDIRECT_HOPS] = 3) are validated through
 *   [OpenSourceNamespace.normalizeRepoUrl] (HTTPS-only, public multi-label ASCII DNS host, no IPs,
 *   no localhost/`.local`/`.internal`, no credentials or fragments).
 * - Response payloads are bounded both by declared `Content-Length` and by streaming up to
 *   `maxBytes + 1` bytes so chunked or misreporting servers can never exhaust memory.
 * - Whole fetch is bounded by [timeoutMillis] (default 15 seconds).
 * - Supports conditional GET (`If-None-Match` -> `304 NotModified`).
 */
class KtorExternalRepoFetcher(
    private val httpClient: HttpClient,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) : ExternalRepoFetcher {
    init {
        require(httpClient.pluginOrNull(HttpCache) == null) {
            "external repo fetcher requires an uncached HTTP client"
        }
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    override suspend fun fetch(
        url: String,
        etag: String?,
        maxBytes: Int,
    ): ExternalRepoFetchResult {
        require(maxBytes > 0) { "maxBytes must be positive" }
        var currentUrl =
            OpenSourceNamespace.normalizeRepoUrl(url)
                ?: return ExternalRepoFetchResult.Failed(AppError.SourcePolicy.InvalidRepoUrl(url))

        return try {
            withTimeout(timeoutMillis) {
                fetchWithRedirects(currentUrl, etag, maxBytes)
            }
        } catch (timeout: TimeoutCancellationException) {
            ExternalRepoFetchResult.Failed(AppError.Network.Timeout(cause = timeout))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            ExternalRepoFetchResult.Failed(classifyFailure(t))
        }
    }

    private sealed interface HopOutcome {
        data class Redirect(
            val nextUrl: String,
        ) : HopOutcome

        data class Done(
            val result: ExternalRepoFetchResult,
        ) : HopOutcome
    }

    @Suppress("ReturnCount")
    private suspend fun fetchWithRedirects(
        initialUrl: String,
        etag: String?,
        maxBytes: Int,
    ): ExternalRepoFetchResult {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECT_HOPS) {
            val outcome =
                httpClient
                    .prepareGet(currentUrl) {
                        header(HttpHeaders.Accept, ACCEPT_JSON)
                        header(HttpHeaders.CacheControl, "no-store")
                        if (hop == 0 && !etag.isNullOrBlank()) {
                            header(HttpHeaders.IfNoneMatch, etag)
                        }
                    }.execute { response ->
                        handleHopResponse(
                            response = response,
                            initialUrl = initialUrl,
                            currentUrl = currentUrl,
                            hop = hop,
                            maxBytes = maxBytes,
                        )
                    }
            when (outcome) {
                is HopOutcome.Redirect -> currentUrl = outcome.nextUrl
                is HopOutcome.Done -> return outcome.result
            }
        }
        return ExternalRepoFetchResult.Failed(AppError.SourcePolicy.InvalidRepoUrl(initialUrl))
    }

    @Suppress("ReturnCount")
    private suspend fun handleHopResponse(
        response: HttpResponse,
        initialUrl: String,
        currentUrl: String,
        hop: Int,
        maxBytes: Int,
    ): HopOutcome {
        if (response.status == HttpStatusCode.NotModified) {
            return HopOutcome.Done(ExternalRepoFetchResult.NotModified)
        }
        if (isRedirectStatus(response.status.value)) {
            if (hop == MAX_REDIRECT_HOPS) {
                return HopOutcome.Done(
                    ExternalRepoFetchResult.Failed(
                        AppError.SourcePolicy.InvalidRepoUrl("Too many redirects for $initialUrl"),
                    ),
                )
            }
            val location = response.headers[HttpHeaders.Location]?.trim().orEmpty()
            val nextUrl =
                resolveAndValidateRedirect(currentUrl, location)
                    ?: return HopOutcome.Done(
                        ExternalRepoFetchResult.Failed(
                            AppError.SourcePolicy.InvalidRepoUrl(location.ifEmpty { currentUrl }),
                        ),
                    )
            return HopOutcome.Redirect(nextUrl)
        }
        if (!response.status.isSuccess()) {
            return HopOutcome.Done(ExternalRepoFetchResult.Failed(AppError.Network.Http(response.status.value)))
        }
        return HopOutcome.Done(readBoundedBody(response, currentUrl, maxBytes))
    }

    @Suppress("ReturnCount")
    private suspend fun readBoundedBody(
        response: HttpResponse,
        finalUrl: String,
        maxBytes: Int,
    ): ExternalRepoFetchResult {
        val declared = response.contentLength()
        if (declared != null && declared > maxBytes.toLong()) {
            return ExternalRepoFetchResult.Failed(AppError.SourcePolicy.PayloadTooLarge(maxBytes.toLong()))
        }
        val channel = response.bodyAsChannel()
        val buffer = Buffer()
        val chunk = ByteArray(STREAM_CHUNK_BYTES)
        var total = 0
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val toRead = minOf(chunk.size, maxBytes - total + 1)
                val count = channel.readAvailable(chunk, 0, toRead)
                if (count == -1) break
                total += count
                if (total > maxBytes) {
                    return ExternalRepoFetchResult.Failed(AppError.SourcePolicy.PayloadTooLarge(maxBytes.toLong()))
                }
                buffer.write(chunk, 0, count)
            }
            channel.closedCause?.let { throw it }
        } finally {
            channel.cancel()
        }
        val payload = buffer.readByteArray().decodeToString()
        val responseEtag = response.headers[HttpHeaders.ETag]?.trim()?.takeIf { it.isNotEmpty() }
        return ExternalRepoFetchResult.Modified(
            payload = payload,
            etag = responseEtag,
            finalUrl = finalUrl,
        )
    }

    private fun resolveAndValidateRedirect(
        currentUrl: String,
        location: String,
    ): String? {
        val candidate =
            when {
                location.isEmpty() -> null
                location.startsWith("//") -> "https:$location"
                location.startsWith("/") -> extractOriginPrefix(currentUrl)?.let { "$it$location" }
                "://" in location -> location
                else -> {
                    val base = currentUrl.substringBefore('?').substringBeforeLast('/')
                    "$base/$location"
                }
            }
        return candidate?.let(OpenSourceNamespace::normalizeRepoUrl)
    }

    private fun extractOriginPrefix(normalizedHttpsUrl: String): String? {
        if (!normalizedHttpsUrl.startsWith(HTTPS_PREFIX)) return null
        val rest = normalizedHttpsUrl.removePrefix(HTTPS_PREFIX)
        val slash = rest.indexOf('/')
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        return if (authority.isNotEmpty()) "$HTTPS_PREFIX$authority" else null
    }

    private fun isRedirectStatus(code: Int): Boolean = code in REDIRECT_STATUS_CODES

    private fun classifyFailure(t: Throwable): AppError {
        val raw = t.message.orEmpty().lowercase()
        return when {
            t is HttpRequestTimeoutException ||
                t is ConnectTimeoutException ||
                t is SocketTimeoutException ||
                TransportErrorMessages.isTimeoutMessage(raw) -> AppError.Network.Timeout(cause = t)
            t is IOException || TransportErrorMessages.isConnectivityMessage(raw) ->
                AppError.Network.NoConnectivity(cause = t)
            else -> AppError.Unexpected(message = t.message ?: t::class.simpleName.orEmpty(), cause = t)
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 15_000L
        const val MAX_REDIRECT_HOPS = 3
        private const val HTTPS_PREFIX = "https://"
        private const val ACCEPT_JSON = "application/json"
        private const val STREAM_CHUNK_BYTES = 8_192
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    }
}

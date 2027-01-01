package me.manga.kira.presentation.common.componants.images

import coil3.network.NetworkClient
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import io.ktor.http.Url
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.sources.runtime.ConfigHostTrust
import me.manga.kira.ui.reader.sourceImageApi

/**
 * Wraps a platform Coil [NetworkClient] (configured with auto-redirects disabled) so HTTP
 * redirects are followed explicitly up to [MAX_REDIRECT_HOPS] hops while stripping sensitive
 * headers (`Cookie`, `Authorization`, `Proxy-Authorization`) whenever a redirect crosses to an
 * untrusted host or downgrades HTTPS to HTTP.
 */
internal class RedirectSanitizingNetworkClient(
    private val delegate: NetworkClient,
    private val isTrustedHost: (api: String, host: String) -> Boolean = { _, _ -> false },
    private val apiForHost: (host: String) -> String? = { null },
    private val maxRedirects: Int = MAX_REDIRECT_HOPS,
    private val isTrustedTargetUrl: ((api: String, url: String) -> Boolean)? = null,
) : NetworkClient {
    override suspend fun <T> executeRequest(
        request: NetworkRequest,
        block: suspend (NetworkResponse) -> T,
    ): T {
        val initialHost = SourceRequestHeaderSanitizer.extractHost(request.url)
        val effectiveApi = request.extras.sourceImageApi ?: initialHost?.let(apiForHost)
        var currentRequest = request
        var hops = 0
        while (true) {
            val step = executeHop(currentRequest, hops, block)
            when (step) {
                is RedirectStep.Completed -> return step.value
                is RedirectStep.Follow -> {
                    currentRequest = buildNextRequest(currentRequest, step, effectiveApi)
                    hops++
                }
            }
        }
    }

    private suspend fun <T> executeHop(
        request: NetworkRequest,
        hops: Int,
        block: suspend (NetworkResponse) -> T,
    ): RedirectStep<T> =
        delegate.executeRequest(request) { response ->
            val nextUrl =
                if (hops < maxRedirects && response.code in REDIRECT_STATUS_CODES) {
                    response.headers[LOCATION_HEADER]?.let { resolveCoilRedirectUrl(request.url, it) }
                } else {
                    null
                }
            if (nextUrl != null) {
                RedirectStep.Follow(nextUrl = nextUrl, statusCode = response.code)
            } else {
                RedirectStep.Completed(block(response))
            }
        }

    private fun buildNextRequest(
        previous: NetworkRequest,
        step: RedirectStep.Follow,
        effectiveApi: String?,
    ): NetworkRequest {
        val nextHeaders =
            sanitizeRedirectHeaders(
                previousUrl = previous.url,
                nextUrl = step.nextUrl,
                headers = previous.headers,
                effectiveApi = effectiveApi,
            )
        val switchToGet =
            step.statusCode == HTTP_SEE_OTHER &&
                previous.method != METHOD_GET &&
                previous.method != METHOD_HEAD
        return NetworkRequest(
            url = step.nextUrl,
            method = if (switchToGet) METHOD_GET else previous.method,
            headers = nextHeaders,
            body = if (switchToGet) null else previous.body,
            extras = previous.extras,
        )
    }

    private fun sanitizeRedirectHeaders(
        previousUrl: String,
        nextUrl: String,
        headers: NetworkHeaders,
        effectiveApi: String?,
    ): NetworkHeaders {
        val headerMap = headers.asMap()
        if (headerMap.keys.none(SourceRequestHeaderSanitizer::isSensitiveHeader)) return headers
        if (isHttpsDowngrade(previousUrl, nextUrl)) return stripSensitiveNetworkHeaders(headerMap)
        val nextHost = SourceRequestHeaderSanitizer.extractHost(nextUrl)
        val trusted =
            nextHost != null &&
                if (effectiveApi != null) {
                    val urlChecker = isTrustedTargetUrl
                    if (urlChecker != null) {
                        urlChecker(effectiveApi, nextUrl)
                    } else {
                        !hasPortChange(previousUrl, nextUrl) && isTrustedHost(effectiveApi, nextHost)
                    }
                } else {
                    isSameOrigin(previousUrl, nextUrl)
                }
        return if (trusted) headers else stripSensitiveNetworkHeaders(headerMap)
    }

    private sealed interface RedirectStep<out T> {
        data class Follow(
            val nextUrl: String,
            val statusCode: Int,
        ) : RedirectStep<Nothing>

        data class Completed<T>(
            val value: T,
        ) : RedirectStep<T>
    }
}

internal fun wrapCoilNetworkClient(
    delegate: NetworkClient,
    hostTrust: ConfigHostTrust?,
): NetworkClient =
    PageProgressNetworkClient(
        RedirectSanitizingNetworkClient(
            delegate = delegate,
            apiForHost = { host -> hostTrust?.apiForHost(host) },
            isTrustedTargetUrl = { api, nextUrl ->
                hostTrust?.allowsSensitiveHeaders(api, nextUrl) == true
            },
        ),
    )

internal fun resolveCoilRedirectUrl(
    currentUrl: String,
    location: String,
): String? {
    val trimmed = location.trim()
    val candidate =
        when {
            trimmed.isEmpty() -> null
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("//") ->
                runCatching { Url(currentUrl).protocol.name }.getOrNull()?.let { "$it:$trimmed" }
            hasExplicitScheme(trimmed) -> null
            else -> resolveRelativeUrl(currentUrl, trimmed)
        }
    val parsed = candidate?.let { runCatching { Url(it) }.getOrNull() }
    val scheme = parsed?.protocol?.name?.lowercase()
    return candidate?.takeIf { parsed != null && (scheme == "http" || scheme == "https") && parsed.host.isNotBlank() }
}

private fun stripSensitiveNetworkHeaders(headerMap: Map<String, List<String>>): NetworkHeaders =
    NetworkHeaders
        .Builder()
        .apply {
            headerMap.forEach { (name, values) ->
                if (!SourceRequestHeaderSanitizer.isSensitiveHeader(name)) {
                    values.forEach { value -> add(name, value) }
                }
            }
        }.build()

private fun isHttpsDowngrade(
    previousUrl: String,
    nextUrl: String,
): Boolean {
    val previousScheme = runCatching { Url(previousUrl).protocol.name.lowercase() }.getOrNull()
    val nextScheme = runCatching { Url(nextUrl).protocol.name.lowercase() }.getOrNull()
    return previousScheme == "https" && nextScheme != "https"
}

private fun hasPortChange(
    previousUrl: String,
    nextUrl: String,
): Boolean {
    val previous = runCatching { Url(previousUrl) }.getOrNull()
    val next = runCatching { Url(nextUrl) }.getOrNull()
    return previous == null || next == null || effectivePort(previous) != effectivePort(next)
}

private fun isSameOrigin(
    previousUrl: String,
    nextUrl: String,
): Boolean {
    val previous = runCatching { Url(previousUrl) }.getOrNull() ?: return false
    val next = runCatching { Url(nextUrl) }.getOrNull() ?: return false
    return previous.protocol.name.equals(next.protocol.name, ignoreCase = true) &&
        previous.host.equals(next.host, ignoreCase = true) &&
        effectivePort(previous) == effectivePort(next)
}

private fun effectivePort(url: Url): Int =
    when (url.port) {
        0 -> url.protocol.defaultPort
        else -> url.port
    }

private fun hasExplicitScheme(value: String): Boolean {
    val colonIndex = value.indexOf(':')
    if (colonIndex <= 0) return false
    val first = value[0]
    if (first !in 'A'..'Z' && first !in 'a'..'z') return false
    for (index in 1 until colonIndex) {
        val ch = value[index]
        val valid = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '-' || ch == '.'
        if (!valid) return false
    }
    return true
}

private fun resolveRelativeUrl(
    currentUrl: String,
    relative: String,
): String? {
    val base = runCatching { Url(currentUrl) }.getOrNull() ?: return null
    val portSuffix = if (base.port != base.protocol.defaultPort) ":${base.port}" else ""
    val origin = "${base.protocol.name}://${base.host}$portSuffix"
    return if (relative.startsWith('/')) {
        "$origin$relative"
    } else {
        val baseDir = base.encodedPath.substringBeforeLast('/', "")
        "$origin$baseDir/$relative"
    }
}

private const val MAX_REDIRECT_HOPS = 5
private const val HTTP_MOVED_PERMANENTLY = 301
private const val HTTP_FOUND = 302
private const val HTTP_SEE_OTHER = 303
private const val HTTP_TEMPORARY_REDIRECT = 307
private const val HTTP_PERMANENT_REDIRECT = 308
private const val LOCATION_HEADER = "location"
private const val METHOD_GET = "GET"
private const val METHOD_HEAD = "HEAD"

private val REDIRECT_STATUS_CODES =
    setOf(
        HTTP_MOVED_PERMANENTLY,
        HTTP_FOUND,
        HTTP_SEE_OTHER,
        HTTP_TEMPORARY_REDIRECT,
        HTTP_PERMANENT_REDIRECT,
    )

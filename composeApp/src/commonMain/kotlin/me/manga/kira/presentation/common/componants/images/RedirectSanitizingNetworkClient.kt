package me.manga.kira.presentation.common.componants.images

import coil3.network.NetworkClient
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import io.ktor.http.Url
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.sources.runtime.ConfigHostTrust
import me.manga.kira.ui.reader.sourceImageApi

/**
 * Wraps a platform Coil [NetworkClient] (configured with auto-redirects disabled) so HTTP
 * redirects are followed explicitly up to [MAX_REDIRECT_HOPS] hops while enforcing the Two-Tier
 * Header Split (`SourceRequestHeaderSanitizer.sanitizeForApi`) whenever a redirect crosses to an
 * untrusted host, changes port, or downgrades HTTPS to HTTP.
 */
internal class RedirectSanitizingNetworkClient(
    private val delegate: NetworkClient,
    private val isTrustedHost: (api: String, host: String) -> Boolean = { _, _ -> false },
    private val apiForHost: (host: String) -> String? = { null },
    private val maxRedirects: Int = MAX_REDIRECT_HOPS,
    private val isTrustedTargetUrl: ((api: String, url: String) -> Boolean)? = null,
    private val hostTrust: SourceHostTrust? = null,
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
        if (headerMap.isEmpty()) return headers
        val flatHeaders = headerMap.mapValues { (_, values) -> values.joinToString(", ") }
        if (isHttpsDowngrade(previousUrl, nextUrl)) {
            return toNetworkHeaders(
                SourceRequestHeaderSanitizer.sanitizeForApi(
                    api = null,
                    url = nextUrl,
                    headers = flatHeaders,
                    hostTrust = UNTRUSTED_HOST_TRUST,
                ),
            )
        }
        val sanitized =
            if (effectiveApi != null) {
                val effectiveTrust = resolveRedirectTrust(previousUrl)
                SourceRequestHeaderSanitizer.sanitizeForApi(
                    api = effectiveApi,
                    url = nextUrl,
                    headers = flatHeaders,
                    hostTrust = effectiveTrust,
                )
            } else if (isSameOrigin(previousUrl, nextUrl)) {
                return headers
            } else {
                SourceRequestHeaderSanitizer.sanitizeForApi(
                    api = null,
                    url = nextUrl,
                    headers = flatHeaders,
                    hostTrust = UNTRUSTED_HOST_TRUST,
                )
            }
        return toNetworkHeaders(sanitized)
    }

    private fun resolveRedirectTrust(previousUrl: String): SourceHostTrust =
        hostTrust ?: object : SourceHostTrust {
            override fun ownsHost(
                api: String,
                host: String,
            ): Boolean = isTrustedHost(api, host)

            override fun allowsSensitiveHeaders(
                api: String,
                url: String,
            ): Boolean {
                val urlChecker = isTrustedTargetUrl
                val nextHost = if (urlChecker == null) SourceRequestHeaderSanitizer.extractHost(url) else null
                return when {
                    urlChecker != null -> urlChecker(api, url)
                    nextHost == null -> false
                    else -> !hasPortChange(previousUrl, url) && isTrustedHost(api, nextHost)
                }
            }

            override fun allowsPublicTransportHeaders(
                api: String,
                url: String,
            ): Boolean = allowsSensitiveHeaders(api, url)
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
            hostTrust = hostTrust,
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

private val UNTRUSTED_HOST_TRUST = SourceHostTrust { _, _ -> false }

private fun toNetworkHeaders(headers: Map<String, String>): NetworkHeaders =
    NetworkHeaders
        .Builder()
        .apply {
            headers.forEach { (name, value) -> add(name, value) }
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

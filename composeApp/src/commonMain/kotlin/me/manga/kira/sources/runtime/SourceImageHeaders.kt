package me.manga.kira.sources.runtime

import coil3.Extras
import coil3.intercept.Interceptor
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.ImageResult
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.ui.reader.sourceImageApi

/** Honor the same capture opt-out as source requests, including images with no explicit headers. */
internal suspend fun sourceImageHeaders(
    descriptor: RuntimeSourceDescriptor?,
    captured: suspend () -> Map<String, String>,
): Map<String, String> {
    if (descriptor == null) return emptyMap()
    if (!descriptor.usesCapturedHeaders) return descriptor.headers
    val stored =
        try {
            captured()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyMap()
        }
    return descriptor.headers + stored
}

private val sourceHeadersResolved = Extras.Key(false)

/** An explicit empty map is authoritative too; another source can share this image host. */
internal fun ImageRequest.Builder.resolvedSourceHeaders(headers: Map<String, String>): ImageRequest.Builder =
    apply {
        extras[sourceHeadersResolved] = true
        httpHeaders(
            NetworkHeaders
                .Builder()
                .apply {
                    headers.forEach { (name, value) -> add(name, value) }
                }.build(),
        )
    }

/**
 * Enforces source host trust before forwarding credential-bearing headers on Coil requests,
 * refreshes trusted API-tagged requests with the latest captured headers from the store (so
 * retrying a failed reader page after solving Cloudflare never resends stale `page.headers`),
 * and attaches host-matched source headers only for unresolved plain requests.
 */
internal class CoilSourceHeaderInterceptor(
    private val ownsHost: (api: String, host: String) -> Boolean = { _, _ -> false },
    private val apiForHost: (host: String) -> String? = { null },
    private val headersForApi: suspend (String) -> Map<String, String> = { emptyMap() },
    private val headersForHost: suspend (String) -> Map<String, String>,
) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val existingHeaders = request.httpHeaders.asMap()
        val hasPrepopulatedHeaders = request.extras[sourceHeadersResolved] == true || existingHeaders.isNotEmpty()
        return if (hasPrepopulatedHeaders) {
            chain.proceedWithSanitizedPrepopulatedHeaders(request, existingHeaders)
        } else {
            chain.proceedWithInferredHeaders(request)
        }
    }

    private suspend fun Interceptor.Chain.proceedWithInferredHeaders(request: ImageRequest): ImageResult {
        val host = extractRequestHost(request)
        val sourceApi = request.sourceImageApi
        val headers =
            when {
                host == null -> emptyMap()
                sourceApi != null -> if (ownsHost(sourceApi, host)) headersForApi(sourceApi) else emptyMap()
                else -> headersForHost(host)
            }
        return if (headers.isEmpty()) {
            proceed()
        } else {
            val resolvedApi = sourceApi ?: host?.let(apiForHost)
            val sanitized =
                if (resolvedApi != null) {
                    SourceRequestHeaderSanitizer.sanitize(requestUrl(request), headers) { ownsHost(resolvedApi, it) }
                } else {
                    headers
                }
            val updated =
                request
                    .newBuilder()
                    .apply {
                        if (sourceApi == null && resolvedApi != null) sourceImageApi(resolvedApi)
                    }.resolvedSourceHeaders(sanitized)
                    .build()
            withRequest(updated).proceed()
        }
    }

    private suspend fun Interceptor.Chain.proceedWithSanitizedPrepopulatedHeaders(
        request: ImageRequest,
        existingHeaders: Map<String, List<String>>,
    ): ImageResult {
        val sourceApi = request.sourceImageApi
        val host = extractRequestHost(request)
        val isTrustedSource = sourceApi != null && host != null && ownsHost(sourceApi, host)
        if (isTrustedSource) {
            val freshHeaders = headersForApi(sourceApi)
            if (freshHeaders.isEmpty()) return proceed()
            val sanitizedFresh =
                SourceRequestHeaderSanitizer.sanitize(requestUrl(request), freshHeaders) { ownsHost(sourceApi, it) }
            val merged = mergeNetworkHeaders(existingHeaders, sanitizedFresh)
            return withRequest(request.newBuilder().httpHeaders(merged).build()).proceed()
        }
        val hasSensitive = existingHeaders.keys.any(SourceRequestHeaderSanitizer::isSensitiveHeader)
        return if (!hasSensitive) {
            proceed()
        } else {
            val sanitized = stripSensitiveNetworkHeaders(existingHeaders)
            withRequest(request.newBuilder().httpHeaders(sanitized).build()).proceed()
        }
    }

    private fun mergeNetworkHeaders(
        base: Map<String, List<String>>,
        overrides: Map<String, String>,
    ): NetworkHeaders {
        val overrideKeysLower = overrides.keys.mapTo(mutableSetOf()) { it.lowercase() }
        return NetworkHeaders
            .Builder()
            .apply {
                base.forEach { (name, values) ->
                    if (name.lowercase() !in overrideKeysLower) {
                        values.forEach { value -> add(name, value) }
                    }
                }
                overrides.forEach { (name, value) -> add(name, value) }
            }.build()
    }

    private fun stripSensitiveNetworkHeaders(existing: Map<String, List<String>>): NetworkHeaders =
        NetworkHeaders
            .Builder()
            .apply {
                existing.forEach { (name, values) ->
                    if (!SourceRequestHeaderSanitizer.isSensitiveHeader(name)) {
                        values.forEach { value -> add(name, value) }
                    }
                }
            }.build()

    private fun requestUrl(request: ImageRequest): String = request.data as? String ?: request.data.toString()

    private fun extractRequestHost(request: ImageRequest): String? {
        val data = requestUrl(request)
        return runCatching { Url(data).host.lowercase() }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}

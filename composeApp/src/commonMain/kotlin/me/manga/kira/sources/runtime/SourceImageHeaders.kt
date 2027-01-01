package me.manga.kira.sources.runtime

import coil3.Extras
import coil3.intercept.Interceptor
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.ImageResult
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.sources.contracts.model.RuntimeSourceDescriptor
import me.manga.kira.ui.reader.sourceImageApi

/** Honor the same capture opt-out as source requests, merging static + imageHeaders under captured headers. */
internal suspend fun sourceImageHeaders(
    descriptor: RuntimeSourceDescriptor?,
    captured: suspend () -> Map<String, String>,
): Map<String, String> {
    if (descriptor == null) return emptyMap()
    val staticHeaders = descriptor.headers + descriptor.imageHeaders
    if (!descriptor.usesCapturedHeaders) return staticHeaders
    val stored =
        try {
            captured()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyMap()
        }
    return staticHeaders + stored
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
 * Enforces Two-Tier Header Split before forwarding headers on Coil requests, refreshes trusted
 * API-tagged requests with latest captured headers, and attaches host-matched headers only for
 * unresolved plain requests.
 */
internal class CoilSourceHeaderInterceptor(
    private val hostTrust: SourceHostTrust,
    private val apiForHost: (host: String) -> String? = { null },
    private val headersForApi: suspend (String) -> Map<String, String> = { emptyMap() },
    private val headersForHost: suspend (String) -> Map<String, String>,
) : Interceptor {
    constructor(
        ownsHost: (api: String, host: String) -> Boolean = { _, _ -> false },
        apiForHost: (host: String) -> String? = { null },
        headersForApi: suspend (String) -> Map<String, String> = { emptyMap() },
        headersForHost: suspend (String) -> Map<String, String>,
    ) : this(
        hostTrust = SourceHostTrust { api, host -> ownsHost(api, host) },
        apiForHost = apiForHost,
        headersForApi = headersForApi,
        headersForHost = headersForHost,
    )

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
        val url = requestUrl(request)
        val sourceApi = request.sourceImageApi
        val headers =
            when {
                host == null -> emptyMap()
                sourceApi != null ->
                    if (hostTrust.allowsPublicTransportHeaders(sourceApi, url) || hostTrust.ownsHost(sourceApi, host)) {
                        headersForApi(sourceApi)
                    } else {
                        emptyMap()
                    }
                else -> headersForHost(host)
            }
        return if (headers.isEmpty()) {
            proceed()
        } else {
            val resolvedApi = sourceApi ?: host?.let(apiForHost)
            val sanitized =
                if (resolvedApi == null) {
                    headers
                } else {
                    SourceRequestHeaderSanitizer.sanitizeForApi(resolvedApi, url, headers, hostTrust)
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
        val updatedHeaders = resolveUpdatedPrepopulatedHeaders(request, existingHeaders)
        val nextChain =
            if (updatedHeaders != null) {
                withRequest(request.newBuilder().httpHeaders(updatedHeaders).build())
            } else {
                this
            }
        return nextChain.proceed()
    }

    private suspend fun resolveUpdatedPrepopulatedHeaders(
        request: ImageRequest,
        existingHeaders: Map<String, List<String>>,
    ): NetworkHeaders? {
        val sourceApi = request.sourceImageApi
        val host = extractRequestHost(request)
        val url = requestUrl(request)
        val canAttachForApi =
            sourceApi != null &&
                host != null &&
                (
                    hostTrust.allowsSensitiveHeaders(sourceApi, url) ||
                        hostTrust.allowsPublicTransportHeaders(sourceApi, url)
                )
        return if (canAttachForApi) {
            val freshHeaders = headersForApi(sourceApi!!)
            val sanitizedFresh = SourceRequestHeaderSanitizer.sanitizeForApi(sourceApi, url, freshHeaders, hostTrust)
            val sanitizedExisting = sanitizeExistingForApi(sourceApi, url, existingHeaders)
            if (freshHeaders.isEmpty() && sanitizedExisting == null) {
                null
            } else {
                mergeNetworkHeaders(sanitizedExisting ?: existingHeaders, sanitizedFresh)
            }
        } else if (existingHeaders.keys.any(SourceRequestHeaderSanitizer::isSensitiveHeader)) {
            stripSensitiveNetworkHeaders(existingHeaders)
        } else {
            null
        }
    }

    private fun sanitizeExistingForApi(
        api: String,
        url: String,
        existing: Map<String, List<String>>,
    ): Map<String, List<String>>? =
        if (hostTrust.allowsSensitiveHeaders(api, url) ||
            existing.keys.none(SourceRequestHeaderSanitizer::isSensitiveHeader)
        ) {
            null
        } else {
            existing.filterKeys { !SourceRequestHeaderSanitizer.isSensitiveHeader(it) }
        }

    private fun mergeNetworkHeaders(
        base: Map<String, List<String>>,
        overrides: Map<String, String>,
    ): NetworkHeaders {
        val overrideKeysLower = overrides.keys.mapTo(mutableSetOf()) { it.lowercase() }
        val builder = NetworkHeaders.Builder()
        for ((name, values) in base) {
            if (name.lowercase() in overrideKeysLower) continue
            values.forEach { value -> builder.add(name, value) }
        }
        overrides.forEach { (name, value) -> builder.add(name, value) }
        return builder.build()
    }

    private fun stripSensitiveNetworkHeaders(existing: Map<String, List<String>>): NetworkHeaders {
        val builder = NetworkHeaders.Builder()
        for ((name, values) in existing) {
            if (SourceRequestHeaderSanitizer.isSensitiveHeader(name)) continue
            values.forEach { value -> builder.add(name, value) }
        }
        return builder.build()
    }

    private fun requestUrl(request: ImageRequest): String = request.data as? String ?: request.data.toString()

    private fun extractRequestHost(request: ImageRequest): String? {
        val data = requestUrl(request)
        return runCatching { Url(data).host.lowercase() }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}

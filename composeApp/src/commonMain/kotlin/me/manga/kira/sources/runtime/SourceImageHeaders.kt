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

/** Case-insensitive header merge where [overrides] replace any matching-case key in [base]. */
internal fun mergeHeadersCaseInsensitive(
    base: Map<String, String>,
    overrides: Map<String, String>,
): Map<String, String> =
    when {
        overrides.isEmpty() -> base
        base.isEmpty() -> overrides
        else -> {
            val overrideKeysLower = overrides.keys.mapTo(mutableSetOf()) { it.trim().lowercase() }
            buildMap {
                for ((name, value) in base) {
                    if (name.trim().lowercase() in overrideKeysLower) continue
                    put(name, value)
                }
                overrides.forEach { (name, value) -> put(name, value) }
            }
        }
    }

/** Honor the same capture opt-out as source requests, merging static + imageHeaders under captured headers. */
internal suspend fun sourceImageHeaders(
    descriptor: RuntimeSourceDescriptor?,
    captured: suspend () -> Map<String, String>,
): Map<String, String> {
    if (descriptor == null) return emptyMap()
    val staticHeaders = mergeHeadersCaseInsensitive(descriptor.headers, descriptor.imageHeaders)
    if (!descriptor.usesCapturedHeaders) return staticHeaders
    val stored =
        try {
            captured()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyMap()
        }
    return mergeHeadersCaseInsensitive(staticHeaders, stored)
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
                SourceRequestHeaderSanitizer.sanitizeForApi(resolvedApi, url, headers, hostTrust)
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
        val flattenedExisting = existingHeaders.mapValues { (_, values) -> values.joinToString(", ") }
        val sanitizedExisting =
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = sourceApi,
                url = url,
                headers = flattenedExisting,
                hostTrust = hostTrust,
            )
        val freshHeaders = if (canAttachForApi) headersForApi(sourceApi!!) else emptyMap()
        val sanitizedFresh =
            if (freshHeaders.isNotEmpty() && sourceApi != null) {
                SourceRequestHeaderSanitizer.sanitizeForApi(sourceApi, url, freshHeaders, hostTrust)
            } else {
                emptyMap()
            }
        val merged = mergeHeadersCaseInsensitive(sanitizedExisting, sanitizedFresh)
        return if (merged == flattenedExisting && existingHeaders.values.all { it.size <= 1 }) {
            null
        } else {
            toNetworkHeaders(merged)
        }
    }

    private fun toNetworkHeaders(headers: Map<String, String>): NetworkHeaders =
        NetworkHeaders
            .Builder()
            .apply {
                headers.forEach { (name, value) -> add(name, value) }
            }.build()

    private fun requestUrl(request: ImageRequest): String = request.data as? String ?: request.data.toString()

    private fun extractRequestHost(request: ImageRequest): String? {
        val data = requestUrl(request)
        return runCatching { Url(data).host.lowercase() }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}

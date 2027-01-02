package me.manga.kira.sources.runtime

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.encodeURLPathPart
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import me.manga.kira.sources.contracts.ConfigSignatureMetadata
import me.manga.kira.sources.contracts.RemoteSourceCatalog
import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogEngineCapabilities
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogManifestResult
import me.manga.kira.sources.contracts.SourceRevisionArtifact

/** Structured error for HTTP 429/503 responses carrying an optional bounded integer Retry-After delay. */
typealias SourceCatalogRateLimitedException = me.manga.kira.sources.contracts.SourceCatalogRateLimitedException

/**
 * Scoped HTTPS transport bounding decoded catalog bytes; the borrowed client must omit HttpCache.
 *
 * Targets the dedicated Catalog v3 endpoint (`/api/v3/source-config/manifest?engineVersion=2` and
 * `/api/v3/source-config/sources/{api}/revisions/{revision}`) and falls back cleanly to `/api/v2/`
 * if `/api/v3/` returns HTTP 404 (pre-v3 backend deployment).
 */
@Suppress("TooManyFunctions")
class KtorRemoteSourceCatalog(
    private val httpClient: HttpClient,
    configuration: SourceRemoteConfiguration,
    private val engineVersion: Int = SourceCatalogEngineCapabilities.LOCAL_ENGINE_VERSION,
) : RemoteSourceCatalog {
    init {
        // HttpCache can eagerly buffer a response before the scoped streaming reader is reached.
        require(httpClient.pluginOrNull(HttpCache) == null) { "source catalog requires an uncached HTTP client" }
    }

    private val baseUrl = configuration.baseUrl.takeIf { configuration.enabled }?.let(::validatedBaseUrl)
    private val appVersion = configuration.appVersion

    override suspend fun fetchManifest(etag: String?): SourceCatalogManifestResult =
        fetchManifest(
            etag = etag,
            force = false,
        )

    override suspend fun fetchManifest(
        etag: String?,
        force: Boolean,
    ): SourceCatalogManifestResult {
        val origin = baseUrl ?: return SourceCatalogManifestResult.Unavailable
        val v3 =
            fetchManifestAt(
                ManifestRequest(
                    url = origin + MANIFEST_V3_PATH,
                    queryName = "engineVersion",
                    queryValue = engineVersion.toString(),
                    etag = etag,
                    force = force,
                    allowNotFoundFallback = true,
                ),
            )
        return v3
            ?: requireNotNull(
                fetchManifestAt(
                    ManifestRequest(
                        url = origin + MANIFEST_V2_PATH,
                        queryName = "appVersion",
                        queryValue = appVersion,
                        etag = etag,
                        force = force,
                        allowNotFoundFallback = false,
                    ),
                ),
            )
    }

    private suspend fun fetchManifestAt(request: ManifestRequest): SourceCatalogManifestResult? =
        httpClient
            .prepareGet(request.url) {
                parameter(request.queryName, request.queryValue)
                if (request.force) {
                    header(HttpHeaders.CacheControl, "no-cache")
                }
                request.etag?.let { header(HttpHeaders.IfNoneMatch, "\"$it\"") }
            }.execute { response ->
                if (request.allowNotFoundFallback && response.status.shouldFallbackToV2()) {
                    return@execute null
                }
                if (response.status == HttpStatusCode.NotModified) {
                    return@execute SourceCatalogManifestResult.NotModified
                }
                response.requireOkStatus("source-catalog manifest")
                response.requireJsonContentType()
                val metadata = response.manifestMetadata()
                val payload = response.boundedBody(MAX_MANIFEST_BYTES, "source-catalog manifest")
                SourceCatalogManifestResult.Modified(SignedSourceCatalogManifest(payload, metadata))
            }

    private data class ManifestRequest(
        val url: String,
        val queryName: String,
        val queryValue: String,
        val etag: String?,
        val force: Boolean,
        val allowNotFoundFallback: Boolean,
    )

    private fun HttpResponse.manifestMetadata(): ConfigSignatureMetadata {
        val previousRevision = headers["X-Config-Previous-Revision"]?.toLong()
        val previousChecksum = headers["X-Config-Previous-Checksum"]
        require((previousRevision == null) == (previousChecksum == null)) {
            "source-catalog chain metadata is incomplete"
        }
        val checksum = requiredHeader("X-Config-Checksum")
        require(etagValue() == checksum) { "source-catalog manifest ETag mismatch" }
        return ConfigSignatureMetadata(
            format = requiredHeader("X-Config-Signature-Format"),
            algorithm = requiredHeader("X-Config-Signature-Algorithm"),
            keyId = requiredHeader("X-Config-Signing-Key-Id"),
            signatureBase64 = requiredHeader("X-Config-Signature"),
            revision = requiredHeader("X-Config-Revision").toLong(),
            checksum = checksum,
            createdAt = requiredHeader("X-Config-Created-At"),
            previousRevision = previousRevision,
            previousChecksum = previousChecksum,
        )
    }

    override suspend fun fetchSource(entry: SourceCatalogEntry): SourceRevisionArtifact {
        val origin = requireNotNull(baseUrl) { "source catalog remote is not configured" }
        val encodedApi = entry.api.encodeURLPathPart()
        val v3Path = "$SOURCE_V3_PATH/$encodedApi/revisions/${entry.sourceRevision}"
        val v3 = fetchSourceAt(origin + v3Path, entry, allowNotFoundFallback = true)
        if (v3 != null) return v3
        val v2Path = "$SOURCE_V2_PATH/$encodedApi/revisions/${entry.sourceRevision}"
        return requireNotNull(fetchSourceAt(origin + v2Path, entry, allowNotFoundFallback = false))
    }

    private suspend fun fetchSourceAt(
        url: String,
        entry: SourceCatalogEntry,
        allowNotFoundFallback: Boolean,
    ): SourceRevisionArtifact? =
        httpClient.prepareGet(url).execute { response ->
            if (allowNotFoundFallback && response.status.shouldFallbackToV2()) {
                return@execute null
            }
            response.requireOkStatus("source revision")
            response.requireJsonContentType()
            response.requireSourceMetadata(entry)
            SourceRevisionArtifact(
                api = entry.api,
                sourceRevision = entry.sourceRevision,
                checksum = entry.checksum,
                canonVersion = CANON_VERSION,
                payload = response.boundedBody(MAX_SOURCE_BYTES, "source revision"),
            )
        }

    private fun HttpResponse.requireSourceMetadata(entry: SourceCatalogEntry) {
        val responseApi = requiredHeader("X-Source-Api")
        val responseRevision = requiredHeader("X-Source-Revision").toLong()
        val responseChecksum = requiredHeader("X-Source-Checksum")
        val canonVersion = requiredHeader("X-Source-Canon-Version")
        require(responseApi == entry.api && responseRevision == entry.sourceRevision) {
            "source revision identity metadata mismatch"
        }
        require(responseChecksum == entry.checksum && etagValue() == entry.checksum) {
            "source revision checksum metadata mismatch"
        }
        require(canonVersion == CANON_VERSION) { "unsupported source canonicalization" }
    }

    private suspend fun HttpResponse.boundedBody(
        limit: Int,
        label: String,
    ): String {
        headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { check(it <= limit.toLong()) }
        val channel = bodyAsChannel()
        try {
            val chunk = ByteArray(READ_CHUNK_BYTES)
            val buffer = Buffer()
            var size = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = channel.readAvailable(chunk, 0, minOf(chunk.size, limit - size + 1))
                if (count == -1) {
                    break
                }
                size += count
                // Reject on the extra byte, without awaiting EOF or another chunk.
                check(size <= limit) { "$label exceeds the configured size limit" }
                buffer.write(chunk, 0, count)
            }
            channel.closedCause?.let { throw it }
            currentCoroutineContext().ensureActive()
            return buffer.readByteArray().decodeToString(throwOnInvalidSequence = true)
        } finally {
            // Also unblock the client-owned copier if it is backpressured on this consumed channel.
            channel.cancel()
        }
    }

    private fun HttpResponse.requireOkStatus(label: String) {
        if (status == HttpStatusCode.OK) return
        if (status == HttpStatusCode.TooManyRequests || status == HttpStatusCode.ServiceUnavailable) {
            val retryAfterSeconds =
                headers[HttpHeaders.RetryAfter]
                    ?.trim()
                    ?.takeIf { value -> value.isNotEmpty() && value.all { it in '0'..'9' } }
                    ?.toLongOrNull()
                    ?.takeIf { it in 0L..MAX_RETRY_AFTER_SECONDS }
            val suffix = retryAfterSeconds?.let { " (Retry-After: ${it}s)" }.orEmpty()
            throw SourceCatalogRateLimitedException(
                statusCode = status.value,
                retryAfterSeconds = retryAfterSeconds,
                message = "$label returned HTTP ${status.value}$suffix",
            )
        }
        error("$label returned HTTP ${status.value}")
    }

    private fun HttpResponse.requiredHeader(name: String): String =
        requireNotNull(headers[name]?.takeIf(String::isNotBlank)) { "response is missing $name" }

    private fun HttpResponse.etagValue(): String = requiredHeader(HttpHeaders.ETag).removeSurrounding("\"")

    private fun HttpResponse.requireJsonContentType() {
        require(requiredHeader(HttpHeaders.ContentType).startsWith(APPLICATION_JSON)) {
            "source-catalog response must be application/json"
        }
    }

    private fun HttpStatusCode.shouldFallbackToV2(): Boolean =
        this == HttpStatusCode.NotFound ||
            this == HttpStatusCode.Unauthorized ||
            this == HttpStatusCode.Forbidden

    private companion object {
        const val MANIFEST_V3_PATH = "/api/v3/source-config/manifest"
        const val MANIFEST_V2_PATH = "/api/v2/source-config/manifest"
        const val SOURCE_V3_PATH = "/api/v3/source-config/sources"
        const val SOURCE_V2_PATH = "/api/v2/source-config/sources"
        const val CANON_VERSION = "kcj-1"
        const val APPLICATION_JSON = "application/json"
        const val MAX_MANIFEST_BYTES = 5 * 1024 * 1024
        const val MAX_SOURCE_BYTES = 256 * 1024
        const val READ_CHUNK_BYTES = 8 * 1024
        const val MAX_RETRY_AFTER_SECONDS = 86_400L
    }
}

private fun validatedBaseUrl(value: String): String {
    val parsed = Url(value)
    require(parsed.protocol.name == "https" && parsed.user == null && parsed.password == null) {
        "source-config base URL must be credential-free HTTPS"
    }
    require(parsed.parameters.isEmpty() && parsed.fragment.isEmpty()) {
        "source-config base URL must not contain query or fragment"
    }
    return value.trimEnd('/')
}

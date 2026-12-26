package me.manga.kira.sources.runtime

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Parameters
import io.ktor.http.charset
import io.ktor.http.contentType
import io.ktor.utils.io.cancel
import io.ktor.utils.io.charsets.Charsets
import io.ktor.utils.io.charsets.decode
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.Buffer
import kotlinx.serialization.SerializationException
import me.manga.kira.sources.contracts.SensitiveHttpExecutor
import me.manga.kira.sources.contracts.SourceHttpMethod
import me.manga.kira.sources.contracts.SourceRequest
import me.manga.kira.sources.contracts.SourceResponse

/**
 * Isolated single-hop Ktor transport implementing [SensitiveHttpExecutor] for encrypted source
 * protocols such as `dilar-ecies-v16`.
 *
 * Refuses clients with response caching, automatic redirects, cookies, or automatic retries;
 * enforces [maxResponseBytes] while streaming before decoding text; and never retains or logs
 * request/response headers.
 */
class KtorSensitiveHttpExecutor(
    private val client: HttpClient,
) : SensitiveHttpExecutor {
    init {
        require(client.pluginOrNull(HttpCache) == null) { "sensitive source transport requires an uncached client" }
        require(client.pluginOrNull(HttpRedirect) == null) { "sensitive source transport requires single-hop HTTP" }
        require(client.pluginOrNull(HttpCookies) == null) { "sensitive source transport forbids cookie storage" }
        require(client.pluginOrNull(HttpRequestRetry) == null) {
            "sensitive source transport forbids automatic retries"
        }
    }

    override suspend fun execute(
        request: SourceRequest,
        maxResponseBytes: Int,
    ): SourceResponse {
        require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
        return client.prepareRequest(request.url) { applyRequest(request) }.execute { response ->
            val responseHeaders =
                response.headers.entries().associate { (key, values) -> key to values.joinToString(", ") }
            SourceResponse(
                status = response.status.value,
                body = response.boundedBody(maxResponseBytes),
                headers = responseHeaders,
            )
        }
    }

    private fun HttpRequestBuilder.applyRequest(request: SourceRequest) {
        request.headers.forEach { (key, value) -> header(key, value) }
        when (request.method) {
            SourceHttpMethod.GET -> method = HttpMethod.Get
            SourceHttpMethod.POST_FORM -> {
                method = HttpMethod.Post
                setBody(FormDataContent(Parameters.build { request.formBody?.forEach { (k, v) -> append(k, v) } }))
            }
            SourceHttpMethod.POST_JSON -> {
                method = HttpMethod.Post
                contentType(ContentType.Application.Json)
                setBody(request.jsonBody ?: "{}")
            }
        }
    }

    private suspend fun HttpResponse.boundedBody(maxResponseBytes: Int): String {
        headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { contentLength ->
            requireBoundedSize(contentLength, maxResponseBytes)
        }
        val decoder = (charset() ?: Charsets.UTF_8).newDecoder()
        val channel = bodyAsChannel()
        try {
            val bytes = ByteArray(READ_CHUNK_BYTES)
            val input = Buffer()
            var size = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val maxRead = minOf(bytes.size.toLong(), maxResponseBytes.toLong() - size.toLong() + 1L).toInt()
                val count = channel.readAvailable(bytes, 0, maxRead)
                if (count == -1) break
                size += count
                requireBoundedSize(size.toLong(), maxResponseBytes)
                input.write(bytes, 0, count)
            }
            channel.closedCause?.let { throw it }
            currentCoroutineContext().ensureActive()
            return decoder.decode(input)
        } finally {
            channel.cancel()
        }
    }

    private fun requireBoundedSize(
        size: Long,
        maxResponseBytes: Int,
    ) {
        if (size > maxResponseBytes.toLong()) {
            throw SerializationException("sensitive source response exceeds maxResponseBytes")
        }
    }

    private companion object {
        const val READ_CHUNK_BYTES = 8 * 1024
    }
}

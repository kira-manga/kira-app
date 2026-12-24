package me.manga.kira.presentation.features.download.domain.clean

import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.platform.media.PageBytePolicy
import me.manga.kira.platform.media.PageImageMetadata
import me.manga.kira.platform.media.PageMediaInspector
import me.manga.kira.platform.media.publishPageSnapshot
import me.manga.kira.platform.media.requireValid
import okio.FileSystem
import okio.IOException
import okio.Path

/** HTTP request and destination for one page. */
internal data class PageDownloadRequest(
    val url: String,
    val headers: Map<String, String>,
    val directory: Path,
    val pageIndex: Int,
    val api: String? = null,
)

/** Scoped Ktor streaming: no saved/full-body response, and no published path before validation. */
@Suppress("LongParameterList")
internal suspend fun downloadValidatedPage(
    client: HttpClient,
    request: PageDownloadRequest,
    system: FileSystem,
    inspector: PageMediaInspector,
    policy: PageBytePolicy,
    hostTrust: SourceHostTrust = SourceHostTrust { _, _ -> false },
    publish: suspend (Path, PageImageMetadata) -> Path = { temporary, metadata ->
        publishPageSnapshot(system, temporary, request.pageIndex, metadata)
    },
): Path {
    requireUncachedPageClient(client)
    require(request.pageIndex >= 0)
    currentCoroutineContext().ensureActive()
    system.createDirectories(request.directory)
    val temporary = pageTemporaryPath(request.directory, request.pageIndex)
    var currentUrl = request.url
    var hops = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val hopHeaders =
            SourceRequestHeaderSanitizer.sanitizeForApi(
                api = request.api,
                url = currentUrl,
                headers = request.headers,
                hostTrust = hostTrust,
            )
        when (
            val outcome =
                executePageHop(client, currentUrl, hopHeaders, system, temporary, inspector, policy, publish)
        ) {
            is PageHopOutcome.Published -> return outcome.path
            is PageHopOutcome.Redirect -> {
                if (hops >= MAX_REDIRECT_HOPS) throw PageDownloadHttpException(outcome.statusCode)
                currentUrl = outcome.targetUrl
                hops++
            }
        }
    }
}

private sealed interface PageHopOutcome {
    data class Published(
        val path: Path,
    ) : PageHopOutcome

    data class Redirect(
        val statusCode: Int,
        val targetUrl: String,
    ) : PageHopOutcome
}

@Suppress("LongParameterList")
private suspend fun executePageHop(
    client: HttpClient,
    url: String,
    hopHeaders: Map<String, String>,
    system: FileSystem,
    temporary: Path,
    inspector: PageMediaInspector,
    policy: PageBytePolicy,
    publish: suspend (Path, PageImageMetadata) -> Path,
): PageHopOutcome =
    client
        .prepareGet(url) {
            headers { hopHeaders.forEach { (name, value) -> append(name, value) } }
        }.execute { response ->
            val redirect = resolveRedirectOutcome(url, response)
            if (redirect != null) {
                redirect
            } else {
                if (!response.status.isSuccess()) throw PageDownloadHttpException(response.status.value)
                // transferPageBody only deletes a file it successfully created; a name collision is not ours.
                transferPageBody(
                    response.bodyAsChannel(),
                    response.headers[HttpHeaders.ContentLength]?.toLongOrNull(),
                    system,
                    temporary,
                    policy,
                )
                // Capture cancellation too: the owned temporary must be removed before propagating it.
                val published =
                    runCatching {
                        currentCoroutineContext().ensureActive()
                        val metadata = inspector.inspect(temporary).requireValid()
                        currentCoroutineContext().ensureActive()
                        publish(temporary, metadata)
                    }.onFailure { failure ->
                        runCatching { system.delete(temporary, mustExist = false) }
                            .exceptionOrNull()
                            ?.let(failure::addSuppressed)
                    }.getOrThrow()
                PageHopOutcome.Published(published)
            }
        }

private fun resolveRedirectOutcome(
    currentUrl: String,
    response: HttpResponse,
): PageHopOutcome.Redirect? {
    val status = response.status.value
    if (status !in REDIRECT_STATUS_CODES) return null
    val location = response.headers[HttpHeaders.Location] ?: throw PageDownloadHttpException(status)
    val resolved = resolveRedirectUrl(currentUrl, location) ?: throw PageDownloadHttpException(status)
    return PageHopOutcome.Redirect(status, resolved)
}

internal fun resolveRedirectUrl(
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
            hasExplicitUriScheme(trimmed) -> null
            else -> resolveRelativeRedirect(currentUrl, trimmed)
        }
    val parsed = candidate?.let { runCatching { Url(it) }.getOrNull() }
    val scheme = parsed?.protocol?.name?.lowercase()
    return candidate?.takeIf { parsed != null && (scheme == "http" || scheme == "https") && parsed.host.isNotBlank() }
}

private fun hasExplicitUriScheme(value: String): Boolean {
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

private fun resolveRelativeRedirect(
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
private val REDIRECT_STATUS_CODES =
    setOf(
        HttpStatusCode.MovedPermanently.value,
        HttpStatusCode.Found.value,
        HttpStatusCode.SeeOther.value,
        HttpStatusCode.TemporaryRedirect.value,
        HttpStatusCode.PermanentRedirect.value,
    )

/** Keeps the existing IOException/message contract while retaining status for challenge recovery. */
internal class PageDownloadHttpException(
    override val httpStatusCode: Int,
) : IOException("Image download HTTP $httpStatusCode"),
    DownloadHttpStatusFailure

package me.manga.kira.core.webview

import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

internal data class AndroidWebViewCallbacks(
    val url: String,
    val onPageFinished: (String) -> Unit,
    val onCookiesAvailable: (String) -> Unit,
    val onUserAgentResolved: (String) -> Unit,
    val allowNavigation: ((String, Boolean) -> Boolean)?,
    val isolatedCookies: Boolean = false,
    val isolatedCookieBaseline: (String) -> Map<String, String> = { emptyMap() },
)

/**
 * Per-session cookie isolation guard for external `ext:*` WebView sessions on Android.
 *
 * Because Android's `CookieManager` is process-global, an external source targeting the same host
 * as an official source must neither send nor harvest pre-existing official cookies:
 * 1. Before loading the target URL, snapshots pre-existing `(name, value)` pairs per host and
 *    expires them from `CookieManager` for that URL/origin.
 * 2. During cookie capture, filters out any `(name, value)` pair present in the pre-load baseline
 *    so only cookies actively earned during this isolated session are persisted to `ext:*`.
 * 3. On dispose, expires cookies for all visited URLs so external cookies do not pollute later
 *    official WebView sessions.
 */
internal class AndroidIsolatedCookieSession {
    private val baselineByHost = HashMap<String, Map<String, String>>()
    private val visitedUrls = LinkedHashSet<String>()

    fun prepareForLoad(url: String) {
        val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val host = extractHost(url) ?: return
        visitedUrls += url
        val existingHeader = cookieManager.getCookie(url)
        if (host !in baselineByHost) {
            baselineByHost[host] = parseCookieHeader(existingHeader)
        }
        expireCookiesForUrl(cookieManager, url, existingHeader)
    }

    fun baselineFor(url: String): Map<String, String> = extractHost(url)?.let { baselineByHost[it] }.orEmpty()

    fun clearOnDispose() {
        val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        for (visited in visitedUrls) {
            expireCookiesForUrl(cookieManager, visited, cookieManager.getCookie(visited))
        }
        visitedUrls.clear()
        baselineByHost.clear()
    }
}

internal class AndroidWebViewClients(
    attempt: AndroidWebViewAttempt,
    current: () -> AndroidWebViewCallbacks,
) {
    val navigation: WebViewClient = AttemptNavigationClient(attempt, current)
    val progress: WebChromeClient =
        object : WebChromeClient() {
            override fun onProgressChanged(
                view: WebView?,
                newProgress: Int,
            ) {
                if (view != null) attempt.progress(newProgress, view)
            }
        }
}

private class AttemptNavigationClient(
    private val attempt: AndroidWebViewAttempt,
    private val current: () -> AndroidWebViewCallbacks,
) : WebViewClient() {
    override fun shouldOverrideUrlLoading(
        view: WebView,
        request: WebResourceRequest,
    ): Boolean {
        if (!attempt.accepts(view)) return true
        // GAP-WV-01: a supplied predicate blocks off-host navigation; null preserves platform default.
        val allowed = current().allowNavigation?.invoke(request.url.toString(), request.isForMainFrame) ?: true
        return !allowed || !attempt.accepts(view)
    }

    override fun onPageStarted(
        view: WebView?,
        url: String?,
        favicon: Bitmap?,
    ) {
        if (view != null) attempt.loading(true, view)
    }

    override fun onPageFinished(
        view: WebView?,
        url: String?,
    ) {
        if (view == null || !attempt.accepts(view)) return
        val resolved = url ?: current().url
        current().onPageFinished(resolved)
        if (!attempt.accepts(view)) return
        attempt.loading(false, view)
        publishCapturedHeaders(view, resolved)
    }

    override fun onRenderProcessGone(
        view: WebView?,
        detail: RenderProcessGoneDetail?,
    ): Boolean {
        if (view != null) attempt.onRenderProcessGone(view)
        return true
    }

    private fun publishCapturedHeaders(
        view: WebView,
        url: String,
    ) {
        if (!attempt.accepts(view)) return
        val callbacks = current()
        val cookieManager = CookieManager.getInstance()
        cookieManager.getCookie(url)?.let { rawCookie ->
            cookieManager.flush()
            val effectiveCookie =
                if (callbacks.isolatedCookies) {
                    filterNewlyEarnedCookies(rawCookie, callbacks.isolatedCookieBaseline(url))
                } else {
                    rawCookie
                }
            if (!effectiveCookie.isNullOrEmpty()) {
                callbacks.onCookiesAvailable(effectiveCookie)
            }
        }
        if (!attempt.accepts(view)) return
        // Bug 4 layer 2: surface the actual outbound UA, paired with the captured cookie.
        view.settings.userAgentString
            ?.takeIf { it.isNotBlank() }
            ?.let { callbacks.onUserAgentResolved(it) }
    }
}

internal fun parseCookieHeader(header: String?): Map<String, String> {
    if (header.isNullOrBlank()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (part in header.split(';')) {
        val trimmed = part.trim()
        val eqIdx = trimmed.indexOf('=')
        if (eqIdx > 0) {
            val name = trimmed.substring(0, eqIdx).trim()
            val value = trimmed.substring(eqIdx + 1).trim()
            if (name.isNotEmpty()) {
                result[name] = value
            }
        }
    }
    return result
}

internal fun filterNewlyEarnedCookies(
    currentHeader: String?,
    baseline: Map<String, String>,
): String? {
    val current = parseCookieHeader(currentHeader)
    if (current.isEmpty()) return null
    val earned =
        current.entries
            .filter { (name, value) -> baseline[name] != value }
            .joinToString("; ") { (name, value) -> "$name=$value" }
    return earned.takeIf { it.isNotEmpty() }
}

private fun expireCookiesForUrl(
    cookieManager: CookieManager,
    url: String,
    existingHeader: String?,
) {
    val parsed = parseCookieHeader(existingHeader)
    if (parsed.isEmpty()) return
    val host = extractHost(url)
    val origin = extractOriginPrefix(url)
    for (name in parsed.keys) {
        cookieManager.setCookie(url, "$name=; Max-Age=0; Path=/")
        if (origin != null && origin != url) {
            cookieManager.setCookie(origin, "$name=; Max-Age=0; Path=/")
        }
        if (host != null) {
            cookieManager.setCookie(url, "$name=; Max-Age=0; Domain=$host; Path=/")
            cookieManager.setCookie(url, "$name=; Max-Age=0; Domain=.$host; Path=/")
        }
    }
    cookieManager.flush()
}

private fun extractHost(url: String): String? =
    runCatching {
        Uri
            .parse(url)
            .host
            ?.lowercase()
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

private fun extractOriginPrefix(url: String): String? =
    runCatching {
        val parsed = Uri.parse(url)
        val scheme =
            parsed.scheme?.takeIf {
                it.equals("http", ignoreCase = true) || it.equals("https", ignoreCase = true)
            }
        val authority = parsed.encodedAuthority?.takeIf { it.isNotBlank() }
        if (scheme != null && authority != null) "$scheme://$authority/" else null
    }.getOrNull()

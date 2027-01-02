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
    val onIsolatedNavigation: ((String) -> Unit)? = null,
)

/**
 * Per-session cookie isolation guard for external `ext:*` WebView sessions on Android.
 *
 * Because Android's `CookieManager` is process-global, an external source targeting the same host
 * as an official source must neither send nor harvest pre-existing official cookies:
 * 1. Before loading the target URL (and on any first visit to a redirected host or its apex/`www.`
 *    sibling), snapshots pre-existing `(name, value)` pairs per host and expires them from
 *    `CookieManager` across the host and all multi-label parent domains (e.g. `.example.com`).
 * 2. During cookie capture, filters out any `(name, value)` pair present in the pre-load baseline
 *    across the host, its apex/`www.` sibling, and ancestor domains so only cookies actively earned
 *    during this isolated session are persisted to `ext:*`.
 * 3. On dispose, expires cookies for all visited URLs and sibling origins so external cookies do
 *    not pollute later official WebView sessions.
 */
internal class AndroidIsolatedCookieSession {
    private val baselineByHost = HashMap<String, MutableMap<String, String>>()
    private val preparedHosts = HashSet<String>()
    private val visitedUrls = LinkedHashSet<String>()

    fun prepareForLoad(url: String) {
        val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        for (candidate in siblingOriginUrls(url)) {
            prepareCandidateOrigin(cookieManager, candidate)
        }
    }

    private fun prepareCandidateOrigin(
        cookieManager: CookieManager,
        candidate: String,
    ) {
        val host = extractHost(candidate) ?: return
        visitedUrls += candidate
        if (!preparedHosts.add(host)) return
        val existingHeader = cookieManager.getCookie(candidate)
        val existingPairs = parseCookieHeader(existingHeader)
        if (existingPairs.isNotEmpty()) {
            val hostBaseline = baselineByHost.getOrPut(host) { LinkedHashMap() }
            existingPairs.forEach { (name, value) -> hostBaseline.putIfAbsent(name, value) }
        }
        expireCookiesForUrl(cookieManager, candidate, existingHeader)
    }

    fun baselineFor(url: String): Map<String, String> {
        val host = extractHost(url) ?: return emptyMap()
        val merged = LinkedHashMap<String, String>()
        val lookupHosts = LinkedHashSet<String>()
        lookupHosts += host
        toggleWwwHost(host)?.let { lookupHosts += it }
        lookupHosts += ancestorCookieDomains(host)
        for (candidate in lookupHosts) {
            baselineByHost[candidate]?.let { merged.putAll(it) }
        }
        return merged
    }

    fun clearOnDispose() {
        val cookieManager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        for (visited in visitedUrls) {
            expireCookiesForUrl(cookieManager, visited, cookieManager.getCookie(visited))
        }
        visitedUrls.clear()
        preparedHosts.clear()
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
        val targetUrl = request.url.toString()
        val callbacks = current()
        // GAP-WV-01: a supplied predicate blocks off-host navigation; null preserves platform default.
        val blocked =
            !attempt.accepts(view) ||
                callbacks.allowNavigation?.invoke(targetUrl, request.isForMainFrame) == false ||
                !attempt.accepts(view)
        if (!blocked && request.isForMainFrame) {
            callbacks.onIsolatedNavigation?.invoke(targetUrl)
        }
        return blocked
    }

    override fun onPageStarted(
        view: WebView?,
        url: String?,
        favicon: Bitmap?,
    ) {
        if (view != null) {
            if (!url.isNullOrBlank() && attempt.accepts(view)) {
                current().onIsolatedNavigation?.invoke(url)
            }
            attempt.loading(true, view)
        }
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
    val domains = host?.let(::ancestorCookieDomains).orEmpty()
    for (name in parsed.keys) {
        cookieManager.setCookie(url, "$name=; Max-Age=0; Path=/")
        if (origin != null && origin != url) {
            cookieManager.setCookie(origin, "$name=; Max-Age=0; Path=/")
        }
        for (domain in domains) {
            cookieManager.setCookie(url, "$name=; Max-Age=0; Domain=$domain; Path=/")
            cookieManager.setCookie(url, "$name=; Max-Age=0; Domain=.$domain; Path=/")
        }
    }
    cookieManager.flush()
}

internal fun ancestorCookieDomains(host: String): List<String> {
    val normalized = host.lowercase().trimEnd('.')
    val labels = normalized.split('.').filter { it.isNotEmpty() }
    if (labels.size < 2) return listOf(normalized).filter { it.isNotEmpty() }
    return (0..labels.size - 2).map { start -> labels.subList(start, labels.size).joinToString(".") }
}

internal fun toggleWwwHost(host: String): String? {
    val normalized = host.lowercase().trimEnd('.')
    if (normalized.isEmpty()) return null
    return if (normalized.startsWith("www.")) {
        normalized.removePrefix("www.").takeIf { it.contains('.') }
    } else if (normalized.contains('.')) {
        "www.$normalized"
    } else {
        null
    }
}

internal fun siblingOriginUrls(url: String): List<String> {
    val result = LinkedHashSet<String>()
    result += url
    val parsed = runCatching { Uri.parse(url) }.getOrNull()
    val scheme =
        parsed?.scheme?.takeIf {
            it.equals("http", ignoreCase = true) || it.equals("https", ignoreCase = true)
        }
    val host = parsed?.host?.lowercase()?.takeIf { it.isNotBlank() }
    if (parsed != null && scheme != null && host != null) {
        val portSuffix = if (parsed.port > 0) ":${parsed.port}" else ""
        result += "$scheme://$host$portSuffix/"
        toggleWwwHost(host)?.let { sibling ->
            result += "$scheme://$sibling$portSuffix/"
        }
    }
    return result.toList()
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

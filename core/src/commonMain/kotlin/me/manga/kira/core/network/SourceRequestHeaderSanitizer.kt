package me.manga.kira.core.network

/**
 * Answers whether [host] belongs to the active config-declared hosts for [api].
 *
 * Defined in `:core` so transport layers (`:data:download`, `:platform`, `:composeApp`) can enforce
 * per-source host trust without depending on `:composeApp` or `:sources:contracts`.
 */
fun interface SourceHostTrust {
    fun ownsHost(
        api: String,
        host: String,
    ): Boolean
}

/**
 * Strips credential-bearing HTTP headers whenever a request targets an untrusted host.
 *
 * Used across Coil image loading, Ktor page downloads, iOS background URLSession transfers, and
 * native iOS Reader projections so cookies or auth tokens captured for one source can never leak
 * to a foreign host or cross-origin redirect.
 */
object SourceRequestHeaderSanitizer {
    private val SENSITIVE_HEADER_NAMES =
        setOf(
            "cookie",
            "authorization",
            "proxy-authorization",
        )

    fun isSensitiveHeader(name: String): Boolean = name.trim().lowercase() in SENSITIVE_HEADER_NAMES

    fun hasSensitiveHeader(headers: Map<String, String>): Boolean = headers.keys.any(::isSensitiveHeader)

    fun stripSensitiveHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { !isSensitiveHeader(it) }

    /**
     * Checks whether [host] matches any host in [declaredHosts] exactly or as a dot-bounded
     * subdomain, ignoring ASCII case.
     */
    fun isHostOwned(
        host: String,
        declaredHosts: Iterable<String>,
    ): Boolean {
        val target = host.trim().lowercase()
        if (target.isEmpty()) return false
        return declaredHosts.any { raw ->
            val declared = raw.trim().lowercase()
            declared.isNotEmpty() && (target == declared || target.endsWith(".$declared"))
        }
    }

    /**
     * Extracts the lowercase authority host from an absolute HTTP(S) URL, or null when the input
     * has no valid network authority (e.g. local file paths, relative URLs, malformed strings).
     */
    fun extractHost(url: String): String? {
        val trimmed = url.trim()
        val schemeEnd = trimmed.indexOf("://")
        val scheme = if (schemeEnd > 0) trimmed.substring(0, schemeEnd).lowercase() else null
        if (scheme != "http" && scheme != "https") return null
        val authorityStart = schemeEnd + SCHEME_SEPARATOR_LENGTH
        val authorityEnd = findAuthorityEnd(trimmed, authorityStart)
        val authority = trimmed.substring(authorityStart, authorityEnd)
        val hostPort = authority.substringAfterLast('@')
        return extractHostFromAuthority(hostPort)?.lowercase()?.takeIf { candidate ->
            candidate.isNotEmpty() && candidate.none { ch -> ch.isWhitespace() || ch == '@' }
        }
    }

    /**
     * Returns [headers] unchanged if no sensitive headers are present or [isTrustedHost] approves
     * the target [url]'s host; otherwise returns a copy without sensitive headers.
     */
    fun sanitize(
        url: String,
        headers: Map<String, String>,
        isTrustedHost: (String) -> Boolean,
    ): Map<String, String> =
        if (!hasSensitiveHeader(headers)) {
            headers
        } else {
            val host = extractHost(url)
            if (host != null && isTrustedHost(host)) headers else stripSensitiveHeaders(headers)
        }

    /**
     * Enforces [hostTrust] for [api] against [url], failing closed whenever [api] is null/blank or
     * [hostTrust] does not own the target host.
     */
    fun sanitizeForApi(
        api: String?,
        url: String,
        headers: Map<String, String>,
        hostTrust: SourceHostTrust,
    ): Map<String, String> =
        when {
            !hasSensitiveHeader(headers) -> headers
            api.isNullOrBlank() -> stripSensitiveHeaders(headers)
            else -> sanitize(url, headers) { host -> hostTrust.ownsHost(api, host) }
        }

    private fun findAuthorityEnd(
        url: String,
        start: Int,
    ): Int {
        var index = start
        while (index < url.length) {
            val ch = url[index]
            if (ch == '/' || ch == '?' || ch == '#') return index
            index++
        }
        return url.length
    }

    private fun extractHostFromAuthority(hostPort: String): String? =
        when {
            hostPort.isEmpty() -> null
            hostPort.startsWith('[') -> {
                val close = hostPort.indexOf(']')
                if (close > 1) hostPort.substring(0, close + 1) else null
            }
            else -> hostPort.substringBefore(':').takeIf { it.isNotEmpty() }
        }

    private const val SCHEME_SEPARATOR_LENGTH = 3
}

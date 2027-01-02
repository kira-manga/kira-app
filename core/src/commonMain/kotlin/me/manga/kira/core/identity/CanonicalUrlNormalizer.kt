package me.manga.kira.core.identity

/**
 * Pure, total, deterministic URL canonicalizer shared by Room migrations, repositories, backup
 * import/export, and Coil cache keys. Never throws on arbitrary or malformed input.
 */
@Suppress("TooManyFunctions")
object CanonicalUrlNormalizer {
    private const val ABS_PREFIX = "abs:"
    private const val SCHEME_SEP = "://"
    private const val DEFAULT_HTTP_PORT = 80
    private const val DEFAULT_HTTPS_PORT = 443
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65_535
    private const val MAX_PORT_DIGITS = 5
    private const val ASCII_PRINTABLE_MIN = 0x20
    private const val ASCII_DEL = 0x7F
    private const val HEX_PERCENT_LEN = 3

    /**
     * Canonicalizes [rawUrl] into a host-independent logical key whenever its authority belongs
     * to [baseUrl], [identityHosts], [previousHosts], or [userMirrorBaseUrl]. External third-party
     * URLs and unparseable strings are preserved verbatim under `"abs:<url>"`.
     */
    @Suppress("LongParameterList")
    fun canonicalizeUrl(
        rawUrl: String,
        baseUrl: String = "",
        basePath: String = "",
        identityHosts: Collection<String> = emptyList(),
        previousHosts: Collection<String> = emptyList(),
        userMirrorBaseUrl: String? = null,
    ): String {
        val trimmed = rawUrl.trim()
        return when {
            trimmed.isEmpty() -> ""
            trimmed.startsWith(ABS_PREFIX) -> trimmed
            trimmed.startsWith("//") -> {
                val scheme = parseHttpUrl(baseUrl.trim())?.scheme ?: "https"
                canonicalizeAbsolute(
                    "$scheme:$trimmed",
                    baseUrl,
                    basePath,
                    identityHosts,
                    previousHosts,
                    userMirrorBaseUrl,
                )
            }
            trimmed.startsWith("/") -> normalizeRelativePath(trimmed, resolveBasePath(basePath, baseUrl))
            else -> canonicalizeAbsolute(trimmed, baseUrl, basePath, identityHosts, previousHosts, userMirrorBaseUrl)
        }
    }

    /**
     * Extracts a deterministic host-agnostic cache-key path from [url] for Coil cover/page keys.
     * For HTTP(S) URLs this strips scheme and authority while keeping normalized path + sorted query.
     */
    fun canonicalMediaPath(url: String): String {
        val trimmed = url.trim()
        val parsed = parseHttpUrl(trimmed)
        return if (parsed != null) {
            normalizePathAndQuery(parsed.path, parsed.query, basePath = "")
        } else {
            trimmed
        }
    }

    /**
     * Materializes a live request URL from a [canonicalKey] and [effectiveBaseUrl].
     * External `"abs:..."` keys return the verbatim URL; relative keys join onto [effectiveBaseUrl].
     */
    fun materializeUrl(
        canonicalKey: String,
        effectiveBaseUrl: String,
    ): String =
        when {
            canonicalKey.startsWith(ABS_PREFIX) -> canonicalKey.removePrefix(ABS_PREFIX)
            canonicalKey.startsWith("/") && effectiveBaseUrl.isNotBlank() ->
                effectiveBaseUrl.trimEnd('/') + canonicalKey
            else -> canonicalKey
        }

    /**
     * Resolves the live request URL for a stored row without requiring DB rewrites on domain moves.
     * If [storedUrl] already targets an active host ([effectiveBaseUrl] or [identityHosts]), it is
     * kept intact to preserve wire path shape (such as trailing slashes or dedicated API hosts).
     * Otherwise, when [storedUrl] targets a retired host or is blank, the URL is materialized from
     * [effectiveBaseUrl] preserving wire path shape where possible.
     */
    @Suppress("LongParameterList", "ReturnCount")
    fun resolveLiveUrl(
        storedUrl: String,
        canonicalKey: String,
        effectiveBaseUrl: String,
        basePath: String = "",
        identityHosts: Collection<String> = emptyList(),
        previousHosts: Collection<String> = emptyList(),
    ): String {
        if (canonicalKey.startsWith(ABS_PREFIX)) return canonicalKey.removePrefix(ABS_PREFIX)
        if (effectiveBaseUrl.isBlank()) return storedUrl.ifBlank { canonicalKey }
        val activeHosts = collectActiveHosts(effectiveBaseUrl, identityHosts)
        val parsed = parseHttpUrl(storedUrl.trim())
        if (parsed != null && matchesHostSet(parsed.host, activeHosts)) {
            return storedUrl.trim()
        }
        val retiredHosts = previousHosts.mapNotNull(::normalizeBareHost).toSet()
        if (parsed != null && matchesHostSet(parsed.host, retiredHosts)) {
            val resolvedBasePath = resolveBasePath(basePath, effectiveBaseUrl)
            val stripped = stripBasePathPrefix(collapseSlashes(parsed.path.ifEmpty { "/" }), resolvedBasePath)
            val querySuffix = if (parsed.query.isNotEmpty()) "?${parsed.query}" else ""
            return effectiveBaseUrl.trimEnd('/') + stripped + querySuffix
        }
        return materializeUrl(canonicalKey, effectiveBaseUrl)
    }

    /** Parses a normalized `scheme://host[:port]` origin from an HTTP(S) URL, or null. */
    fun extractOrigin(url: String): HttpOrigin? {
        val parsed = parseHttpUrl(url.trim()) ?: return null
        val defaultPort = if (parsed.scheme == "https") DEFAULT_HTTPS_PORT else DEFAULT_HTTP_PORT
        val effectivePort = parsed.port ?: defaultPort
        return HttpOrigin(scheme = parsed.scheme, host = parsed.host, port = effectivePort)
    }

    /** Extracts a bare lowercase host without scheme, port, or path, or null if invalid. */
    @Suppress("ReturnCount")
    fun normalizeBareHost(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (SCHEME_SEP in trimmed) {
            return parseHttpUrl(trimmed)?.host
        }
        val authority =
            trimmed
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
        if (authority.isEmpty() || '@' in authority) return null
        return parseHostAndPort(authority)?.first
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun canonicalizeAbsolute(
        trimmed: String,
        baseUrl: String,
        basePath: String,
        identityHosts: Collection<String>,
        previousHosts: Collection<String>,
        userMirrorBaseUrl: String?,
    ): String {
        val parsed = parseHttpUrl(trimmed) ?: return ABS_PREFIX + trimmed
        val knownHosts = collectKnownHosts(baseUrl, identityHosts, previousHosts, userMirrorBaseUrl)
        if (!matchesHostSet(parsed.host, knownHosts)) {
            return ABS_PREFIX + trimmed
        }
        val mirrorHost = userMirrorBaseUrl?.let { parseHttpUrl(it.trim())?.host }
        val mirrorBasePath = userMirrorBaseUrl?.let { extractPathFromBaseUrl(it) }.orEmpty()
        val effectiveBasePath =
            when {
                basePath.isNotBlank() -> normalizeBasePath(basePath)
                mirrorBasePath.isNotEmpty() &&
                    mirrorHost != null &&
                    matchesHostSet(parsed.host, setOf(mirrorHost)) -> mirrorBasePath
                else -> extractPathFromBaseUrl(baseUrl)
            }
        return normalizePathAndQuery(parsed.path, parsed.query, effectiveBasePath)
    }

    private fun normalizeRelativePath(
        rawPathWithQuery: String,
        basePath: String,
    ): String {
        val withoutFragment = rawPathWithQuery.substringBefore('#')
        val queryIdx = withoutFragment.indexOf('?')
        val pathPart = if (queryIdx >= 0) withoutFragment.substring(0, queryIdx) else withoutFragment
        val queryPart = if (queryIdx >= 0) withoutFragment.substring(queryIdx + 1) else ""
        return normalizePathAndQuery(pathPart, queryPart, basePath)
    }

    private fun normalizePathAndQuery(
        rawPath: String,
        rawQuery: String,
        basePath: String,
    ): String {
        val collapsed = collapseSlashes(rawPath.ifEmpty { "/" })
        val stripped = stripBasePathPrefix(collapsed, basePath)
        val encodedPath = uppercasePercentEncoding(stripped)
        val normalizedPath =
            if (encodedPath.length > 1) encodedPath.trimEnd('/').ifEmpty { "/" } else encodedPath.ifEmpty { "/" }
        val normalizedQuery = normalizeQuery(rawQuery)
        return if (normalizedQuery.isEmpty()) normalizedPath else "$normalizedPath?$normalizedQuery"
    }

    private fun normalizeQuery(rawQuery: String): String {
        if (rawQuery.isEmpty()) return ""
        val pairs =
            rawQuery
                .split('&')
                .filter { it.isNotEmpty() }
                .map { segment ->
                    val eqIdx = segment.indexOf('=')
                    if (eqIdx >= 0) {
                        val k = uppercasePercentEncoding(segment.substring(0, eqIdx))
                        val v = uppercasePercentEncoding(segment.substring(eqIdx + 1))
                        QueryPair(key = k, value = v, hasEquals = true)
                    } else {
                        QueryPair(key = uppercasePercentEncoding(segment), value = "", hasEquals = false)
                    }
                }.sortedWith(compareBy<QueryPair> { it.key }.thenBy { it.value })
        return pairs.joinToString("&") { pair ->
            if (pair.hasEquals) "${pair.key}=${pair.value}" else pair.key
        }
    }

    private fun uppercasePercentEncoding(input: String): String {
        if ('%' !in input) return input
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            val isPercentHex =
                ch == '%' &&
                    i + HEX_PERCENT_LEN <= input.length &&
                    isHexPair(input[i + 1], input[i + 2])
            if (isPercentHex) {
                sb.append('%')
                sb.append(input[i + 1].uppercaseChar())
                sb.append(input[i + 2].uppercaseChar())
                i += HEX_PERCENT_LEN
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun isHex(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private fun collapseSlashes(path: String): String {
        val prefixed = if (path.startsWith('/')) path else "/$path"
        val sb = StringBuilder(prefixed.length)
        var prevSlash = false
        for (ch in prefixed) {
            if (ch == '/') {
                if (!prevSlash) sb.append(ch)
                prevSlash = true
            } else {
                sb.append(ch)
                prevSlash = false
            }
        }
        return sb.toString()
    }

    private fun isHexPair(
        first: Char,
        second: Char,
    ): Boolean = isHex(first) && isHex(second)

    @Suppress("ReturnCount")
    private fun stripBasePathPrefix(
        path: String,
        basePath: String,
    ): String {
        if (basePath.isEmpty()) return path
        val normalizedBase = normalizeBasePath(basePath)
        if (normalizedBase.isEmpty()) return path
        return when {
            path == normalizedBase -> "/"
            path.startsWith("$normalizedBase/") -> path.substring(normalizedBase.length)
            else -> path
        }
    }

    private fun resolveBasePath(
        explicitBasePath: String,
        baseUrl: String,
    ): String =
        if (explicitBasePath.isNotBlank()) {
            normalizeBasePath(explicitBasePath)
        } else {
            extractPathFromBaseUrl(baseUrl)
        }

    private fun extractPathFromBaseUrl(baseUrl: String): String {
        val parsed = parseHttpUrl(baseUrl.trim()) ?: return ""
        return normalizeBasePath(parsed.path)
    }

    private fun normalizeBasePath(path: String): String {
        val trimmed = path.trim().trimEnd('/')
        return if (trimmed.isEmpty() || trimmed == "/") "" else collapseSlashes(trimmed)
    }

    private fun collectKnownHosts(
        baseUrl: String,
        identityHosts: Collection<String>,
        previousHosts: Collection<String>,
        userMirrorBaseUrl: String?,
    ): Set<String> =
        buildSet {
            parseHttpUrl(baseUrl.trim())?.host?.let(::add)
            userMirrorBaseUrl?.let { parseHttpUrl(it.trim())?.host }?.let(::add)
            identityHosts.mapNotNull(::normalizeBareHost).forEach(::add)
            previousHosts.mapNotNull(::normalizeBareHost).forEach(::add)
        }

    private fun collectActiveHosts(
        effectiveBaseUrl: String,
        identityHosts: Collection<String>,
    ): Set<String> =
        buildSet {
            parseHttpUrl(effectiveBaseUrl.trim())?.host?.let(::add)
            identityHosts.mapNotNull(::normalizeBareHost).forEach(::add)
        }

    private fun matchesHostSet(
        host: String,
        knownHosts: Set<String>,
    ): Boolean {
        if (host in knownHosts) return true
        val apex = host.removePrefix("www.")
        return apex in knownHosts || "www.$apex" in knownHosts
    }

    @Suppress("ReturnCount")
    private fun parseHttpUrl(raw: String): ParsedHttpUrl? {
        val schemeIdx = raw.indexOf(SCHEME_SEP)
        if (schemeIdx <= 0) return null
        val scheme = raw.substring(0, schemeIdx).lowercase()
        if (scheme != "http" && scheme != "https") return null
        val rest = raw.substring(schemeIdx + SCHEME_SEP.length).substringBefore('#')
        val authorityEnd = findAuthorityEnd(rest)
        val authority = rest.substring(0, authorityEnd)
        if (authority.any(::isDisallowedAuthorityChar)) return null
        val hostPort = authority.substringAfterLast('@')
        val (host, port) = parseHostAndPort(hostPort) ?: return null
        val afterAuthority = rest.substring(authorityEnd)
        val queryIdx = afterAuthority.indexOf('?')
        val path = if (queryIdx >= 0) afterAuthority.substring(0, queryIdx) else afterAuthority
        val query = if (queryIdx >= 0) afterAuthority.substring(queryIdx + 1) else ""
        return ParsedHttpUrl(scheme = scheme, host = host, port = port, path = path, query = query)
    }

    private fun findAuthorityEnd(rest: String): Int {
        for (i in rest.indices) {
            val ch = rest[i]
            if (ch == '/' || ch == '?') return i
        }
        return rest.length
    }

    private fun parseHostAndPort(hostPort: String): Pair<String, Int?>? {
        if (hostPort.isEmpty() || hostPort.any { isDisallowedAuthorityChar(it) || it == '@' }) return null
        return if (hostPort.startsWith('[')) {
            parseBracketedHostAndPort(hostPort)
        } else {
            parseUnbracketedHostAndPort(hostPort)
        }
    }

    @Suppress("ReturnCount")
    private fun parseBracketedHostAndPort(hostPort: String): Pair<String, Int?>? {
        val closeIdx = hostPort.indexOf(']')
        if (closeIdx <= 1) return null
        val host = hostPort.substring(0, closeIdx + 1).lowercase()
        val after = hostPort.substring(closeIdx + 1)
        return when {
            after.isEmpty() -> host to null
            after.startsWith(':') -> {
                val port = parseStrictPort(after.substring(1)) ?: return null
                host to port
            }
            else -> null
        }
    }

    @Suppress("ReturnCount")
    private fun parseUnbracketedHostAndPort(hostPort: String): Pair<String, Int?>? {
        val colonIdx = hostPort.indexOf(':')
        val rawHost = if (colonIdx >= 0) hostPort.substring(0, colonIdx) else hostPort
        if ('[' in rawHost || ']' in rawHost) return null
        val host = rawHost.lowercase().removeSuffix(".")
        if (host.isEmpty()) return null
        val port =
            if (colonIdx >= 0) {
                parseStrictPort(hostPort.substring(colonIdx + 1)) ?: return null
            } else {
                null
            }
        return host to port
    }

    private fun parseStrictPort(raw: String): Int? =
        raw
            .takeIf { it.isNotEmpty() && it.length <= MAX_PORT_DIGITS && it.all { ch -> ch in '0'..'9' } }
            ?.toIntOrNull()
            ?.takeIf { it in MIN_PORT..MAX_PORT }

    private fun isDisallowedAuthorityChar(ch: Char): Boolean =
        ch.isWhitespace() || ch == '\\' || ch.code < ASCII_PRINTABLE_MIN || ch.code == ASCII_DEL

    private data class ParsedHttpUrl(
        val scheme: String,
        val host: String,
        val port: Int?,
        val path: String,
        val query: String,
    )

    private data class QueryPair(
        val key: String,
        val value: String,
        val hasEquals: Boolean,
    )
}

/** Normalized HTTP(S) origin (`scheme://host[:port]`) for exact-origin checks and Referer stripping. */
data class HttpOrigin(
    val scheme: String,
    val host: String,
    val port: Int,
) {
    fun toOriginHeaderValue(): String {
        val defaultPort = if (scheme == "https") HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT
        val portSuffix = if (port == defaultPort) "" else ":$port"
        return "$scheme://$host$portSuffix/"
    }

    private companion object {
        const val HTTP_DEFAULT_PORT = 80
        const val HTTPS_DEFAULT_PORT = 443
    }
}

package me.manga.kira.core.network

import me.manga.kira.core.identity.CanonicalUrlNormalizer

/**
 * Answers whether [host] belongs to the active config-declared hosts for [api], and enforces the
 * Two-Tier Header Split:
 * - **Tier A (Sensitive credentials)**: exact-origin only (`baseUrl`, HTTPS `imageBase`, exact
 *   `trustedHosts`), NEVER `previousHosts`, `previousImageHosts`, `trustedDomainSuffixes`, or
 *   subdomains.
 * - **Tier B (Public transport)**: Tier A origins + dot-bounded HTTPS `trustedDomainSuffixes` +
 *   `www.`/apex variants.
 *
 * Defined in `:core` as a `fun interface` so transport layers (`:data:download`, `:platform`,
 * `:composeApp`) and existing single-method test lambdas continue to compile seamlessly.
 */
fun interface SourceHostTrust {
    fun ownsHost(
        api: String,
        host: String,
    ): Boolean

    /** Tier A (Sensitive credentials): exact-origin only when overridden by [ConfigHostTrust]. */
    fun allowsSensitiveHeaders(
        api: String,
        url: String,
    ): Boolean {
        val host = SourceRequestHeaderSanitizer.extractHost(url) ?: return false
        return ownsHost(api, host)
    }

    /** Tier B (Public transport): Tier A origins + dot-bounded HTTPS suffixes + www./apex. */
    fun allowsPublicTransportHeaders(
        api: String,
        url: String,
    ): Boolean = allowsSensitiveHeaders(api, url)
}

/**
 * Enforces the Two-Tier Header Split whenever a request targets a source or CDN host.
 *
 * - **Tier A (Sensitive):** `Cookie`, `Authorization`, `Proxy-Authorization`, `X-Api-Key`,
 *   `Api-Key`, `X-Auth-Token`, and any header name containing `token`, `secret`, `password`,
 *   `apikey`, `api-key`, `auth`, `session`, `cookie`, or `credential` (case-insensitive).
 *   Forwarded ONLY to Tier A exact origins.
 * - **Tier B (Public Transport):** `User-Agent`, origin-only `Referer` (`scheme://host[:port]/`),
 *   `Accept`, `Accept-Language`. Forwarded to Tier A origins and Tier B hosts (dot-bounded HTTPS
 *   `trustedDomainSuffixes` + `www.`/apex).
 * - **Untrusted:** strict allowlist `<= Tier B` (`User-Agent`, `Accept`, `Accept-Language` only;
 *   no `Referer` or custom headers).
 */
object SourceRequestHeaderSanitizer {
    private val SENSITIVE_HEADER_NAMES =
        setOf(
            "cookie",
            "cookie2",
            "set-cookie",
            "authorization",
            "proxy-authorization",
            "x-api-key",
            "api-key",
            "apikey",
            "x-auth-token",
            "x-session-id",
            "x-csrf-token",
            "x-xsrf-token",
        )

    private val SENSITIVE_SUBSTRINGS =
        listOf(
            "token",
            "secret",
            "password",
            "apikey",
            "api-key",
            "auth",
            "session",
            "cookie",
            "credential",
        )

    private val PUBLIC_TRANSPORT_HEADER_NAMES =
        setOf(
            "user-agent",
            "referer",
            "accept",
            "accept-language",
        )

    private val UNTRUSTED_HEADER_NAMES =
        setOf(
            "user-agent",
            "accept",
            "accept-language",
        )

    fun isSensitiveHeader(name: String): Boolean {
        val normalized = name.trim().lowercase()
        return normalized in SENSITIVE_HEADER_NAMES ||
            SENSITIVE_SUBSTRINGS.any { needle -> needle in normalized }
    }

    fun isPublicTransportHeader(name: String): Boolean = name.trim().lowercase() in PUBLIC_TRANSPORT_HEADER_NAMES

    fun isUntrustedAllowedHeader(name: String): Boolean = name.trim().lowercase() in UNTRUSTED_HEADER_NAMES

    fun hasSensitiveHeader(headers: Map<String, String>): Boolean = headers.keys.any(::isSensitiveHeader)

    fun stripSensitiveHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { !isSensitiveHeader(it) }

    /**
     * Strips path, query, and fragment from a `Referer` header value, returning origin-only
     * `scheme://host[:port]/` (or `null` when the input is not a valid HTTP(S) URL).
     */
    fun originOnlyReferer(referer: String): String? =
        CanonicalUrlNormalizer.extractOrigin(referer)?.toOriginHeaderValue()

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
    fun extractHost(url: String): String? = CanonicalUrlNormalizer.extractOrigin(url)?.host

    /**
     * Legacy host-predicate sanitizer. When [isTrustedHost] approves the target [url]'s host,
     * preserves headers (normalizing `Referer` to origin-only); otherwise enforces Tier B public
     * transport allowlist with origin-only `Referer` (stripping all sensitive and custom headers).
     */
    fun sanitize(
        url: String,
        headers: Map<String, String>,
        isTrustedHost: (String) -> Boolean,
    ): Map<String, String> {
        val host = extractHost(url)
        return if (host != null && isTrustedHost(host)) {
            sanitizeTierA(headers)
        } else {
            sanitizeTierBOnly(headers)
        }
    }

    /**
     * Enforces the Two-Tier Header Split via [hostTrust] for [api] against [url], failing closed
     * whenever [api] is null/blank or [hostTrust] does not approve the target origin.
     *
     * - Tier A (`allowsSensitiveHeaders`): preserves all headers (normalizing `Referer` to origin).
     * - Tier B (`allowsPublicTransportHeaders`): strips all Tier A sensitive headers and keeps
     *   only Tier B public transport headers with origin-only `Referer`.
     * - Untrusted: enforces a strict allowlist `<= Tier B` (`User-Agent`, `Accept`,
     *   `Accept-Language` only; drops `Referer`, sensitive, and custom headers).
     */
    fun sanitizeForApi(
        api: String?,
        url: String,
        headers: Map<String, String>,
        hostTrust: SourceHostTrust,
    ): Map<String, String> =
        when {
            api.isNullOrBlank() -> sanitizeUntrusted(headers)
            hostTrust.allowsSensitiveHeaders(api, url) -> sanitizeTierA(headers)
            hostTrust.allowsPublicTransportHeaders(api, url) -> sanitizeTierBOnly(headers)
            else -> sanitizeUntrusted(headers)
        }
}

private fun sanitizeTierBOnly(headers: Map<String, String>): Map<String, String> =
    buildMap {
        for ((name, value) in headers) {
            if (
                SourceRequestHeaderSanitizer.isSensitiveHeader(name) ||
                !SourceRequestHeaderSanitizer.isPublicTransportHeader(name)
            ) {
                continue
            }
            putSanitizedHeader(name, value)
        }
    }

private fun sanitizeTierA(headers: Map<String, String>): Map<String, String> =
    buildMap {
        for ((name, value) in headers) {
            putSanitizedHeader(name, value)
        }
    }

private fun sanitizeUntrusted(headers: Map<String, String>): Map<String, String> =
    buildMap {
        for ((name, value) in headers) {
            if (
                SourceRequestHeaderSanitizer.isSensitiveHeader(name) ||
                !SourceRequestHeaderSanitizer.isUntrustedAllowedHeader(name)
            ) {
                continue
            }
            put(name, value)
        }
    }

private fun MutableMap<String, String>.putSanitizedHeader(
    name: String,
    value: String,
) {
    if (name.trim().equals("referer", ignoreCase = true)) {
        SourceRequestHeaderSanitizer.originOnlyReferer(value)?.let { put(name, it) }
    } else {
        put(name, value)
    }
}

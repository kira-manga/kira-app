package me.manga.kira.navigation.push

import io.ktor.http.Url
import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.sources.runtime.ConfigHostTrust

/**
 * #8 (intent-redirection guard): true if a push deep-link's URL(s) belong to its own source's
 * active HTTPS domain. `MainActivity` is an exported launcher, so a co-installed app can start it
 * with crafted extras; without this a forced Reader/Details navigation would fetch an
 * attacker-controlled URL through the claimed source's client, attaching that source's stored
 * Cookie / cf_clearance / User-Agent to the attacker host. Tab destinations carry no URL and are
 * always trusted.
 *
 * EVERY url field is validated — including [PushDestination.Reader.coverUrl] (2026-07 audit): the
 * cover is persisted into history/library rows and later loaded through the source-scoped image
 * request path, which attaches the source's stored headers to whatever host the URL names.
 *
 * Security invariants enforced on every URL:
 * - Strict `https://` scheme via [CanonicalUrlNormalizer.extractOrigin] with a valid port.
 * - Rejects credentials/userinfo (`@`), control chars, and malformed authorities.
 * - Requires active Tier A or Tier B host trust (`allowsSensitiveHeaders` /
 *   `allowsPublicTransportHeaders`) — NEVER trusts retired `previousHosts` / `previousImageHosts`.
 */
internal suspend fun PushDestination.isHostTrustedFor(
    configTrust: ConfigHostTrust,
): Boolean =
    when (this) {
        is PushDestination.MangaDetail -> isTrustedActiveHttpsUrl(configTrust, url, api)
        is PushDestination.Reader ->
            isTrustedActiveHttpsUrl(configTrust, mangaUrl, api) &&
                isTrustedActiveHttpsUrl(configTrust, chapterUrl, api) &&
                isTrustedActiveHttpsUrl(configTrust, coverUrl, api)
        PushDestination.Updates, PushDestination.Home -> true
    }

@Suppress("ReturnCount")
private fun isTrustedActiveHttpsUrl(
    configTrust: ConfigHostTrust,
    url: String,
    api: String,
): Boolean {
    if (api.isBlank()) return false
    val trimmed = url.trim()
    if (trimmed.isEmpty() || hasAuthorityUserInfo(trimmed)) return false
    val origin = CanonicalUrlNormalizer.extractOrigin(trimmed) ?: return false
    if (origin.scheme != HTTPS_SCHEME || origin.port !in MIN_PORT..MAX_PORT) return false
    val parsed = runCatching { Url(trimmed) }.getOrNull() ?: return false
    if (parsed.user != null || parsed.password != null) return false
    return configTrust.allowsSensitiveHeaders(api, trimmed) ||
        configTrust.allowsPublicTransportHeaders(api, trimmed)
}

private fun hasAuthorityUserInfo(url: String): Boolean {
    val schemeSep = url.indexOf("://")
    if (schemeSep <= 0) return true
    val rest = url.substring(schemeSep + SCHEME_SEP_LEN)
    val authorityEnd =
        rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
    return '@' in rest.substring(0, authorityEnd)
}

private const val HTTPS_SCHEME = "https"
private const val SCHEME_SEP_LEN = 3
private const val MIN_PORT = 1
private const val MAX_PORT = 65_535

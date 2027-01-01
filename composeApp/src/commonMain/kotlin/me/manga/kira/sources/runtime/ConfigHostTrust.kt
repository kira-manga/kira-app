package me.manga.kira.sources.runtime

import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.core.identity.HttpOrigin
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.concurrent.Volatile

/**
 * Memoized per-revision host trust index enforcing the Two-Tier Header Split:
 * - **Tier A (Sensitive credentials)**: exact-origin only (`baseUrl`, HTTPS `imageBase`, exact
 *   `trustedHosts`). NEVER `previousHosts`, `previousImageHosts`, `trustedDomainSuffixes`, or
 *   subdomains.
 * - **Tier B (Public transport)**: Tier A origins + `www.`/apex variants of Tier A hosts +
 *   dot-bounded HTTPS `trustedDomainSuffixes`.
 * - **`ownsHost` / `apiForHost`**: O(1) indexed over active generic configs, memoized by
 *   `activeDocument().revision` so cover grids never linearly scan or re-parse URLs.
 */
class ConfigHostTrust(
    private val updateManager: SourceUpdateManager,
) : SourceHostTrust {
    @Volatile
    private var cachedIndex: HostTrustIndex? = null

    override fun ownsHost(
        api: String,
        host: String,
    ): Boolean {
        val target = host.trim().lowercase()
        val entry = if (target.isEmpty()) null else index().byApi[api]
        return entry != null && SourceRequestHeaderSanitizer.isHostOwned(target, entry.allOwnedHosts)
    }

    override fun allowsSensitiveHeaders(
        api: String,
        url: String,
    ): Boolean {
        val origin = CanonicalUrlNormalizer.extractOrigin(url)
        val entry = origin?.let { index().byApi[api] }
        val exactHosts = entry?.tierAExactTrustedHosts.orEmpty()
        val isHttpsExact =
            origin?.scheme == HTTPS_SCHEME &&
                origin.port == DEFAULT_HTTPS_PORT &&
                origin.host in exactHosts
        return origin != null && entry != null && (origin in entry.tierAOrigins || isHttpsExact)
    }

    override fun allowsPublicTransportHeaders(
        api: String,
        url: String,
    ): Boolean {
        val origin = CanonicalUrlNormalizer.extractOrigin(url)
        val entry = if (origin == null) null else index().byApi[api]
        return if (origin == null || entry == null) {
            false
        } else {
            val isTierA =
                origin in entry.tierAOrigins ||
                    (
                        origin.scheme == HTTPS_SCHEME &&
                            origin.port == DEFAULT_HTTPS_PORT &&
                            origin.host in entry.tierAExactTrustedHosts
                    )
            val isWwwOrApex = origin.host in entry.tierBWwwAndApexHosts
            val isHttpsSuffix =
                origin.scheme == HTTPS_SCHEME &&
                    entry.tierBHttpsSuffixes.any { suffix -> origin.host == suffix || origin.host.endsWith(".$suffix") }
            isTierA || isWwwOrApex || isHttpsSuffix
        }
    }

    /** Returns all lowercase config-declared trusted hosts for [api], or empty when absent. */
    fun trustedHostsForApi(api: String): Set<String> =
        if (api.isBlank()) {
            emptySet()
        } else {
            index().byApi[api]?.allOwnedHosts.orEmpty()
        }

    /** Reverse lookup: the first active generic api claiming [host] (exact or dot-bounded subdomain). */
    fun apiForHost(host: String): String? {
        val target = host.trim().lowercase()
        if (target.isEmpty()) return null
        val current = index()
        return current.exactHostToApi[target]
            ?: current.orderedHostEntries
                .firstOrNull { (declared, _) -> target == declared || target.endsWith(".$declared") }
                ?.second
    }

    private fun index(): HostTrustIndex {
        val document = updateManager.activeDocument()
        val existing = cachedIndex
        if (existing != null && existing.revision == document.revision && existing.document === document) {
            return existing
        }
        return buildIndex(document).also { cachedIndex = it }
    }

    private fun buildIndex(document: SourceConfigDocument): HostTrustIndex {
        val byApi = LinkedHashMap<String, ApiTrustEntry>()
        val exactHostToApi = HashMap<String, String>()
        val orderedHostEntries = mutableListOf<Pair<String, String>>()
        for (cfg in document.sources) {
            if (cfg.engine != ENGINE_GENERIC || cfg.lifecycle != LIFECYCLE_ACTIVE) continue
            val entry = buildApiEntry(cfg)
            byApi[cfg.api] = entry
            for (declared in entry.allOwnedHosts) {
                if (declared !in exactHostToApi) {
                    exactHostToApi[declared] = cfg.api
                }
                orderedHostEntries += declared to cfg.api
            }
        }
        return HostTrustIndex(
            revision = document.revision,
            document = document,
            byApi = byApi,
            exactHostToApi = exactHostToApi,
            orderedHostEntries = orderedHostEntries,
        )
    }

    private fun buildApiEntry(cfg: SourceConfig): ApiTrustEntry {
        val baseOrigin = CanonicalUrlNormalizer.extractOrigin(cfg.baseUrl)
        val imageOrigin = CanonicalUrlNormalizer.extractOrigin(cfg.imageBase)
        val tierAOrigins =
            buildSet {
                baseOrigin?.let(::add)
                imageOrigin?.takeIf { it.scheme == HTTPS_SCHEME }?.let(::add)
            }
        val exactTrusted = cfg.trustedHosts.mapNotNull(CanonicalUrlNormalizer::normalizeBareHost).toSet()
        val tierBVariants =
            buildSet {
                tierAOrigins.forEach { addWwwAndApex(it.host) }
                exactTrusted.forEach { addWwwAndApex(it) }
            }
        val suffixes =
            cfg.trustedDomainSuffixes
                .mapNotNull { raw -> CanonicalUrlNormalizer.normalizeBareHost(raw.trim().removePrefix(".")) }
                .toSet()
        val allOwned =
            buildSet {
                baseOrigin?.host?.let(::add)
                imageOrigin?.host?.let(::add)
                cfg.previousHosts.mapNotNull(CanonicalUrlNormalizer::normalizeBareHost).forEach(::add)
                cfg.previousImageHosts.mapNotNull(CanonicalUrlNormalizer::normalizeBareHost).forEach(::add)
                addAll(exactTrusted)
                addAll(suffixes)
            }
        return ApiTrustEntry(
            allOwnedHosts = allOwned,
            tierAOrigins = tierAOrigins,
            tierAExactTrustedHosts = exactTrusted,
            tierBWwwAndApexHosts = tierBVariants,
            tierBHttpsSuffixes = suffixes,
        )
    }

    private fun MutableSet<String>.addWwwAndApex(host: String) {
        val apex = host.removePrefix("www.")
        add(apex)
        add("www.$apex")
    }

    private class HostTrustIndex(
        val revision: Long,
        val document: SourceConfigDocument,
        val byApi: Map<String, ApiTrustEntry>,
        val exactHostToApi: Map<String, String>,
        val orderedHostEntries: List<Pair<String, String>>,
    )

    private data class ApiTrustEntry(
        val allOwnedHosts: Set<String>,
        val tierAOrigins: Set<HttpOrigin>,
        val tierAExactTrustedHosts: Set<String>,
        val tierBWwwAndApexHosts: Set<String>,
        val tierBHttpsSuffixes: Set<String>,
    )

    private companion object {
        const val ENGINE_GENERIC = "generic"
        const val LIFECYCLE_ACTIVE = "active"
        const val HTTPS_SCHEME = "https"
        const val DEFAULT_HTTPS_PORT = 443
    }
}

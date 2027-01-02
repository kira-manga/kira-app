package me.manga.kira.sources.runtime

import kotlinx.coroutines.flow.StateFlow
import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.core.identity.HttpOrigin
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.core.network.SourceRequestHeaderSanitizer
import me.manga.kira.sources.contracts.ActiveSourceCatalogProvider
import me.manga.kira.sources.contracts.ExternalSourceProvenance
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.concurrent.Volatile

/**
 * Memoized per-revision host trust index enforcing the Two-Tier Header Split and official-vs-external
 * host isolation:
 * - **Tier A (Sensitive credentials)**: exact-origin only (`baseUrl`, HTTPS `imageBase`, exact
 *   `trustedHosts`). NEVER `previousHosts`, `previousImageHosts`, `trustedDomainSuffixes`, or
 *   subdomains. External `ext:*` sources may send ONLY their own isolated per-`api` header bucket
 *   to their own declared exact HTTPS Tier-A origins (even when coexisting with an official source
 *   on the same host), and NEVER receive Tier A on HTTP, subdomains, suffixes, or official
 *   `previousHosts`.
 * - **Tier B (Public transport)**: Tier A origins + HTTPS:443 `www.`/apex variants of Tier A hosts
 *   + HTTPS:443 dot-bounded `trustedDomainSuffixes`.
 * - **`ownsHost` / `apiForHost`**: O(1) indexed over active generic configs (official first),
 *   memoized by active [SourceConfigDocument] identity so cover grids never linearly scan.
 */
class ConfigHostTrust(
    private val catalogProvider: ActiveSourceCatalogProvider,
) : SourceHostTrust {
    constructor(updateManager: SourceUpdateManager) : this(
        object : ActiveSourceCatalogProvider {
            override val activeDocument: StateFlow<SourceConfigDocument> = updateManager.acceptedDocument

            override fun currentDocument(): SourceConfigDocument = updateManager.activeDocument()

            override fun originFor(api: String): ExternalSourceProvenance? = null
        },
    )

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
        val origin = CanonicalUrlNormalizer.extractOrigin(url) ?: return false
        val entry = index().byApi[api]
        val isExternalNonHttps =
            OpenSourceNamespace.isExternalApi(api) && origin.scheme != HTTPS_SCHEME
        return if (entry == null || isExternalNonHttps) {
            false
        } else {
            val isHttpsExact =
                origin.scheme == HTTPS_SCHEME &&
                    origin.port == DEFAULT_HTTPS_PORT &&
                    origin.host in entry.tierAExactTrustedHosts
            origin in entry.tierAOrigins || isHttpsExact
        }
    }

    override fun allowsPublicTransportHeaders(
        api: String,
        url: String,
    ): Boolean {
        val origin = CanonicalUrlNormalizer.extractOrigin(url) ?: return false
        val entry = index().byApi[api]
        return if (entry == null) {
            false
        } else {
            val isHttpsDefaultPort = origin.scheme == HTTPS_SCHEME && origin.port == DEFAULT_HTTPS_PORT
            val isTierA =
                origin in entry.tierAOrigins ||
                    (isHttpsDefaultPort && origin.host in entry.tierAExactTrustedHosts)
            val isWwwOrApex = isHttpsDefaultPort && origin.host in entry.tierBWwwAndApexHosts
            val isHttpsSuffix =
                isHttpsDefaultPort &&
                    entry.tierBHttpsSuffixes.any { suffix ->
                        origin.host == suffix || origin.host.endsWith(".$suffix")
                    }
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

    /**
     * Returns ONLY Tier A exact HTTPS:443 hosts for [api] (never `previousHosts`,
     * `previousImageHosts`, or `trustedDomainSuffixes`). External `ext:*` sources receive only
     * their own declared exact HTTPS:443 Tier-A hosts (backed by their isolated per-`api` header
     * bucket) and never inherit official `previousHosts` or suffixes.
     */
    fun tierATrustedHostsForApi(api: String): Set<String> {
        val current = if (api.isBlank()) null else index()
        val entry = current?.byApi?.get(api) ?: return emptySet()
        return buildSet {
            entry.tierAOrigins.forEach { origin ->
                if (origin.scheme == HTTPS_SCHEME && origin.port == DEFAULT_HTTPS_PORT) {
                    add(origin.host)
                }
            }
            addAll(entry.tierAExactTrustedHosts)
        }
    }

    /** Reverse lookup: the first active generic api claiming [host] (active official sources always win). */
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
        val document = catalogProvider.currentDocument()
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
        val activeOfficialHosts = HashSet<String>()

        val activeGeneric =
            document.sources.filter { it.engine == ENGINE_GENERIC && it.lifecycle == LIFECYCLE_ACTIVE }
        val (externalSources, officialSources) =
            activeGeneric.partition { OpenSourceNamespace.isExternalApi(it.api) }

        for (cfg in officialSources) {
            val entry = buildApiEntry(cfg)
            byApi[cfg.api] = entry
            activeOfficialHosts.addAll(entry.allOwnedHosts)
            activeOfficialHosts.addAll(entry.tierBWwwAndApexHosts)
            for (declared in entry.allOwnedHosts) {
                if (declared !in exactHostToApi) {
                    exactHostToApi[declared] = cfg.api
                }
                orderedHostEntries += declared to cfg.api
            }
        }

        for (cfg in externalSources) {
            val entry = buildApiEntry(cfg)
            byApi[cfg.api] = entry
            for (declared in entry.allOwnedHosts) {
                if (declared in activeOfficialHosts ||
                    SourceRequestHeaderSanitizer.isHostOwned(declared, activeOfficialHosts)
                ) {
                    continue
                }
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
            activeOfficialHosts = activeOfficialHosts,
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
        val retiredHosts =
            buildSet {
                cfg.previousHosts.mapNotNull(CanonicalUrlNormalizer::normalizeBareHost).forEach(::add)
                cfg.previousImageHosts.mapNotNull(CanonicalUrlNormalizer::normalizeBareHost).forEach(::add)
            }
        // Retired hosts (previousHosts / previousImageHosts) are NEVER elevated into Tier A even
        // if an older bundled or remote stanza also lists them under trustedHosts.
        val exactTrusted =
            cfg.trustedHosts
                .mapNotNull(CanonicalUrlNormalizer::normalizeBareHost)
                .filterNot { it in retiredHosts }
                .toSet()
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
                addAll(retiredHosts)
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
        val activeOfficialHosts: Set<String>,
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

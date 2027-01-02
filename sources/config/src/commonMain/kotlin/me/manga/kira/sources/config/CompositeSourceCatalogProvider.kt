package me.manga.kira.sources.config

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import me.manga.kira.sources.contracts.ActiveSourceCatalogProvider
import me.manga.kira.sources.contracts.ExternalSourceProvenance
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import me.manga.kira.sources.contracts.model.SourceTrustTier

/**
 * Composes the optional built-in signed Kira catalog (gated by [defaultCatalogEnabled]) with
 * zero or more user-installed external JSON repositories ([externalSources]).
 *
 * Security invariants enforced on every composition:
 * - Official signed sources are ALWAYS ordered first and never carry an `ext:` prefix.
 * - External sources MUST carry the exact prefix `"ext:${entry.repoId}:"` — any malformed or
 *   spoofed entry is dropped defensively.
 * - Duplicate API keys are never admitted (official always wins over any colliding key).
 */
class CompositeSourceCatalogProvider(
    private val officialDocument: StateFlow<SourceConfigDocument>,
    private val externalSources: StateFlow<List<ExternalSourceEntry>>,
    private val defaultCatalogEnabled: Flow<Boolean> = MutableStateFlow(true),
    private val isDefaultCatalogEnabled: () -> Boolean = { true },
    scope: CoroutineScope? = null,
) : ActiveSourceCatalogProvider {
    private val composed =
        MutableStateFlow(
            compose(
                official = officialDocument.value,
                includeOfficial = isDefaultCatalogEnabled(),
                external = externalSources.value,
            ),
        )

    private var provenanceByApi: Map<String, ExternalSourceProvenance> =
        buildProvenanceMap(externalSources.value)

    override val activeDocument: StateFlow<SourceConfigDocument> = composed.asStateFlow()

    init {
        scope?.launch {
            combine(officialDocument, defaultCatalogEnabled, externalSources) { official, includeOfficial, external ->
                Triple(official, includeOfficial, external)
            }.collect { (official, includeOfficial, external) ->
                provenanceByApi = buildProvenanceMap(external)
                composed.value = compose(official, includeOfficial, external)
            }
        }
    }

    override fun currentDocument(): SourceConfigDocument =
        compose(
            official = officialDocument.value,
            includeOfficial = isDefaultCatalogEnabled(),
            external = externalSources.value,
        )

    override fun originFor(api: String): ExternalSourceProvenance? {
        if (!OpenSourceNamespace.isExternalApi(api)) return null
        return provenanceByApi[api]
            ?: externalSources.value
                .firstOrNull { it.config.api == api && it.config.api.startsWith("ext:${it.repoId}:") }
                ?.let { ExternalSourceProvenance(it.repoId, it.repoName, SourceTrustTier.EXTERNAL_UNSIGNED) }
    }

    /** Forces a synchronous refresh of [activeDocument] when constructed without a reactive [CoroutineScope]. */
    fun refreshSnapshot() {
        val external = externalSources.value
        provenanceByApi = buildProvenanceMap(external)
        composed.value =
            compose(
                official = officialDocument.value,
                includeOfficial = isDefaultCatalogEnabled(),
                external = external,
            )
    }

    private fun compose(
        official: SourceConfigDocument,
        includeOfficial: Boolean,
        external: List<ExternalSourceEntry>,
    ): SourceConfigDocument {
        val seenApis = hashSetOf<String>()
        val merged = mutableListOf<SourceConfig>()

        if (includeOfficial) {
            for (source in official.sources) {
                if (OpenSourceNamespace.isOfficialApiAllowed(source.api) && seenApis.add(source.api)) {
                    merged += source
                }
            }
        }

        for (entry in external) {
            val expectedPrefix = "${OpenSourceNamespace.EXTERNAL_PREFIX}${entry.repoId}:"
            val api = entry.config.api
            if (api.startsWith(expectedPrefix) && seenApis.add(api)) {
                merged += entry.config
            }
        }

        return official.copy(sources = merged)
    }

    private fun buildProvenanceMap(external: List<ExternalSourceEntry>): Map<String, ExternalSourceProvenance> =
        buildMap {
            for (entry in external) {
                val expectedPrefix = "${OpenSourceNamespace.EXTERNAL_PREFIX}${entry.repoId}:"
                if (entry.config.api.startsWith(expectedPrefix)) {
                    put(
                        entry.config.api,
                        ExternalSourceProvenance(
                            repoId = entry.repoId,
                            repoName = entry.repoName,
                            trustTier = SourceTrustTier.EXTERNAL_UNSIGNED,
                        ),
                    )
                }
            }
        }
}

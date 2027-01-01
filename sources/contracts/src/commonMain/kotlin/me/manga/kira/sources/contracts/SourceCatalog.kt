package me.manga.kira.sources.contracts

import kotlinx.serialization.Serializable
import me.manga.kira.sources.contracts.model.SourceConfigDocument

/** Local persistence/verification budgets, not a source wire-schema or backend canonicalization change. */
object SourceCatalogLimits {
    const val MANIFEST_BYTES = 5 * 1024 * 1024
    const val ARTIFACT_BYTES = 256 * 1024
    const val EVIDENCE_BYTES = 32L * 1024 * 1024
    const val SOURCES = 512
}

/**
 * Signed lightweight authority for one complete source-catalog revision.
 *
 * Entries are ordered and immutable by `(api, sourceRevision, checksum)`. The client must fetch
 * and verify every referenced source before it activates this manifest.
 */
@Serializable
data class SourceCatalogManifest(
    val schemaVersion: Int,
    val sourceSchemaVersion: Int,
    val catalogRevision: Long,
    val generatedAt: String,
    val sources: List<SourceCatalogEntry>,
    val removedSources: List<RemovedSourceEntry> = emptyList(),
)

/** Local engine version and supported capability vocabulary for Catalog v3 compatibility gating. */
object SourceCatalogEngineCapabilities {
    const val LOCAL_ENGINE_VERSION = 2

    val SUPPORTED_CAPABILITIES: Set<String> =
        setOf(
            "format:dilar-ecies-v16",
            "endpoint:singlePage",
            "field:chapter.entries",
            "template:chapterId",
            "field:trustedDomainSuffixes",
            "field:imageHeaders",
            "field:defaultHeadersPolicy",
            "field:identityHosts",
            "endpoint:headers",
            "endpoint:challengeMarkers",
            "endpoint:pageStart",
        )
}

/** Signed fallback revision metadata carried on a Catalog v3 entry when `minEngineVersion > 1`. */
@Serializable
data class SourceCatalogFallback(
    val sourceRevision: Long,
    val minEngineVersion: Int,
    val checksum: String,
    val sourceSigningKeyId: String,
    val sourceSignature: String,
)

/** One source revision referenced by a signed [SourceCatalogManifest]. */
@Serializable
data class SourceCatalogEntry(
    val api: String,
    val sourceRevision: Long,
    val checksum: String,
    val order: Int,
    val lifecycle: String,
    val engine: String,
    val sourceSigningKeyId: String,
    val sourceSignature: String,
    val minEngineVersion: Int = 1,
    val requiredCapabilities: List<String> = emptyList(),
    val fallback: SourceCatalogFallback? = null,
) {
    /** Projects the signed fallback metadata into a fetchable/verifiable [SourceCatalogEntry]. */
    fun asFallbackEntry(): SourceCatalogEntry? {
        val fb = fallback ?: return null
        return copy(
            sourceRevision = fb.sourceRevision,
            checksum = fb.checksum,
            sourceSigningKeyId = fb.sourceSigningKeyId,
            sourceSignature = fb.sourceSignature,
            minEngineVersion = fb.minEngineVersion,
            requiredCapabilities = emptyList(),
            fallback = null,
        )
    }
}

/** Signed tombstone for an API that must not resolve to a source client. */
@Serializable
data class RemovedSourceEntry(
    val api: String,
    val lifecycle: String = "removed",
)

/** Exact signed manifest response retained for verification after every process restart. */
@Serializable
data class SignedSourceCatalogManifest(
    val payload: String,
    val metadata: ConfigSignatureMetadata,
)

/** Exact immutable source bytes and authenticated response metadata. */
@Serializable
data class SourceRevisionArtifact(
    val api: String,
    val sourceRevision: Long,
    val checksum: String,
    val canonVersion: String,
    val payload: String,
)

/**
 * Complete persisted catalog. A store must expose either all of it or none of it.
 *
 * [effectiveEntries] carries the genuine signed entries (with original `sourceSigningKeyId` and
 * `sourceSignature`) for active artifacts when an isolated/partial v3 commit retained a prior
 * source revision, activated a signed fallback, or omitted a brand-new incompatible/rejected
 * source. Empty when every active artifact matches the manifest's primary entries directly.
 */
data class StoredSourceCatalog(
    val manifest: SignedSourceCatalogManifest,
    val sources: List<SourceRevisionArtifact>,
    val effectiveEntries: List<SourceCatalogEntry> = emptyList(),
)

/** Durable anti-rollback floor retained even if cached payload bytes later become corrupt. */
data class SourceCatalogAcceptanceFloor(
    val catalogRevision: Long,
    val checksum: String,
)

/** Conditional manifest result. `NotModified` never requires source payload requests. */
sealed interface SourceCatalogManifestResult {
    /** Remote delivery is intentionally disabled for this build. */
    data object Unavailable : SourceCatalogManifestResult

    data object NotModified : SourceCatalogManifestResult

    data class Modified(
        val manifest: SignedSourceCatalogManifest,
    ) : SourceCatalogManifestResult
}

/** Bounded transport for the v2 manifest and immutable per-source revisions. */
interface RemoteSourceCatalog {
    suspend fun fetchManifest(etag: String?): SourceCatalogManifestResult

    suspend fun fetchManifest(
        etag: String?,
        force: Boolean,
    ): SourceCatalogManifestResult = fetchManifest(etag)

    suspend fun fetchSource(entry: SourceCatalogEntry): SourceRevisionArtifact
}

/**
 * Durable all-or-nothing catalog storage.
 *
 * Host-independent canonical DB identity makes domain moves O(1): activating a catalog only
 * persists verified manifests/artifacts (pruning older history to active + N-1) and updates the
 * `sources` projection in one atomic Room writer transaction.
 */
interface SourceCatalogStore {
    fun readBundled(): String?

    suspend fun readActive(): StoredSourceCatalog?

    suspend fun readAcceptanceFloor(): SourceCatalogAcceptanceFloor?

    suspend fun readAcceptedManifest(): SignedSourceCatalogManifest?

    suspend fun findSource(
        api: String,
        sourceRevision: Long,
        checksum: String,
    ): SourceRevisionArtifact?

    suspend fun activateCatalog(
        document: SourceConfigDocument,
        stored: StoredSourceCatalog?,
        manifest: SourceCatalogManifest?,
        advancesSignedFloor: Boolean,
    )
}

/** Verifies the manifest and each source revision against app-pinned Ed25519 keys. */
interface SourceCatalogSignatureVerifier {
    fun verifyManifest(manifest: SignedSourceCatalogManifest): Boolean

    fun verifySource(
        entry: SourceCatalogEntry,
        artifact: SourceRevisionArtifact,
    ): Boolean
}

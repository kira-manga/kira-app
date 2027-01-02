package me.manga.kira.sources.contracts

import kotlinx.coroutines.flow.StateFlow
import me.manga.kira.core.error.AppError
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import me.manga.kira.sources.contracts.model.SourceTrustTier

/** Provenance metadata for an active external unsigned source. */
data class ExternalSourceProvenance(
    val repoId: String,
    val repoName: String,
    val trustTier: SourceTrustTier = SourceTrustTier.EXTERNAL_UNSIGNED,
)

/**
 * Read-only composite catalog seam consumed by `DefaultSourceRegistry`, `ConfigHostTrust`, and
 * `:data` repositories. Combines the optional built-in signed Kira catalog with zero or more
 * user-installed external JSON repositories while keeping official sources first.
 */
interface ActiveSourceCatalogProvider {
    val activeDocument: StateFlow<SourceConfigDocument>

    fun currentDocument(): SourceConfigDocument = activeDocument.value

    /** Returns provenance for an external source API (`ext:<repoId>:<rawApi>`), or null for official sources. */
    fun originFor(api: String): ExternalSourceProvenance?
}

/** Durable persistence record for one user-installed external JSON repository. */
data class ExternalRepoRecord(
    val repoId: String,
    val url: String,
    val name: String,
    val description: String? = null,
    val homepageUrl: String? = null,
    val authorName: String? = null,
    val isEnabled: Boolean = true,
    val etag: String? = null,
    val lastGoodPayloadJson: String? = null,
    val lastGoodChecksum: String? = null,
    val sourceCount: Int = 0,
    val lastSyncedAtEpochMillis: Long? = null,
    val lastError: String? = null,
    val addedAtEpochMillis: Long = 0L,
)

/** Persistence port for user-installed external JSON repositories (implemented in Room v19). */
interface ExternalRepoStore {
    suspend fun listAll(): List<ExternalRepoRecord>

    suspend fun getById(repoId: String): ExternalRepoRecord?

    suspend fun getByUrl(url: String): ExternalRepoRecord?

    suspend fun upsert(record: ExternalRepoRecord)

    suspend fun delete(repoId: String)
}

/** Outcome of fetching an external HTTPS repository JSON document. */
sealed interface ExternalRepoFetchResult {
    data object NotModified : ExternalRepoFetchResult

    data class Modified(
        val payload: String,
        val etag: String? = null,
        val finalUrl: String? = null,
    ) : ExternalRepoFetchResult

    data class Failed(
        val error: AppError,
    ) : ExternalRepoFetchResult
}

/**
 * Isolated HTTPS-only fetcher for untrusted external repository JSON payloads.
 * Implementations must disable cookies and caches, enforce HTTPS-only redirects (max 3 hops),
 * validate every hop against public-host rules, and cap streamed bytes at [maxBytes].
 */
interface ExternalRepoFetcher {
    suspend fun fetch(
        url: String,
        etag: String? = null,
        maxBytes: Int = OpenSourceRepoParser.MAX_REPO_BYTES,
    ): ExternalRepoFetchResult
}

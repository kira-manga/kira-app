package me.manga.kira.sources.config

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.ExternalRepoFetchResult
import me.manga.kira.sources.contracts.ExternalRepoFetcher
import me.manga.kira.sources.contracts.ExternalRepoRecord
import me.manga.kira.sources.contracts.ExternalRepoStore
import me.manga.kira.sources.contracts.ExternalSourceValidationResult
import me.manga.kira.sources.contracts.ExternalSourceValidator
import me.manga.kira.sources.contracts.OpenSourceEntry
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.OpenSourceRepoParser
import me.manga.kira.sources.contracts.ParsedExternalRepo
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.sourceBaseUrlHost
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** One validated external unsigned source paired with its owning repository metadata. */
data class ExternalSourceEntry(
    val repoId: String,
    val repoName: String,
    val config: SourceConfig,
)

/**
 * Manages the full lifecycle of user-installed external `kira-source-engine` JSON repositories:
 * - Strict HTTPS URL canonicalization & deterministic `repoId` derivation
 * - Bounded fetch via isolated [ExternalRepoFetcher] + strict parsing via [OpenSourceRepoParser]
 * - Per-source untrusted validation & `ext:<repoId>:<rawApi>` namespacing via [ExternalSourceValidator]
 * - Per-repo refresh with `ETag` conditional GET and automatic rollback to `lastGoodPayloadJson`
 *   on any fetch/parse/validation failure (sibling repos and the official catalog are untouched)
 * - Enable/disable and removal with cleanup hook [onRepoRemoved]
 */
@Suppress("TooManyFunctions")
class ExternalRepoCatalogManager(
    private val store: ExternalRepoStore,
    private val fetcher: ExternalRepoFetcher,
    private val externalValidator: ExternalSourceValidator,
    private val nowEpochMillis: () -> Long = ::defaultEpochMillis,
    private val onRepoRemoved: suspend (repoId: String) -> Unit = {},
) {
    private val lock = Mutex()
    private val repoRecords = MutableStateFlow<List<ExternalRepoRecord>>(emptyList())
    private val sourcesByRepo = LinkedHashMap<String, List<ExternalSourceEntry>>()
    private val activeSources = MutableStateFlow<List<ExternalSourceEntry>>(emptyList())

    val repos: StateFlow<List<ExternalRepoRecord>> = repoRecords.asStateFlow()
    val activeExternalSources: StateFlow<List<ExternalSourceEntry>> = activeSources.asStateFlow()

    /** Restores persisted external repositories and their last-known-good validated sources. */
    suspend fun restoreFromStore() {
        lock.withLock {
            val stored = store.listAll()
            sourcesByRepo.clear()
            for (record in stored) {
                val payload = record.lastGoodPayloadJson?.takeIf { record.isEnabled } ?: continue
                val parsed = OpenSourceRepoParser.parse(payload, record.url)
                if (parsed is AppResult.Success) {
                    val validated = validateRawSources(record.repoId, parsed.value.sources)
                    if (validated.valid.isNotEmpty()) {
                        sourcesByRepo[record.repoId] =
                            validated.valid.map { cfg -> ExternalSourceEntry(record.repoId, record.name, cfg) }
                    }
                }
            }
            repoRecords.value = stored
            publishActiveSourcesLocked()
        }
    }

    /** Validates, fetches, installs (or refreshes if already installed), and activates a custom repo. */
    @Suppress("ReturnCount")
    suspend fun addRepo(rawUrl: String): AppResult<ExternalRepoRecord> =
        lock.withLock {
            val canonicalUrl =
                OpenSourceNamespace.normalizeRepoUrl(rawUrl)
                    ?: return@withLock AppResult.Failure(AppError.SourcePolicy.InvalidRepoUrl(rawUrl))
            val repoId = OpenSourceNamespace.repoIdForUrl(canonicalUrl)
            val existing = store.getById(repoId) ?: store.getByUrl(canonicalUrl)
            if (existing == null && repoRecords.value.size >= OpenSourceRepoParser.MAX_EXTERNAL_REPOS) {
                return@withLock AppResult.Failure(
                    AppError.SourcePolicy.UnsupportedSchema(
                        "Maximum of ${OpenSourceRepoParser.MAX_EXTERNAL_REPOS} external repositories reached",
                    ),
                )
            }
            val fetched =
                fetcher.fetch(
                    url = canonicalUrl,
                    etag = null,
                    maxBytes = OpenSourceRepoParser.MAX_REPO_BYTES,
                )
            when (fetched) {
                is ExternalRepoFetchResult.Failed -> AppResult.Failure(fetched.error)
                ExternalRepoFetchResult.NotModified ->
                    existing?.let { AppResult.Success(it) }
                        ?: AppResult.Failure(AppError.SourcePolicy.EmptyRepository(canonicalUrl))
                is ExternalRepoFetchResult.Modified ->
                    admitFetchedPayloadLocked(
                        repoId = repoId,
                        canonicalUrl = canonicalUrl,
                        existing = existing,
                        payload = fetched.payload,
                        etag = fetched.etag,
                    )
            }
        }

    /** Refreshes a single repository, retaining its `lastGoodPayloadJson` on any failure. */
    @Suppress("ReturnCount")
    suspend fun refreshRepo(repoId: String): AppResult<ExternalRepoRecord> =
        lock.withLock {
            refreshRepoLocked(repoId)
        }

    /** Refreshes every enabled repository independently, never letting one failure block siblings. */
    suspend fun refreshAllRepos(): AppResult<Unit> =
        lock.withLock {
            var firstFailure: AppError? = null
            for (record in repoRecords.value) {
                if (!record.isEnabled) continue
                val result = refreshRepoLocked(record.repoId)
                if (result is AppResult.Failure && firstFailure == null) {
                    firstFailure = result.error
                }
            }
            firstFailure?.let { AppResult.Failure(it) } ?: AppResult.Success(Unit)
        }

    /** Enables or disables an installed external repository without deleting its saved data. */
    suspend fun setRepoEnabled(
        repoId: String,
        enabled: Boolean,
    ): AppResult<Unit> =
        lock.withLock {
            val existing =
                store.getById(repoId)
                    ?: return@withLock AppResult.Failure(AppError.Storage.NotFound(repoId))
            val updated = existing.copy(isEnabled = enabled)
            store.upsert(updated)
            if (enabled) {
                val payload = updated.lastGoodPayloadJson
                if (payload != null) {
                    val parsed = OpenSourceRepoParser.parse(payload, updated.url)
                    if (parsed is AppResult.Success) {
                        val validated = validateRawSources(repoId, parsed.value.sources)
                        if (validated.valid.isNotEmpty()) {
                            sourcesByRepo[repoId] =
                                validated.valid.map { cfg -> ExternalSourceEntry(repoId, updated.name, cfg) }
                        }
                    }
                }
            } else {
                sourcesByRepo.remove(repoId)
            }
            replaceRecordLocked(updated)
            publishActiveSourcesLocked()
            AppResult.Success(Unit)
        }

    /** Removes an installed external repository and triggers [onRepoRemoved] cleanup. */
    suspend fun removeRepo(repoId: String): AppResult<Unit> =
        lock.withLock {
            store.delete(repoId)
            sourcesByRepo.remove(repoId)
            repoRecords.value = repoRecords.value.filterNot { it.repoId == repoId }
            publishActiveSourcesLocked()
            onRepoRemoved(repoId)
            AppResult.Success(Unit)
        }

    @Suppress("ReturnCount")
    private suspend fun refreshRepoLocked(repoId: String): AppResult<ExternalRepoRecord> {
        val existing =
            store.getById(repoId)
                ?: return AppResult.Failure(AppError.Storage.NotFound(repoId))
        return when (
            val fetched =
                fetcher.fetch(
                    url = existing.url,
                    etag = existing.etag,
                    maxBytes = OpenSourceRepoParser.MAX_REPO_BYTES,
                )
        ) {
            ExternalRepoFetchResult.NotModified -> {
                val updated = existing.copy(lastSyncedAtEpochMillis = nowEpochMillis(), lastError = null)
                store.upsert(updated)
                replaceRecordLocked(updated)
                AppResult.Success(updated)
            }
            is ExternalRepoFetchResult.Failed -> {
                recordRefreshFailureLocked(existing, fetched.error)
                AppResult.Failure(fetched.error)
            }
            is ExternalRepoFetchResult.Modified -> {
                val admitted =
                    admitFetchedPayloadLocked(
                        repoId = existing.repoId,
                        canonicalUrl = existing.url,
                        existing = existing,
                        payload = fetched.payload,
                        etag = fetched.etag,
                    )
                if (admitted is AppResult.Failure) {
                    recordRefreshFailureLocked(existing, admitted.error)
                }
                admitted
            }
        }
    }

    @Suppress("ReturnCount")
    private suspend fun admitFetchedPayloadLocked(
        repoId: String,
        canonicalUrl: String,
        existing: ExternalRepoRecord?,
        payload: String,
        etag: String?,
    ): AppResult<ExternalRepoRecord> {
        val parsed =
            when (val result = OpenSourceRepoParser.parse(payload, canonicalUrl)) {
                is AppResult.Failure -> return result
                is AppResult.Success -> result.value
            }
        val resolvedRawSources =
            when (val resolved = resolveAllSources(canonicalUrl, parsed)) {
                is AppResult.Failure -> return resolved
                is AppResult.Success -> resolved.value
            }
        val validated = validateRawSources(repoId, resolvedRawSources)
        if (validated.valid.isEmpty()) {
            val error =
                validated.errors.firstOrNull()?.let { AppError.SourcePolicy.UnsupportedSchema(it) }
                    ?: AppError.SourcePolicy.EmptyRepository(canonicalUrl)
            return AppResult.Failure(error)
        }
        val storedPayload =
            if (parsed.linkedEntries.isEmpty()) {
                payload
            } else {
                OpenSourceRepoParser.encodeInlineManifest(parsed.metadata, validated.rawAccepted)
            }
        val now = nowEpochMillis()
        val record =
            ExternalRepoRecord(
                repoId = repoId,
                url = canonicalUrl,
                name = parsed.metadata.name,
                description = parsed.metadata.description,
                homepageUrl = parsed.metadata.homepageUrl,
                authorName = parsed.metadata.authorName,
                isEnabled = existing?.isEnabled ?: true,
                etag = etag,
                lastGoodPayloadJson = storedPayload,
                lastGoodChecksum = OpenSourceNamespace.sha256Hex(storedPayload.encodeToByteArray()),
                sourceCount = validated.valid.size,
                lastSyncedAtEpochMillis = now,
                lastError = null,
                addedAtEpochMillis = existing?.addedAtEpochMillis ?: now,
            )
        store.upsert(record)
        if (record.isEnabled) {
            sourcesByRepo[repoId] = validated.valid.map { cfg -> ExternalSourceEntry(repoId, record.name, cfg) }
        } else {
            sourcesByRepo.remove(repoId)
        }
        replaceRecordLocked(record)
        publishActiveSourcesLocked()
        return AppResult.Success(record)
    }

    @Suppress("ReturnCount")
    private suspend fun resolveAllSources(
        manifestUrl: String,
        parsed: ParsedExternalRepo,
    ): AppResult<List<SourceConfig>> {
        if (parsed.linkedEntries.isEmpty()) return AppResult.Success(parsed.sources)
        val manifestHost =
            sourceBaseUrlHost(manifestUrl)
                ?: return AppResult.Failure(AppError.SourcePolicy.InvalidRepoUrl(manifestUrl))
        val combined = parsed.sources.toMutableList()
        for (entry in parsed.linkedEntries) {
            if (combined.size >= OpenSourceRepoParser.MAX_SOURCES_PER_REPO) break
            val resolved = resolveLinkedEntry(manifestHost, entry)
            if (resolved is AppResult.Success) {
                combined += resolved.value
            } else if (resolved is AppResult.Failure && parsed.sources.isEmpty() && parsed.linkedEntries.size == 1) {
                return resolved
            }
        }
        return AppResult.Success(combined)
    }

    @Suppress("ReturnCount")
    private suspend fun resolveLinkedEntry(
        manifestHost: String,
        entry: OpenSourceEntry,
    ): AppResult<SourceConfig> {
        val rawUrl = entry.configUrl?.trim().orEmpty()
        val normalizedUrl =
            OpenSourceNamespace.normalizeRepoUrl(rawUrl)
                ?: return AppResult.Failure(AppError.SourcePolicy.InvalidRepoUrl(rawUrl))
        val entryHost = sourceBaseUrlHost(normalizedUrl)
        if (entryHost != manifestHost) {
            return AppResult.Failure(
                AppError.SourcePolicy.UndeclaredHost(entryHost ?: rawUrl),
            )
        }
        val expectedSha =
            entry.sha256
                ?.trim()
                ?.lowercase()
                .orEmpty()
        if (!SHA256_HEX_PATTERN.matches(expectedSha)) {
            return AppResult.Failure(
                AppError.SourcePolicy.UnsupportedSchema("Linked configUrl requires a 64-char hex sha256"),
            )
        }
        val fetched =
            fetcher.fetch(
                url = normalizedUrl,
                etag = null,
                maxBytes = OpenSourceRepoParser.MAX_SOURCE_BYTES,
            )
        return when (fetched) {
            is ExternalRepoFetchResult.Failed -> AppResult.Failure(fetched.error)
            ExternalRepoFetchResult.NotModified ->
                AppResult.Failure(AppError.SourcePolicy.EmptyRepository(normalizedUrl))
            is ExternalRepoFetchResult.Modified -> {
                val actualSha = OpenSourceNamespace.sha256Hex(fetched.payload.encodeToByteArray())
                if (actualSha != expectedSha) {
                    AppResult.Failure(
                        AppError.SourcePolicy.UnsupportedSchema("Linked source sha256 mismatch for '${entry.id}'"),
                    )
                } else {
                    OpenSourceRepoParser.parseLinkedSourceConfig(fetched.payload)
                }
            }
        }
    }

    private fun validateRawSources(
        repoId: String,
        rawSources: List<SourceConfig>,
    ): ValidatedBatch {
        val valid = mutableListOf<SourceConfig>()
        val rawAccepted = mutableListOf<SourceConfig>()
        val errors = mutableListOf<String>()
        val seenApis = hashSetOf<String>()
        for (raw in rawSources.take(OpenSourceRepoParser.MAX_SOURCES_PER_REPO)) {
            when (val result = externalValidator.validateAndNamespace(repoId, raw)) {
                is ExternalSourceValidationResult.Invalid -> errors += result.errors
                is ExternalSourceValidationResult.Valid -> {
                    if (seenApis.add(result.config.api)) {
                        valid += result.config
                        rawAccepted += raw
                    } else {
                        errors += "duplicate source api '${raw.api}' in repository"
                    }
                }
            }
        }
        return ValidatedBatch(valid = valid, rawAccepted = rawAccepted, errors = errors)
    }

    private suspend fun recordRefreshFailureLocked(
        existing: ExternalRepoRecord,
        error: AppError,
    ) {
        val summary = formatErrorSummary(error)
        val updated = existing.copy(lastError = summary)
        store.upsert(updated)
        replaceRecordLocked(updated)
    }

    private fun replaceRecordLocked(record: ExternalRepoRecord) {
        val current = repoRecords.value
        val index = current.indexOfFirst { it.repoId == record.repoId }
        repoRecords.value =
            if (index >= 0) {
                current.toMutableList().apply { set(index, record) }
            } else {
                current + record
            }
    }

    private fun publishActiveSourcesLocked() {
        val ordered =
            repoRecords.value
                .filter { it.isEnabled }
                .flatMap { record -> sourcesByRepo[record.repoId].orEmpty() }
        activeSources.value = ordered
    }

    @Suppress("CyclomaticComplexMethod")
    private fun formatErrorSummary(error: AppError): String =
        when (error) {
            is AppError.SourcePolicy.InvalidRepoUrl -> "Invalid HTTPS repository URL"
            is AppError.SourcePolicy.UnsupportedSchema -> error.detail
            is AppError.SourcePolicy.PayloadTooLarge -> "Repository exceeds maximum size (${error.maxBytes} bytes)"
            is AppError.SourcePolicy.EmptyRepository -> "Repository contains no valid sources"
            is AppError.SourcePolicy.UndeclaredHost -> "Undeclared host: ${error.host}"
            is AppError.SourcePolicy.NonRootBaseUrl -> "Non-root baseUrl: ${error.baseUrl}"
            is AppError.SourcePolicy.AliasConflict -> "Alias conflict: ${error.alias}"
            is AppError.Network.Http -> "HTTP ${error.statusCode}"
            is AppError.Network.Timeout -> "Request timed out"
            is AppError.Network.NoConnectivity -> "No network connectivity"
            is AppError.Network.Serialization -> "Invalid JSON payload"
            is AppError.Unexpected -> error.message
            else -> error::class.simpleName ?: "Refresh failed"
        }

    private data class ValidatedBatch(
        val valid: List<SourceConfig>,
        val rawAccepted: List<SourceConfig>,
        val errors: List<String>,
    )

    private companion object {
        val SHA256_HEX_PATTERN = Regex("[0-9a-f]{64}")
    }
}

@OptIn(ExperimentalTime::class)
private fun defaultEpochMillis(): Long = Clock.System.now().toEpochMilliseconds()

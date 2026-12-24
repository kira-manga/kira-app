package me.manga.kira.sources.runtime

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.manga.kira.core.dispatchers.platformIoDispatcher
import me.manga.kira.platform.storage.DataStoreHelper

/**
 * App-lifetime per-API serialized header persistence coordinator.
 *
 * Guarantees that concurrent WebView Cookie/User-Agent captures for the same [api]:
 *  1. Never interleave or lose fields (a Cookie-only update preserves an existing `User-Agent`).
 *  2. Never let a delayed older write overwrite a newer committed value for the same header key.
 *  3. Complete durably under [NonCancellable] IO so popping the WebView route cannot cancel an
 *     in-flight commit before the Cloudflare retry runs.
 */
class SourceHeaderPersistence internal constructor(
    private val readHeaders: suspend (String) -> Map<String, String>?,
    private val writeHeaders: suspend (String, Map<String, String>) -> Boolean,
    private val ioDispatcher: CoroutineDispatcher = platformIoDispatcher,
) {
    constructor(
        dataStore: DataStoreHelper,
        ioDispatcher: CoroutineDispatcher = platformIoDispatcher,
    ) : this(
        readHeaders = dataStore::getHeadersForApi,
        writeHeaders = dataStore::saveHeadersForApiChecked,
        ioDispatcher = ioDispatcher,
    )

    private val log = Logger.withTag(TAG)
    private val coordinatorsLock = Mutex()
    private val coordinators = mutableMapOf<String, ApiCoordinator>()

    /**
     * Merges and durably persists [headers] for [api]. Returns `true` when the durable store holds
     * the merged state (including when a newer write already superseded every field in [headers]),
     * or `false` if the underlying write failed or [api] is blank.
     */
    suspend fun persistHeaders(
        api: String,
        headers: Map<String, String>,
    ): Boolean {
        val cleaned = headers.filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
        if (api.isBlank() || cleaned.isEmpty()) return false
        val coordinator = coordinatorFor(api)
        val sequence = coordinator.allocateSequence()
        return commitWithSequence(coordinator, api, cleaned, sequence)
    }

    /**
     * Variant allowing deterministic sequence ordering in tests (e.g., simulating a delayed lower-
     * sequence write arriving after a higher-sequence write has already committed).
     */
    internal suspend fun persistHeadersWithSequence(
        api: String,
        headers: Map<String, String>,
        sequence: Long,
    ): Boolean {
        val cleaned = headers.filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
        if (api.isBlank() || cleaned.isEmpty()) return false
        val coordinator = coordinatorFor(api)
        return commitWithSequence(coordinator, api, cleaned, sequence)
    }

    /** Waits until any in-flight write for [api] has finished committing. */
    suspend fun awaitPending(api: String) {
        if (api.isBlank()) return
        val coordinator = coordinatorFor(api)
        withContext(NonCancellable + ioDispatcher) {
            coordinator.writeLock.withLock { /* Barrier on in-flight writes. */ }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun commitWithSequence(
        coordinator: ApiCoordinator,
        api: String,
        incoming: Map<String, String>,
        sequence: Long,
    ): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            coordinator.writeLock.withLock {
                try {
                    val existing = readHeaders(api).orEmpty()
                    val mergeResult = mergeHeaders(existing, incoming, sequence, coordinator.keySequences)
                    if (!mergeResult.changed) return@withLock true
                    val written = writeHeaders(api, mergeResult.merged)
                    if (written) {
                        mergeResult.updatedKeys.forEach { key -> coordinator.keySequences[key] = sequence }
                    }
                    written
                } catch (failure: Exception) {
                    log.w(failure) { "Failed to persist serialized headers for api=$api" }
                    false
                }
            }
        }

    private suspend fun coordinatorFor(api: String): ApiCoordinator =
        coordinatorsLock.withLock {
            coordinators.getOrPut(api) { ApiCoordinator() }
        }

    private fun mergeHeaders(
        existing: Map<String, String>,
        incoming: Map<String, String>,
        sequence: Long,
        committedKeySequences: Map<String, Long>,
    ): MergeResult {
        val merged = LinkedHashMap<String, String>(existing)
        val updatedKeys = mutableListOf<String>()
        var changed = false
        for ((name, value) in incoming) {
            val normalizedKey = name.trim().lowercase()
            val committedSeq = committedKeySequences[normalizedKey] ?: 0L
            if (sequence < committedSeq) continue
            val existingEntry = merged.entries.firstOrNull { it.key.trim().lowercase() == normalizedKey }
            if (existingEntry != null && existingEntry.key != name) {
                merged.remove(existingEntry.key)
            }
            if (existingEntry == null || existingEntry.value != value || existingEntry.key != name) {
                merged[name] = value
                changed = true
            }
            updatedKeys += normalizedKey
        }
        return MergeResult(merged = merged, updatedKeys = updatedKeys, changed = changed)
    }

    private class ApiCoordinator {
        val writeLock = Mutex()
        val keySequences = mutableMapOf<String, Long>()
        private val seqLock = Mutex()
        private var nextSeq = 0L

        suspend fun allocateSequence(): Long =
            seqLock.withLock {
                nextSeq += 1L
                nextSeq
            }
    }

    private data class MergeResult(
        val merged: Map<String, String>,
        val updatedKeys: List<String>,
        val changed: Boolean,
    )

    private companion object {
        const val TAG = "SourceHeaderPersistence"
    }
}

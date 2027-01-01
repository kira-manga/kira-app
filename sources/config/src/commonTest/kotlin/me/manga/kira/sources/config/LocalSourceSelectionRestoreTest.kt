package me.manga.kira.sources.config

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.SourceCatalogManifestResult
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/** Local-entry routing and coroutine ownership tests for [IncrementalSourceCatalogManager]. */
class LocalSourceSelectionRestoreTest {
    @Test
    fun cold_signed_catalog_restores_without_remote_http() =
        runTest {
            val catalog = verifiedCatalogAt(10, "https://current.test")
            val store = FakeCatalogStore(assertNotNull(catalog.stored))
            val remote = FakeRemote(SourceCatalogManifestResult.Unavailable)
            val subject = manager(store, remote)

            val restored = assertIs<AppResult.Success<*>>(subject.restoreLocalSelection())

            assertEquals(catalog.document, restored.value)
            assertEquals(0, store.activationCount)
            assertEquals(0, store.bundleProjectionCount)
            assertNoLocalRestoreHttp(remote)
        }

    @Test
    fun local_waiter_cancellation_cannot_release_the_refresh_lock() =
        runTest {
            val store = FakeCatalogStore(storedCatalog(10, listOf(entry("floor", 1) to artifact("floor", 1))))
            val remote =
                FakeRemote(
                    SourceCatalogManifestResult.Modified(signedManifest(11, listOf(entry("floor", 2)), 10)),
                    mapOf("floor" to artifact("floor", 2)),
                )
            val subject = manager(store, remote)
            assertIs<AppResult.Success<*>>(subject.restoreLocalSelection())
            assertNoLocalRestoreHttp(remote)

            withHeldLocalRestoreRefresh(subject, remote) { held ->
                checkQueuedLocalRestores(subject, held)
            }

            assertEquals(11, subject.activeDocument().revision)
            assertEquals(1, remote.manifestFetches)
            assertEquals(1, remote.sourceFetches)
        }
}

private fun assertNoLocalRestoreHttp(remote: FakeRemote) {
    assertEquals(0, remote.manifestFetches)
    assertEquals(0, remote.sourceFetches)
}

private data class HeldLocalRestoreRefresh(
    val release: CompletableDeferred<Unit>,
    val request: Deferred<AppResult<SourceConfigDocument>>,
)

private suspend fun withHeldLocalRestoreRefresh(
    subject: IncrementalSourceCatalogManager,
    remote: FakeRemote,
    block: suspend (HeldLocalRestoreRefresh) -> Unit,
) = coroutineScope {
    val fetching = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    remote.beforeSourceFetch = {
        fetching.complete(Unit)
        release.await()
    }
    val request = async(start = CoroutineStart.UNDISPATCHED) { subject.refresh() }
    try {
        fetching.await()
        block(HeldLocalRestoreRefresh(release, request))
    } finally {
        release.complete(Unit)
        withContext(NonCancellable) { request.cancelAndJoin() }
    }
}

private suspend fun checkQueuedLocalRestores(
    subject: IncrementalSourceCatalogManager,
    held: HeldLocalRestoreRefresh,
) = coroutineScope {
    val cancelled = async(start = CoroutineStart.UNDISPATCHED) { subject.restoreLocalSelection() }
    val successor = async(start = CoroutineStart.UNDISPATCHED) { subject.restoreLocalSelection() }
    try {
        assertFalse(successor.isCompleted)
        cancelLocalRestore(cancelled, "local waiter cancellation")
        assertFalse(held.request.isCompleted)
        assertFalse(successor.isCompleted)
        held.release.complete(Unit)
        assertIs<AppResult.Success<*>>(held.request.await())
        assertIs<AppResult.Success<*>>(successor.await())
    } finally {
        withContext(NonCancellable) {
            cancelled.cancelAndJoin()
            successor.cancelAndJoin()
        }
    }
}

private suspend fun cancelLocalRestore(
    request: Deferred<AppResult<SourceConfigDocument>>,
    message: String,
) {
    assertFalse(request.isCompleted)
    request.cancel(CancellationException(message))
    request.join()
    val failure = assertFailsWith<CancellationException> { request.await() }
    assertEquals(message, failure.message)
}

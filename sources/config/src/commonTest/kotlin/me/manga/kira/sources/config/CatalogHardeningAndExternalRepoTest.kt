package me.manga.kira.sources.config

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.ConfigSignatureMetadata
import me.manga.kira.sources.contracts.ExternalRepoFetchResult
import me.manga.kira.sources.contracts.ExternalRepoFetcher
import me.manga.kira.sources.contracts.ExternalRepoRecord
import me.manga.kira.sources.contracts.ExternalRepoStore
import me.manga.kira.sources.contracts.ExternalSourceValidationResult
import me.manga.kira.sources.contracts.ExternalSourceValidator
import me.manga.kira.sources.contracts.OpenSourceNamespace
import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogManifestResult
import me.manga.kira.sources.contracts.SourceUpdateManager
import me.manga.kira.sources.contracts.StoredSourceCatalog
import me.manga.kira.sources.contracts.UpdateState
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogHardeningAndExternalRepoTest {
    @Test
    fun v3CorruptEmptiedCacheDoesNotActivateZeroSourceCatalog() =
        runTest {
            val manifest =
                signedManifestV3(
                    revision = 12,
                    entries = listOf(entry("a", 1), entry("b", 1)),
                )
            val corruptStored = StoredSourceCatalog(manifest = manifest, sources = emptyList())
            val store = FakeCatalogStore(corruptStored)
            val remote = FakeRemote(SourceCatalogManifestResult.Unavailable)
            val mgr = manager(store, remote)

            assertIs<AppResult.Success<SourceConfigDocument>>(mgr.restoreLocalSelection())
            // Must reject the corrupt empty cache and stay on the bundled floor!
            assertEquals(BUNDLED_REVISION, mgr.activeDocument().revision)
            assertEquals(listOf("floor"), mgr.activeDocument().sources.map { it.api })
        }

    @Test
    fun cancellationDuringRefreshRestoresActiveUpdateStateInsteadOfStrandingRefreshing() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val store = FakeCatalogStore(active = null)
            val remote =
                FakeRemote(SourceCatalogManifestResult.Unavailable).apply {
                    beforeManifestFetch = {
                        started.complete(Unit)
                        gate.await()
                    }
                }
            val mgr = manager(store, remote)
            val job = launch { mgr.refresh() }
            started.await()
            assertEquals(UpdateState.Refreshing, mgr.state.value)
            job.cancelAndJoin()
            assertIs<UpdateState.Active>(mgr.state.value)
        }

    @Test
    fun manualRefreshSuccessCancelsPendingBackoffRetry() =
        runTest {
            var refreshCalls = 0
            var failFirst = true
            val waitingInBackoff = CompletableDeferred<Unit>()
            val releaseBackoff = CompletableDeferred<Unit>()
            val fakeManager =
                object : SourceUpdateManager {
                    private val doc = SourceConfigDocument(schemaVersion = 1, revision = 1, sources = emptyList())
                    override val state =
                        MutableStateFlow<UpdateState>(UpdateState.Active(1, UpdateState.Origin.BUNDLED))
                    override val acceptedDocument = MutableStateFlow(doc)

                    override fun activeDocument(): SourceConfigDocument = doc

                    override suspend fun restoreLocalSelection(): AppResult<SourceConfigDocument> {
                        val snapshot = doc
                        return AppResult.Success(snapshot)
                    }

                    override suspend fun refresh(): AppResult<SourceConfigDocument> = refresh(force = false)

                    override suspend fun refresh(force: Boolean): AppResult<SourceConfigDocument> {
                        refreshCalls++
                        return if (!force && failFirst) {
                            failFirst = false
                            AppResult.Failure(AppError.Network.Timeout())
                        } else {
                            AppResult.Success(doc)
                        }
                    }
                }
            val scheduler =
                SourceCatalogRefreshScheduler(
                    updateManager = fakeManager,
                    nowMillis = { 1_000L },
                    delayMillis = {
                        waitingInBackoff.complete(Unit)
                        releaseBackoff.await()
                    },
                )
            val fgJob = launch { scheduler.onForegroundSession() }
            waitingInBackoff.await()
            assertIs<AppResult.Success<SourceConfigDocument>>(scheduler.manualRefresh())
            releaseBackoff.complete(Unit)
            fgJob.join()
            // Only 2 refresh calls total: initial failed fg attempt + manualRefresh (no redundant retry after wakeup!)
            assertEquals(2, refreshCalls)
        }

    @Test
    fun externalRepoManagerHandlesInstallRefreshRollbackDisableRemoveAndCompositeOrdering() =
        runTest {
            val repoUrl = "https://community.example.org/sources.json"
            var nextFetchResult: ExternalRepoFetchResult =
                ExternalRepoFetchResult.Modified(payload = SAMPLE_COMMUNITY_REPO_JSON, etag = "etag-1")
            val store = InMemoryExternalRepoStore()
            val fetcher =
                object : ExternalRepoFetcher {
                    override suspend fun fetch(
                        url: String,
                        etag: String?,
                        maxBytes: Int,
                    ): ExternalRepoFetchResult = nextFetchResult
                }
            val validator =
                object : ExternalSourceValidator {
                    override fun validateAndNamespace(
                        repoId: String,
                        source: SourceConfig,
                    ): ExternalSourceValidationResult =
                        ExternalSourceValidationResult.Valid(
                            source.copy(api = OpenSourceNamespace.namespacedApi(repoId, source.api), enabled = false),
                        )
                }
            val removedIds = mutableListOf<String>()
            val externalMgr =
                ExternalRepoCatalogManager(
                    store = store,
                    fetcher = fetcher,
                    externalValidator = validator,
                    nowEpochMillis = { 10_000L },
                    onRepoRemoved = { removedIds += it },
                )

            // Reject non-HTTPS URL
            assertIs<AppResult.Failure>(externalMgr.addRepo("http://insecure.example.org/repo.json"))

            // Install valid repo
            val installed = assertIs<AppResult.Success<ExternalRepoRecord>>(externalMgr.addRepo(repoUrl)).value
            assertEquals("Community EN", installed.name)
            assertEquals(1, installed.sourceCount)
            assertEquals(1, externalMgr.activeExternalSources.value.size)
            val expectedApi = OpenSourceNamespace.namespacedApi(installed.repoId, "demo")
            val activeSource = externalMgr.activeExternalSources.value.single()
            assertEquals(expectedApi, activeSource.config.api)

            // Compose with official catalog -> official ALWAYS first
            val defaultEnabled = MutableStateFlow(true)
            val composite =
                CompositeSourceCatalogProvider(
                    officialDocument = MutableStateFlow(sampleOfficialAzoraDocument()),
                    externalSources = externalMgr.activeExternalSources,
                    defaultCatalogEnabled = defaultEnabled,
                    isDefaultCatalogEnabled = { defaultEnabled.value },
                    scope = backgroundScope,
                )
            advanceUntilIdle()
            assertEquals(listOf("Azora", expectedApi), composite.currentDocument().sources.map { it.api })
            assertEquals("Community EN", composite.originFor(expectedApi)?.repoName)
            assertNull(composite.originFor("Azora"))

            // Refresh failure rolls back to lastGoodPayloadJson and keeps active sources intact
            nextFetchResult = ExternalRepoFetchResult.Failed(AppError.Network.Http(500))
            assertIs<AppResult.Failure>(externalMgr.refreshRepo(installed.repoId))
            assertEquals(1, externalMgr.activeExternalSources.value.size)
            val refreshedRepo = externalMgr.repos.value.single()
            assertEquals("HTTP 500", refreshedRepo.lastError)

            // Disable repo drops active external sources without deleting record
            assertIs<AppResult.Success<Unit>>(externalMgr.setRepoEnabled(installed.repoId, false))
            assertTrue(externalMgr.activeExternalSources.value.isEmpty())

            // Remove repo clears store and fires cleanup callback
            assertIs<AppResult.Success<Unit>>(externalMgr.removeRepo(installed.repoId))
            assertEquals(listOf(installed.repoId), removedIds)
            assertTrue(externalMgr.repos.value.isEmpty())
        }

    private fun sampleOfficialAzoraDocument(): SourceConfigDocument =
        SourceConfigDocument(
            schemaVersion = 1,
            revision = 1,
            sources =
                listOf(
                    SourceConfig(
                        api = "Azora",
                        language = "(AR)",
                        baseUrl = "https://azoramoon.com",
                        engine = "generic",
                    ),
                ),
        )

    private fun signedManifestV3(
        revision: Long,
        entries: List<SourceCatalogEntry>,
    ): SignedSourceCatalogManifest {
        val ordered = entries.mapIndexed { index, e -> e.copy(order = index) }
        val sourcesJson =
            ordered.joinToString(",") { e ->
                """{"api":"${e.api}","sourceRevision":${e.sourceRevision},"checksum":"${e.checksum}",""" +
                    """"order":${e.order},"lifecycle":"${e.lifecycle}","engine":"${e.engine}",""" +
                    """"sourceSigningKeyId":"${e.sourceSigningKeyId}","sourceSignature":"${e.sourceSignature}"}"""
            }
        val payload =
            """{"schemaVersion":2,"sourceSchemaVersion":1,"catalogRevision":$revision,""" +
                """"generatedAt":"2026-07-23T00:00:00Z","sources":[$sourcesJson],"removedSources":[]}"""
        return SignedSourceCatalogManifest(
            payload = payload,
            metadata =
                ConfigSignatureMetadata(
                    format = "kira-source-catalog-manifest-v1",
                    algorithm = "Ed25519",
                    keyId = "test-key",
                    signatureBase64 = "sig",
                    revision = revision,
                    checksum = checksum(revision),
                    createdAt = "2026-07-23T00:00:00Z",
                ),
        )
    }

    private class InMemoryExternalRepoStore : ExternalRepoStore {
        private val items = LinkedHashMap<String, ExternalRepoRecord>()

        override suspend fun listAll(): List<ExternalRepoRecord> = items.values.toList()

        override suspend fun getById(repoId: String): ExternalRepoRecord? = items[repoId]

        override suspend fun getByUrl(url: String): ExternalRepoRecord? = items.values.firstOrNull { it.url == url }

        override suspend fun upsert(record: ExternalRepoRecord) {
            items[record.repoId] = record
        }

        override suspend fun delete(repoId: String) {
            items.remove(repoId)
        }
    }
}

private val SAMPLE_COMMUNITY_REPO_JSON =
    """
    {
      "formatVersion": 1,
      "kind": "kira-source-repo",
      "repo": { "name": "Community EN", "revision": 1 },
      "sources": [
        {
          "id": "demo",
          "config": {
            "api": "demo",
            "language": "(EN)",
            "displayName": "Demo",
            "baseUrl": "https://demo.example.org",
            "engine": "generic"
          }
        }
      ]
    }
    """.trimIndent()

package me.manga.kira.sources.config

import kotlinx.coroutines.test.runTest
import me.manga.kira.core.result.AppResult
import me.manga.kira.sources.contracts.ConfigSignatureMetadata
import me.manga.kira.sources.contracts.SignedSourceCatalogManifest
import me.manga.kira.sources.contracts.SourceCatalogAcceptanceFloor
import me.manga.kira.sources.contracts.SourceCatalogEntry
import me.manga.kira.sources.contracts.SourceCatalogFallback
import me.manga.kira.sources.contracts.SourceCatalogManifestResult
import me.manga.kira.sources.contracts.SourceConfigValidator
import me.manga.kira.sources.contracts.SourceSyncStatus
import me.manga.kira.sources.contracts.UpdateState
import me.manga.kira.sources.contracts.ValidationResult
import me.manga.kira.sources.contracts.model.SourceConfig
import me.manga.kira.sources.contracts.model.SourceConfigDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phase 3 OTA v3 two-layer fail-closed per-source isolation, signed fallback, kill-switch
 * precedence, per-source anti-rollback floor, and corrupt-manifest self-healing tests.
 */
class SourceCatalogV3IsolationTest {
    @Test
    fun failed_fetch_on_source_a_quarantines_only_source_a_while_siblings_b_and_c_activate() =
        runTest {
            val stored =
                storedCatalog(
                    10,
                    listOf(
                        entry("a", 1) to artifact("a", 1),
                        entry("b", 1) to artifact("b", 1),
                        entry("c", 1) to artifact("c", 1),
                    ),
                )
            val store = FakeCatalogStore(stored)
            val manifest =
                signedV3Manifest(
                    revision = 11,
                    entries = listOf(entry("a", 2), entry("b", 2), entry("c", 2)),
                    previousRevision = 10,
                )
            // Source "a" is missing from remote -> simulates HTTP 404 / fetch failure.
            val remote =
                FakeRemote(
                    SourceCatalogManifestResult.Modified(manifest),
                    mapOf("b" to artifact("b", 2), "c" to artifact("c", 2)),
                )
            val manager = manager(store, remote)

            assertIs<AppResult.Success<SourceConfigDocument>>(manager.refresh())
            assertEquals(11, manager.activeDocument().revision)
            assertEquals(listOf("a", "b", "c"), manager.activeDocument().sources.map { it.api })
            val byApi =
                manager.diagnostics.value.activeSources
                    .associateBy { it.api }
            assertEquals(1L, byApi.getValue("a").sourceRevision)
            assertEquals(SourceSyncStatus.REJECTED, byApi.getValue("a").syncStatus)
            assertNotNull(byApi.getValue("a").syncDetail)
            assertEquals(2L, byApi.getValue("b").sourceRevision)
            assertEquals(SourceSyncStatus.UP_TO_DATE, byApi.getValue("b").syncStatus)
            assertEquals(2L, byApi.getValue("c").sourceRevision)
            assertEquals(SourceSyncStatus.UP_TO_DATE, byApi.getValue("c").syncStatus)
        }

    @Test
    fun bad_signature_or_validation_failure_on_source_a_isolates_source_a_and_activates_siblings() =
        runTest {
            val stored =
                storedCatalog(
                    10,
                    listOf(
                        entry("a", 1) to artifact("a", 1),
                        entry("b", 1) to artifact("b", 1),
                    ),
                )
            val store = FakeCatalogStore(stored)
            val manifest =
                signedV3Manifest(
                    revision = 11,
                    entries = listOf(entry("a", 2), entry("b", 2)),
                    previousRevision = 10,
                )
            val remote =
                FakeRemote(
                    SourceCatalogManifestResult.Modified(manifest),
                    mapOf("a" to artifact("a", 2), "b" to artifact("b", 2)),
                )
            val rejectingAValidator =
                object : SourceConfigValidator {
                    override fun validate(document: SourceConfigDocument): ValidationResult = ValidationResult.OK

                    override fun validateSingleSource(source: SourceConfig): ValidationResult =
                        if (source.api == "a" && source.siteState == "WORKING") {
                            ValidationResult.failed(listOf("bad selector in source a"))
                        } else {
                            ValidationResult.OK
                        }
                }
            val manager = IncrementalSourceCatalogManager(store, FakeCatalogVerifier, rejectingAValidator, remote)

            assertIs<AppResult.Success<SourceConfigDocument>>(manager.refresh())
            val byApi =
                manager.diagnostics.value.activeSources
                    .associateBy { it.api }
            assertEquals(1L, byApi.getValue("a").sourceRevision)
            assertEquals(SourceSyncStatus.REJECTED, byApi.getValue("a").syncStatus)
            assertTrue(
                byApi
                    .getValue("a")
                    .syncDetail
                    .orEmpty()
                    .contains("bad selector"),
            )
            assertEquals(2L, byApi.getValue("b").sourceRevision)
            assertEquals(SourceSyncStatus.UP_TO_DATE, byApi.getValue("b").syncStatus)
        }

    @Test
    fun per_source_anti_rollback_rejects_downgraded_source_a_while_upgrading_sibling_b() =
        runTest {
            val stored =
                storedCatalog(
                    10,
                    listOf(
                        entry("a", 3) to artifact("a", 3),
                        entry("b", 1) to artifact("b", 1),
                    ),
                )
            val store = FakeCatalogStore(stored)
            val manifest =
                signedV3Manifest(
                    revision = 11,
                    entries = listOf(entry("a", 2), entry("b", 2)),
                    previousRevision = 10,
                )
            val remote =
                FakeRemote(
                    SourceCatalogManifestResult.Modified(manifest),
                    mapOf("a" to artifact("a", 2), "b" to artifact("b", 2)),
                )
            val manager = manager(store, remote)

            assertIs<AppResult.Success<SourceConfigDocument>>(manager.refresh())
            assertEquals(listOf("b"), remote.fetchedApis)
            val byApi =
                manager.diagnostics.value.activeSources
                    .associateBy { it.api }
            assertEquals(3L, byApi.getValue("a").sourceRevision)
            assertEquals(SourceSyncStatus.REJECTED, byApi.getValue("a").syncStatus)
            assertEquals(2L, byApi.getValue("b").sourceRevision)
            assertEquals(SourceSyncStatus.UP_TO_DATE, byApi.getValue("b").syncStatus)
        }

    @Test
    fun incompatible_entry_activates_signed_fallback_when_available_else_keeps_previous() =
        runTest {
            val stored =
                storedCatalog(
                    10,
                    listOf(
                        entry("a", 1) to artifact("a", 1),
                        entry("b", 1) to artifact("b", 1),
                    ),
                )
            val store = FakeCatalogStore(stored)
            val fallbackA =
                SourceCatalogFallback(
                    sourceRevision = 2,
                    minEngineVersion = 1,
                    checksum = checksum(2),
                    sourceSigningKeyId = "test-key",
                    sourceSignature = "signature",
                )
            val entryA =
                entry("a", 3).copy(
                    minEngineVersion = 99,
                    requiredCapabilities = listOf("future:cap"),
                    fallback = fallbackA,
                )
            val entryB =
                entry("b", 2).copy(
                    minEngineVersion = 99,
                    requiredCapabilities = listOf("future:cap"),
                    fallback = null,
                )
            val manifest = signedV3Manifest(11, listOf(entryA, entryB), previousRevision = 10)
            val remote =
                FakeRemote(
                    SourceCatalogManifestResult.Modified(manifest),
                    mapOf("a" to artifact("a", 2)),
                )
            val manager = manager(store, remote)

            assertIs<AppResult.Success<SourceConfigDocument>>(manager.refresh())
            assertEquals(listOf("a"), remote.fetchedApis)
            val byApi =
                manager.diagnostics.value.activeSources
                    .associateBy { it.api }
            assertEquals(2L, byApi.getValue("a").sourceRevision)
            assertEquals(SourceSyncStatus.FALLBACK_ACTIVE, byApi.getValue("a").syncStatus)
            assertEquals(1L, byApi.getValue("b").sourceRevision)
            assertEquals(SourceSyncStatus.INCOMPATIBLE_KEPT_PREVIOUS, byApi.getValue("b").syncStatus)
        }

    @Test
    fun manifest_kill_switch_applies_unconditionally_even_when_sibling_active_source_fails_fetch() =
        runTest {
            val stored =
                storedCatalog(
                    10,
                    listOf(
                        entry("a", 1) to artifact("a", 1),
                        entry("killed", 1) to artifact("killed", 1),
                        entry("tombstoned", 1) to artifact("tombstoned", 1),
                    ),
                )
            val store = FakeCatalogStore(stored)
            val manifest =
                signedV3Manifest(
                    revision = 11,
                    entries = listOf(entry("a", 2), entry("killed", 1, lifecycle = "disabled")),
                    previousRevision = 10,
                    removedApis = listOf("tombstoned"),
                )
            // Active source "a" fails fetch (not in map), yet kill-switches for "killed" & "tombstoned" MUST apply!
            val remote = FakeRemote(SourceCatalogManifestResult.Modified(manifest))
            val manager = manager(store, remote)

            assertIs<AppResult.Success<SourceConfigDocument>>(manager.refresh())
            assertEquals(11, manager.activeDocument().revision)
            assertEquals(listOf("a"), manager.activeDocument().sources.map { it.api })
            assertEquals(1, manager.diagnostics.value.inactiveSourceCount)
            assertEquals(1, manager.diagnostics.value.removedSourceCount)
            val sourceA =
                manager.diagnostics.value.activeSources
                    .single()
            assertEquals(1L, sourceA.sourceRevision)
            assertEquals(SourceSyncStatus.REJECTED, sourceA.syncStatus)
        }

    @Test
    fun corrupt_missing_cached_manifest_self_heals_on_valid_chain_advancement_and_rejects_broken_chain() =
        runTest {
            val storeBroken = FakeCatalogStore(active = null, floor = SourceCatalogAcceptanceFloor(20, checksum(20)))
            val brokenRemote =
                FakeRemote(
                    SourceCatalogManifestResult.Modified(
                        signedV3Manifest(21, listOf(entry("a", 3)), previousRevision = 19),
                    ),
                    mapOf("a" to artifact("a", 3)),
                )
            val brokenManager = manager(storeBroken, brokenRemote)
            assertIs<AppResult.Success<SourceConfigDocument>>(brokenManager.refresh())
            assertEquals(BUNDLED_REVISION, brokenManager.activeDocument().revision)
            assertEquals(0, storeBroken.activationCount)

            val storeHeal = FakeCatalogStore(active = null, floor = SourceCatalogAcceptanceFloor(20, checksum(20)))
            val healRemote =
                FakeRemote(
                    SourceCatalogManifestResult.Modified(
                        signedV3Manifest(21, listOf(entry("a", 3)), previousRevision = 20),
                    ),
                    mapOf("a" to artifact("a", 3)),
                )
            val healManager = manager(storeHeal, healRemote)
            assertIs<AppResult.Success<SourceConfigDocument>>(healManager.refresh())
            assertEquals(21, healManager.activeDocument().revision)
            assertEquals(1, storeHeal.activationCount)
            assertEquals(UpdateState.Origin.REMOTE, healManager.diagnostics.value.origin)
            assertEquals(listOf("a"), healManager.activeDocument().sources.map { it.api })
        }

    @Test
    fun cold_restart_preserves_rejected_kept_previous_without_reverting_to_bundled() =
        runTest {
            val stored =
                storedCatalog(
                    10,
                    listOf(
                        entry("a", 1).copy(sourceSignature = "sig-a-rev1") to artifact("a", 1),
                        entry("b", 1).copy(sourceSignature = "sig-b-rev1") to artifact("b", 1),
                    ),
                )
            val store = FakeCatalogStore(stored)
            val manifest =
                signedV3Manifest(
                    revision = 11,
                    entries =
                        listOf(
                            entry("a", 2).copy(sourceSignature = "sig-a-rev2"),
                            entry("b", 2).copy(sourceSignature = "sig-b-rev2"),
                        ),
                    previousRevision = 10,
                )
            val strictVerifier =
                strictSignatureVerifier(
                    mapOf(
                        ("a" to 1L) to "sig-a-rev1",
                        ("b" to 1L) to "sig-b-rev1",
                        ("b" to 2L) to "sig-b-rev2",
                    ),
                )
            val remote = FakeRemote(SourceCatalogManifestResult.Modified(manifest), mapOf("b" to artifact("b", 2)))
            val first = IncrementalSourceCatalogManager(store, strictVerifier, SchemaOnlyValidator, remote)
            assertIs<AppResult.Success<SourceConfigDocument>>(first.refresh())

            val restarted =
                IncrementalSourceCatalogManager(
                    store,
                    strictVerifier,
                    SchemaOnlyValidator,
                    FakeRemote(SourceCatalogManifestResult.Unavailable),
                )
            assertIs<AppResult.Success<SourceConfigDocument>>(restarted.restoreLocalSelection())
            assertEquals(11L, restarted.activeDocument().revision)
            assertEquals(UpdateState.Origin.CACHE, restarted.diagnostics.value.origin)
            val byApi =
                restarted.diagnostics.value.activeSources
                    .associateBy { it.api }
            assertEquals(1L, byApi.getValue("a").sourceRevision)
            assertEquals(2L, byApi.getValue("b").sourceRevision)
        }

    @Test
    fun cold_restart_preserves_incompatible_kept_previous_and_omits_brand_new_incompatible_source() =
        runTest {
            val stored =
                storedCatalog(
                    10,
                    listOf(
                        entry("a", 1).copy(sourceSignature = "sig-a-rev1") to artifact("a", 1),
                        entry("b", 1).copy(sourceSignature = "sig-b-rev1") to artifact("b", 1),
                    ),
                )
            val store = FakeCatalogStore(stored)
            val manifest =
                signedV3Manifest(
                    revision = 11,
                    entries =
                        listOf(
                            entry("a", 2).copy(sourceSignature = "sig-a-rev2"),
                            entry("b", 2).copy(
                                minEngineVersion = 99,
                                requiredCapabilities = listOf("future:cap"),
                                fallback = null,
                                sourceSignature = "sig-b-rev2",
                            ),
                            entry("brand_new", 1).copy(
                                minEngineVersion = 99,
                                requiredCapabilities = listOf("future:cap"),
                                fallback = null,
                                sourceSignature = "sig-new-rev1",
                            ),
                        ),
                    previousRevision = 10,
                )
            val strictVerifier =
                strictSignatureVerifier(
                    mapOf(
                        ("a" to 1L) to "sig-a-rev1",
                        ("a" to 2L) to "sig-a-rev2",
                        ("b" to 1L) to "sig-b-rev1",
                    ),
                )
            val remote = FakeRemote(SourceCatalogManifestResult.Modified(manifest), mapOf("a" to artifact("a", 2)))
            val first = IncrementalSourceCatalogManager(store, strictVerifier, SchemaOnlyValidator, remote)
            assertIs<AppResult.Success<SourceConfigDocument>>(first.refresh())

            val restarted =
                IncrementalSourceCatalogManager(
                    store,
                    strictVerifier,
                    SchemaOnlyValidator,
                    FakeRemote(SourceCatalogManifestResult.Unavailable),
                )
            assertIs<AppResult.Success<SourceConfigDocument>>(restarted.restoreLocalSelection())
            assertEquals(11L, restarted.activeDocument().revision)
            assertEquals(UpdateState.Origin.CACHE, restarted.diagnostics.value.origin)
            assertEquals(listOf("a", "b"), restarted.activeDocument().sources.map { it.api })
            val byApi =
                restarted.diagnostics.value.activeSources
                    .associateBy { it.api }
            assertEquals(2L, byApi.getValue("a").sourceRevision)
            assertEquals(1L, byApi.getValue("b").sourceRevision)
        }

    @Test
    fun cold_restart_keeps_killed_and_removed_sources_disabled_even_when_sibling_failed_fetch() =
        runTest {
            val stored =
                storedCatalog(
                    10,
                    listOf(
                        entry("a", 1).copy(sourceSignature = "sig-a-rev1") to artifact("a", 1),
                        entry("killed", 1).copy(sourceSignature = "sig-k-rev1") to artifact("killed", 1),
                        entry("tombstoned", 1).copy(sourceSignature = "sig-t-rev1") to artifact("tombstoned", 1),
                    ),
                )
            val store = FakeCatalogStore(stored)
            val manifest =
                signedV3Manifest(
                    revision = 11,
                    entries =
                        listOf(
                            entry("a", 2).copy(sourceSignature = "sig-a-rev2"),
                            entry("killed", 1, lifecycle = "disabled").copy(sourceSignature = "sig-k-rev1"),
                        ),
                    previousRevision = 10,
                    removedApis = listOf("tombstoned"),
                )
            val strictVerifier =
                strictSignatureVerifier(
                    mapOf(
                        ("a" to 1L) to "sig-a-rev1",
                        ("killed" to 1L) to "sig-k-rev1",
                        ("tombstoned" to 1L) to "sig-t-rev1",
                    ),
                )
            val first =
                IncrementalSourceCatalogManager(
                    store,
                    strictVerifier,
                    SchemaOnlyValidator,
                    FakeRemote(SourceCatalogManifestResult.Modified(manifest)),
                )
            assertIs<AppResult.Success<SourceConfigDocument>>(first.refresh())

            val restarted =
                IncrementalSourceCatalogManager(
                    store,
                    strictVerifier,
                    SchemaOnlyValidator,
                    FakeRemote(SourceCatalogManifestResult.Unavailable),
                )
            assertIs<AppResult.Success<SourceConfigDocument>>(restarted.restoreLocalSelection())
            assertEquals(11L, restarted.activeDocument().revision)
            assertEquals(UpdateState.Origin.CACHE, restarted.diagnostics.value.origin)
            assertEquals(listOf("a"), restarted.activeDocument().sources.map { it.api })
            assertEquals(1, restarted.diagnostics.value.inactiveSourceCount)
            assertEquals(1, restarted.diagnostics.value.removedSourceCount)
        }

    @Test
    fun transient_source_fetch_failure_recovers_on_next_refresh_even_when_manifest_returns_304() =
        runTest {
            val stored =
                storedCatalog(
                    10,
                    listOf(
                        entry("a", 1) to artifact("a", 1),
                        entry("b", 1) to artifact("b", 1),
                    ),
                )
            val store = FakeCatalogStore(stored)
            val manifest11 =
                signedV3Manifest(
                    revision = 11,
                    entries = listOf(entry("a", 2), entry("b", 2)),
                    previousRevision = 10,
                )
            val artifacts = mutableMapOf("b" to artifact("b", 2))
            val remote = FakeRemote(SourceCatalogManifestResult.Modified(manifest11), artifacts)
            val manager = manager(store, remote)

            // First refresh: "a" fails fetch transiently while "b" activates on manifest rev 11.
            assertIs<AppResult.Success<SourceConfigDocument>>(manager.refresh())
            val firstA =
                manager.diagnostics.value.activeSources
                    .first { it.api == "a" }
            assertEquals(1L, firstA.sourceRevision)
            assertEquals(SourceSyncStatus.REJECTED, firstA.syncStatus)
            assertNotNull(manager.diagnostics.value.lastSyncError)

            // Server stays on manifest rev 11 (304 NotModified), and "a" artifact is now reachable!
            remote.manifestResult = SourceCatalogManifestResult.NotModified
            artifacts["a"] = artifact("a", 2)
            assertIs<AppResult.Success<SourceConfigDocument>>(manager.refresh())
            val byApi =
                manager.diagnostics.value.activeSources
                    .associateBy { it.api }
            assertEquals(2L, byApi.getValue("a").sourceRevision)
            assertEquals(SourceSyncStatus.UP_TO_DATE, byApi.getValue("a").syncStatus)
            assertEquals(2L, byApi.getValue("b").sourceRevision)
            assertEquals(null, manager.diagnostics.value.lastSyncError)
        }

    private fun strictSignatureVerifier(expectedSignatures: Map<Pair<String, Long>, String>) =
        object : me.manga.kira.sources.contracts.SourceCatalogSignatureVerifier {
            override fun verifyManifest(manifest: SignedSourceCatalogManifest): Boolean = true

            override fun verifySource(
                entry: SourceCatalogEntry,
                artifact: me.manga.kira.sources.contracts.SourceRevisionArtifact,
            ): Boolean =
                entry.api == artifact.api &&
                    entry.sourceRevision == artifact.sourceRevision &&
                    entry.checksum == artifact.checksum &&
                    expectedSignatures[entry.api to entry.sourceRevision] == entry.sourceSignature
        }

    private fun signedV3Manifest(
        revision: Long,
        entries: List<SourceCatalogEntry>,
        previousRevision: Long? = null,
        removedApis: List<String> = emptyList(),
    ): SignedSourceCatalogManifest {
        val sources = entries.mapIndexed { index, entry -> v3EntryJson(entry.copy(order = index)) }.joinToString(",")
        val removed = removedApis.joinToString(",") { """{"api":"$it","lifecycle":"removed"}""" }
        val payload =
            """{"schemaVersion":2,"sourceSchemaVersion":1,"catalogRevision":$revision,""" +
                """"generatedAt":"2026-07-23T00:00:00Z","sources":[$sources],""" +
                """"removedSources":[$removed],"futureField":true}"""
        return SignedSourceCatalogManifest(
            payload,
            ConfigSignatureMetadata(
                format = "kira-source-catalog-manifest-v1",
                algorithm = "Ed25519",
                keyId = "test-key",
                signatureBase64 = "signature",
                revision = revision,
                checksum = checksum(revision),
                createdAt = "2026-07-23T00:00:00Z",
                previousRevision = previousRevision,
                previousChecksum = previousRevision?.let(::checksum),
            ),
        )
    }

    private fun v3EntryJson(entry: SourceCatalogEntry): String {
        val caps = entry.requiredCapabilities.joinToString(",") { "\"$it\"" }
        val fb =
            entry.fallback
                ?.let {
                    ""","fallback":{"sourceRevision":${it.sourceRevision},""" +
                        """"minEngineVersion":${it.minEngineVersion},""" +
                        """"checksum":"${it.checksum}","sourceSigningKeyId":"${it.sourceSigningKeyId}",""" +
                        """"sourceSignature":"${it.sourceSignature}"}"""
                }.orEmpty()
        return """{"api":"${entry.api}","sourceRevision":${entry.sourceRevision},"checksum":"${entry.checksum}",""" +
            """"order":${entry.order},"lifecycle":"${entry.lifecycle}","engine":"${entry.engine}",""" +
            """"sourceSigningKeyId":"${entry.sourceSigningKeyId}","sourceSignature":"${entry.sourceSignature}",""" +
            """"minEngineVersion":${entry.minEngineVersion},"requiredCapabilities":[$caps]$fb}"""
    }
}

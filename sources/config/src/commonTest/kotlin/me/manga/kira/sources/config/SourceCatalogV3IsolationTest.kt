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

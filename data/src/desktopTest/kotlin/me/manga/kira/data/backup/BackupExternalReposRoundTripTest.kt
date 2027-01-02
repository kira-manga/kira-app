@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("MagicNumber")

package me.manga.kira.data.backup

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.backup.model.BackupExternalRepo
import me.manga.kira.data.backup.model.BackupFile
import me.manga.kira.data.repository.progress.ProgressRuntimeFixture
import me.manga.kira.data.sources.RoomExternalRepoStore
import me.manga.kira.domain.model.backup.BackupExportResult
import me.manga.kira.domain.model.backup.BackupScope
import me.manga.kira.platform.backup.BackupZipWriter
import me.manga.kira.sources.contracts.ExternalRepoRecord
import me.manga.kira.sources.contracts.OpenSourceNamespace
import okio.Buffer
import okio.Path.Companion.toPath
import okio.openZip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies Room v19 backup export and restore of external JSON repositories:
 * 1. Export serializes ONLY metadata (`url`, `name`, `isEnabled`, `addedAtEpochMs`) and never raw
 *    `lastGoodPayloadJson`.
 * 2. Restore validates and normalizes URLs, computes canonical `repoId`, restores missing repos,
 *    and preserves `lastGoodPayloadJson`/`etag` on already-installed repos.
 * 3. Crafted archives containing HTTP, localhost, IP-literal, or malformed repo URLs are skipped
 *    silently without aborting backup restore.
 */
class BackupExternalReposRoundTripTest {
    @Test
    fun externalReposExportMetadataOnlyAndRestoreIntoCleanRoomDatabase() =
        runTest {
            ProgressRuntimeFixture().use { sourceRuntime ->
                ProgressRuntimeFixture().use { targetRuntime ->
                    val files = BackupTestFileSystem("external-repos-roundtrip")
                    try {
                        val sourceStore = RoomExternalRepoStore(sourceRuntime.db.externalSourceRepoDao())
                        val targetStore = RoomExternalRepoStore(targetRuntime.db.externalSourceRepoDao())
                        val fixture = seedRoundTripRepos(sourceStore, targetStore)

                        val sourceRepo =
                            backupTestRepository(
                                db = sourceRuntime.db,
                                files = files,
                                mergeWriter = BackupMergeWriter(sourceRuntime.owners, sourceRuntime.legacySettings),
                                externalRepoStore = sourceStore,
                            )
                        val exported =
                            assertIs<AppResult.Success<BackupExportResult>>(
                                sourceRepo.exportBackup(BackupScope.FullLibrary, includeDownloads = false),
                            )
                        val archivePath = exported.value.archivePath
                        assertExportedManifestMetadataOnly(files.readManifestJson(archivePath))

                        val targetRepo =
                            backupTestRepository(
                                db = targetRuntime.db,
                                files = files,
                                mergeWriter = BackupMergeWriter(targetRuntime.owners, targetRuntime.legacySettings),
                                externalRepoStore = targetStore,
                            )
                        assertIs<AppResult.Success<*>>(targetRepo.importBackup(archivePath))
                        assertRestoredRepos(targetStore, fixture)
                    } finally {
                        files.cleanUp()
                    }
                }
            }
        }

    private suspend fun seedRoundTripRepos(
        sourceStore: RoomExternalRepoStore,
        targetStore: RoomExternalRepoStore,
    ): RoundTripFixture {
        val urlA = "https://community.example.org/repos/arabic.json"
        val urlB = "https://mirror.example.net/kira/single.json"
        val repoIdA = OpenSourceNamespace.repoIdForUrl(urlA)
        val repoIdB = OpenSourceNamespace.repoIdForUrl(urlB)
        val existingPayload = """{"kind":"kira-source-repo","preserved":true}"""

        sourceStore.upsert(
            ExternalRepoRecord(
                repoId = repoIdA,
                url = urlA,
                name = "Arabic Community",
                isEnabled = true,
                etag = "\"etag-a\"",
                lastGoodPayloadJson = """{"kind":"kira-source-repo","secret":"do-not-export"}""",
                lastGoodChecksum = "a".repeat(64),
                sourceCount = 5,
                addedAtEpochMillis = 1_700_000_111L,
            ),
        )
        sourceStore.upsert(
            ExternalRepoRecord(
                repoId = repoIdB,
                url = urlB,
                name = "Disabled Mirror",
                isEnabled = false,
                addedAtEpochMillis = 1_700_000_222L,
            ),
        )
        targetStore.upsert(
            ExternalRepoRecord(
                repoId = repoIdA,
                url = urlA,
                name = "Existing Local Arabic",
                isEnabled = true,
                etag = "\"local-etag\"",
                lastGoodPayloadJson = existingPayload,
                sourceCount = 9,
                addedAtEpochMillis = 1_600_000_000L,
            ),
        )
        return RoundTripFixture(repoIdA, repoIdB, urlB, existingPayload)
    }

    private fun assertExportedManifestMetadataOnly(manifestJson: String) {
        assertFalse("do-not-export" in manifestJson)
        assertFalse("lastGoodPayloadJson" in manifestJson)
        val rootObj = Json.parseToJsonElement(manifestJson).jsonObject
        val dbVersion =
            rootObj
                .getValue("dbVersion")
                .jsonPrimitive
                .content
                .toInt()
        assertEquals(BACKUP_DB_VERSION, dbVersion)
        assertEquals(2, rootObj.getValue("externalRepos").jsonArray.size)
    }

    private suspend fun assertRestoredRepos(
        targetStore: RoomExternalRepoStore,
        fixture: RoundTripFixture,
    ) {
        val restoredA = assertNotNull(targetStore.getById(fixture.repoIdA))
        assertEquals("Existing Local Arabic", restoredA.name)
        assertEquals(fixture.existingPayload, restoredA.lastGoodPayloadJson)
        assertEquals("\"local-etag\"", restoredA.etag)
        assertEquals(9, restoredA.sourceCount)

        val restoredB = assertNotNull(targetStore.getById(fixture.repoIdB))
        assertEquals(fixture.urlB, restoredB.url)
        assertEquals("Disabled Mirror", restoredB.name)
        assertFalse(restoredB.isEnabled)
        assertEquals(1_700_000_222L, restoredB.addedAtEpochMillis)
        assertNull(restoredB.lastGoodPayloadJson)
    }

    private data class RoundTripFixture(
        val repoIdA: String,
        val repoIdB: String,
        val urlB: String,
        val existingPayload: String,
    )

    @Test
    fun craftedBackupWithInvalidHttpOrPrivateRepoUrlsSkipsBadEntriesSafely() =
        runTest {
            ProgressRuntimeFixture().use { runtime ->
                val files = BackupTestFileSystem("external-repos-invalid-urls")
                try {
                    val store = RoomExternalRepoStore(runtime.db.externalSourceRepoDao())
                    val validUrl = "https://Valid.Example.Org:443/repo.json"
                    val canonicalValidUrl = assertNotNull(OpenSourceNamespace.normalizeRepoUrl(validUrl))
                    val validRepoId = OpenSourceNamespace.repoIdForUrl(canonicalValidUrl)

                    val crafted =
                        BackupFile(
                            formatVersion = BACKUP_FORMAT_VERSION,
                            dbVersion = BACKUP_DB_VERSION,
                            externalRepos =
                                listOf(
                                    BackupExternalRepo(url = "http://insecure.example.org/repo.json", name = "HTTP"),
                                    BackupExternalRepo(url = "https://127.0.0.1/repo.json", name = "Loopback IP"),
                                    BackupExternalRepo(url = "https://localhost/repo.json", name = "Localhost"),
                                    BackupExternalRepo(url = "https://intranet.local/repo.json", name = "Local TLD"),
                                    BackupExternalRepo(url = "javascript:alert(1)", name = "XSS"),
                                    BackupExternalRepo(url = "   ", name = "Blank"),
                                    BackupExternalRepo(
                                        url = validUrl,
                                        name = "Valid Repo",
                                        isEnabled = true,
                                        addedAtEpochMs = 5_555L,
                                    ),
                                    // Duplicate under different casing/default port must be deduplicated cleanly.
                                    BackupExternalRepo(
                                        url = "https://valid.example.org/repo.json",
                                        name = "Duplicate Valid Repo",
                                        isEnabled = false,
                                        addedAtEpochMs = 9_999L,
                                    ),
                                ),
                        )
                    val archivePath = files.writeArchive("crafted.zip", crafted)
                    val repo =
                        backupTestRepository(
                            db = runtime.db,
                            files = files,
                            mergeWriter = BackupMergeWriter(runtime.owners, runtime.legacySettings),
                            externalRepoStore = store,
                        )

                    assertIs<AppResult.Success<*>>(repo.importBackup(archivePath))
                    val allRepos = store.listAll()
                    assertEquals(1, allRepos.size)
                    val kept = allRepos.single()
                    assertEquals(validRepoId, kept.repoId)
                    assertEquals(canonicalValidUrl, kept.url)
                    assertEquals("Valid Repo", kept.name)
                    assertTrue(kept.isEnabled)
                    assertEquals(5_555L, kept.addedAtEpochMillis)
                } finally {
                    files.cleanUp()
                }
            }
        }

    private fun BackupTestFileSystem.writeArchive(
        fileName: String,
        document: BackupFile,
    ): String {
        val archive = Buffer()
        BackupZipWriter(archive).apply {
            writeEntryBytes(BACKUP_JSON_ENTRY, backupJson.encodeToString(document).encodeToByteArray())
            finish()
        }
        fileSystem().createDirectories(cacheDir)
        val path = cacheDir / fileName
        fileSystem().write(path) { writeAll(archive) }
        return path.toString()
    }

    private fun BackupTestFileSystem.readManifestJson(archivePath: String): String =
        fileSystem().openZip(archivePath.toPath()).use { zip ->
            zip.read("/$BACKUP_JSON_ENTRY".toPath()) { readUtf8() }
        }
}

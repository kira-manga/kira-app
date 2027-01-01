@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("MagicNumber")

package me.manga.kira.data.backup

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.backup.model.BackupFile
import me.manga.kira.data.identity.SourceIdentityDescriptor
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.data.repository.progress.ProgressRuntimeFixture
import me.manga.kira.domain.model.backup.BackupScope
import me.manga.kira.domain.model.identity.ChapterLocator
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.platform.backup.BackupZipWriter
import okio.Buffer
import okio.Path.Companion.toPath
import okio.openZip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Proves `1.0.7` <-> `v18` backup round-trip compatibility:
 * 1. A `1.0.7` archive (no `canonicalKey` fields) with Team X on `olympustaff.com` imports cleanly
 *    onto a `v18` database already running `fareeqx.com` with zero duplicate rows.
 * 2. A `v18` export reconstructs live full URLs (`fareeqx.com`) into `url`/`mangaUrl`/`chapterUrl`
 *    alongside additive `canonicalKey` fields that `1.0.7` safely ignores (`ignoreUnknownKeys`).
 */
class BackupRoundTripV18Test {
    @Test
    fun backup107WithOldDomainImportsCleanlyIntoV18AndExportsReconstructedUrls() =
        runTest {
            ProgressRuntimeFixture().use { runtime ->
                val files = BackupTestFileSystem("roundtrip-v18")
                try {
                    runtime.identities.set(
                        SourceIdentityDescriptor(
                            api = "Team X",
                            baseUrl = "https://fareeqx.com",
                            previousHosts = listOf("olympustaff.com"),
                        ),
                    )
                    val existing =
                        runtime.parent(
                            SavedMangaEntity(
                                api = "Team X",
                                language = "(AR)",
                                url = "https://fareeqx.com/series/foo",
                                imageUrl = "https://fareeqx.com/cover.jpg",
                                title = "Foo",
                                description = "desc",
                                status = "ongoing",
                                rating = "5",
                                genres = listOf("Action"),
                                savedTimestamp = 100L,
                                lastOpenTimestamp = 200L,
                                canonicalKey = "/series/foo",
                                coverRef = "https://fareeqx.com/cover.jpg",
                            ),
                        )
                    runtime.chapter(
                        SavedChapterEntity(
                            mangaId = existing.id,
                            name = "Ch 1",
                            number = "1",
                            url = "https://fareeqx.com/series/foo/ch-1",
                            date = null,
                            isRead = false,
                            isBookmarked = false,
                            canonicalKey = "/series/foo/ch-1",
                        ),
                    )

                    val legacy107Json =
                        """
                        {
                          "formatVersion": 1,
                          "appVersion": "1.0.7",
                          "platform": "android",
                          "exportedAtEpochMs": 1700000000000,
                          "mangas": [
                            {
                              "api": "Team X",
                              "language": "(AR)",
                              "url": "https://olympustaff.com/series/foo",
                              "imageUrl": "https://olympustaff.com/cover.jpg",
                              "title": "Foo",
                              "description": "desc",
                              "status": "ongoing",
                              "genres": ["Action"],
                              "savedTimestamp": 50,
                              "lastOpenTimestamp": 300,
                              "isLiked": true,
                              "isWatchingNow": true,
                              "chapters": [
                                {
                                  "name": "Ch 1",
                                  "number": "1",
                                  "url": "https://olympustaff.com/series/foo/ch-1",
                                  "isRead": true,
                                  "isBookmarked": true,
                                  "lastReadDate": 900,
                                  "resumePage": 6
                                },
                                {
                                  "name": "Ch 2",
                                  "number": "2",
                                  "url": "https://olympustaff.com/series/foo/ch-2",
                                  "isRead": false,
                                  "lastReadDate": 0
                                }
                              ]
                            }
                          ],
                          "history": [
                            {
                              "api": "Team X",
                              "language": "(AR)",
                              "mangaUrl": "https://olympustaff.com/series/foo",
                              "mangaTitle": "Foo",
                              "mangaImageUrl": "https://olympustaff.com/cover.jpg",
                              "chapterUrl": "https://olympustaff.com/series/foo/ch-1",
                              "chapterTitle": "1",
                              "lastReadDateEpochMs": 1700000000000,
                              "lastReadPage": 6,
                              "totalPages": 18
                            }
                          ]
                        }
                        """.trimIndent()

                    val archivePath = files.writeRawManifest(legacy107Json)
                    val repo = backupTestRepository(runtime.db, files, BackupMergeWriter(runtime.owners, runtime.legacySettings))
                    val imported = (repo.importBackup(archivePath) as AppResult.Success).value
                    assertEquals(0, imported.mangasAdded, "must merge into existing fareeqx.com row without duplicate")
                    assertEquals(1, imported.chaptersAdded, "only Ch 2 is new; Ch 1 merged via canonicalKey")
                    assertEquals(1, imported.historyMerged)

                    val savedMangas = runtime.db.backupDao().getAllSavedManga()
                    assertEquals(1, savedMangas.size)
                    val merged = savedMangas.single()
                    assertEquals(existing.id, merged.id)
                    assertTrue(merged.isLiked && merged.isWatchingNow)

                    val chapters =
                        runtime.db
                            .backupDao()
                            .getChaptersForManga(merged.id)
                            .associateBy { it.canonicalKey }
                    assertEquals(setOf("/series/foo/ch-1", "/series/foo/ch-2"), chapters.keys)
                    assertTrue(assertNotNull(chapters["/series/foo/ch-1"]).isRead)
                    assertTrue(assertNotNull(chapters["/series/foo/ch-1"]).isBookmarked)
                    val locator =
                        ChapterLocator(
                            WorkLocator("Team X", "https://fareeqx.com/series/foo"),
                            "https://fareeqx.com/series/foo/ch-1",
                        )
                    assertEquals(6, (runtime.native.readPosition(locator) as AppResult.Success).value)

                    val exported =
                        (repo.exportBackup(BackupScope.FullLibrary, includeDownloads = false) as AppResult.Success).value
                    val exportedJson = files.readManifestJson(exported.archivePath)
                    val rootObj = Json.parseToJsonElement(exportedJson).jsonObject
                    val mangasArr = rootObj.getValue("mangas").jsonArray
                    val mangaObj = mangasArr.single().jsonObject
                    assertEquals("https://fareeqx.com/series/foo", mangaObj.getValue("url").jsonPrimitive.content)
                    assertEquals("/series/foo", mangaObj.getValue("canonicalKey").jsonPrimitive.content)

                    // 1.0.7 parser with ignoreUnknownKeys=true decodes v18 export cleanly.
                    val legacyDecoder = Json { ignoreUnknownKeys = true }
                    val decoded = legacyDecoder.decodeFromString<BackupFile>(exportedJson)
                    assertEquals("https://fareeqx.com/series/foo", decoded.mangas.single().url)
                    assertEquals("https://fareeqx.com/series/foo", decoded.history.single().mangaUrl)
                } finally {
                    files.cleanUp()
                }
            }
        }

    private fun BackupTestFileSystem.writeRawManifest(json: String): String {
        val archive = Buffer()
        BackupZipWriter(archive).apply {
            writeEntryBytes(BACKUP_JSON_ENTRY, json.encodeToByteArray())
            finish()
        }
        fileSystem().createDirectories(cacheDir)
        val path = cacheDir / "legacy-107.zip"
        fileSystem().write(path) { writeAll(archive) }
        return path.toString()
    }

    private fun BackupTestFileSystem.readManifestJson(archivePath: String): String =
        fileSystem().openZip(archivePath.toPath()).use { zip ->
            zip.read("/$BACKUP_JSON_ENTRY".toPath()) { readUtf8() }
        }
}

@file:OptIn(kotlin.time.ExperimentalTime::class)

package me.manga.kira.data.backup

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.backup.model.BackupChapter
import me.manga.kira.data.backup.model.BackupFile
import me.manga.kira.data.backup.model.BackupHistoryItem
import me.manga.kira.data.backup.model.BackupManga
import me.manga.kira.data.repository.progress.ProgressRuntimeFixture
import me.manga.kira.platform.backup.BackupZipWriter
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class BackupMultiSourceAuditTest {
    @Test
    fun backupImportAllowsDistinctApisSharingSameUrlAndRejectsBlankHistoryApi() =
        runTest {
            ProgressRuntimeFixture().use { runtime ->
                val files = BackupTestFileSystem("multi-source-audit")
                try {
                    val repo =
                        backupTestRepository(
                            runtime.db,
                            files,
                            BackupMergeWriter(runtime.owners, runtime.legacySettings),
                        )
                    val sharedUrl = "https://shared.example.org/series/one"
                    val sharedChapterUrl = "https://shared.example.org/series/one/ch-1"
                    val multiSourceDoc =
                        BackupFile(
                            mangas =
                                listOf(
                                    BackupManga(
                                        api = "OfficialA",
                                        language = "en",
                                        url = sharedUrl,
                                        title = "Shared Official",
                                        chapters = listOf(BackupChapter(url = sharedChapterUrl, number = "1")),
                                    ),
                                    BackupManga(
                                        api = "ext:0123456789abcdef:mirror",
                                        language = "en",
                                        url = sharedUrl,
                                        title = "Shared External",
                                        chapters = listOf(BackupChapter(url = sharedChapterUrl, number = "1")),
                                    ),
                                ),
                            history =
                                listOf(
                                    BackupHistoryItem(
                                        api = "OfficialA",
                                        mangaUrl = sharedUrl,
                                        chapterUrl = sharedChapterUrl,
                                        lastReadDateEpochMs = 1_000L,
                                    ),
                                    BackupHistoryItem(
                                        api = "ext:0123456789abcdef:mirror",
                                        mangaUrl = sharedUrl,
                                        chapterUrl = sharedChapterUrl,
                                        lastReadDateEpochMs = 2_000L,
                                    ),
                                ),
                        )
                    val okArchive = files.writeArchive("multi.zip", multiSourceDoc)
                    val imported = assertIs<AppResult.Success<*>>(repo.importBackup(okArchive))
                    assertEquals(2, runtime.db.backupDao().getAllSavedManga().size)
                    assertEquals(2, runtime.db.backupDao().getAllHistoryOnce().size)
                    assertIs<AppResult.Success<*>>(imported)

                    val blankApiDoc =
                        BackupFile(
                            history =
                                listOf(
                                    BackupHistoryItem(
                                        api = "   ",
                                        mangaUrl = "https://shared.example.org/series/two",
                                        chapterUrl = "https://shared.example.org/series/two/ch-1",
                                    ),
                                ),
                        )
                    val badArchive = files.writeArchive("bad-history.zip", blankApiDoc)
                    assertIs<AppResult.Failure>(repo.importBackup(badArchive))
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
}

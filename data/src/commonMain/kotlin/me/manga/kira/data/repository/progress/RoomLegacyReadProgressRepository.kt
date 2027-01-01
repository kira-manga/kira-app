package me.manga.kira.data.repository.progress

import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.identity.ChapterLocator
import me.manga.kira.domain.model.progress.LegacyProgressCleanup
import me.manga.kira.domain.model.progress.LegacyProgressDisposition
import me.manga.kira.domain.model.progress.LegacyProgressPreparation
import me.manga.kira.domain.model.progress.LegacyProgressReconciliation
import me.manga.kira.domain.repository.LegacyReadProgressRepository

/**
 * Migrates any remaining legacy `ObservableSettings` page-index entry into durable
 * `reader_work_state` / `reader_chapter_state` without requiring the retired
 * `reader_legacy_cleanup` SQL table.
 */
class RoomLegacyReadProgressRepository(
    private val owners: ProgressOwnerTransactions,
    private val settings: LegacyProgressSettings,
) : LegacyReadProgressRepository {
    override suspend fun prepare(chapter: ChapterLocator): AppResult<LegacyProgressPreparation> =
        progressStorageResult {
            val captured =
                settings.capture(chapter.chapterUrl)
                    ?: return@progressStorageResult LegacyProgressPreparation(LegacyProgressDisposition.ABSENT)
            val decoded =
                captured.decode(chapter.chapterUrl)
                    ?: return@progressStorageResult LegacyProgressPreparation(LegacyProgressDisposition.RETAINED)
            val disposition =
                owners.write {
                    val resolved = resolveChapter(chapter)
                    val current = anchors.ensure(resolved)
                    if (current.pageIndex == null &&
                        current.workGeneration == 0L &&
                        current.chapterGeneration == 0L
                    ) {
                        requireProgress(
                            storage.progress.savePosition(current, decoded.pageIndex),
                            ProgressRejection.WRITE_COUNT,
                        )
                        LegacyProgressDisposition.COPIED
                    } else {
                        LegacyProgressDisposition.SUPERSEDED
                    }
                }
            val cleanup = settings.cleanup(captured)
            LegacyProgressPreparation(disposition, cleanup)
        }

    override suspend fun reconcile(): AppResult<LegacyProgressReconciliation> =
        AppResult.Success(LegacyProgressReconciliation(acknowledged = 0, conflicts = 0, deferred = 0))
}

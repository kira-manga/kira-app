package me.manga.kira.data.backup

import me.manga.kira.data.backup.model.BackupFile
import me.manga.kira.data.local.entity.HistoryItemD
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.data.repository.progress.LegacyProgressSettings
import me.manga.kira.data.repository.progress.ProgressOwnerTransactions
import me.manga.kira.domain.model.backup.BackupScope
import me.manga.kira.domain.model.backup.isValid

/**
 * Backup's owned Room boundary using host-independent canonical keys for v18 <-> 1.0.7 round-trips.
 * Exports reconstruct live full URLs via `SourceOriginResolver` alongside additive `canonicalKey`s;
 * imports canonicalize incoming 1.0.7 URLs so domain moves never create duplicates.
 */
class BackupMergeWriter(
    private val owners: ProgressOwnerTransactions,
    @Suppress("UnusedPrivateProperty")
    private val settings: LegacyProgressSettings,
) {
    internal suspend fun batch(
        document: BackupFile,
        admittedHistory: List<HistoryItemD> = document.history.map { it.toEntity(resolvedMangaId = null) },
    ): BackupImportBatch =
        owners.write {
            planBackupImport(document, identityProvider, admittedHistory)
        }

    internal suspend fun export(
        scope: BackupScope,
        shouldStop: () -> Boolean,
    ): List<BackupOwnedExport>? {
        requireBackup(scope.isValid, "backup_scope")
        return owners.write {
            val mangas = resolveExportMangas(scope)
            val historyByKey = resolveExportHistory(scope, mangas)
            buildExportList(mangas, historyByKey, shouldStop)
        }
    }

    internal suspend fun importGroup(
        batch: BackupImportBatch,
        group: BackupImportGroup,
    ): BackupOwnedMerge {
        requireBackup(group in batch.groups, "backup_unknown_group")
        return owners.write {
            mergeBackupPlan(planGroup(group))
        }
    }

    internal suspend fun checkDownloadOwner(
        manga: SavedMangaEntity,
        chapter: SavedChapterEntity,
    ) = owners.write {
        val currentManga = storage.savedCatalog.getMangaByCanonicalKey(manga.api, manga.canonicalKey)
        requireBackup(currentManga?.id == manga.id, "backup_download_work_changed")
        val currentChapter = storage.savedCatalog.getChapterByMangaAndCanonicalKey(manga.id, chapter.canonicalKey)
        requireBackup(
            currentChapter?.id == chapter.id && chapter.mangaId == manga.id,
            "backup_download_chapter_changed",
        )
    }
}

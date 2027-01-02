package me.manga.kira.data.backup

import me.manga.kira.core.identity.CanonicalUrlNormalizer
import me.manga.kira.data.backup.model.BackupFile
import me.manga.kira.data.backup.model.BackupHistoryItem
import me.manga.kira.data.backup.model.BackupManga
import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.identity.WorkKey
import me.manga.kira.data.local.entity.HistoryItemD
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.data.repository.progress.ProgressOwnerSession
import me.manga.kira.data.repository.progress.ResolvedProgressChapter
import me.manga.kira.data.repository.progress.ResolvedProgressWork
import me.manga.kira.domain.model.identity.ChapterLocator
import me.manga.kira.domain.model.identity.WorkLocator

internal class BackupOwnershipException(reason: String) : IllegalStateException(reason)

internal fun requireBackup(
    condition: Boolean,
    reason: String,
) {
    if (!condition) throw BackupOwnershipException(reason)
}

internal data class BackupImportBatch(
    val groups: List<BackupImportGroup>,
)

internal data class BackupImportGroup(
    val work: WorkLocator,
    val workKey: WorkKey,
    val manga: BackupManga? = null,
    val history: BackupHistoryItem? = null,
    val admittedHistory: HistoryItemD? = null,
)

internal data class BackupLocalGroup(
    val manga: SavedMangaEntity?,
    val chapters: List<SavedChapterEntity>,
    val history: HistoryItemD?,
)

internal data class BackupImportPlan(
    val group: BackupImportGroup,
    val work: ResolvedProgressWork,
    val local: BackupLocalGroup,
    val chapters: Map<ChapterLocator, ResolvedProgressChapter>,
)

internal fun resolveIncomingKey(
    api: String,
    rawUrl: String,
    explicitCanonicalKey: String?,
    provider: SourceIdentityProvider,
): String {
    val trimmedExplicit = explicitCanonicalKey?.trim().orEmpty()
    val validRelative = trimmedExplicit.startsWith("/") && '\u0000' !in trimmedExplicit
    return when {
        validRelative -> CanonicalUrlNormalizer.canonicalizeUrl(trimmedExplicit, baseUrl = "")
        trimmedExplicit.startsWith("abs:") && '\u0000' !in trimmedExplicit ->
            SourceCanonicalIdentity.canonicalKey(api, trimmedExplicit.removePrefix("abs:"), provider)
        else -> SourceCanonicalIdentity.canonicalKey(api, rawUrl, provider)
    }
}

internal fun planBackupImport(
    document: BackupFile,
    provider: SourceIdentityProvider,
    admittedHistory: List<HistoryItemD> = document.history.map { it.toEntity(resolvedMangaId = null) },
): BackupImportBatch {
    requireBackup(admittedHistory.size == document.history.size, "backup_history_admission")
    val groups = mutableListOf<BackupImportGroup>()
    val byKey = linkedMapOf<WorkKey, Int>()
    val packedEntries = mutableSetOf<String>()

    document.mangas.forEach { manga ->
        val work = WorkLocator(manga.api, manga.url)
        requireBackupWork(work)
        val key = WorkKey(manga.api, resolveIncomingKey(manga.api, manga.url, manga.canonicalKey, provider))
        requireBackup(key !in byKey, "backup_duplicate_work")
        validateIncomingChapters(manga, provider, packedEntries)
        byKey[key] = groups.size
        groups += BackupImportGroup(work = work, workKey = key, manga = manga)
    }

    document.history.zip(admittedHistory).forEach { (item, admitted) ->
        val work = WorkLocator(item.api, item.mangaUrl)
        requireBackupWork(work)
        requireBackup(item.lastReadPage >= 0 && item.totalPages >= 0, "backup_history_page")
        val key = WorkKey(item.api, resolveIncomingKey(item.api, item.mangaUrl, item.canonicalKey, provider))
        val existingIdx = byKey[key]
        if (existingIdx == null) {
            byKey[key] = groups.size
            groups += BackupImportGroup(work = work, workKey = key, history = item, admittedHistory = admitted)
        } else {
            val current = groups[existingIdx]
            requireBackup(current.history == null, "backup_duplicate_history")
            groups[existingIdx] = current.copy(history = item, admittedHistory = admitted)
        }
    }
    return BackupImportBatch(groups = groups)
}

private fun validateIncomingChapters(
    manga: BackupManga,
    provider: SourceIdentityProvider,
    packedEntries: MutableSet<String>,
) {
    val seenKeys = mutableSetOf<String>()
    manga.chapters.forEach { chapter ->
        requireBackupWork(WorkLocator(manga.api, chapter.url))
        val key = resolveIncomingKey(manga.api, chapter.url, chapter.canonicalKey, provider)
        requireBackup(seenKeys.add(key), "backup_duplicate_chapter")
        requireBackup(chapter.resumePage == null || chapter.resumePage >= 0, "backup_negative_page")
        chapter.downloadEntry?.let { entry ->
            requireBackup(entry.isNotBlank() && packedEntries.add(entry), "backup_duplicate_packed_entry")
        }
    }
}

internal fun requireBackupWork(work: WorkLocator) {
    requireBackup(work.api.isNotBlank() && work.url.isNotBlank(), "backup_invalid_identity")
}

internal suspend fun ProgressOwnerSession.planGroup(group: BackupImportGroup): BackupImportPlan {
    val manga = storage.savedCatalog.getMangaByCanonicalKey(group.workKey.sourceApi, group.workKey.canonicalKey)
    val work = resolveWork(group.work)
    val localChapters = manga?.let { storage.savedCatalog.getChaptersForManga(it.id) }.orEmpty()
    val localHistory =
        storage.savedCatalog.getHistoryByCanonicalKey(group.workKey.sourceApi, group.workKey.canonicalKey)
    val local = BackupLocalGroup(manga = manga, chapters = localChapters, history = localHistory)
    val chapterLocators = linkedSetOf<ChapterLocator>()
    group.manga?.chapters?.forEach { chapterLocators += ChapterLocator(group.work, it.url) }
    localChapters.forEach { chapterLocators += ChapterLocator(work.destination, it.url) }
    val resolvedChapters = chapterLocators.associateWith { resolveChapter(it) }
    return BackupImportPlan(group = group, work = work, local = local, chapters = resolvedChapters)
}

internal data class BackupOwnedMerge(
    val manga: SavedMangaEntity?,
    val mangaWasNew: Boolean,
    val chapters: Map<ChapterLocator, SavedChapterEntity>,
    val chaptersAdded: Int,
    val historyMerged: Int,
) {
    val chaptersMerged: Int get() = chapters.size - chaptersAdded
}

internal data class BackupOwnedExport(
    val manga: SavedMangaEntity?,
    val resolvedMangaUrl: String,
    val chapters: List<BackupExportChapter>,
    val history: HistoryItemD?,
    val resolvedHistoryMangaUrl: String?,
    val resolvedHistoryChapterUrl: String?,
)

internal data class BackupExportChapter(
    val row: SavedChapterEntity,
    val resolvedUrl: String,
    val pageIndex: Int?,
)

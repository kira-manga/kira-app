package me.manga.kira.data.backup

import me.manga.kira.data.backup.model.BackupChapter
import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceOriginResolver
import me.manga.kira.data.identity.WorkKey
import me.manga.kira.data.local.dao.BackupChapterUpdate
import me.manga.kira.data.local.dao.BackupMangaUpdate
import me.manga.kira.data.local.entity.HistoryItemD
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.data.repository.progress.ProgressOwnerSession
import me.manga.kira.domain.model.backup.BackupScope
import me.manga.kira.domain.model.identity.ChapterLocator
import me.manga.kira.domain.model.identity.WorkLocator

internal suspend fun ProgressOwnerSession.resolveExportMangas(scope: BackupScope): List<SavedMangaEntity> =
    when (scope) {
        BackupScope.FullLibrary -> storage.savedCatalog.getAllSavedManga()
        is BackupScope.Mangas -> {
            requireBackup(scope.keys.isNotEmpty(), "backup_empty_scope")
            val keys = scope.keys.map { WorkKey(it.work.api, canonicalKey(it.work.api, it.work.url)) }
            requireBackup(keys.distinct().size == keys.size, "backup_duplicate_scope")
            keys.map { key ->
                storage.savedCatalog.getMangaByCanonicalKey(key.sourceApi, key.canonicalKey)
                    ?: throw BackupOwnershipException("backup_scope_owner_missing")
            }
        }
        BackupScope.Invalid -> throw BackupOwnershipException("backup_scope")
    }

internal suspend fun ProgressOwnerSession.resolveExportHistory(
    scope: BackupScope,
    mangas: List<SavedMangaEntity>,
): Map<WorkKey, HistoryItemD> {
    val allHistory = storage.savedCatalog.getAllHistoryOnce()
    val selectedKeys = mangas.mapTo(mutableSetOf()) { WorkKey(it.api, it.canonicalKey) }
    val filtered =
        if (scope is BackupScope.FullLibrary) {
            allHistory
        } else {
            allHistory.filter { item -> WorkKey(item.api, item.canonicalKey) in selectedKeys }
        }
    return filtered
        .sortedBy { it.lastReadDate }
        .associateBy { WorkKey(it.api, it.canonicalKey) }
}

internal suspend fun ProgressOwnerSession.buildExportList(
    mangas: List<SavedMangaEntity>,
    historyByKey: Map<WorkKey, HistoryItemD>,
    shouldStop: () -> Boolean,
): List<BackupOwnedExport>? {
    val result = mutableListOf<BackupOwnedExport>()
    val consumedHistory = mutableSetOf<WorkKey>()
    var stopped = false
    for (manga in mangas) {
        if (shouldStop()) {
            stopped = true
            break
        }
        val key = WorkKey(manga.api, manga.canonicalKey)
        val history = historyByKey[key]?.also { consumedHistory += key }
        result += exportMangaSnapshot(manga, history)
    }
    if (!stopped) {
        for ((_, history) in historyByKey.filterKeys { it !in consumedHistory }) {
            if (shouldStop()) {
                stopped = true
                break
            }
            result += exportHistoryOnlySnapshot(history)
        }
    }
    return if (stopped) null else result
}

private suspend fun ProgressOwnerSession.exportMangaSnapshot(
    manga: SavedMangaEntity,
    history: HistoryItemD?,
): BackupOwnedExport {
    val descriptor = identityProvider.descriptorFor(manga.api)
    val liveMangaUrl = SourceOriginResolver.resolve(manga.url, manga.canonicalKey, descriptor)
    val chapters =
        storage.savedCatalog.getChaptersForManga(manga.id).map { row ->
            val liveChapterUrl = SourceOriginResolver.resolve(row.url, row.canonicalKey, descriptor)
            val page = readPosition(ChapterLocator(WorkLocator(manga.api, liveMangaUrl), liveChapterUrl))
            BackupExportChapter(row = row, resolvedUrl = liveChapterUrl, pageIndex = page)
        }
    val liveHistoryChapter =
        history?.let { h ->
            val chKey = SourceCanonicalIdentity.canonicalKey(h.api, h.chapterUrl, identityProvider)
            SourceOriginResolver.resolve(h.chapterUrl, chKey, descriptor)
        }
    return BackupOwnedExport(
        manga = manga,
        resolvedMangaUrl = liveMangaUrl,
        chapters = chapters,
        history = history,
        resolvedHistoryMangaUrl = history?.let { liveMangaUrl },
        resolvedHistoryChapterUrl = liveHistoryChapter,
    )
}

private fun ProgressOwnerSession.exportHistoryOnlySnapshot(history: HistoryItemD): BackupOwnedExport {
    val descriptor = identityProvider.descriptorFor(history.api)
    val liveMangaUrl = SourceOriginResolver.resolve(history.mangaUrl, history.canonicalKey, descriptor)
    val chKey = SourceCanonicalIdentity.canonicalKey(history.api, history.chapterUrl, identityProvider)
    val liveChapterUrl = SourceOriginResolver.resolve(history.chapterUrl, chKey, descriptor)
    return BackupOwnedExport(
        manga = null,
        resolvedMangaUrl = liveMangaUrl,
        chapters = emptyList(),
        history = history,
        resolvedHistoryMangaUrl = liveMangaUrl,
        resolvedHistoryChapterUrl = liveChapterUrl,
    )
}

internal suspend fun ProgressOwnerSession.mergeBackupPlan(plan: BackupImportPlan): BackupOwnedMerge {
    val manga = mergeManga(plan)
    val chapters = linkedMapOf<ChapterLocator, SavedChapterEntity>()
    var added = 0
    plan.group.manga?.chapters?.forEach { incoming ->
        val raw = ChapterLocator(plan.group.work, incoming.url)
        val chapterCanonical =
            resolveIncomingKey(plan.group.work.api, incoming.url, incoming.canonicalKey, identityProvider)
        val mergedManga = checkNotNull(manga)
        val localChapter =
            storage.savedCatalog.getChapterByMangaAndCanonicalKey(mergedManga.id, chapterCanonical)
        val row = mergeChapter(mergedManga, incoming, localChapter, chapterCanonical)
        chapters[raw] = row
        if (localChapter == null) added++
        val mergedLocator = ChapterLocator(WorkLocator(mergedManga.api, mergedManga.url), row.url)
        restorePage(mergedLocator, incoming, localChapter)
    }
    val historyChanged = mergeHistory(plan, manga)
    return BackupOwnedMerge(
        manga = manga,
        mangaWasNew = plan.group.manga != null && plan.local.manga == null,
        chapters = chapters,
        chaptersAdded = added,
        historyMerged = if (historyChanged) 1 else 0,
    )
}

private suspend fun ProgressOwnerSession.mergeManga(plan: BackupImportPlan): SavedMangaEntity? {
    val incomingDto = plan.group.manga ?: return plan.local.manga
    val canonical = plan.group.workKey.canonicalKey
    val descriptor = identityProvider.descriptorFor(incomingDto.api)
    val liveUrl = SourceOriginResolver.resolve(incomingDto.url, canonical, descriptor)
    val incoming = incomingDto.toEntity(resolvedCanonicalKey = canonical).copy(url = liveUrl)
    val local = plan.local.manga
    return if (local == null) {
        val id = storage.savedCatalog.insertMangaRow(incoming)
        requireBackup(id > 0, "backup_manga_insert_conflict")
        incoming.copy(id = id)
    } else {
        val merged = BackupMergePolicy.mergeManga(local, incoming)
        val count =
            storage.savedCatalog.updateMangaEngagement(
                BackupMangaUpdate(
                    local.id,
                    merged.isLiked,
                    merged.isWatchingNow,
                    merged.lastOpenTimestamp,
                    merged.savedTimestamp,
                ),
            )
        requireBackup(count == 1, "backup_manga_update_conflict")
        merged
    }
}

private suspend fun ProgressOwnerSession.mergeChapter(
    manga: SavedMangaEntity,
    incoming: BackupChapter,
    local: SavedChapterEntity?,
    chapterCanonical: String,
): SavedChapterEntity {
    val descriptor = identityProvider.descriptorFor(manga.api)
    val liveUrl = SourceOriginResolver.resolve(incoming.url, chapterCanonical, descriptor)
    val draft = incoming.toEntity(resolvedCanonicalKey = chapterCanonical).copy(mangaId = manga.id, url = liveUrl)
    if (local == null) {
        val id = storage.savedCatalog.insertChapterRow(draft)
        requireBackup(id > 0, "backup_chapter_insert_conflict")
        return draft.copy(id = id)
    }
    val merged = BackupMergePolicy.mergeChapter(local, draft)
    val count =
        storage.savedCatalog.updateChapterReading(
            BackupChapterUpdate(local.id, merged.isRead, merged.isBookmarked, merged.lastReadDate),
        )
    requireBackup(count == 1, "backup_chapter_update_conflict")
    return merged
}

private suspend fun ProgressOwnerSession.restorePage(
    raw: ChapterLocator,
    incoming: BackupChapter,
    localBefore: SavedChapterEntity?,
) {
    val page = incoming.resumePage ?: return
    val resolved = resolveChapter(raw)
    val current = anchors.read(resolved)
    val cleared =
        current?.pageIndex == null &&
            ((resolved.work.anchor?.workGeneration ?: 0L) != 0L || (resolved.anchor?.chapterGeneration ?: 0L) != 0L)
    val blocked = cleared || (localBefore == null && current?.pageIndex != null)
    val eligible =
        !blocked &&
            BackupMergePolicy.shouldRestoreResumePage(
                localBefore == null,
                incoming.lastReadDate,
                localBefore?.lastReadDate ?: 0L,
                current?.pageIndex,
            )
    if (eligible) {
        val snapshot = anchors.ensure(resolved)
        requireBackup(storage.progress.savePosition(snapshot, page), "backup_progress_write_conflict")
    }
}

private suspend fun ProgressOwnerSession.mergeHistory(
    plan: BackupImportPlan,
    manga: SavedMangaEntity?,
): Boolean {
    val item = plan.group.history ?: return false
    val canonical = plan.group.workKey.canonicalKey
    val descriptor = identityProvider.descriptorFor(item.api)
    val liveMangaUrl = SourceOriginResolver.resolve(item.mangaUrl, canonical, descriptor)
    val liveChapterUrl =
        if (item.chapterUrl.isBlank()) {
            item.chapterUrl
        } else {
            val chKey = canonicalKey(item.api, item.chapterUrl)
            SourceOriginResolver.resolve(item.chapterUrl, chKey, descriptor)
        }
    val incoming =
        checkNotNull(plan.group.admittedHistory).copy(
            mangaId = manga?.id ?: 0L,
            mangaUrl = liveMangaUrl,
            chapterUrl = liveChapterUrl,
            canonicalKey = canonical,
        )
    val local = plan.local.history
    return if (local == null) {
        requireBackup(storage.savedCatalog.insertHistoryRow(incoming) > 0, "backup_history_insert_conflict")
        true
    } else {
        if (local.mangaId == 0L && manga != null) {
            storage.savedCatalog.linkHistoryMangaId(local.id, manga.id)
        }
        if (BackupMergePolicy.shouldReplaceHistory(local, incoming)) {
            val count =
                storage.savedCatalog.updateHistoryPosition(
                    local.id,
                    incoming.chapterUrl,
                    incoming.chapterTitle,
                    incoming.lastReadDate,
                    incoming.lastReadPage,
                    incoming.totalPages,
                )
            requireBackup(count == 1, "backup_history_update_conflict")
            true
        } else {
            false
        }
    }
}

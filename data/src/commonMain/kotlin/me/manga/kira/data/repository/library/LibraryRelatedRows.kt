package me.manga.kira.data.repository.library

import me.manga.kira.data.local.dao.LibraryDeo
import me.manga.kira.data.local.entity.ChapterNotification
import me.manga.kira.data.local.entity.HistoryItemD
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.domain.model.identity.WorkLocator

internal data class LibraryRelatedRows(
    val history: List<HistoryItemD>,
    val notifications: List<ChapterNotification>,
)

internal suspend fun LibraryOwnerSession.relatedRows(
    owner: SavedMangaEntity,
    libraryDao: LibraryDeo,
): LibraryRelatedRows {
    val ownerLocator = WorkLocator(owner.api, owner.url)
    val history =
        libraryDao.getLibraryHistoryCandidates(owner.id, owner.api).filter { item ->
            val matchesWork = sameWork(ownerLocator, WorkLocator(item.api, item.mangaUrl))
            if (matchesWork) {
                requireLibraryWrite(
                    item.mangaId == 0L || item.mangaId == owner.id,
                    LibraryWriteRejection.RELATED_OWNER_CHANGED,
                )
            }
            item.mangaId == owner.id || matchesWork
        }
    val notifications =
        libraryDao.getLibraryNotificationCandidates(owner.id, owner.api).filter { item ->
            val matchesWork = sameWork(ownerLocator, WorkLocator(item.api, item.mangaUrl))
            if (matchesWork) {
                requireLibraryWrite(
                    item.mangaId == 0L || item.mangaId == owner.id,
                    LibraryWriteRejection.RELATED_OWNER_CHANGED,
                )
            }
            item.mangaId == owner.id || matchesWork
        }
    return LibraryRelatedRows(history, notifications)
}

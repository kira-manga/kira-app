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
            item.mangaId == owner.id ||
                sameWork(ownerLocator, WorkLocator(item.api, item.mangaUrl))
        }
    val notifications =
        libraryDao.getLibraryNotificationCandidates(owner.id, owner.api).filter { item ->
            item.mangaId == owner.id ||
                sameWork(ownerLocator, WorkLocator(item.api, item.mangaUrl))
        }
    return LibraryRelatedRows(history, notifications)
}

package me.manga.kira.data.repository.library

import me.manga.kira.data.local.dao.ChapterDao
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.identity.WorkLocator

/** Resolves saved child chapters by host-independent `(mangaId, canonicalKey)`. */
internal suspend fun LibraryOwnerSession.resolveLibraryChildren(
    chapterDao: ChapterDao,
    manga: Manga,
    chapterUrls: List<String>,
): List<SavedChapterEntity> {
    val owner = resolve(WorkLocator(manga.api, manga.url)) ?: return emptyList()
    return chapterUrls
        .map { canonicalKey(owner.api, it) }
        .distinct()
        .mapNotNull { key -> chapterDao.getChapterByMangaAndCanonicalKey(owner.id, key) }
        .distinctBy { it.id }
}

package me.manga.kira.data.repository

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import me.manga.kira.data.local.dao.ChapterDao
import me.manga.kira.data.repository.library.LibraryOwnerTransactions
import me.manga.kira.data.repository.library.resolveLibraryChildren
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.repository.ChapterBookmarkRepository

/** Saved-row bookmarks keyed by host-independent canonical keys; reads use indexed Room Flows. */
class ChapterBookmarkRepositoryImpl(
    private val owners: LibraryOwnerTransactions,
    private val chapterDao: ChapterDao,
) : ChapterBookmarkRepository {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeBookmark(
        manga: Manga,
        chapterUrl: String,
    ): Flow<Boolean> {
        if (manga.api.isBlank() || manga.url.isBlank() || chapterUrl.isBlank()) {
            return flowOf(false)
        }
        val workKey = owners.canonicalKey(manga.api, manga.url)
        val chapterKey = owners.canonicalKey(manga.api, chapterUrl)
        return owners.mangaDao
            .observeMangaByCanonicalKey(manga.api, workKey)
            .flatMapLatest { parent ->
                if (parent == null) {
                    flowOf(false)
                } else {
                    chapterDao.getChaptersByMangaId(parent.id).map { chapters ->
                        chapters.firstOrNull { it.canonicalKey == chapterKey }?.isBookmarked == true
                    }
                }
            }.distinctUntilChanged()
    }

    override suspend fun toggleBookmark(
        manga: Manga,
        chapterUrl: String,
    ): Boolean =
        owners.write {
            val child =
                resolveLibraryChildren(chapterDao, manga, listOf(chapterUrl)).singleOrNull()
                    ?: return@write false
            chapterDao.toggleChapterBookmark(child.id)
            true
        }

    override suspend fun toggleBookmark(
        manga: Manga,
        chapterUrls: List<String>,
    ) {
        if (chapterUrls.isEmpty()) return
        owners.write {
            val ids = resolveLibraryChildren(chapterDao, manga, chapterUrls).map { it.id }
            if (ids.isNotEmpty()) chapterDao.toggleChaptersBookmark(ids)
        }
    }
}

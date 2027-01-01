package me.manga.kira.data.repository

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.local.dao.ChapterDao
import me.manga.kira.data.mapper.savedIdentity
import me.manga.kira.data.mapper.toDomainDetails
import me.manga.kira.data.mapper.withResolvedUrl
import me.manga.kira.data.repository.library.LibraryOwnerTransactions
import me.manga.kira.data.repository.library.libraryStorageFailures
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.domain.model.library.SavedWorkDetails
import me.manga.kira.domain.repository.SavedMangaDetailsRepository

/**
 * Plain indexed Room `@Query` Flow projection for saved manga details — zero `BEGIN IMMEDIATE`
 * writer locks on the read path, and live URL materialization via `SourceOriginResolver`.
 */
class SavedMangaDetailsRepositoryImpl(
    private val owners: LibraryOwnerTransactions,
    private val chapterDao: ChapterDao,
    private val dispatchers: DispatcherProvider,
) : SavedMangaDetailsRepository {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeSavedDetails(work: WorkLocator): Flow<AppResult<SavedWorkDetails?>> {
        if (work.api.isBlank() || work.url.isBlank()) {
            return flowOf(AppResult.Success(null))
        }
        val key = owners.canonicalKey(work.api, work.url)
        return owners.mangaDao
            .observeMangaByCanonicalKey(work.api, key)
            .flatMapLatest { parent ->
                if (parent == null) {
                    flowOf(AppResult.Success(null))
                } else {
                    val descriptor = owners.descriptorFor(parent.api)
                    val liveParent = parent.withResolvedUrl(descriptor)
                    chapterDao.getChaptersByMangaId(parent.id).map { chapters ->
                        val ordered =
                            chapters
                                .sortedByDescending { it.id }
                                .map { it.withResolvedUrl(descriptor) }
                        AppResult.Success<SavedWorkDetails?>(
                            SavedWorkDetails(liveParent.savedIdentity(), liveParent.toDomainDetails(ordered)),
                        )
                    }
                }
            }.libraryStorageFailures()
            .distinctUntilChanged()
            .flowOn(dispatchers.io)
    }
}

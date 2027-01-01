package me.manga.kira.presentation.features.library.domain

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.manga.kira.core.dispatchers.platformIoDispatcher
import me.manga.kira.core.result.AppResult
import me.manga.kira.data.local.dao.ChapterDao
import me.manga.kira.data.local.dao.LibraryDeo
import me.manga.kira.data.local.dao.MangaDao
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.data.local.entity.SavedMangaEntity
import me.manga.kira.domain.model.identity.SavedWorkIdentity
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.domain.repository.LibraryMetadataRepository
import me.manga.kira.domain.service.FileService
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Room-backed saved library facade relocated out of `:sources:legacy` (Phase 0 dead-code retirement).
 * Preserves the exact public contract consumed by `:data`, `:data:download`, `:composeApp`, and `:app`.
 */
@OptIn(ExperimentalTime::class)
@Suppress("TooManyFunctions")
class LibraryRepository(
    private val mangaDao: MangaDao,
    private val chapterDao: ChapterDao,
    private val libraryDeo: LibraryDeo,
    private val metadata: LibraryMetadataRepository,
    @Suppress("UnusedPrivateProperty")
    private val fileService: FileService,
) {
    suspend fun getApiById(mangaId: Long) = mangaDao.getApiByMangaId(mangaId)

    fun isChapterBookmarkedFlow(chapterId: Long): Flow<Boolean> =
        chapterDao
            .getChapterById(chapterId)
            .map { it?.isBookmarked == true }

    @Suppress("TooGenericExceptionCaught")
    suspend fun insertChapterList(chapters: List<SavedChapterEntity>): List<Long> =
        withContext(platformIoDispatcher) {
            try {
                chapterDao.insertChaptersSafely(chapters)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.withTag(TAG).e(e) { "insertChapterList failed: ${e.message}" }
                emptyList()
            }
        }

    fun getAllSavedManga(): Flow<List<SavedMangaEntity>> = mangaDao.getAllSavedMangaFlow()

    suspend fun updateLastOpenTimestamp(
        mangaId: Long,
        timestamp: Long = Clock.System.now().toEpochMilliseconds(),
    ) {
        mangaDao.updateLastOpenTimestamp(mangaId, timestamp)
    }

    suspend fun deleteChapter(chapter: SavedChapterEntity) = chapterDao.deleteChapterById(chapter.id)

    suspend fun getMangaById(mangaId: Long): SavedMangaEntity? = mangaDao.getMangaById(mangaId)

    fun getChaptersByMangaId(mangaId: Long): Flow<List<SavedChapterEntity>> = chapterDao.getChaptersByMangaId(mangaId)

    suspend fun insertChapters(chapters: List<SavedChapterEntity>) {
        chapterDao.insertAll(chapters)
    }

    suspend fun updateChapterLocalPaths(
        chapterId: Long,
        paths: List<String>,
    ) = chapterDao.updateChapterLocalPaths(chapterId, paths)

    suspend fun markChapterAsDownloaded(chapterId: Long) = chapterDao.markChapterDownloaded(chapterId)

    suspend fun markChapterNotDownloaded(chapterId: Long) = chapterDao.markChaptersNotDownloaded(listOf(chapterId))

    suspend fun getChapterIdByUrl(
        mangaId: Long,
        chapterUrl: String,
    ): Long? = chapterDao.getChapterIdsByUrlForManga(mangaId, listOf(chapterUrl))[chapterUrl]

    suspend fun toggleChapterBookmark(chapterId: Long) = chapterDao.toggleChapterBookmark(chapterId)

    suspend fun toggleChapterRead(chapterId: Long) = libraryDeo.markChapterAndNotificationRead(chapterId)

    suspend fun toggleChaptersBookmark(chapterIds: List<Long>) = chapterDao.toggleChaptersBookmark(chapterIds)

    suspend fun toggleChaptersRead(chapterIds: List<Long>) = chapterDao.toggleChaptersRead(chapterIds)

    suspend fun markChaptersRead(chapterIds: List<Long>) = chapterDao.markChaptersRead(chapterIds)

    suspend fun markChapterAsRead(chapterId: Long) {
        chapterDao.markChapterAsRead(chapterId)
    }

    suspend fun markChapterIsNew(chapterId: Long) = chapterDao.markChapterIsNew(chapterId)

    /**
     * Scoped cover-only bridge. The shared writer revalidates the retained parent and both work
     * locators; it updates only cover columns, never a stale whole parent or a URL-wide group.
     * Identity/count/storage failures are returned to the caller, not silently ignored.
     */
    suspend fun updateMangaImageUrlEverywhere(
        owner: SavedWorkIdentity,
        fetched: WorkLocator,
        newImageUrl: String,
    ): AppResult<Unit> = metadata.updateCoverIfChanged(owner, fetched, newImageUrl)

    private companion object {
        const val TAG = "LibraryRepository"
    }
}

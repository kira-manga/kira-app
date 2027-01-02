package me.manga.kira.domain.usecase.library

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.result.AppResult
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.MangaDetails
import me.manga.kira.domain.model.identity.SavedWorkIdentity
import me.manga.kira.domain.model.identity.WorkLocator
import me.manga.kira.domain.model.library.LibraryRefreshRequest
import me.manga.kira.domain.repository.LibraryMetadataRepository
import me.manga.kira.domain.repository.LibraryRepository
import me.manga.kira.domain.repository.MangaDetailsRepository
import me.manga.kira.domain.testing.FakeLibraryRepository
import me.manga.kira.domain.testing.sampleLibraryManga
import me.manga.kira.domain.testing.sampleManga
import me.manga.kira.domain.usecase.details.FetchMangaDetailsUseCase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RefreshAllLibraryChaptersUseCaseTest {
    private fun testDispatchers(dispatcher: CoroutineDispatcher): DispatcherProvider =
        object : DispatcherProvider {
            override val main: CoroutineDispatcher = dispatcher
            override val mainImmediate: CoroutineDispatcher = dispatcher
            override val io: CoroutineDispatcher = dispatcher
            override val default: CoroutineDispatcher = dispatcher
            override val unconfined: CoroutineDispatcher = dispatcher
        }

    private fun sampleDetails(manga: Manga): MangaDetails =
        MangaDetails(
            api = manga.api,
            language = manga.language,
            title = manga.title,
            url = manga.url,
            coverUrl = manga.coverUrl,
            description = "desc",
            author = "author",
            rating = "5.0",
            status = "Ongoing",
            genres = emptyList(),
            chapters = emptyList(),
        )

    @Test
    fun slowFetchNearTimeoutDoesNotCancelPersistenceOrAbortLaterBatches() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val rows =
                (1..6).map { idx ->
                    val manga = sampleManga(title = "Series $idx", url = "https://example.test/series/$idx")
                    sampleLibraryManga(manga = manga, id = idx.toLong())
                }
            var persistDelayCalls = 0
            val delegate = FakeLibraryRepository()
            delegate.emitLibrary(rows)
            val libraryRepo =
                object : LibraryRepository by delegate {
                    override suspend fun refresh(
                        requests: List<LibraryRefreshRequest>,
                        notify: Boolean,
                    ): AppResult<List<me.manga.kira.domain.model.library.LibraryRefreshReceipt>> {
                        persistDelayCalls++
                        // Local Room write takes 500ms after a 29.9s network fetch -> total 30.4s > 30s
                        delay(500L)
                        return delegate.refresh(requests, notify)
                    }
                }

            val detailsRepo =
                object : MangaDetailsRepository {
                    override suspend fun fetchDetails(manga: Manga): AppResult<MangaDetails> {
                        if (manga.title == "Series 1") {
                            delay(RefreshAllLibraryChaptersUseCase.PER_MANGA_TIMEOUT_MS - 100L)
                        }
                        return AppResult.Success(sampleDetails(manga))
                    }
                }
            val metadataRepo =
                object : LibraryMetadataRepository {
                    override suspend fun updateCoverIfChanged(
                        owner: SavedWorkIdentity,
                        fetched: WorkLocator,
                        newCoverUrl: String,
                    ): AppResult<Unit> = AppResult.Success(Unit)
                }

            val useCase =
                RefreshAllLibraryChaptersUseCase(
                    observeLibrary = ObserveLibraryUseCase(libraryRepo),
                    fetchDetails = FetchMangaDetailsUseCase(detailsRepo),
                    persistAndNotify = PersistNewChaptersAndNotifyUseCase(libraryRepo),
                    dispatchers = testDispatchers(dispatcher),
                    libraryMetadata = metadataRepo,
                )

            val result = useCase()
            assertTrue(result is AppResult.Success, "Expected success but got $result")
            assertEquals(6, persistDelayCalls)
        }

    @Test
    fun fetchTimeoutOnOneItemDoesNotAbortLaterBatches() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val rows =
                (1..6).map { idx ->
                    val manga = sampleManga(title = "Series $idx", url = "https://example.test/series/$idx")
                    sampleLibraryManga(manga = manga, id = idx.toLong())
                }
            val libraryRepo = FakeLibraryRepository()
            libraryRepo.emitLibrary(rows)
            val fetchedTitles = mutableListOf<String>()
            val detailsRepo =
                object : MangaDetailsRepository {
                    override suspend fun fetchDetails(manga: Manga): AppResult<MangaDetails> {
                        fetchedTitles += manga.title
                        if (manga.title == "Series 1") {
                            delay(RefreshAllLibraryChaptersUseCase.PER_MANGA_TIMEOUT_MS + 1_000L)
                        }
                        return AppResult.Success(sampleDetails(manga))
                    }
                }
            val metadataRepo =
                object : LibraryMetadataRepository {
                    override suspend fun updateCoverIfChanged(
                        owner: SavedWorkIdentity,
                        fetched: WorkLocator,
                        newCoverUrl: String,
                    ): AppResult<Unit> = AppResult.Success(Unit)
                }

            val useCase =
                RefreshAllLibraryChaptersUseCase(
                    observeLibrary = ObserveLibraryUseCase(libraryRepo),
                    fetchDetails = FetchMangaDetailsUseCase(detailsRepo),
                    persistAndNotify = PersistNewChaptersAndNotifyUseCase(libraryRepo),
                    dispatchers = testDispatchers(dispatcher),
                    libraryMetadata = metadataRepo,
                )

            val result = useCase()
            assertTrue(result is AppResult.Failure)
            assertEquals(6, fetchedTitles.size, "Later batch item Series 6 must still be attempted")
        }
}

package me.manga.kira.presentation.features.download.ui.test2

import android.app.Notification
import android.app.NotificationManager
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.manga.kira.core.cbz.OptimizedCbzManager
import me.manga.kira.core.storage.StorageKeys
import me.manga.kira.core.util.heap.DeviceTier
import me.manga.kira.data.download.selection.DownloadCatalogAdmission
import me.manga.kira.data.local.dao.ChapterDownloadDao
import me.manga.kira.data.local.dao.MangaDao
import me.manga.kira.domain.service.FileService
import me.manga.kira.platform.device.DeviceTierProbe
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.media.AndroidPageMediaInspector
import me.manga.kira.presentation.features.download.domain.ChapterDownloadArchive
import me.manga.kira.presentation.features.download.domain.ChapterDownloadPersistence
import me.manga.kira.presentation.features.download.domain.ChapterDownloadService
import me.manga.kira.presentation.features.download.domain.clean.ChapterPageProvider
import me.manga.kira.presentation.features.download.domain.clean.DownloadPage
import me.manga.kira.presentation.features.download.domain.clean.PageDownloadTransfer
import me.manga.kira.presentation.features.library.domain.LibraryRepository
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [NOTIF_TEST_SDK], application = DownloadLocaleTestApplication::class, qualifiers = "en-rUS")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DownloadWorkerNotificationAndForegroundTest {
    @Test
    fun emptyQueueNeverPromotesForegroundService() =
        runBlocking {
            check(GlobalContext.getOrNull() == null) { "Refusing to replace another test's global Koin" }
            val app = RuntimeEnvironment.getApplication() as DownloadLocaleTestApplication
            CancellationFixtureStorage(app).use { storage ->
                DownloadWorkerCancellationRows(storage, NativeCommitGate()).use { rows ->
                    withTimeout(NOTIF_CASE_TIMEOUT_MS) {
                        rows.db.backupDao().insertMangaRow(rows.manga)
                        val client = HttpClient(MockEngine { respond(ByteArray(0), HttpStatusCode.OK) })
                        val service = createEmptyQueueService(storage, rows, client)
                        val provider =
                            object : ChapterPageProvider {
                                override suspend fun pagesOrNull(
                                    api: String,
                                    mangaUrl: String,
                                    mangaLanguage: String,
                                    chapterUrl: String,
                                ): List<DownloadPage> = error("Empty queue must not resolve pages")
                            }
                        val owned =
                            startKoin {
                                modules(
                                    module {
                                        single<ChapterDownloadDao> { rows.realDao }
                                        single<MangaDao> { rows.db.mangaDao() }
                                        single { service }
                                        single { rows.artifacts }
                                        single { rows.operations }
                                        single<DownloadCatalogAdmission> { rows.catalogAdmission }
                                        single<ChapterPageProvider> { provider }
                                        single<AppFileSystem> { storage.fileSystem }
                                    },
                                )
                            }
                        try {
                            val foregroundCalls = AtomicInteger(0)
                            val worker =
                                TestListenableWorkerBuilder<DownloadWorkerV2>(storage.context)
                                    .setForegroundUpdater(ImmediateFixtureForegroundUpdater(foregroundCalls))
                                    .build()
                            val result = worker.doWork()
                            assertEquals(ListenableWorker.Result.success(), result)
                            assertEquals(0, foregroundCalls.get())
                        } finally {
                            check(GlobalContext.getOrNull() === owned.koin) { "Global Koin ownership changed" }
                            stopKoin()
                            client.close()
                        }
                    }
                }
            }
        }

    @Test
    fun chapterNotifIdAndCancelRequestCodeAreCollisionFree() {
        val sampleIds =
            listOf(
                0L,
                1L,
                2L,
                CHAPTER_ID_SAMPLE,
                CHAPTER_ID_MEDIUM,
                CHAPTER_ID_LARGE,
                Long.MAX_VALUE,
                -1L,
                -CHAPTER_ID_SAMPLE,
            )
        sampleIds.forEach { chapterId ->
            val notifId = DownloadWorkerV2.chapterNotifId(chapterId)
            val requestCode = DownloadWorkerV2.chapterCancelRequestCode(chapterId)
            assertEquals(notifId, requestCode)
            assertNotEquals(0, notifId)
            assertNotEquals(DownloadWorkerV2.NOTIF_ALL_ID, notifId)
            assertNotEquals(RESERVED_SUMMARY_ID, notifId)
            assertTrue(notifId >= CHAPTER_NOTIF_MIN)
            assertTrue(notifId < CHAPTER_NOTIF_MAX)
        }
        val distinctSequential = (0L until DISTINCT_SAMPLE_COUNT).map { DownloadWorkerV2.chapterNotifId(it) }.toSet()
        assertEquals(DISTINCT_SAMPLE_COUNT.toInt(), distinctSequential.size)
    }

    @Test
    fun localeCachedChannelsThrottledProgressAndCompressingCancelAction() {
        val app = RuntimeEnvironment.getApplication() as DownloadLocaleTestApplication
        val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
        val worker = actualDownloadWorker(app)

        app.androidLocaleState.settings.putString(StorageKeys.SELECTED_LANGUAGE, "fr")
        worker.buildChapterProgressNotification(CHAPTER_ID_SAMPLE, MANGA_ID_SAMPLE, "7", 1, TOTAL_PAGES)
        val allChannel = assertNotNull(manager.getNotificationChannel(CHANNEL_ALL))
        assertEquals(NotificationManager.IMPORTANCE_LOW, allChannel.importance)
        val frenchDescription = allChannel.description

        // Mutate the channel description while staying on "fr": cached locale tag skips redundant IPC.
        allChannel.description = SENTINEL_DESCRIPTION
        manager.createNotificationChannel(allChannel)
        worker.buildChapterProgressNotification(CHAPTER_ID_SAMPLE, MANGA_ID_SAMPLE, "7", 2, TOTAL_PAGES)
        assertEquals(SENTINEL_DESCRIPTION, assertNotNull(manager.getNotificationChannel(CHANNEL_ALL)).description)

        // Switching to "ar" invalidates the cached locale tag and refreshes the channel labels.
        app.androidLocaleState.settings.putString(StorageKeys.SELECTED_LANGUAGE, "ar")
        worker.buildChapterProgressNotification(CHAPTER_ID_SAMPLE, MANGA_ID_SAMPLE, "7", 2, TOTAL_PAGES)
        val arabicDescription = assertNotNull(manager.getNotificationChannel(CHANNEL_ALL)).description
        assertNotEquals(SENTINEL_DESCRIPTION, arabicDescription)
        assertNotEquals(frenchDescription, arabicDescription)

        // Verify compressing notification carries ongoing, onlyAlertOnce, and Cancel chapter action.
        val compressing = worker.buildChapterCompressingNotification("7", CHAPTER_ID_SAMPLE, MANGA_ID_SAMPLE)
        assertTrue((compressing.flags and Notification.FLAG_ONGOING_EVENT) != 0)
        assertTrue((compressing.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
        val cancelAction = compressing.actions.single()
        val cancelShadow = shadowOf(cancelAction.actionIntent)
        assertEquals(DownloadWorkerV2.ACTION_CANCEL_CHAPTER, cancelShadow.savedIntent.action)
        assertEquals(DownloadWorkerV2.chapterCancelRequestCode(CHAPTER_ID_SAMPLE), cancelShadow.requestCode)

        // Verify progress notification 400ms throttling while always posting first & final pages.
        val shadowManager = shadowOf(manager)
        val notifId = DownloadWorkerV2.chapterNotifId(CHAPTER_ID_SAMPLE)
        worker.notifyChapterProgress(CHAPTER_ID_SAMPLE, MANGA_ID_SAMPLE, "7", 1, TOTAL_PAGES)
        assertEquals(
            1,
            assertNotNull(shadowManager.getNotification(notifId)).extras.getInt(Notification.EXTRA_PROGRESS),
        )

        ShadowSystemClock.advanceBy(Duration.ofMillis(UNDER_THROTTLE_MS))
        worker.notifyChapterProgress(CHAPTER_ID_SAMPLE, MANGA_ID_SAMPLE, "7", 2, TOTAL_PAGES)
        assertEquals(
            1,
            assertNotNull(shadowManager.getNotification(notifId)).extras.getInt(Notification.EXTRA_PROGRESS),
        )

        ShadowSystemClock.advanceBy(Duration.ofMillis(OVER_THROTTLE_MS))
        worker.notifyChapterProgress(CHAPTER_ID_SAMPLE, MANGA_ID_SAMPLE, "7", PAGE_THREE, TOTAL_PAGES)
        assertEquals(
            PAGE_THREE,
            assertNotNull(shadowManager.getNotification(notifId)).extras.getInt(Notification.EXTRA_PROGRESS),
        )

        ShadowSystemClock.advanceBy(Duration.ofMillis(UNDER_THROTTLE_MS))
        worker.notifyChapterProgress(CHAPTER_ID_SAMPLE, MANGA_ID_SAMPLE, "7", TOTAL_PAGES, TOTAL_PAGES)
        assertEquals(
            TOTAL_PAGES,
            assertNotNull(shadowManager.getNotification(notifId)).extras.getInt(Notification.EXTRA_PROGRESS),
        )
    }

    private fun createEmptyQueueService(
        storage: CancellationFixtureStorage,
        rows: DownloadWorkerCancellationRows,
        client: HttpClient,
    ): ChapterDownloadService {
        val files = FileService(storage.fileSystem)
        val library =
            LibraryRepository(
                mangaDao = rows.db.mangaDao(),
                chapterDao = rows.db.chapterDao(),
                libraryDeo = rows.db.libraryDeo(),
                metadata = DownloadFixtureUnusedCoverMetadata,
                fileService = files,
            )
        val tierProbe =
            object : DeviceTierProbe {
                override fun detect(): DeviceTier = DeviceTier.LOW
            }
        return ChapterDownloadService(
            context = storage.context,
            persistence = ChapterDownloadPersistence(library, rows.db.notificationDao(), rows.realDao, files),
            pageTransfer = PageDownloadTransfer(client, AndroidPageMediaInspector()),
            archive = ChapterDownloadArchive(OptimizedCbzManager(storage.context, tierProbe), storage.settings),
            artifacts = rows.artifacts,
        )
    }
}

private const val NOTIF_TEST_SDK = 35
private const val NOTIF_CASE_TIMEOUT_MS = 60_000L
private const val CHANNEL_ALL = "download_all_channel"
private const val SENTINEL_DESCRIPTION = "sentinel-cached-channel-check"
private const val CHAPTER_ID_SAMPLE = 7L
private const val MANGA_ID_SAMPLE = 11L
private const val CHAPTER_ID_MEDIUM = 999_999L
private const val CHAPTER_ID_LARGE = 1_000_000L
private const val RESERVED_SUMMARY_ID = 2
private const val CHAPTER_NOTIF_MIN = 100
private const val CHAPTER_NOTIF_MAX = 1_000_100
private const val DISTINCT_SAMPLE_COUNT = 200L
private const val TOTAL_PAGES = 10
private const val PAGE_THREE = 3
private const val UNDER_THROTTLE_MS = 100L
private const val OVER_THROTTLE_MS = 450L

package me.manga.kira.presentation.features.download.ui.test2

import androidx.work.WorkInfo
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.WorkManagerTestInitHelper
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.manga.kira.core.cbz.OptimizedCbzManager
import me.manga.kira.core.util.heap.DeviceTier
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.domain.model.downloads.DownloadedChapter
import me.manga.kira.domain.service.FileService
import me.manga.kira.platform.device.DeviceTierProbe
import me.manga.kira.platform.media.AndroidPageMediaInspector
import me.manga.kira.presentation.features.download.data.DownloadingState
import me.manga.kira.presentation.features.download.domain.ChapterDownloadArchive
import me.manga.kira.presentation.features.download.domain.ChapterDownloadPersistence
import me.manga.kira.presentation.features.download.domain.ChapterDownloadService
import me.manga.kira.presentation.features.download.domain.clean.DownloadRepositoryImpl
import me.manga.kira.presentation.features.download.domain.clean.PageDownloadTransfer
import me.manga.kira.presentation.features.library.domain.LibraryRepository
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [SCHEDULING_TEST_SDK], application = DownloadLocaleTestApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DownloadRepositoryWorkSchedulingTest {
    @Test
    fun bulkEnqueueOfTwentyFiveChaptersCapsUniqueWorkChain() =
        schedulingCase { env ->
            val chapters =
                List(BULK_CHAPTER_COUNT) { index ->
                    env.insertChapter(index + FIRST_EXTRA_CHAPTER_INDEX)
                }
            chapters.forEach { chapter ->
                env.repository.enqueueChapterDownload(chapter, env.rows.manga.title, FIXTURE_API)
            }
            val infos = env.uniqueWorkInfos()
            assertTrue(infos.size <= MAX_CHAIN_LENGTH, "Expected <= $MAX_CHAIN_LENGTH nodes, got ${infos.size}")
            assertEquals(1, infos.size)
            assertEquals(WorkInfo.State.ENQUEUED, infos.single().state)
            assertEquals(BULK_CHAPTER_COUNT, env.rows.realDao.countByState(DownloadingState.QUEUED))
        }

    @Test
    fun emptyQueueReconcileInterruptedDownloadsEnqueuesZeroWork() =
        schedulingCase { env ->
            assertEquals(0, env.rows.realDao.countByState(DownloadingState.QUEUED))
            env.repository.reconcileInterruptedDownloads()
            assertTrue(env.uniqueWorkInfos().isEmpty())
        }

    @Test
    fun onCancelOfQueuedChapterDoesNotCancelUnrelatedRunningWork() =
        schedulingCase { env ->
            val runningChapter = env.insertChapter(RUNNING_CHAPTER_INDEX)
            val queuedChapter = env.insertChapter(QUEUED_CHAPTER_INDEX)
            env.repository.enqueueChapterDownload(runningChapter, env.rows.manga.title, FIXTURE_API)
            env.repository.enqueueChapterDownload(queuedChapter, env.rows.manga.title, FIXTURE_API)

            val originalWorkId = env.uniqueWorkInfos().single().id
            val runningRow = assertNotNull(env.rows.realDao.getDownloadByChapter(runningChapter.id))
            val runningClaim =
                assertNotNull(
                    env.rows.artifacts.ownership
                        .currentClaim(runningChapter.id),
                )
            val producingEntered = CompletableDeferred<Unit>()
            val releaseProducing = CompletableDeferred<Unit>()

            coroutineScope {
                val producer =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        env.rows.artifacts.ownership.producing(runningClaim) {
                            env.rows.realDao.updateStateChId(runningRow.chapterId, DownloadingState.RUNNING)
                            producingEntered.complete(Unit)
                            releaseProducing.await()
                        }
                    }
                try {
                    withTimeout(SCHEDULING_GATE_TIMEOUT_MS) { producingEntered.await() }

                    // Cancel the QUEUED chapter: must NOT cancel WorkManager or touch the RUNNING chapter.
                    env.repository.onCancel(queuedChapter.id)

                    val cancelledRow = assertNotNull(env.rows.realDao.getDownloadByChapter(queuedChapter.id))
                    assertEquals(DownloadingState.FAILED, cancelledRow.state)
                    assertEquals(DownloadedChapter.CANCELLED_BY_USER_SENTINEL, cancelledRow.errorMsg)
                    assertEquals(
                        DownloadingState.RUNNING,
                        assertNotNull(env.rows.realDao.getDownloadByChapter(runningChapter.id)).state,
                    )
                    val infosAfterQueuedCancel = env.uniqueWorkInfos()
                    assertEquals(1, infosAfterQueuedCancel.size)
                    assertEquals(originalWorkId, infosAfterQueuedCancel.single().id)
                    assertEquals(WorkInfo.State.ENQUEUED, infosAfterQueuedCancel.single().state)

                    // Cancel the actually producing RUNNING chapter: cancels WorkManager and leaves queue empty.
                    val runningCancel =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            env.repository.onCancel(runningChapter.id)
                        }
                    env.awaitWorkCancelled(originalWorkId)
                    releaseProducing.complete(Unit)
                    withTimeout(SCHEDULING_GATE_TIMEOUT_MS) {
                        producer.await()
                        runningCancel.await()
                    }

                    val infosAfterRunningCancel = env.uniqueWorkInfos()
                    assertTrue(infosAfterRunningCancel.none { it.state == WorkInfo.State.ENQUEUED })
                    assertTrue(
                        infosAfterRunningCancel.any {
                            it.id == originalWorkId && it.state == WorkInfo.State.CANCELLED
                        },
                    )
                } finally {
                    releaseProducing.complete(Unit)
                }
            }
        }

    @Test
    fun onCancelOfRunningChapterReEnqueuesWhenAnotherQueuedChapterRemains() =
        schedulingCase { env ->
            val runningChapter = env.insertChapter(RUNNING_CHAPTER_INDEX)
            val remainingQueued = env.insertChapter(QUEUED_CHAPTER_INDEX)
            env.repository.enqueueChapterDownload(runningChapter, env.rows.manga.title, FIXTURE_API)
            env.repository.enqueueChapterDownload(remainingQueued, env.rows.manga.title, FIXTURE_API)

            val originalWorkId = env.uniqueWorkInfos().single().id
            val runningClaim =
                assertNotNull(
                    env.rows.artifacts.ownership
                        .currentClaim(runningChapter.id),
                )
            val producingEntered = CompletableDeferred<Unit>()
            val releaseProducing = CompletableDeferred<Unit>()

            coroutineScope {
                val producer =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        env.rows.artifacts.ownership.producing(runningClaim) {
                            env.rows.realDao.updateStateChId(runningChapter.id, DownloadingState.RUNNING)
                            producingEntered.complete(Unit)
                            releaseProducing.await()
                        }
                    }
                try {
                    withTimeout(SCHEDULING_GATE_TIMEOUT_MS) { producingEntered.await() }
                    val runningCancel =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            env.repository.onCancel(runningChapter.id)
                        }
                    env.awaitWorkCancelled(originalWorkId)
                    releaseProducing.complete(Unit)
                    withTimeout(SCHEDULING_GATE_TIMEOUT_MS) {
                        producer.await()
                        runningCancel.await()
                    }

                    val infos = env.uniqueWorkInfos()
                    val active = infos.filter { it.state == WorkInfo.State.ENQUEUED }
                    assertEquals(1, active.size)
                    assertNotEquals(originalWorkId, active.single().id)
                } finally {
                    releaseProducing.complete(Unit)
                }
            }
        }

    private fun schedulingCase(block: suspend (SchedulingTestEnv) -> Unit) =
        runBlocking {
            check(GlobalContext.getOrNull() == null) { "Refusing to replace another test's global Koin" }
            CancellationFixtureStorage(RuntimeEnvironment.getApplication()).use { storage ->
                DownloadWorkerCancellationRows(storage, NativeCommitGate()).use { rows ->
                    withTimeout(SCHEDULING_CASE_TIMEOUT_MS) {
                        rows.db.backupDao().insertMangaRow(rows.manga)
                        SchedulingTestEnv(storage, rows).use { env -> block(env) }
                    }
                }
            }
        }
}

private class SchedulingTestEnv(
    val storage: CancellationFixtureStorage,
    val rows: DownloadWorkerCancellationRows,
) : AutoCloseable {
    private val previousWorkManager: WorkManagerImpl? = WorkManagerImpl.getInstance()
    private val client = HttpClient(MockEngine { respond(ByteArray(0), HttpStatusCode.OK) })
    val workManager: WorkManagerImpl
    val repository: DownloadRepositoryImpl

    init {
        WorkManagerTestInitHelper.initializeTestWorkManager(storage.context)
        workManager = WorkManagerImpl.getInstance(storage.context)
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
        val service =
            ChapterDownloadService(
                context = storage.context,
                persistence = ChapterDownloadPersistence(library, rows.db.notificationDao(), rows.realDao, files),
                pageTransfer = PageDownloadTransfer(client, AndroidPageMediaInspector()),
                archive = ChapterDownloadArchive(OptimizedCbzManager(storage.context, tierProbe), storage.settings),
                artifacts = rows.artifacts,
            )
        repository =
            DownloadRepositoryImpl(
                workManager = workManager,
                dao = rows.realDao,
                chapterDownloadService = service,
                artifacts = rows.artifacts,
                operations = rows.operations,
            )
    }

    suspend fun insertChapter(number: Int): SavedChapterEntity {
        val draft =
            SavedChapterEntity(
                mangaId = rows.manga.id,
                name = "Chapter $number",
                number = number.toString(),
                url = "https://example.test/chapter/${rows.manga.id}/$number",
                date = null,
            )
        val id = rows.db.backupDao().insertChapterRow(draft)
        return draft.copy(id = id)
    }

    fun uniqueWorkInfos(): List<WorkInfo> =
        workManager
            .getWorkInfosForUniqueWork(DownloadWorkerV2.WORK_NAME)
            .get(GATE_TIMEOUT_SECONDS, TimeUnit.SECONDS)

    suspend fun awaitWorkCancelled(workId: java.util.UUID) {
        withTimeout(SCHEDULING_GATE_TIMEOUT_MS) {
            workManager
                .getWorkInfoByIdFlow(workId)
                .first { it?.state == WorkInfo.State.CANCELLED }
        }
    }

    override fun close() {
        try {
            workManager.cancelAllWork().result.get(GATE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            try {
                WorkManagerTestInitHelper.closeWorkDatabase()
            } finally {
                WorkManagerImpl.setDelegate(previousWorkManager)
                client.close()
            }
        }
    }
}

private const val SCHEDULING_TEST_SDK = 35
private const val SCHEDULING_CASE_TIMEOUT_MS = 60_000L
private const val SCHEDULING_GATE_TIMEOUT_MS = 10_000L
private const val BULK_CHAPTER_COUNT = 25
private const val FIRST_EXTRA_CHAPTER_INDEX = 1
private const val RUNNING_CHAPTER_INDEX = 100
private const val QUEUED_CHAPTER_INDEX = 101
private const val MAX_CHAIN_LENGTH = 2

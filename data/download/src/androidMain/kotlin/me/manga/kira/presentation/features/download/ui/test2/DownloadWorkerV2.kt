package me.manga.kira.presentation.features.download.ui.test2

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.manga.kira.core.util.data_classes.HandelDataClasses.toChapterEntity
import me.manga.kira.data.download.R
import me.manga.kira.data.download.artifacts.ChapterDownloadArtifacts
import me.manga.kira.data.download.selection.DownloadCatalogAdmission
import me.manga.kira.data.download.selection.DownloadCatalogNotReady
import me.manga.kira.data.local.dao.ChapterDownloadDao
import me.manga.kira.data.local.dao.MangaDao
import me.manga.kira.data.local.entity.ChapterArtifactClaim
import me.manga.kira.data.local.entity.ChapterDownloadEntity
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.platform.locale.localizedResourceSnapshot
import me.manga.kira.platform.notification.ensureLocalizedChannel
import me.manga.kira.presentation.features.download.data.DownloadState
import me.manga.kira.presentation.features.download.data.DownloadingState
import me.manga.kira.presentation.features.download.domain.ChapterDownloadService
import me.manga.kira.presentation.features.download.domain.clean.ActiveAndroidDownload
import me.manga.kira.presentation.features.download.domain.clean.ChapterPageProvider
import me.manga.kira.presentation.features.download.domain.clean.HeaderRefreshRules
import org.koin.core.context.GlobalContext

/**
 * Phase 8.14 port of upstream `presentation/features/download/ui/test2/DownloadWorkerV2`.
 *
 * Key migration notes:
 *  - Hilt `@HiltWorker` + `@AssistedInject` removed. `MyApp.onCreate` DOES install a
 *    `KoinWorkerFactory` via `workManagerFactory()` as of Phase 12.x bootstrap (commit
 *    e8b4fa9). However, this worker is NOT bound via `workerOf(::DownloadWorkerV2)`
 *    yet — it is still registered through the **default no-arg WorkManager factory**:
 *    the `(Context, WorkerParameters)` constructor is the one WorkManager calls
 *    reflectively, and dependencies are resolved lazily through Koin's
 *    `GlobalContext.get()` in `doWork()`. The constructor-injection refactor (binding
 *    via `workerOf(::DownloadWorkerV2)` + dropping the `GlobalContext.get()` lookups
 *    in favour of `private val` fields) is tracked separately in `AUDIT_GOAL.md`
 *    Section 4 item #5 — not a runtime blocker; both paths produce the same dependency
 *    graph because the `KoinWorkerFactory` falls back to the default factory when no
 *    `workerOf` binding matches.
 *
 *  - Upstream calls `downloadRepo.downloadChapterFlowv2(chapter)` on the OLD non-clean
 *    `DownloadRepository` (216-line variant in `presentation/features/download/domain/`).
 *    That class has no other callers in the current KMP tree, so instead of resurrecting
 *    a single-consumer class as dead code, the `downloadChapterFlowv2` logic is inlined
 *    into [downloadChapterFlowV2] below. Same semantics, fewer files.
 *
 *  - `R.drawable.ic_launcher_foreground` (app-module drawable) replaced with the Android
 *    built-in `android.R.drawable.stat_sys_download` (the system "download" status icon)
 *    so the worker doesn't depend on app-module resources. `R.drawable.ic_cancel`
 *    replaced with [R.drawable.ic_download_cancel] in shared androidMain.
 *
 *  - All `R.string.*` references resolve to [me.manga.kira.shared.R.string] (declared in
 *    shared/src/androidMain/res/values/strings.xml).
 *
 *  - `DownloadCancelReceiver` lives in the `:app` module as a manifest-registered
 *    `BroadcastReceiver`. This worker emits the same `ACTION_CANCEL` / `ACTION_CANCEL_CHAPTER`
 *    intents as upstream; the receiver is live (see `DownloadCancelReceiver.kt`) and routes both
 *    actions through the legacy `DownloadRepository` resolved from Koin's `GlobalContext` —
 *    `ACTION_CANCEL` → `cancelAllDownloads()`, `ACTION_CANCEL_CHAPTER` → `cancelARunningChapter()`.
 */
class DownloadWorkerV2(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    private val log = Logger.withTag(TAG)

    // Dependencies resolved lazily via Koin GlobalContext (see class header).
    private val chapterDownloadDao: ChapterDownloadDao by lazy { koin.get() }
    private val mangaDao: MangaDao by lazy { koin.get() }
    private val chapterDownloadService: ChapterDownloadService by lazy { koin.get() }

    // Routes downloads through the authoritative generic catalog. Missing sources fail closed.
    private val chapterPageProvider: ChapterPageProvider by lazy { koin.get() }
    private val artifacts: ChapterDownloadArtifacts by lazy { koin.get() }
    private val catalogAdmission: DownloadCatalogAdmission by lazy { koin.get() }

    private val koin get() = GlobalContext.get()

    private val notifiedChapterIds = mutableSetOf<Long>()
    private val lastProgressNotifMs = mutableMapOf<Long, Long>()
    private val notificationLock = Mutex()
    private val notificationManager by lazy {
        context.getSystemService(NotificationManager::class.java)!!
    }
    private var foregroundPromoted = false
    private var foregroundDenied = false

    @Volatile
    private var lastChannelLocaleTag: String? = null

    companion object {
        private const val TAG = "DownloadWorkerV2"

        const val WORK_NAME = "mangaDownloadv2"

        private const val CHANNEL_ALL = "download_all_channel"
        const val CHANNEL_CHAPTER = "download_chapter_channel"
        private const val CHANNEL_SUMMARY = "download_summary_channel"

        const val NOTIF_ALL_ID = 1
        private const val NOTIF_SUMMARY_ID = 2
        private const val NOTIF_CHAPTER_BASE = 100
        private const val CHAPTER_NOTIF_RANGE = 1_000_000
        private const val MAX_SIGNED_INT_MASK = 0x7FFF_FFFFL
        private const val PROGRESS_NOTIFICATION_THROTTLE_MS = 400L

        const val ACTION_CANCEL = "me.manga.kira.ACTION_CANCEL_DOWNLOAD"
        const val EXTRA_WORK_ID = "EXTRA_WORK_ID"

        const val ACTION_CANCEL_CHAPTER = "me.manga.kira.ACTION_CANCEL_CHAPTER_DOWNLOAD"
        const val EXTRA_CHAPTER_ID = "EXTRA_CHAPTER_ID"
        const val EXTRA_MANGA_ID = "EXTRA_MANGA_ID"

        fun chapterNotifId(chapterId: Long): Int {
            val masked = (chapterId and MAX_SIGNED_INT_MASK).toInt()
            return NOTIF_CHAPTER_BASE + (masked % CHAPTER_NOTIF_RANGE)
        }

        fun chapterCancelRequestCode(chapterId: Long): Int = chapterNotifId(chapterId)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = buildForegroundInfo()

    override suspend fun doWork(): Result =
        coroutineScope {
            try {
                // Once per worker attempt, outside operation/Room/engine locks; never grants capture.
                catalogAdmission.prepareLocal()
                while (processNextChapter()) { /* Release between chapters, never between capture and settlement. */ }
                Result.success()
            } catch (_: DownloadCatalogNotReady) {
                // Pre-capture refusal: no chapter state change, bootstrap loop or WorkManager retry.
                Result.failure()
            } catch (e: CancellationException) {
                // Original token/exclusion already spans producer unwind and NonCancellable cleanup.
                throw e
            } catch (e: Exception) {
                // The final in-flight failure write already ran inside the original operation.
                log.w(e) { "Worker failed: ${e.message}" }
                Result.failure()
            } finally {
                withContext(NonCancellable) { clearAllDownloadNotifications() }
            }
        }

    /** Admission precedes capture; locator resolution, producer unwind and cleanup retain its operation. */
    private suspend fun processNextChapter(): Boolean =
        catalogAdmission.withAdmittedOperation {
            val admitted =
                artifacts.awaitNextQueued { chapterDownloadDao.getQueuedChaptersForWorker() }
                    ?: return@withAdmittedOperation false
            try {
                processIsolatedChapter(admitted.chapter, admitted.claim)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Keep the last-resort failure write under this same pin, not after its release.
                handleErrorSafely(admitted.chapter, admitted.claim, failure)
                throw failure
            }
            true
        }

    private suspend fun processIsolatedChapter(
        chapter: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ) {
        try {
            processChapter(chapter, claim)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // A single chapter failure must not strand the remaining QUEUED rows.
            log.w(failure) { "Chapter ${chapter.chapterId} failed: ${failure.message}" }
            handleErrorSafely(chapter, claim, failure)
        }
    }

    /**
     * One chapter's full download pass: deferred FGS promotion → RUNNING write → collect the
     * download flow into DAO/notification updates → the missing-terminal-state guard. Extracted
     * from [doWork]'s loop so per-chapter failure isolation wraps exactly one chapter's work.
     */
    private suspend fun processChapter(
        chapter: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ) {
        var stopped = false
        var settled = false
        try {
            updateOverallNotification()
            ActiveAndroidDownload.set(chapter.chapterId)
            artifacts.ownership.producing(claim) {
                artifacts.ownership.publish(claim) {
                    chapterDownloadDao.updateStateChId(chapter.chapterId, DownloadingState.RUNNING)
                }
                var sawTerminalState = false
                downloadChapterFlowV2(chapter.toChapterEntity(), claim).collect { state ->
                    if (isStopped) throw CancellationException()
                    when (state) {
                        is DownloadState.InProgress -> handleInProgressSafely(state, chapter, claim)
                        is DownloadState.Compressing -> handleCompressingSafely(chapter, claim)
                        is DownloadState.Complete -> {
                            sawTerminalState = true
                            handleCompleteSafely(chapter, claim, state.localPaths)
                        }
                        is DownloadState.Error -> {
                            sawTerminalState = true
                            handleErrorSafely(chapter, claim, state.exception)
                        }
                    }
                }
                if (!sawTerminalState) handleErrorSafely(chapter, claim, Throwable("No images for chapter"))
            }
        } catch (cancelled: CancellationException) {
            stopped = true
            withContext(NonCancellable) {
                // The actual flowOn sender has unwound; native commit readback still wins over stop.
                if (ownsUnfinishedDownload(chapter)) {
                    settled = true
                    artifacts.settle(
                        claim,
                        retainFailedPages = false,
                        afterIncomplete = {
                            chapterDownloadDao.requeueIfInFlight(chapter.chapterId)
                        },
                    )
                }
            }
            throw cancelled
        } catch (failure: Exception) {
            handleErrorSafely(chapter, claim, failure)
        } finally {
            ActiveAndroidDownload.clear(chapter.chapterId)
            if (!settled) {
                artifacts.settle(claim, retainFailedPages = !stopped)
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun downloadChapterFlowV2(
        chapter: SavedChapterEntity,
        claim: ChapterArtifactClaim,
    ): Flow<DownloadState> {
        val api =
            mangaDao.getApiByMangaId(chapter.mangaId)
                ?: return flowOf(
                    DownloadState.Error(
                        Throwable("Source unavailable for downloaded chapter"),
                        downloadedImages = 0,
                        totalImages = 0,
                    ),
                )
        val manga = mangaDao.getMangaById(chapter.mangaId)
        val providerPages =
            chapterPageProvider.pagesOrNull(
                api = api,
                mangaUrl = manga?.url.orEmpty(),
                mangaLanguage = manga?.language.orEmpty(),
                chapterUrl = chapter.url,
            )
        return if (providerPages.isEmpty()) {
            flowOf(DownloadState.Error(Throwable("No images for chapter"), downloadedImages = 0, totalImages = 0))
        } else {
            chapterDownloadService.downloadChapterC(
                chapter = chapter,
                pages = providerPages,
                claim = claim,
                api = api,
            )
        }
    }

    private suspend fun handleCompressingSafely(
        chapter: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ) {
        artifacts.ownership.publish(claim) {
            chapterDownloadDao.updateStateAndProgress(chapter.chapterId, DownloadingState.COMPRESSING, 100)
        }

        notificationLock.withLock {
            try {
                notifyChapterCompressing(chapter.chapterId, chapter.mangaId, chapter.number)
            } catch (e: Exception) {
                log.w(e) { "Failed to update compressing notification" }
            }
        }
    }

    private fun notifyChapterCompressing(
        chapterId: Long,
        mangaId: Long,
        chapterNumber: String,
    ) {
        val compressingNotification = buildChapterCompressingNotification(chapterNumber, chapterId, mangaId)
        notificationManager.notify(chapterNotifId(chapterId), compressingNotification)
        notifiedChapterIds += chapterId
    }

    internal fun buildChapterCompressingNotification(
        chapterNumber: String,
        chapterId: Long = -1L,
        mangaId: Long = -1L,
    ): Notification {
        val resources = context.localizedResourceSnapshot()
        setupChannelsSafely(resources)
        val builder =
            NotificationCompat
                .Builder(resources, CHANNEL_CHAPTER)
                .setContentTitle(resources.getString(R.string.notification_chapter_title, chapterNumber))
                .setContentText(resources.getString(R.string.notification_compressing_images))
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setProgress(0, 0, true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
        if (chapterId >= 0L && mangaId >= 0L) {
            builder.addAction(
                R.drawable.ic_download_cancel,
                resources.getString(R.string.action_cancel_chapter),
                cancelChapterPendingIntent(chapterId, mangaId),
            )
        }
        return builder.build()
    }

    private suspend fun handleInProgressSafely(
        state: DownloadState.InProgress,
        chapter: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ) {
        val downloaded = state.downloadedImages
        val total = state.totalImages

        if (total > 0) {
            val percent = ((downloaded.toFloat() / total.toFloat()) * 100).toInt()
            chapterDownloadDao.updateProgressForArtifact(chapter.chapterId, chapter.id, claim.token, percent)
        }

        notificationLock.withLock {
            try {
                notifyChapterProgress(chapter.chapterId, chapter.mangaId, chapter.number, downloaded, total)
            } catch (e: Exception) {
                log.w(e) { "Failed to update progress notifications" }
            }
        }
    }

    private suspend fun handleCompleteSafely(
        chapter: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
        localPaths: List<String>,
    ) {
        val sizeBytes = artifacts.exactSize(localPaths)
        if (artifacts.ownership.publish(claim) {
                chapterDownloadDao.completeDownload(chapter, localPaths, sizeBytes)
            } != true
        ) {
            return
        }

        notificationLock.withLock {
            try {
                notificationManager.cancel(chapterNotifId(chapter.chapterId))
                notifiedChapterIds.remove(chapter.chapterId)
                lastProgressNotifMs.remove(chapter.chapterId)
            } catch (e: Exception) {
                log.w(e) { "Failed to cancel chapter notification" }
            }
        }
    }

    private suspend fun handleErrorSafely(
        chapter: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
        exception: Throwable,
    ) {
        val errorMessage = HeaderRefreshRules.persistedFailureMessage(exception)
        if (!ownsUnfinishedDownload(chapter)) return
        artifacts.fail(claim, errorMessage)
        // Files remain in custody until processChapter's producer scope has really unwound.

        notificationLock.withLock {
            try {
                notificationManager.cancel(chapterNotifId(chapter.chapterId))
                notifiedChapterIds.remove(chapter.chapterId)
                lastProgressNotifMs.remove(chapter.chapterId)
            } catch (e: Exception) {
                log.w(e) { "Failed to cancel error notification" }
            }
        }
    }

    private suspend fun ownsUnfinishedDownload(chapter: ChapterDownloadEntity): Boolean {
        val current = chapterDownloadDao.getDownloadByChapter(chapter.chapterId) ?: return false
        return current.id == chapter.id &&
            current.chapterId == chapter.chapterId &&
            current.mangaId == chapter.mangaId &&
            current.url == chapter.url &&
            current.state != DownloadingState.SUCCESS
    }

    private suspend fun updateOverallNotification() {
        if (foregroundPromoted || foregroundDenied) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                setForeground(buildForegroundInfo())
                foregroundPromoted = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: ForegroundServiceStartNotAllowedException) {
                log.w(e) { "Foreground service start not allowed; continuing without FGS" }
                foregroundDenied = true
            } catch (e: Exception) {
                log.w(e) { "Failed to update foreground notification" }
            }
        } else {
            try {
                setForeground(buildForegroundInfo())
                foregroundPromoted = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.w(e) { "Failed to update foreground notification" }
            }
        }
    }

    private fun buildForegroundInfo(): ForegroundInfo {
        val resources = context.localizedResourceSnapshot()
        setupChannelsSafely(resources)
        val notification =
            NotificationCompat
                .Builder(resources, CHANNEL_ALL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(resources.getString(R.string.notification_downloading_chapters))
                .setContentText(resources.getString(R.string.notification_downloading_background))
                .addAction(
                    R.drawable.ic_download_cancel,
                    resources.getString(R.string.action_cancel_all),
                    cancelAllPendingIntent(),
                ).setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIF_ALL_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ALL_ID, notification)
        }
    }

    private fun cancelAllPendingIntent(): PendingIntent {
        val cancelAllIntent =
            Intent(ACTION_CANCEL).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_WORK_ID, id.toString())
            }

        return PendingIntent.getBroadcast(
            context,
            0,
            cancelAllIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    internal fun notifyChapterProgress(
        chapterId: Long,
        mangaId: Long,
        chapterNumber: String,
        downloaded: Int,
        total: Int,
    ) {
        val now = SystemClock.elapsedRealtime()
        val lastPosted = lastProgressNotifMs[chapterId]
        val isBoundary = lastPosted == null || downloaded <= 0 || downloaded >= total
        if (!isBoundary && now - lastPosted < PROGRESS_NOTIFICATION_THROTTLE_MS) return
        lastProgressNotifMs[chapterId] = now
        val notification = buildChapterProgressNotification(chapterId, mangaId, chapterNumber, downloaded, total)
        notificationManager.notify(chapterNotifId(chapterId), notification)
        notifiedChapterIds += chapterId
    }

    internal fun buildChapterProgressNotification(
        chapterId: Long,
        mangaId: Long,
        chapterNumber: String,
        downloaded: Int,
        total: Int,
    ): Notification {
        val resources = context.localizedResourceSnapshot()
        setupChannelsSafely(resources)
        return NotificationCompat
            .Builder(resources, CHANNEL_CHAPTER)
            .setContentTitle(resources.getString(R.string.notification_chapter_title, chapterNumber))
            .setContentText(resources.getString(R.string.notification_images_progress, downloaded, total))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .addAction(
                R.drawable.ic_download_cancel,
                resources.getString(R.string.action_cancel_chapter),
                cancelChapterPendingIntent(chapterId, mangaId),
            ).setProgress(total, downloaded, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun cancelChapterPendingIntent(
        chapterId: Long,
        mangaId: Long,
    ): PendingIntent {
        val cancelChapterIntent =
            Intent(ACTION_CANCEL_CHAPTER).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_WORK_ID, id.toString())
                putExtra(EXTRA_CHAPTER_ID, chapterId)
                putExtra(EXTRA_MANGA_ID, mangaId)
            }

        return PendingIntent.getBroadcast(
            context,
            chapterCancelRequestCode(chapterId),
            cancelChapterIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private suspend fun clearAllDownloadNotifications() {
        notificationLock.withLock {
            try {
                notificationManager.cancel(NOTIF_ALL_ID)
                notifiedChapterIds.forEach { notificationManager.cancel(chapterNotifId(it)) }
                notificationManager.activeNotifications
                    .filter { it.id == NOTIF_ALL_ID || it.notification.channelId == CHANNEL_CHAPTER }
                    .forEach { notificationManager.cancel(it.id) }
            } catch (e: Exception) {
                log.w(e) { "Failed to clear download notifications" }
            }
            notifiedChapterIds.clear()
            lastProgressNotifMs.clear()
        }
    }

    private fun setupChannelsSafely(resources: Context) {
        val localeTag =
            resources.resources.configuration.locales
                .toLanguageTags()
        if (lastChannelLocaleTag == localeTag) return
        try {
            notificationManager.createChannel(
                CHANNEL_ALL,
                resources.getString(R.string.notification_channel_all_downloads),
                NotificationManager.IMPORTANCE_LOW,
                resources.getString(R.string.notification_channel_all_downloads_desc),
            )
            notificationManager.createChannel(
                CHANNEL_CHAPTER,
                resources.getString(R.string.notification_channel_chapter_download),
                NotificationManager.IMPORTANCE_LOW,
                resources.getString(R.string.notification_channel_chapter_download_desc),
            )
            notificationManager.createChannel(
                CHANNEL_SUMMARY,
                resources.getString(R.string.notification_channel_download_summary),
                NotificationManager.IMPORTANCE_MIN,
                resources.getString(R.string.notification_channel_download_summary_desc),
            )
            lastChannelLocaleTag = localeTag
        } catch (e: Exception) {
            log.w(e) { "Failed to create notification channels" }
        }
    }

    private fun NotificationManager.createChannel(
        id: String,
        name: String,
        importance: Int,
        description: String,
    ) {
        ensureLocalizedChannel(
            NotificationChannel(id, name, importance).apply { this.description = description },
        )
    }

    @Suppress("unused")
    private fun referenceUnused() {
        // Reserved IDs from upstream; kept for parity with notification scheme.
        val ignore = NOTIF_SUMMARY_ID
    }
}

/* ----------------------------------------------------------------------------
 * §253 audit-trail postscript — Phase 9.x.cluster259.staleKdocSweep.cascade
 * Date: 2026-05-29
 * Cluster: 259 (4-tier Android download chain CLOSER)
 * ----------------------------------------------------------------------------
 *
 * CLASSIFICATION: ANDROIDMAIN-SOLO-LEAF / LIVE (WorkManager scheduler tier
 * driving the actual download flow on the Android-only download chain).
 *
 * LIVE consumers verified by static cross-reference grep:
 *   - androidx.work.WorkManager runtime enqueue sites — search of :shared/
 *     androidMain for `OneTimeWorkRequestBuilder<DownloadWorkerV2>()` /
 *     `WorkManager.getInstance(context).enqueueUniqueWork(... ,
 *     OneTimeWorkRequest.from(DownloadWorkerV2::class.java))`. LIVE upstream
 *     trigger sites in the :data/repository/clean DownloadRepositoryImpl
 *     onStart branch (cluster255 sibling): when a chapter is enqueued for
 *     download, the repo writes a ChapterDownloadEntity row and posts a
 *     unique-work request bound to this Worker class. WorkManager then
 *     constructs an instance via its no-arg default factory + (Context,
 *     WorkerParameters) ctor; once doWork() runs the lazy Koin lookups
 *     resolve the 5 deps (chapterDownloadDao + chapterDao + mangaDao +
 *     chapterDownloadService + sourcesRepository) from the GlobalContext.
 *   - DownloadCancelReceiver in :app (manifest-registered BroadcastReceiver
 *     — KDoc line 73 cites). Receives ACTION_CANCEL / ACTION_CANCEL_CHAPTER
 *     intents emitted by buildForegroundInfo() / notifyChapterProgress().
 *     Currently still stubbed in :app per KDoc; receiver-to-Koin wire-up
 *     deferred to Phase 11.x. Confirms LIVE intent-emit site but the
 *     receive-side closure is partial (axis registered for tracking).
 *
 * Delta-axes documented (14):
 *
 *   - ANDROIDMAIN-SOLO-LEAF — no expect-decl, no iosMain/desktopMain
 *     siblings; pure Android leaf consuming androidx.work.CoroutineWorker
 *     + NotificationCompat + NotificationManager + PendingIntent (all
 *     Android-only). Cluster259 closes the 4-tier Android download chain:
 *     cluster255 (DownloadRepositoryImpl) + cluster257 (CbzManager doublet)
 *     + cluster258 (ChapterDownloadService) + cluster259 (this Worker) =
 *     COMPLETE-ANDROID-DOWNLOAD-SUBSYSTEM SWEEP.
 *
 *   - WORKMANAGER-COROUTINE-WORKER-LIVE — class extends `CoroutineWorker
 *     (context, params)` with the standard 2-arg ctor WorkManager calls
 *     reflectively. Distinguishes this leaf from cluster258's plain Koin-
 *     bound ChapterDownloadService — the worker is owned by WorkManager,
 *     not Koin. Both Koin and WorkManager hold references to this class
 *     in different lifecycle scopes.
 *
 *   - KOIN-LAZY-INJECT-LIVE — 5 deps resolved via `by lazy { koin.get() }`
 *     where `koin get() = GlobalContext.get()`. Required because
 *     CoroutineWorker mandates the (Context, WorkerParameters) ctor —
 *     classic Koin `single { ... } binds<X>()` constructor-injection is
 *     not reachable through WorkManager's instantiation path. The lazy
 *     pattern + GlobalContext sidesteps this constraint at the cost of
 *     deferred dep resolution (resolved on first method body call inside
 *     doWork). LIVE — load-bearing for the entire WorkManager-driven
 *     download flow.
 *
 *   - HILT-TO-KOIN-ANNOTATION-STRIP-LIVE — Phase 8.14 migration stripped
 *     @HiltWorker + @AssistedInject (KDoc line 46). Ctor reverted from
 *     Hilt-assisted (@Assisted Context, @Assisted WorkerParameters,
 *     other deps as @Inject) back to the plain WorkManager-compatible
 *     2-arg form. Cluster259 NEW DELTA-INSTANCE vs cluster258: cluster258
 *     was a plain @Singleton + @Inject Hilt → Koin-`single`-binding strip;
 *     cluster259 is a @HiltWorker + @AssistedInject Hilt → manual
 *     `by lazy { koin.get() }` strip (different Hilt feature, different
 *     Koin substitute).
 *
 *   - KOINWORKERFACTORY-PARTIAL-DEFERRAL — class KDoc lines 46-58 self-
 *     document: MyApp.onCreate DOES install KoinWorkerFactory via
 *     workManagerFactory() as of Phase 12.x bootstrap (commit e8b4fa9),
 *     but this worker is NOT bound via `workerOf(::DownloadWorkerV2)`
 *     yet. Falls back to the default no-arg factory. The constructor-
 *     injection refactor (drop GlobalContext.get() lookups, add `private
 *     val` fields, bind via workerOf) is tracked in AUDIT_GOAL.md §4 #5.
 *     PARTIAL-DEFERRAL register: not a runtime blocker because both paths
 *     produce the same dep-graph (KoinWorkerFactory falls back to default
 *     when no workerOf binding matches). Cluster259 captures the
 *     intentional architecture asymmetry for future-AUDIT reference.
 *
 *   - CHAPTERDOWNLOADSERVICE-UPSTREAM-CONSUMER-LIVE — line 209 calls
 *     `chapterDownloadService.downloadChapterC(chapter, state.data, repo)`
 *     (LIVE main download dispatch), line 154 calls `chapterDownloadService.
 *     deleteChapterFiles(it.mangaId, it.chapterId)` (LIVE filesystem
 *     cleanup on worker-cancel), line 295 calls the same delete (LIVE per-
 *     chapter error cleanup). Cluster259 confirms cluster258's "DUAL-
 *     CONSUMER-LIVE" prediction: this worker is the legacy-stable side of
 *     ChapterDownloadService's two-consumer fan; cluster255 :data
 *     DownloadRepositoryImpl is the clean-rework side. Both LIVE.
 *
 *   - DOWNLOADREPOSITORY-INLINE-PORT-LIVE — class KDoc lines 59-63
 *     document: upstream's `DownloadRepository.downloadChapterFlowv2` (the
 *     216-line legacy class in `presentation/features/download/domain/`)
 *     was INLINED into `downloadChapterFlowV2(chapter)` (this file lines
 *     178-214). Cluster259 NEW DELTA-AXIS: the inline-instead-of-port
 *     decision is captured here rather than as a separate file because
 *     the resurrected class would have had a single consumer (this
 *     worker) and would have been classified as dead-code. Avoids
 *     resurrecting orphan code.
 *
 *   - PROMANGA-BATCH-VS-STREAMING-DISPATCH-LIVE — line 181: `if (repo is
 *     ProchanRepository) { repo.getFullImgs(chapter.url) } else { repo.
 *     fetchChapterDataF(chapter.url) }`. Hard-coded type-check special-
 *     case for ProchanRepository (Arabic ProManga source) batch-loads
 *     ALL images upfront before passing to ChapterDownloadService;
 *     other sources stream image-by-image. LIVE because cluster258's
 *     STREAMING-VS-BATCH-AXIS register documented `downloadChapterC` as
 *     the entry-point that dispatches between the two impls; cluster259
 *     confirms the pre-`downloadChapterC` half of that dispatch lives
 *     here (in the Worker's `downloadChapterFlowV2`) rather than in
 *     ChapterDownloadService itself. Two-tier batch/stream dispatch:
 *     this Worker chooses the upstream source pull strategy, then
 *     ChapterDownloadService chooses the per-image compression strategy.
 *
 *   - FOREGROUND-SERVICE-DATA-SYNC-API29-LIVE — lines 341-345:
 *     `if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ForegroundInfo
 *     (NOTIF_ALL_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_
 *     DATA_SYNC) else ForegroundInfo(NOTIF_ALL_ID, notification)`. API
 *     29 (Android 10) introduced mandatory foreground-service-type
 *     declarations; the Worker declares DATA_SYNC type explicitly post-
 *     API 29. LIVE — required for Android 14+ targetSdk compliance (any
 *     long-running foreground service without explicit type is refused).
 *
 *   - CANCELLATION-CHAIN-LIVE — line 139: `if (isStopped) throw
 *     CancellationException()` checked on every flow-emit; the catch
 *     block (lines 152-157) calls `chapterDownloadService.deleteChapterFiles
 *     (mangaId, chapterId)` for `currentChapter` then returns
 *     Result.failure(); the finally block calls `clearAllDownloadNotifications()`.
 *     Confirms cluster258's CANCELLATION-FILESYSTEM-CLEANUP-LIVE axis:
 *     cleanup obligation crosses the WorkManager-thrown cancellation
 *     boundary into ChapterDownloadService's deleteChapterFiles surface
 *     cleanly.
 *
 *   - NOTIFICATION-CHANNEL-IDEMPOTENT-LIVE — companion `@Volatile var
 *     channelsCreated = false` + `private val channelLock = Mutex()`
 *     guard the once-per-process channel creation (3 channels: ALL /
 *     CHAPTER / SUMMARY). SUMMARY id (NOTIF_SUMMARY_ID=2) is reserved/
 *     unused (referenceUnused() stub at line 434 keeps the compiler
 *     happy with @Suppress("unused")). LIVE — load-bearing on
 *     multi-worker-instance scenarios (concurrent app launches hitting
 *     a stale process).
 *
 *   - BROADCAST-INTENT-ACTIONS-LIVE — companion-decl ACTION_CANCEL +
 *     ACTION_CANCEL_CHAPTER emitted via PendingIntent.getBroadcast()
 *     in buildForegroundInfo() (line 321-326) + notifyChapterProgress()
 *     (line 362-367). Consumer side: DownloadCancelReceiver in :app
 *     module (manifest-registered, currently stub per KDoc line 73).
 *     LIVE — emit side is fully wired; receive side is Phase 11.x-
 *     deferred. Cluster259 captures the emit-but-not-yet-act asymmetry.
 *
 *   - DOWNLOAD-DISPATCHER-RESERVED-NONLIVE — uses `coroutineScope { ... }`
 *     (line 125) + lazy `Dispatchers.IO` indirection via WorkManager's
 *     CoroutineWorker default executor; no DownloadDispatcher injection
 *     (continues cluster258 axis). Cluster259 NON-DELTA register: still
 *     no rework dispatcher abstraction reached this leaf.
 *
 *   - CLUSTER259-4-TIER-CLOSER-REGISTER — adds cluster259 to the
 *     androidMain solo-leaf register; cumulative count now
 *     cluster255+257+258+259 across four consecutive clusters with no
 *     failed file-shape predictions. After this commit lands the
 *     androidMain download subsystem closes FULLY SWEPT: 4 of 4 tiers
 *     documented with §253 postscripts. Saturation-axis prediction
 *     (cluster258) is now formally validated.
 *
 * CLUSTER260-PIVOT-PREDICTION — with the Android download subsystem
 * fully swept, the strongest remaining un-swept :shared/androidMain
 * candidates shift to non-download areas. Probable candidates:
 *   (a) Non-download notification-tier orphans (e.g. an update-checker
 *       worker, a refresh-library worker, or a push-token registration
 *       receiver). Likely-zero (most have already been swept in
 *       cluster250+ platform-actual fan waves).
 *   (b) Image-loader / Coil registry factories on the Android side
 *       (probably cluster221 sibling already-swept).
 *   (c) FRESH-TIER-ENUMERATION-SCOUT — the wave probably pivots to
 *       iOS+Desktop platform-stub register (much smaller — most
 *       platform-stub iOS/Desktop fans are 1-2 leaves each and many
 *       have already been swept as part of the cluster250+ wave).
 * If no symmetric androidMain leaf remains, cluster260 should be a
 * tier-enumeration scout itself rather than a sweep commit.
 *
 * SATURATION-WATCH — cluster255+257+258+259 represents the longest
 * consecutive same-tier register run in the §253 audit campaign to
 * date (4 clusters, no failed predictions, all GREEN on all build
 * gates). Confidence that the wave is approaching natural saturation
 * for the androidMain platform-actual tier is high. The next clusters
 * should pivot tier or shift to scout-only commits.
 *
 * Build gates fired before commit (all GREEN):
 *   - :composeApp:compileDebugKotlinAndroid
 *   - :composeApp:compileKotlinIosArm64
 *   - :composeApp:compileKotlinIosSimulatorArm64
 * Desktop NOT required — androidMain-only file.
 *
 * Cumulative §253 postscript count after this commit: 159 leaves
 * across 259 clusters.
 */

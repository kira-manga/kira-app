package me.manga.kira.presentation.features.download.domain.clean

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.manga.kira.core.dispatchers.platformIoDispatcher
import me.manga.kira.core.util.data_classes.HandelDataClasses.toChapterDownloadEntity
import me.manga.kira.core.util.runCatchingCancellable
import me.manga.kira.data.download.artifacts.ChapterDownloadArtifacts
import me.manga.kira.data.download.artifacts.QueuedArtifactAdmission
import me.manga.kira.data.download.artifacts.RestoredDownloadAdmission
import me.manga.kira.data.download.artifacts.RestoredNativePages
import me.manga.kira.data.download.selection.DownloadCatalogAdmission
import me.manga.kira.data.download.selection.DownloadCatalogNotReady
import me.manga.kira.data.local.dao.ChapterDownloadDao
import me.manga.kira.data.local.entity.ChapterArtifactClaim
import me.manga.kira.data.local.entity.ChapterArtifactOperation
import me.manga.kira.data.local.entity.ChapterDownloadEntity
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.platform.background.BackgroundExecutionGuard
import me.manga.kira.platform.download.BackgroundScheduler
import me.manga.kira.platform.download.BackgroundTransport
import me.manga.kira.platform.download.BackgroundWorkSignal
import me.manga.kira.platform.download.BgDownloadLog
import me.manga.kira.platform.download.DownloadOperationExclusion
import me.manga.kira.platform.download.IosBackgroundWorkController
import me.manga.kira.platform.download.StagedDownloadPage
import me.manga.kira.platform.download.TransferListener
import me.manga.kira.platform.download.TransferRequest
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.filesystem.chapterDir
import me.manga.kira.platform.media.PageBytePolicy
import me.manga.kira.platform.media.PageMediaInspector
import me.manga.kira.platform.media.inspectPageArchive
import me.manga.kira.platform.media.isPagePolicyRejection
import me.manga.kira.platform.notification.DownloadNotificationStrings
import me.manga.kira.platform.notification.DownloadNotifier
import me.manga.kira.platform.storage.DataStoreHelper
import me.manga.kira.presentation.features.download.data.DownloadingState
import okio.IOException
import okio.Path.Companion.toPath
import platform.Foundation.NSLock
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSThread
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * iOS [DownloadRepository] backed by a background `NSURLSession` (background-downloads M2–M5).
 *
 * Selected only when `DownloadEngineFlags.IOS_BACKGROUND_ENGINE_ENABLED` is `true`; otherwise iOS
 * keeps the proven `CoroutineDownloadRepositoryImpl`. Page transfers run through [BackgroundTransport]
 * (a background session), so they continue while the app is suspended. This class owns only the
 * platform-neutral orchestration and reuses the M1 collaborators ([ChapterPageResolver],
 * [ChapterFinalizer]) plus the M3 durable-state pieces ([DownloadManifestStore], [BackgroundReconciler]).
 *
 * Flow per chapter: QUEUED → (resolve + persist manifest + enqueue a rolling window) → RUNNING →
 * (pages land on disk) → DOWNLOADED → (finalize, foreground only) → SUCCESS.
 *
 * All meaningful behavior is traced under the `KiraBgDownload` tag ([BgDownloadLog]) for the test build.
 */
@Suppress("LargeClass", "TooManyFunctions")
@OptIn(ExperimentalForeignApi::class)
class BackgroundUrlSessionDownloadRepository(
    storage: BackgroundDownloadStorage,
    stages: ChapterDownloadStages,
    pageTransfer: BackgroundPageTransfer,
    host: BackgroundDownloadHost,
    // The live store supplies fresh retry headers and the user's compression opt-in.
    private val dataStoreHelper: DataStoreHelper,
    private val artifacts: ChapterDownloadArtifacts,
    private val operations: DownloadOperationExclusion,
    private val catalog: DownloadCatalogAdmission,
) : DownloadRepository,
    TransferListener,
    IosBackgroundWorkController {
    private val dao: ChapterDownloadDao = storage.downloads
    private val manifestStore: DownloadManifestStore = storage.manifests
    private val appFileSystem: AppFileSystem = storage.files
    private val chapterPageResolver: ChapterPageResolver = stages.resolver
    private val chapterFinalizer: ChapterFinalizer = stages.finalizer
    private val transport: BackgroundTransport = pageTransfer.transport
    private val mediaInspector: PageMediaInspector = pageTransfer.mediaInspector
    private val pageBytePolicy: PageBytePolicy = pageTransfer.pageBytePolicy
    private val applicationScope: CoroutineScope = host.applicationScope
    private val downloadNotifier: DownloadNotifier = host.downloadNotifier
    private val notificationStrings: DownloadNotificationStrings = host.notificationStrings
    private val backgroundScheduler: BackgroundScheduler = host.scheduler
    private val workSignal: BackgroundWorkSignal = host.workSignal
    private val backgroundGuard: BackgroundExecutionGuard = host.backgroundGuard

    private val mutex = Mutex()
    private val attempts = mutableMapOf<Long, ChapterArtifactClaim>()

    /** Only an explicit enqueue/Retry in this process may create otherwise unowned transfers. */
    private val explicitAttempts = mutableSetOf<String>()
    private val recoveredNativePages = mutableMapOf<String, MutableSet<Int>>()
    private val deferredRestoredAttempts = mutableSetOf<String>()
    private var restoredScanned = false
    private var parentAdmissionWaiter: Job? = null

    /** chapterIds with a finalize coroutine in flight — guards against double-finalize. (Guarded by [mutex].) */
    private val finalizing = mutableSetOf<Long>()

    /** Active per-chapter jobs tracked for clean expiration unwinding via [cancelInFlightBackgroundWork]. */
    private val resolveJobs = mutableMapOf<Long, Job>()
    private val prefetchJobs = mutableMapOf<Long, Job>()
    private val finalizeJobs = mutableMapOf<Long, Job>()
    private val jobRegistryLock = NSLock()
    private val activeBackgroundJobs = LinkedHashSet<Job>()

    /** Retained NSNotificationCenter observer tokens removed in [close]. */
    private val notificationObservers = mutableListOf<NSObjectProtocol>()

    @Volatile
    private var closed = false

    /** chapterIds with a resolve coroutine in flight (B6: the network scrape runs OFF [mutex], so a second
     *  pump pass must not launch a duplicate resolve for the same chapter). (Guarded by [mutex].) */
    private val resolving = mutableSetOf<Long>()

    /** chapterIds with a resolve-AHEAD (prefetch) scrape in flight — at most one at a time
     *  ([ResolveAheadRules] serializes on this set). (Guarded by [mutex].) */
    private val prefetching = mutableSetOf<Long>()

    /** Set when a prefetch scrape fails (challenge / 403 / rate-limit / anything): prefetching stays
     *  paused for [PREFETCH_FAILURE_BACKOFF] so a struggling source is never hammered by lookahead.
     *  The REAL resolve when a chapter's turn comes is unaffected. (Guarded by [mutex].) */
    private var prefetchPausedAtMark: TimeSource.Monotonic.ValueTimeMark? = null

    /** Serializes the heavy CBZ encode across chapters (CPU-bound) — held OUTSIDE [mutex]. */
    private val finalizeSemaphore = Semaphore(1)

    /** Whether the app is foregrounded. Drives [canCompressNow] (foreground compression is gated on a
     *  settled, healthy device; background compression needs a real BG-task window). */
    @Volatile
    private var appActive = false

    /** Monotonic mark of the last foreground entry (didBecomeActive). [canCompressNow] requires the app to
     *  have been foreground for [FOREGROUND_SETTLE] before allowing a foreground encode, so compression
     *  never collides with launch/reopen warm-up (the confirmed freeze). Null until the first foregrounding. */
    @Volatile
    private var foregroundedAtMark: TimeSource.Monotonic.ValueTimeMark? = null

    /** User opt-in to compress even while iOS Low Power Mode is active (settings toggle; default false =
     *  respect the battery-saving intent). Mirrors [DataStoreHelper.allowCompressionInLowPowerFlow]; kept as a
     *  plain cached field for the synchronous [canCompressNow] read (same advisory cross-thread pattern as
     *  [appActive]) and refreshed by the compression-gate watcher in `init`. */
    @Volatile
    private var allowLowPowerCompression = false

    // ---- per-chapter hot-path caches (all access under [mutex]) ----
    //
    // Page completion fires once per page (hundreds of times for a long webtoon chapter). Each call
    // used to re-read + JSON-parse the WHOLE manifest (`manifestStore.read`) AND list the WHOLE chapter
    // directory (`pagesOnDiskSet`) — O(pages) work × O(pages) callbacks = O(pages²), all under [mutex].
    // On a real device a 360-page chapter made that storm jank the whole app (the original lag report).
    // These three caches collapse the hot path to O(1):

    /** Chapter manifest, cached after first read/create. Only [DownloadManifest.pages] (index/url/headers)
     *  is read on the hot path and it is immutable post-creation, so the cache is never stale for
     *  progress/completion. Seeded by [reconcileChapterLocked] / [prepareLocked]; dropped by [clearChapterCaches]. */
    private val manifestCache = HashMap<Long, DownloadManifest>()

    /** Page indices known on disk, updated incrementally as pages land ([handlePageCompleteLocked]) and
     *  **re-grounded in real disk truth** by [reconcileChapterLocked] (which runs on every pump / window
     *  fill / relaunch) — so force-quit recovery is unaffected and a stale entry self-heals next reconcile. */
    private val onDiskCache = HashMap<Long, MutableSet<Int>>()

    /** Last percent handed to Room/notifier per chapter — lets [updateProgressLocked] skip an unchanged
     *  percent instead of re-writing Room + re-posting the notification on every single page. */
    private val lastPostedPercent = HashMap<Long, Int>()

    /** Verified page files `(pageIndex -> (path, sizeBytes))` for the current session. */
    private val verifiedPageCache = VerifiedPageRosterCache(appFileSystem, mediaInspector, pageBytePolicy)

    /** Chapters whose DOWNLOADED-transition bookkeeping (mark-readable + slot release) has already run —
     *  guards [markDownloadedAndMaybeFinalizeLocked] so a repeat page-complete / reconcile pass for an
     *  already-readable (CBZ-pending) chapter doesn't re-walk the dir + rewrite Room every tick. The CBZ
     *  retry for a deferred chapter comes from the pump's finalize sweep, not from re-running this.
     *  Dropped by [clearChapterCaches] (finalize attempt done / cancel / delete / fresh enqueue). */
    private val readableMarked = mutableSetOf<Long>()

    init {
        BgDownloadLog.log("engine.init", "engine" to "BackgroundUrlSession")
        initializeAppActiveState()
        transport.setListener(this)
        val center = NSNotificationCenter.defaultCenter
        notificationObservers +=
            center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, null) { _ ->
                if (closed) return@addObserverForName
                appActive = true
                foregroundedAtMark = TimeSource.Monotonic.markNow()
                BgDownloadLog.log("lifecycle.didBecomeActive")
                applicationScope.launch {
                    runCatalogContinuation("didBecomeActive") {
                        mutex.withLock { pumpLocked("didBecomeActive") }
                    }
                }
            }
        notificationObservers +=
            center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, null) { _ ->
                if (closed) return@addObserverForName
                appActive = false
                BgDownloadLog.log("lifecycle.didEnterBackground")
            }
        applicationScope.launch {
            BgDownloadLog.log("lifecycle.launch startupReconcile")
            runCatchingCancellable {
                // Native recovery must attach even while source/artifact admission is still closed.
                // Its own operation custody covers recovered tasks before they can deliver pages.
                transport.ensureReady()
                runCatalogContinuation("startup") {
                    mutex.withLock { pumpLocked("startup") }
                }
            }.onFailure { BgDownloadLog.error(it, "startup.pumpFailed") }
        }
        // Mirror queue state into the work signal (read synchronously by the iOS host's BG-task layer)
        // and ask the OS for a background CPU window when work first becomes pending.
        applicationScope.launch {
            var lastPending = false
            // conflate(): Room re-emits the whole-table flow on every write, so a bulk "Download all"
            // fires a burst of ~3N emissions. We only need the LATEST snapshot to refresh the signal —
            // conflate collapses the burst to one recompute instead of N, cutting enqueue-time churn.
            dao.observeAllDownloads().conflate().collect {
                // Treat the emission only as an invalidation. Never apply its pre-admission rows
                // after a selection/removal writer; capture the advisory snapshot under the gate.
                operations.withOperation {
                    val list = dao.observeAllDownloads().first()
                    // One-chapter-at-a-time Live Activity inputs, computed by the pure WorkSignalRules:
                    // whole-queue percent = the LEAD chapter's progress (what the Live Activity actually
                    // shows), NOT a sum/active.size average — that average REGRESSED as the divisor shrank
                    // when a 100% chapter left the active set (B8).
                    val s = WorkSignalRules.compute(list)
                    workSignal.update(s.pending, s.progressPercent, s.chapterProgress, s.leadChapterId, s.hasTransferWork)
                    BgDownloadLog.log(
                        "signal.update",
                        "pending" to s.pending,
                        "progress" to s.progressPercent,
                        "activeChapters" to s.activeCount,
                        "lead" to s.leadChapterId,
                    )
                    if (s.pending && !lastPending) {
                        BgDownloadLog.log("scheduler.requestProcessing", "reason" to "workBecamePending")
                        backgroundScheduler.scheduleProcessing()
                    }
                    lastPending = s.pending
                }
            }
        }
        // Compression-gate watcher — the SINGLE owner of deferred-finalize re-drives (the host bridge no
        // longer edge-pumps on stress changes). Collects the two device-stress flags + the user's Low-Power
        // opt-in: caches the opt-in for the synchronous [canCompressNow] read, and when the effective
        // deferral CLEARS (thermal cooled, Low Power Mode turned off, OR the user opted in) with work still
        // pending, re-drives the finalize sweep so a chapter parked as "paused (Low Power Mode)" starts
        // compressing immediately instead of waiting for the next app background/foreground cycle.
        applicationScope.launch {
            var wasDeferred = false
            combine(
                workSignal.thermallyStressed,
                workSignal.lowPowerMode,
                dataStoreHelper.allowCompressionInLowPowerFlow,
            ) { thermal, lowPower, allowLpm ->
                allowLowPowerCompression = allowLpm
                CompressionGateRules.isDeferred(thermal, lowPower, allowLpm)
            }.collect { deferred ->
                if (wasDeferred && !deferred && workSignal.hasPendingWork) {
                    BgDownloadLog.log("compressionGate.clearedPump")
                    runCatchingCancellable {
                        transport.ensureReady()
                        runCatalogContinuation("compressionGateCleared") {
                            mutex.withLock { pumpLocked("compressionGateCleared") }
                        }
                    }.onFailure { BgDownloadLog.error(it, "compressionGate.pumpFailed") }
                }
                wasDeferred = deferred
            }
        }
    }

    private fun initializeAppActiveState() {
        if (NSThread.isMainThread) {
            sampleAppActiveOnMain()
        } else {
            dispatch_async(dispatch_get_main_queue()) {
                if (!closed) sampleAppActiveOnMain()
            }
        }
    }

    private fun sampleAppActiveOnMain() {
        val isActive =
            UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive
        if (isActive && !appActive) {
            appActive = true
            if (foregroundedAtMark == null) {
                foregroundedAtMark = TimeSource.Monotonic.markNow()
            }
            BgDownloadLog.log("lifecycle.initActive")
        }
    }

    fun close() {
        closed = true
        val center = NSNotificationCenter.defaultCenter
        notificationObservers.forEach { center.removeObserver(it) }
        notificationObservers.clear()
    }

    private fun trackBackgroundJob(job: Job) {
        if (!job.isActive) return
        jobRegistryLock.lock()
        try {
            if (job.isActive) activeBackgroundJobs.add(job)
        } finally {
            jobRegistryLock.unlock()
        }
        job.invokeOnCompletion {
            jobRegistryLock.lock()
            try {
                activeBackgroundJobs.remove(job)
            } finally {
                jobRegistryLock.unlock()
            }
        }
    }

    override suspend fun cancelInFlightBackgroundWork(timeoutMillis: Long) {
        workSignal.setBackgroundProcessingActive(false)
        val jobsToCancel =
            run {
                jobRegistryLock.lock()
                try {
                    activeBackgroundJobs.toList()
                } finally {
                    jobRegistryLock.unlock()
                }
            }
        jobsToCancel.forEach { it.cancel() }
        if (jobsToCancel.isEmpty()) return
        BgDownloadLog.log("bgWork.cancelInFlight", "jobs" to jobsToCancel.size, "timeoutMs" to timeoutMillis)
        val unwound =
            withTimeoutOrNull(timeoutMillis) {
                jobsToCancel.forEach { runCatching { it.join() } }
                true
            } ?: false
        if (!unwound) {
            BgDownloadLog.warn("bgWork.cancelInFlight.timedOut", "timeoutMs" to timeoutMillis)
        }
    }

    // ---- DownloadRepository: observable stream ----

    override fun observeAllDownloads(): Flow<List<ChapterDownloadEntity>> = dao.observeAllDownloads()

    // ---- DownloadRepository: mutating ops ----

    override suspend fun enqueueChapterDownload(
        chapter: SavedChapterEntity,
        title: String,
        mangaApi: String,
    ): Unit =
        withContext(Dispatchers.Default) {
            transport.ensureReady()
            withCatalogAdmission {
                mutex.withLock {
                    scanRestoredBeforeEnqueueLocked()
                    val claim =
                        artifacts.enqueue(chapter, chapter.toChapterDownloadEntity(apiName = mangaApi, title = title))
                            ?: return@withLock
                    attempts[chapter.id]?.let { forgetAttemptAuthorization(it) }
                    attempts[chapter.id] = claim
                    explicitAttempts += claim.token
                    clearChapterCaches(chapter.id)
                    artifacts.ownership.files(claim) { manifestStore.delete(chapter.mangaId, chapter.id) }
                    fillWindowLocked()
                }
            }
        }

    override suspend fun retryChapterDownload(expected: ChapterDownloadEntity): Boolean =
        withContext(platformIoDispatcher) {
            transport.ensureReady()
            withCatalogAdmission {
                val original =
                    mutex.withLock {
                        scanRestoredBeforeEnqueueLocked()
                        retainedFailedClaimLocked(expected)
                    }
                // A committed repair may have lost its suspend return. Drain only exact proved custody,
                // outside the engine mutex; the ordinary compare-and-reserve still decides Retry.
                if (original != null) settleMissingRestored(original)
                mutex.withLock {
                    val claim =
                        artifacts.retry(expected) { token -> prepareRetryManifest(expected, token) }
                            ?: return@withLock false
                    attempts[expected.chapterId]?.let { forgetAttemptAuthorization(it) }
                    attempts[expected.chapterId] = claim
                    explicitAttempts += claim.token
                    clearChapterCaches(expected.chapterId)
                    fillWindowLocked()
                    true
                }
            }
        }

    /** Atomic file publication precedes QUEUED visibility under the existing retry file pin. */
    private fun prepareRetryManifest(
        expected: ChapterDownloadEntity,
        token: String,
    ) {
        manifestStore.cleanOrphanedStaging(expected.mangaId, expected.chapterId)
        if (!manifestStore.exists(expected.mangaId, expected.chapterId)) return
        val retained =
            checkNotNull(manifestStore.read(expected.mangaId, expected.chapterId)) {
                "Retained download manifest is unreadable"
            }
        check(retained.api == expected.api) { "Retained download manifest source changed" }
        manifestStore.write(
            retained.copy(
                attemptToken = token,
                pages = retained.pages.map { if (it.policyRejected) it else it.copy(attempts = 0) },
            ),
        )
    }

    override suspend fun deleteDownload(chapterId: Long): Unit =
        operations.withOperation {
            artifacts.ownership.awaitReady()
            val row = mutex.withLock { dao.getDownloadByChapter(chapterId) } ?: return@withOperation
            try {
                check(
                    artifacts.deleteAttempt(row) { claim ->
                        mutex.withLock {
                            transport.cancelChapter(chapterId, claim.token)
                            forgetAttemptAuthorization(claim)
                            clearChapterCaches(chapterId)
                            runCatching { downloadNotifier.clear(chapterId.toInt()) }
                        }
                    },
                ) { "Download cleanup could not be settled" }
            } finally {
                scheduleFollowups(ReceiverFollowups().apply { fillWindow = true })
            }
        }

    override suspend fun onCancel(chapterId: Long): Unit =
        operations.withOperation {
            artifacts.ownership.awaitReady()
            val claim = mutex.withLock { cancelLocked(chapterId) }
            try {
                // Revoke is synchronous; observe cleanup outside the engine mutex after real users drain.
                if (claim != null) check(artifacts.settleCancelled(claim)) { "Download cleanup could not be settled" }
            } finally {
                scheduleFollowups(ReceiverFollowups().apply { fillWindow = true })
            }
        }

    private suspend fun cancelLocked(chapterId: Long): ChapterArtifactClaim? {
        val claim = artifacts.cancel(chapterId, CANCELLED_BY_USER) ?: return null
        transport.cancelChapter(chapterId, claim.token)
        forgetAttemptAuthorization(claim)
        clearChapterCaches(chapterId)
        runCatching { downloadNotifier.clear(chapterId.toInt()) }
        return claim
    }

    override suspend fun cancelARunningChapter(
        chapterId: Long,
        mangaId: Long,
    ) = onCancel(chapterId)

    override suspend fun cancelAllDownloads(): Unit =
        operations.withOperation {
            artifacts.ownership.awaitReady()
            val claims =
                mutex.withLock {
                    dao
                        .observeAllDownloads()
                        .first()
                        .filter { it.state in WorkSignalRules.ACTIVE_STATES }
                        .mapNotNull { cancelLocked(it.chapterId) }
                }
            var settled = true
            claims.forEach { if (!artifacts.settleCancelled(it)) settled = false }
            check(settled) { "Download cleanup could not be settled" }
        }

    override suspend fun reconcileInterruptedDownloads() {
        transport.ensureReady()
        withCatalogAdmission {
            mutex.withLock {
                BgDownloadLog.log("reconcile.requested")
                pumpLocked("reconcileInterrupted")
            }
        }
    }

    /** Nested public calls may skip preparation, never the adapter's actual same-graph proof. */
    private suspend fun <T> withCatalogAdmission(action: suspend () -> T): T {
        if (currentCoroutineContext()[DownloadOperationExclusion.Operation] == null) catalog.prepareLocal()
        return catalog.withAdmittedOperation {
            artifacts.ownership.awaitReady()
            action()
        }
    }

    /** A refusal parks until an external edge; it is not a chapter failure or a retry signal. */
    private suspend fun runCatalogContinuation(
        reason: String,
        action: suspend () -> Unit,
    ) {
        try {
            withCatalogAdmission(action)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: DownloadCatalogNotReady) {
            BgDownloadLog.log("catalog.parked", "reason" to reason)
        } catch (failure: Throwable) {
            BgDownloadLog.error(failure, "catalog.continuationFailed", "reason" to reason)
        }
    }

    /**
     * Called only after the transport's admitted event window drains. Refreshes durable pending work
     * independently of the advisory collector, then requests continuation before completing on main.
     * Admission and the fresh query have a short timeout; expiry keeps work unknown, unlike parent cancellation.
     * [requestProcessing] directly submits the host's BGProcessing request, without another async hop.
     * No reconciliation, retry delay, producer drain or CBZ encode is joined by this completion tail.
     */
    suspend fun completeBackgroundEventWindow(
        requestProcessing: () -> Unit,
        completionHandler: () -> Unit,
    ) {
        var pendingOrUnknown = true
        try {
            val refreshed =
                withTimeoutOrNull(COMPLETION_REFRESH_TIMEOUT_MS) {
                    operations.withOperation {
                        val snapshot = WorkSignalRules.compute(dao.observeAllDownloads().first())
                        workSignal.update(
                            snapshot.pending,
                            snapshot.progressPercent,
                            snapshot.chapterProgress,
                            snapshot.leadChapterId,
                            snapshot.hasTransferWork,
                        )
                        snapshot.pending
                    }
                }
            if (refreshed == null) {
                BgDownloadLog.warn("session.pendingWork.refreshTimedOut")
            } else {
                pendingOrUnknown = refreshed
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            BgDownloadLog.error(failure, "session.pendingWork.refreshFailed")
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                try {
                    if (pendingOrUnknown) requestProcessing()
                } finally {
                    completionHandler()
                }
            }
        }
    }

    // ---- TransferListener (callbacks from the background session delegate queue) ----

    override fun onPageComplete(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        attemptToken: String,
        page: StagedDownloadPage,
        operation: DownloadOperationExclusion.Operation,
        acknowledge: () -> Unit,
    ) {
        val followups = ReceiverFollowups()
        // Enter finally before the first suspension, including an already-cancelled application scope.
        launchRetainedOperation(operation) {
            try {
                withContext(followups) {
                    operations.withOperation {
                        if (!awaitCallbackReadiness(chapterId)) return@withOperation
                        try {
                            mutex.withLock {
                                acceptReceivedPageLocked(mangaId, chapterId, pageIndex, attemptToken, page)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            BgDownloadLog.error(failure, "page.complete.failed", "chapterId" to chapterId)
                            recordPageFailure(
                                PageFailureReport(
                                    mangaId = mangaId,
                                    chapterId = chapterId,
                                    pageIndex = pageIndex,
                                    attemptToken = attemptToken,
                                    message = failure.message,
                                    enqueueImmediately = false,
                                ),
                            )
                        }
                    }
                }
            } finally {
                disposeReceivedPage(chapterId, page, acknowledge)
                scheduleFollowups(followups)
            }
        }
    }

    private suspend fun acceptReceivedPageLocked(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        attemptToken: String,
        page: StagedDownloadPage,
    ) {
        val claim = callbackClaimLocked(mangaId, chapterId, attemptToken) ?: return
        rememberNativePages(claim, setOf(pageIndex))
        recheckRestoredAfterReceipt(claim)
        artifacts.ownership.producing(claim) {
            val manifest = cachedManifest(mangaId, chapterId) ?: return@producing
            if (manifest.pages.none { it.index == pageIndex && !it.policyRejected }) return@producing
            val publishedPath =
                artifacts.ownership.files(claim) {
                    page.publish(appFileSystem.chapterDir(mangaId, chapterId), pageIndex)
                } ?: return@producing
            verifiedPageCache.recordPublished(chapterId, publishedPath, pageIndex)
            handlePageCompleteLocked(mangaId, chapterId, pageIndex)
        }
    }

    private fun disposeReceivedPage(
        chapterId: Long,
        page: StagedDownloadPage,
        acknowledge: () -> Unit,
    ) {
        try {
            page.discard() // Never deletes another attempt's live chapter directory.
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // An undeletable private stage remains owned by the existing next-startup staging prune.
            BgDownloadLog.error(failure, "page.staging.retained", "chapterId" to chapterId)
        } finally {
            acknowledge()
        }
    }

    override fun onPageFailed(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        attemptToken: String,
        message: String?,
        operation: DownloadOperationExclusion.Operation,
        acknowledge: () -> Unit,
    ) {
        val followups = ReceiverFollowups()
        launchRetainedOperation(operation) {
            try {
                withContext(followups) {
                    operations.withOperation {
                        if (awaitCallbackReadiness(chapterId)) {
                            recordPageFailure(
                                PageFailureReport(
                                    mangaId = mangaId,
                                    chapterId = chapterId,
                                    pageIndex = pageIndex,
                                    attemptToken = attemptToken,
                                    message = message,
                                    enqueueImmediately = true,
                                ),
                            )
                        }
                    }
                }
            } finally {
                acknowledge()
                scheduleFollowups(followups)
            }
        }
    }

    /** Called after receiver ACK/owned cleanup; the application scope inherits no caller operation. */
    private fun scheduleFollowups(followups: ReceiverFollowups) {
        followups.retries.forEach(::scheduleRetry)
        if (!followups.pump &&
            !followups.fillWindow &&
            !followups.prefetch &&
            !followups.settleRetry &&
            followups.finalizeChapterIds.isEmpty() &&
            followups.restoredChapterIds.isEmpty()
        ) {
            return
        }
        applicationScope.launch {
            runCatalogContinuation("ownedFollowup") {
                mutex.withLock {
                    // Hints only: recapture under fresh admission, never an old row/manifest.
                    followups.restoredChapterIds.forEach { chapterId ->
                        dao
                            .getDownloadByChapter(chapterId)
                            ?.takeIf { it.state in WorkSignalRules.ACTIVE_STATES }
                            ?.let { claimLocked(it) }
                    }
                    if (followups.pump) {
                        pumpLocked("ownedFollowup")
                    } else if (followups.fillWindow || followups.restoredChapterIds.isNotEmpty()) {
                        fillWindowLocked()
                    }
                    followups.finalizeChapterIds.forEach { launchFinalize(it) }
                    if (followups.prefetch && !followups.pump) maybePrefetchLocked()
                    if (followups.settleRetry) {
                        if (canCompressNow()) {
                            pumpLocked("settleRetry")
                        } else {
                            scheduleSettleRetryLocked()
                        }
                    }
                }
            }
        }
    }

    /** Admission failures dispose/acknowledge the callback, never rewrite its retry ledger. */
    private suspend fun awaitCallbackReadiness(chapterId: Long): Boolean =
        try {
            artifacts.ownership.awaitReady()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            BgDownloadLog.error(failure, "page.admission.failed", "chapterId" to chapterId)
            false
        }

    /** Receiver-side publication failures use the same bounded retry path as native transfer failures. */
    private suspend fun recordPageFailure(report: PageFailureReport) {
        try {
            mutex.withLock {
                val claim =
                    callbackClaimLocked(report.mangaId, report.chapterId, report.attemptToken) ?: return@withLock
                rememberNativePages(claim, setOf(report.pageIndex))
                recheckRestoredAfterReceipt(claim)
                handlePageFailedLocked(report)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            BgDownloadLog.error(failure, "page.failed.persistence", "chapterId" to report.chapterId)
            try {
                mutex.withLock {
                    callbackClaimLocked(report.mangaId, report.chapterId, report.attemptToken)?.let { claim ->
                        currentAttempt(claim)?.let { failChapterLocked(it, "Download retry state could not be read") }
                        fillWindowLocked()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (recoveryFailure: Exception) {
                // A second storage/transport failure must not escape the delegate's launched job.
                // Keep the retained state for a later pump; acknowledgement remains in its finally.
                BgDownloadLog.error(recoveryFailure, "page.failed.recovery", "chapterId" to report.chapterId)
            }
        }
    }

    private suspend fun callbackClaimLocked(
        mangaId: Long,
        chapterId: Long,
        token: String,
    ): ChapterArtifactClaim? {
        val claim =
            artifacts.ownership
                .currentClaim(chapterId)
                ?.takeIf {
                    it.token == token &&
                        it.owner.mangaId == mangaId &&
                        it.operation == ChapterArtifactOperation.DOWNLOAD
                }?.takeIf { currentAttempt(it) != null }
        if (claim != null) attempts[chapterId] = claim
        return claim
    }

    private suspend fun claimLocked(
        entity: ChapterDownloadEntity,
        admitted: ChapterArtifactClaim? = null,
    ): ChapterArtifactClaim? {
        val retained = attempts[entity.chapterId]
        val claim =
            admitted ?: retained?.takeIf { it.downloadId == entity.id && currentAttempt(it) != null }
                ?: artifacts.claim(entity) ?: return null
        if (retained?.token != claim.token) {
            retained?.let { forgetAttemptAuthorization(it) }
            clearChapterCaches(entity.chapterId)
        }
        attempts[entity.chapterId] = claim
        return admitClaimLocked(entity, claim)
    }

    private suspend fun admitClaimLocked(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ): ChapterArtifactClaim? =
        try {
            when (inspectClaimLocked(entity, claim)) {
                RestoredDownloadAdmission.READY -> {
                    deferredRestoredAttempts.remove(claim.token)
                    claim
                }
                RestoredDownloadAdmission.DEFERRED -> {
                    deferredRestoredAttempts += claim.token
                    null
                }
                RestoredDownloadAdmission.FAILED -> {
                    settleMissingRestoredLocked(claim)
                    null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failChapterLocked(entity, "Download manifest could not be read")
            null
        }

    private suspend fun settleMissingRestoredLocked(claim: ChapterArtifactClaim) {
        // Scheduling is not a drain wait under mutex. Unknown readback keeps the original claim.
        launchRetainedOperation(currentOperation()) {
            withContext(NonCancellable) { settleMissingRestored(claim) }
        }
    }

    private suspend fun settleMissingRestored(claim: ChapterArtifactClaim) {
        if (!artifacts.settleMissingRestoredFailure(claim)) return
        mutex.withLock {
            if (attempts[claim.owner.chapterId]?.token != claim.token) return@withLock
            attempts.remove(claim.owner.chapterId)
            forgetAttemptAuthorization(claim)
            clearChapterCaches(claim.owner.chapterId)
            BgDownloadLog.log("reconcile.missing.retryRequired", "chapterId" to claim.owner.chapterId)
        }
    }

    /** The map retains the original pre-write claim, never a freshly looked-up replacement token. */
    private fun retainedFailedClaimLocked(row: ChapterDownloadEntity): ChapterArtifactClaim? =
        attempts[row.chapterId]?.takeIf {
            row.state == DownloadingState.FAILED &&
                it.downloadId == row.id &&
                it.owner.mangaId == row.mangaId &&
                it.owner.chapterUrl == row.url
        }

    private suspend fun inspectClaimLocked(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ): RestoredDownloadAdmission =
        artifacts.ownership.files(claim) {
            val manifest = withContext(platformIoDispatcher) { manifestStore.read(entity.mangaId, entity.chapterId) }
            val validManifestCustody =
                manifest == null ||
                    (
                        manifest.api == entity.api &&
                            (manifest.attemptToken == null || manifest.attemptToken == claim.token)
                    )
            check(validManifestCustody) {
                "Download manifest custody changed"
            }
            val admission =
                if (claim.token in explicitAttempts) {
                    RestoredDownloadAdmission.READY
                } else {
                    recoverRestoredLocked(entity, claim, manifest).also { decision ->
                        // A legitimately persisted QUEUED or mid-chapter crashed RUNNING attempt admitted
                        // cleanly on startup may proceed to download its remaining pages.
                        if (decision == RestoredDownloadAdmission.READY &&
                            (entity.state == DownloadingState.QUEUED || entity.state == DownloadingState.RUNNING)
                        ) {
                            explicitAttempts += claim.token
                        }
                    }
                }
            if (admission == RestoredDownloadAdmission.READY) {
                withContext(platformIoDispatcher) {
                    // Only an admitted attempt may remove staging or bind a legacy readable roster.
                    manifestStore.cleanOrphanedStaging(entity.mangaId, entity.chapterId)
                    if (manifest != null && manifest.attemptToken == null) manifestStore.write(manifest.copy(attemptToken = claim.token))
                }
            }
            admission
        } ?: RestoredDownloadAdmission.DEFERRED

    private suspend fun recoverRestoredLocked(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
        manifest: DownloadManifest?,
    ): RestoredDownloadAdmission =
        try {
            val inFlight = transport.inFlightPages(entity.chapterId, claim.token)
            rememberNativePages(claim, inFlight)
            artifacts.reconcileRestoredUnderFilePin(
                claim,
                entity,
                manifest,
                RestoredNativePages(inFlight, recoveredNativePages[claim.token].orEmpty()),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            RestoredDownloadAdmission.DEFERRED
        }

    private fun rememberNativePages(
        claim: ChapterArtifactClaim,
        pages: Set<Int>,
    ) {
        if (pages.isNotEmpty()) recoveredNativePages.getOrPut(claim.token) { mutableSetOf() }.addAll(pages)
    }

    private fun forgetAttemptAuthorization(claim: ChapterArtifactClaim) {
        explicitAttempts.remove(claim.token)
        recoveredNativePages.remove(claim.token)
        deferredRestoredAttempts.remove(claim.token)
    }

    private fun mayReplacePage(
        claim: ChapterArtifactClaim,
        pageIndex: Int,
    ): Boolean = claim.token in explicitAttempts || pageIndex in recoveredNativePages[claim.token].orEmpty()

    /** Only a deferred restored probe needs rechecking; ordinary native callbacks stay O(1).
     * Classify after ACK without pumping RUNNING pages past their retry delay. */
    private suspend fun recheckRestoredAfterReceipt(claim: ChapterArtifactClaim) {
        if (claim.token in deferredRestoredAttempts) {
            currentCoroutineContext()[ReceiverFollowups]?.restoredChapterIds?.add(claim.owner.chapterId)
        }
    }

    /** First explicit enqueue can follow a parked startup; classify old rows before occupying slots. */
    private suspend fun scanRestoredBeforeEnqueueLocked() {
        if (restoredScanned) return
        dao
            .observeAllDownloads()
            .first()
            .filter { it.state in WorkSignalRules.ACTIVE_STATES }
            .forEach { claimLocked(it) }
        restoredScanned = true
    }

    private suspend fun currentAttempt(claim: ChapterArtifactClaim): ChapterDownloadEntity? {
        val row = dao.getDownloadByChapter(claim.owner.chapterId) ?: return null
        if (row.id != claim.downloadId || row.mangaId != claim.owner.mangaId || row.url != claim.owner.chapterUrl) return null
        return row.takeIf { artifacts.ownership.publish(claim) { true } == true }
    }

    /** The captured parent's child survives a cancelled caller; only actual job completion releases it. */
    private fun launchRetainedOperation(
        operation: DownloadOperationExclusion.Operation,
        completed: () -> Unit = {},
        action: suspend () -> Unit,
    ): Job {
        val child = operation.retain()
        val job =
            try {
                applicationScope.launch(child, start = CoroutineStart.UNDISPATCHED) { action() }
            } catch (failure: Throwable) {
                child.release()
                throw failure
            }
        job.invokeOnCompletion {
            child.release()
            completed()
        }
        return job
    }

    /** Internal callers already own admission before the engine/artifact mutex; never wait here. */
    private suspend fun currentOperation(): DownloadOperationExclusion.Operation =
        checkNotNull(currentCoroutineContext()[DownloadOperationExclusion.Operation]) {
            "Download operation must be acquired before capturing engine inputs"
        }

    private suspend fun launchOwned(
        claim: ChapterArtifactClaim,
        finished: suspend () -> Unit = {},
        action: suspend () -> Unit,
    ): Job {
        val followups = ReceiverFollowups()
        return launchRetainedOperation(currentOperation(), completed = { scheduleFollowups(followups) }) {
            try {
                withContext(followups) { artifacts.ownership.producing(claim, action) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                BgDownloadLog.error(failure, "artifact.producer.failed", "chapterId" to claim.owner.chapterId)
            } finally {
                withContext(NonCancellable + followups) {
                    // Runs even when revocation won BEFORE producing admitted the action. Guards
                    // set by the caller must never be left stuck by a skipped/cancelled launch.
                    runCatching { finished() }
                        .onFailure { BgDownloadLog.error(it, "artifact.producer.finishFailed", "chapterId" to claim.owner.chapterId) }
                    runCatching {
                        if (artifacts.ownership.publish(claim) { true } != true) artifacts.settle(claim)
                    }.onFailure { BgDownloadLog.error(it, "artifact.settlement.retained", "chapterId" to claim.owner.chapterId) }
                }
            }
        }
    }

    private fun readManifest(
        mangaId: Long,
        chapterId: Long,
    ): DownloadManifest? {
        val manifest = manifestStore.read(mangaId, chapterId) ?: return null
        if (manifest.attemptToken == null || manifest.attemptToken != attempts[chapterId]?.token) {
            throw IOException("Download manifest custody changed")
        }
        return manifest
    }

    // ---- locked internals (callers hold [mutex]) ----

    private suspend fun pumpLocked(reason: String) {
        currentCoroutineContext()[ReceiverFollowups]?.let {
            it.pump = true
            return
        }
        val snapshot = dao.observeAllDownloads().first()
        // FAILED rows are outside active admission, but a lost repair return may still retain custody.
        snapshot.mapNotNull(::retainedFailedClaimLocked).forEach { settleMissingRestoredLocked(it) }
        val all =
            snapshot
                .filter { it.state in WorkSignalRules.ACTIVE_STATES }
                .filter { claimLocked(it) != null }
        restoredScanned = true
        BgDownloadLog.log(
            "pump.start",
            "reason" to reason,
            "queued" to all.count { it.state == DownloadingState.QUEUED },
            "running" to all.count { it.state == DownloadingState.RUNNING },
            "downloaded" to all.count { it.state == DownloadingState.DOWNLOADED },
        )
        // 1. Catch-up sweep: re-drive DOWNLOADED **or COMPRESSING** chapters (deferred completions, leftovers
        // from a prior session, B1 crash-recovery) when compression is admitted (canCompressNow — foreground
        // settled+healthy, or a background window; NOT during launch/reopen, which is the freeze). Each in its
        // own coroutine (launchFinalize) so the encode never holds the mutex. COMPRESSING is included for B1:
        // a kill mid-CBZ strands the row (the encode runs on applicationScope, not a cancellable BG-task Job);
        // the idempotent finalize re-runs (loose pages still on disk — markReadable kept it readable).
        val finalizePending = all.filter { it.state == DownloadingState.DOWNLOADED || it.state == DownloadingState.COMPRESSING }
        val useCbz = dataStoreHelper.useCbzFormatFlow.first()
        if (!useCbz || canCompressNow()) {
            finalizePending.forEach { launchFinalize(it.chapterId) }
        } else if (finalizePending.isNotEmpty()) {
            // Deferred while foreground only because the app hasn't settled yet (the launch pump runs at
            // didBecomeActive+0s, always inside FOREGROUND_SETTLE): re-pump once at the settle deadline,
            // else leftover DOWNLOADED chapters sit "Finalizing…" all session with nothing to re-drive them.
            scheduleSettleRetryLocked()
        }
        // 2. Reconcile admitted RUNNING chapters (owned page retry / detect done|fail).
        // Reuses the step-1 snapshot: everything that mutates RUNNING rows holds [mutex] (the off-mutex
        // finalize coroutines only touch DOWNLOADED/COMPRESSING→SUCCESS), so a second full-table read
        // here could never observe a different RUNNING set.
        all
            .filter { it.state == DownloadingState.RUNNING }
            .forEach { entity ->
                val manifest = readManifest(entity.mangaId, entity.chapterId)
                if (manifest != null) {
                    reconcileChapterLocked(entity, manifest)
                } else {
                    BgDownloadLog.log("manifest.missing", "chapterId" to entity.chapterId, "fallback" to "explicitResolve")
                    prepareLocked(entity)
                }
            }
        // 3. Prepare QUEUED chapters up to the rolling window.
        fillWindowLocked()
        // 4. Top up the resolve-ahead window (manifests only; no-op when filled/paused/disabled).
        maybePrefetchLocked()
    }

    /**
     * Strict chapter-by-chapter **transfer**: start a QUEUED chapter only while fewer than
     * [CHAPTER_CONCURRENCY] (= 1) chapters are actively TRANSFERRING. The slot is held only by `RUNNING`
     * (scrape + page transfer) — NOT by `DOWNLOADED`/`COMPRESSING`. Once a chapter's pages are all on disk
     * it is marked readable and frees the slot immediately (see [markDownloadedAndMaybeFinalizeLocked]),
     * so the next chapter transfers while the previous one's CBZ is built as decoupled post-processing
     * (compression is CPU; transfers are out-of-process — overlapping them is free, and it stops a
     * CPU-gated CBZ from ever stalling the queue). Still never two chapters transferring at once.
     */
    private suspend fun fillWindowLocked() {
        currentCoroutineContext()[ReceiverFollowups]?.let {
            it.fillWindow = true
            return
        }
        parentAdmissionWaiter?.cancel()
        parentAdmissionWaiter = null
        // Only an in-flight TRANSFER occupies the slot. A DOWNLOADED (readable, CBZ-pending) or COMPRESSING
        // chapter is post-transfer work that must not block the next transfer. Use an indexed COUNT, not a
        // whole-table scan: bulk "Download all" calls this once per enqueue, and every enqueue after the
        // first sees the slot full and returns on the COUNT alone — no history-inclusive SELECT *, no
        // queued-list fetch (the prior O(N) full scans under the mutex were the bulk-enqueue lag).
        val winMark = TimeSource.Monotonic.markNow() // DLPERF: time inside the engine mutex (incl. resolve)
        val active = dao.countByState(DownloadingState.RUNNING)
        var slots = (CHAPTER_CONCURRENCY - active).coerceAtLeast(0)
        if (slots <= 0) {
            BgDownloadLog.log("window.fill", "active" to active, "freeSlots" to 0, "concurrency" to CHAPTER_CONCURRENCY)
            return
        }
        val queued = dao.getQueuedChapters()
        BgDownloadLog.log(
            "window.fill",
            "active" to active,
            "queued" to queued.size,
            "freeSlots" to slots,
            "concurrency" to CHAPTER_CONCURRENCY,
        )
        val remaining = queued.toMutableList()
        while (slots > 0 && remaining.isNotEmpty()) {
            val admission = artifacts.scanQueued(remaining)
            val attempt = admission.attempt
            if (attempt == null) {
                resumeAfterParentReopen(admission)
                break
            }
            remaining.removeAll { it.id == attempt.chapter.id }
            if (prepareLocked(attempt.chapter, attempt.claim)) slots--
        }
        BgDownloadLog.dlperf("window.ms", "queued" to queued.size, "ms" to winMark.elapsedNow().inWholeMilliseconds)
    }

    /**
     * Fast, zero-scrape / zero-CBZ continuation executed BEFORE `acknowledge()` when page N/N finishes
     * inside a background `NSURLSession` event window. Only already-manifested QUEUED chapters are
     * promoted and enqueued into [transport]; any unmanifested chapter falls back to post-ack [fillWindowLocked].
     */
    private suspend fun fillManifestBackedWindowLocked() {
        val active = dao.countByState(DownloadingState.RUNNING)
        var slots = (CHAPTER_CONCURRENCY - active).coerceAtLeast(0)
        if (slots <= 0) return
        val queued = dao.getQueuedChapters()
        if (queued.isEmpty()) return
        val remaining = queued.toMutableList()
        var needsPostAckFill = false
        while (slots > 0 && remaining.isNotEmpty() && !needsPostAckFill) {
            val attempt = artifacts.scanQueued(remaining).attempt
            val canContinue =
                attempt != null && manifestStore.exists(attempt.chapter.mangaId, attempt.chapter.chapterId)
            if (!canContinue) {
                needsPostAckFill = true
            } else {
                val candidate = checkNotNull(attempt)
                remaining.removeAll { it.id == candidate.chapter.id }
                val started =
                    runCatchingCancellable {
                        prepareManifestBackedLocked(candidate.chapter, candidate.claim)
                    }.getOrElse { failure ->
                        BgDownloadLog.error(
                            failure,
                            "window.manifestContinuation.failed",
                            "chapterId" to candidate.chapter.chapterId,
                        )
                        needsPostAckFill = true
                        false
                    }
                if (started) slots--
            }
        }
        if (needsPostAckFill) {
            currentCoroutineContext()[ReceiverFollowups]?.fillWindow = true
        }
    }

    private suspend fun prepareManifestBackedLocked(
        entity: ChapterDownloadEntity,
        admitted: ChapterArtifactClaim,
    ): Boolean {
        val claim = claimLocked(entity, admitted)
        val existing = claim?.let { readManifest(entity.mangaId, entity.chapterId) }
        val claimedRunning =
            when {
                claim == null || existing == null -> false
                entity.state != DownloadingState.QUEUED -> true
                artifacts.ownership.publish(claim) { dao.claimQueuedAsRunning(entity.chapterId) } == 1 -> {
                    BgDownloadLog.log(
                        "state.transition",
                        "chapterId" to entity.chapterId,
                        "from" to "QUEUED",
                        "to" to "RUNNING",
                    )
                    true
                }
                else -> {
                    BgDownloadLog.log("prepare.claim.raced", "chapterId" to entity.chapterId)
                    false
                }
            }
        if (claimedRunning && existing != null) {
            val runningRow = dao.getDownloadByChapter(entity.chapterId) ?: entity
            BgDownloadLog.log("manifest.continuation", "chapterId" to entity.chapterId, "pages" to existing.pages.size)
            reconcileChapterLocked(runningRow, existing)
        }
        return claimedRunning && existing != null
    }

    /** One cancellable waiter, outside the engine mutex and every producer/file-use scope. */
    private fun resumeAfterParentReopen(admission: QueuedArtifactAdmission) {
        if (admission.parentReopens.isEmpty()) return
        val waiter = applicationScope.launch(start = CoroutineStart.LAZY) { resumeWindow(admission) }
        parentAdmissionWaiter = waiter
        waiter.start()
    }

    private suspend fun resumeWindow(admission: QueuedArtifactAdmission) {
        val running = currentCoroutineContext()[Job]
        try {
            admission.awaitParentReopen()
            runCatalogContinuation("parentReopened") {
                mutex.withLock {
                    if (parentAdmissionWaiter !== running) return@withLock
                    parentAdmissionWaiter = null
                    fillWindowLocked()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            BgDownloadLog.error(failure, "admission.resume.failed")
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { if (parentAdmissionWaiter === running) parentAdmissionWaiter = null }
            }
        }
    }

    private suspend fun prepareLocked(
        entity: ChapterDownloadEntity,
        admitted: ChapterArtifactClaim? = null,
    ): Boolean {
        val claim = claimLocked(entity, admitted) ?: return false
        val claimedRunning =
            entity.state != DownloadingState.QUEUED ||
                artifacts.ownership.publish(claim) { dao.claimQueuedAsRunning(entity.chapterId) } == 1
        if (!claimedRunning) {
            BgDownloadLog.log("prepare.claim.raced", "chapterId" to entity.chapterId)
        } else {
            if (entity.state == DownloadingState.QUEUED) {
                BgDownloadLog.log(
                    "state.transition",
                    "chapterId" to entity.chapterId,
                    "from" to "QUEUED",
                    "to" to "RUNNING",
                )
            }
            dispatchPreparedLocked(entity, claim)
        }
        return claimedRunning
    }

    private suspend fun dispatchPreparedLocked(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ) {
        val existing = readManifest(entity.mangaId, entity.chapterId)
        when {
            existing != null -> {
                BgDownloadLog.log("manifest.read", "chapterId" to entity.chapterId, "pages" to existing.pages.size)
                reconcileChapterLocked(entity, existing)
            }
            entity.chapterId in prefetching ->
                BgDownloadLog.log("prepare.awaitingPrefetch", "chapterId" to entity.chapterId)
            !resolving.add(entity.chapterId) ->
                BgDownloadLog.log("prepare.resolve.alreadyInFlight", "chapterId" to entity.chapterId)
            else -> launchResolve(entity, claim)
        }
    }

    /**
     * B6: resolve a chapter's pages (network scrape) OFF [mutex], then re-acquire the lock only for the
     * fast manifest write + reconcile. The caller has already claimed the row RUNNING under the lock and
     * added it to [resolving]; this releases that guard in `finally`.
     */
    private suspend fun launchResolve(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ) {
        val job =
            launchOwned(claim, finished = {
                val running = currentCoroutineContext()[Job]
                mutex.withLock {
                    resolving.remove(entity.chapterId)
                    if (resolveJobs[entity.chapterId] === running) resolveJobs.remove(entity.chapterId)
                }
            }) {
                backgroundGuard.runGuarded("kira.bg.resolve.${entity.chapterId}") {
                    executeResolve(entity, claim)
                }
            }
        if (job.isActive) {
            resolveJobs[entity.chapterId] = job
            trackBackgroundJob(job)
        }
    }

    private suspend fun executeResolve(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ) {
        BgDownloadLog.log("prepare.resolve.start", "chapterId" to entity.chapterId)
        val resolved = resolveChapterPages(entity, claim) ?: return
        if (resolved.imageUrls.isEmpty()) {
            BgDownloadLog.warn("prepare.resolve.empty", "chapterId" to entity.chapterId)
            mutex.withLock {
                if (currentAttempt(claim) != null) failResolveLocked(entity.chapterId, "No images for chapter")
            }
            return
        }
        mutex.withLock { finishResolvedChapterLocked(entity, claim, resolved) }
    }

    private suspend fun resolveChapterPages(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ): ResolvedChapter? {
        val resolveMark = TimeSource.Monotonic.markNow()
        return try {
            chapterPageResolver.resolve(entity).also {
                BgDownloadLog.dlperf(
                    "resolve.ms",
                    "chapterId" to entity.chapterId,
                    "pages" to it.imageUrls.size,
                    "ms" to resolveMark.elapsedNow().inWholeMilliseconds,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            BgDownloadLog.error(t, "prepare.resolve.failed", "chapterId" to entity.chapterId)
            val failMsg = HeaderRefreshRules.persistedFailureMessage(t)
            if (failMsg == CLOUDFLARE_CHALLENGE) {
                BgDownloadLog.log("prepare.resolve.cloudflare", "chapterId" to entity.chapterId)
            }
            mutex.withLock {
                if (currentAttempt(claim) != null) failResolveLocked(entity.chapterId, failMsg)
            }
            null
        }
    }

    private suspend fun finishResolvedChapterLocked(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
        resolved: ResolvedChapter,
    ) {
        val current = currentAttempt(claim)
        if (current == null || current.state != DownloadingState.RUNNING) {
            BgDownloadLog.log(
                "prepare.resolve.discarded",
                "chapterId" to entity.chapterId,
                "state" to current?.state,
            )
            return
        }
        val manifest =
            readManifest(entity.mangaId, entity.chapterId)
                ?: buildManifest(entity, resolved).also {
                    if (!persistManifestLocked(it)) return
                    BgDownloadLog.log(
                        "manifest.created",
                        "chapterId" to entity.chapterId,
                        "pages" to it.pages.size,
                    )
                }
        reconcileChapterLocked(current, manifest)
    }

    private fun buildManifest(
        entity: ChapterDownloadEntity,
        resolved: ResolvedChapter,
    ): DownloadManifest =
        DownloadManifest(
            mangaId = entity.mangaId,
            chapterId = entity.chapterId,
            api = entity.api,
            attemptToken = checkNotNull(attempts[entity.chapterId]).token,
            pages =
                resolved.pages.mapIndexed { index, page ->
                    ManifestPage(index = index, url = page.url, headers = page.headers)
                },
        )

    // ---- limited resolve-ahead (owner-approved 2026-07-02) ----

    /**
     * Top up the resolve-ahead window: prefetch the manifest of ONE not-yet-manifested chapter
     * among the next [RESOLVE_AHEAD_WINDOW] queued (processing order), so the brief background wake
     * at chapter completion only needs manifest-read + task-enqueue — not a network scrape — to
     * keep a multi-chapter batch moving (the pre-iOS-26 batch-continuation gap). Selection rules
     * are the pure [ResolveAheadRules] (window cap, one-scrape-at-a-time, no duplicate work); this
     * adds the failure backoff ([prefetchPausedAtMark]) so a struggling source is left alone.
     * Called at reconcile/pump end — never from the enqueue hot path. Transfers stay strictly
     * one-chapter-at-a-time; a prefetched QUEUED chapter gets a manifest, never live transfers.
     */
    private suspend fun maybePrefetchLocked() {
        currentCoroutineContext()[ReceiverFollowups]?.let {
            it.prefetch = true
            return
        }
        if (RESOLVE_AHEAD_WINDOW <= 0 || prefetching.isNotEmpty()) return
        prefetchPausedAtMark?.let { paused ->
            if (paused.elapsedNow() < PREFETCH_FAILURE_BACKOFF) return
            prefetchPausedAtMark = null
        }
        val queued = dao.getQueuedChapters()
        if (queued.isEmpty()) return
        val byId = queued.associateBy { it.chapterId }
        val targetId =
            ResolveAheadRules.selectNextPrefetch(
                queuedInProcessingOrder = queued.map { it.chapterId },
                window = RESOLVE_AHEAD_WINDOW,
                resolving = resolving,
                prefetching = prefetching,
                // This is only a resolve-ahead selection hint. Admission validates the retained
                // roster under its file pin; unreadable bytes are not permission to scrape again.
                hasManifest = { id -> byId.getValue(id).let { manifestStore.exists(it.mangaId, it.chapterId) } },
            ) ?: return
        val entity = byId.getValue(targetId)
        val claim = claimLocked(entity) ?: return
        prefetching.add(targetId)
        launchPrefetchResolve(entity, claim)
    }

    /**
     * Resolve a QUEUED chapter's pages ahead of its turn and persist the manifest — OFF [mutex],
     * like [launchResolve]. The row is NOT claimed and NO transfers are enqueued; the chapter stays
     * QUEUED and starts through the normal window fill (which then hits the manifest fast path).
     * If the chapter's turn arrives mid-scrape ([prepareLocked] sees it in [prefetching] and
     * defers), the completion acts as the real resolve: success → persist + reconcile (transfers
     * enqueue); failure → [failResolveLocked]. A failure for a still-QUEUED chapter leaves the row
     * untouched (its real attempt will classify/fail it through the normal path) and pauses
     * prefetching. Header staleness is a non-issue: reconcile/retry overlay FRESH site headers (B3)
     * at enqueue time regardless of when the manifest was written.
     */
    private suspend fun launchPrefetchResolve(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ) {
        val job =
            launchOwned(claim, finished = {
                val running = currentCoroutineContext()[Job]
                mutex.withLock {
                    prefetching.remove(entity.chapterId)
                    if (prefetchJobs[entity.chapterId] === running) prefetchJobs.remove(entity.chapterId)
                    // Chain the next top-up (no-op when admission is closed/paused/disabled).
                    runCatching { maybePrefetchLocked() }
                }
            }) {
                backgroundGuard.runGuarded("kira.bg.prefetch.${entity.chapterId}") {
                    // Space chained top-ups; the network scrape must remain outside the engine mutex.
                    delay(PREFETCH_SPACING_MS)
                    BgDownloadLog.log("prefetch.resolve.start", "chapterId" to entity.chapterId)
                    val resolved = resolvePrefetch(entity, claim) ?: return@runGuarded
                    mutex.withLock { if (currentAttempt(claim) != null) completePrefetchLocked(entity, resolved) }
                }
            }
        if (job.isActive) {
            prefetchJobs[entity.chapterId] = job
            trackBackgroundJob(job)
        }
    }

    private suspend fun resolvePrefetch(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
    ): ResolvedChapter? =
        runCatchingCancellable { chapterPageResolver.resolve(entity) }.getOrElse { failure ->
            handlePrefetchFailure(entity, failure, claim)
            null
        }

    private suspend fun handlePrefetchFailure(
        entity: ChapterDownloadEntity,
        failure: Throwable,
        claim: ChapterArtifactClaim,
    ) {
        val message = HeaderRefreshRules.persistedFailureMessage(failure)
        val isChallenge = message == CLOUDFLARE_CHALLENGE
        BgDownloadLog.warn(
            "prefetch.resolve.failed",
            "chapterId" to entity.chapterId,
            "challenge" to isChallenge,
        )
        mutex.withLock {
            pausePrefetchLocked()
            // Turn arrived mid-scrape: this is now the real resolve, so surface its failure.
            if (currentAttempt(claim)?.state == DownloadingState.RUNNING) {
                failResolveLocked(entity.chapterId, message)
            }
        }
    }

    private suspend fun completePrefetchLocked(
        entity: ChapterDownloadEntity,
        resolved: ResolvedChapter,
    ) {
        val current = dao.getDownloadByChapter(entity.chapterId)
        when {
            current == null || current.id != entity.id ->
                BgDownloadLog.log("prefetch.discarded", "chapterId" to entity.chapterId, "reason" to "rowGone")
            resolved.imageUrls.isEmpty() -> failEmptyPrefetchLocked(current)
            current.state == DownloadingState.QUEUED -> persistQueuedPrefetchLocked(entity, resolved)
            current.state == DownloadingState.RUNNING -> promotePrefetchLocked(entity, current, resolved)
            else ->
                BgDownloadLog.log("prefetch.discarded", "chapterId" to entity.chapterId, "state" to logState(current.state))
        }
    }

    private suspend fun failEmptyPrefetchLocked(current: ChapterDownloadEntity) {
        BgDownloadLog.warn("prefetch.resolve.empty", "chapterId" to current.chapterId)
        pausePrefetchLocked()
        if (current.state == DownloadingState.RUNNING) {
            failResolveLocked(current.chapterId, "No images for chapter")
        }
    }

    private suspend fun persistQueuedPrefetchLocked(
        entity: ChapterDownloadEntity,
        resolved: ResolvedChapter,
    ) {
        if (readManifest(entity.mangaId, entity.chapterId) == null) {
            val manifest = buildManifest(entity, resolved)
            if (!persistManifestLocked(manifest)) return
            BgDownloadLog.log(
                "prefetch.manifest.written",
                "chapterId" to entity.chapterId,
                "pages" to manifest.pages.size,
            )
        }
    }

    private suspend fun promotePrefetchLocked(
        entity: ChapterDownloadEntity,
        current: ChapterDownloadEntity,
        resolved: ResolvedChapter,
    ) {
        // Turn arrived mid-scrape: only a persisted manifest may reach reconcile/transfer enqueue.
        BgDownloadLog.log("prefetch.promotedToResolve", "chapterId" to entity.chapterId)
        val existing = readManifest(entity.mangaId, entity.chapterId)
        val manifest = existing ?: buildManifest(entity, resolved)
        if (existing == null && !persistManifestLocked(manifest)) return
        reconcileChapterLocked(current, manifest)
    }

    private fun pausePrefetchLocked() {
        prefetchPausedAtMark = TimeSource.Monotonic.markNow()
        BgDownloadLog.warn("prefetch.paused", "forMs" to PREFETCH_FAILURE_BACKOFF.inWholeMilliseconds)
    }

    private suspend fun persistManifestLocked(manifest: DownloadManifest): Boolean {
        return try {
            val claim =
                attempts[manifest.chapterId]?.takeIf { it.token == manifest.attemptToken }
                    ?: return false
            artifacts.ownership.files(claim) { manifestStore.write(manifest) } != null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            pausePrefetchLocked()
            failResolveLocked(manifest.chapterId, "Download manifest could not be saved")
            false
        }
    }

    private suspend fun reconcileChapterLocked(
        entity: ChapterDownloadEntity,
        manifest: DownloadManifest,
    ) {
        val claim = attempts[entity.chapterId]?.takeIf { it.token == manifest.attemptToken } ?: return
        if (currentAttempt(claim)?.id != entity.id) return
        manifestCache[entity.chapterId] = manifest
        val onDisk = artifacts.ownership.files(claim) { pagesOnDiskSet(entity.mangaId, entity.chapterId) } ?: return
        // Re-ground the hot-path caches in real disk truth. Reconcile runs on every pump / window fill /
        // relaunch, so this is what keeps the incrementally-maintained onDiskCache honest across
        // force-quit, OS-killed transfers, and resume — the per-page path only ever ADDS to it.
        onDiskCache[entity.chapterId] = onDisk.toMutableSet()
        val inFlight = transport.inFlightPages(entity.chapterId, claim.token)
        val plan = BackgroundReconciler.plan(manifest, onDisk, inFlight, MAX_ATTEMPTS)
        BgDownloadLog.log(
            "reconcile.plan",
            "chapterId" to entity.chapterId,
            "roomState" to logState(entity.state),
            "manifestPages" to manifest.pages.size,
            "onDisk" to onDisk.size,
            "inFlight" to inFlight.size,
            "toEnqueue" to plan.toEnqueue.size,
            "complete" to plan.isComplete,
            "failedPage" to plan.failedPageIndex,
        )
        updateProgressLocked(entity, manifest, onDisk.size)
        when {
            plan.failedPageIndex != null -> {
                val rejected = manifest.pages.any { it.index == plan.failedPageIndex && it.policyRejected }
                failChapterLocked(
                    entity,
                    if (rejected) {
                        "__page_policy_rejected__:ENCODED_OR_NATIVE_POLICY"
                    } else {
                        "Page ${plan.failedPageIndex} failed after $MAX_ATTEMPTS attempts"
                    },
                )
            }
            plan.isComplete ->
                markDownloadedAndMaybeFinalizeLocked(entity.chapterId)
            plan.toEnqueue.isNotEmpty() -> {
                val byIndex = manifest.pages.associateBy { it.index }
                // Refresh only when the current catalog permits captures. Opt-out also strips old
                // captured values from the saved manifest; read at most once for this batch.
                val live = freshSiteHeaders(manifest.api, chapterPageResolver.headerPolicy(manifest.api))
                val pendingPages = plan.toEnqueue.filter { mayReplacePage(claim, it) }.mapNotNull(byIndex::get)
                BgDownloadLog.log("reconcile.enqueue", "chapterId" to entity.chapterId, "pages" to plan.toEnqueue.size)
                if (pendingPages.isNotEmpty()) {
                    artifacts.ownership.publish(claim) {
                        // Both the store read and ownership admission can suspend across catalog changes.
                        val headerPolicy = chapterPageResolver.headerPolicy(manifest.api)
                        val requests =
                            pendingPages.map { mp ->
                                val headers = HeaderRefreshRules.headersForPolicy(headerPolicy, frozen = mp.headers, fresh = live)
                                TransferRequest(
                                    mangaId = entity.mangaId,
                                    chapterId = entity.chapterId,
                                    pageIndex = mp.index,
                                    url = mp.url,
                                    headers = headers,
                                    attemptToken = claim.token,
                                    api = manifest.api,
                                )
                            }
                        transport.enqueue(requests)
                    }
                } else if (inFlight.isEmpty()) {
                    // Guard against stranding CHAPTER_CONCURRENCY = 1 forever when unauthorized pages cannot enqueue.
                    BgDownloadLog.warn("reconcile.stranded.unauthorized", "chapterId" to entity.chapterId)
                    failChapterLocked(entity, null)
                }
            }
            else -> BgDownloadLog.log("reconcile.waitInFlight", "chapterId" to entity.chapterId, "inFlight" to inFlight.size)
        }
        // A chapter is actively transferring and we have CPU right now — the moment resolve-ahead
        // pays for: top up the next queued chapters' manifests (no-op when filled/paused/disabled).
        maybePrefetchLocked()
    }

    private suspend fun handlePageCompleteLocked(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
    ) {
        val entity = dao.getDownloadByChapter(chapterId) ?: return
        if (entity.state == DownloadingState.RUNNING || entity.state == DownloadingState.DOWNLOADED) {
            recordPageCompleteLocked(entity, mangaId, pageIndex)
        } else {
            BgDownloadLog.log("page.complete.ignored", "chapterId" to chapterId, "state" to logState(entity.state))
        }
    }

    private suspend fun recordPageCompleteLocked(
        entity: ChapterDownloadEntity,
        mangaId: Long,
        pageIndex: Int,
    ) {
        val chapterId = entity.chapterId
        val manifest =
            cachedManifest(mangaId, chapterId) ?: run {
                BgDownloadLog.log("manifest.missing", "chapterId" to chapterId, "fallback" to "pump")
                pumpLocked("pageCompleteNoManifest")
                return
            }
        if (entity.mangaId != mangaId || manifest.pages.none { it.index == pageIndex && !it.policyRejected }) {
            return
        }
        // The transport already published the file; update the O(1), idempotent hot-path cache.
        val onDisk = cachedOnDisk(mangaId, chapterId)?.apply { add(pageIndex) } ?: return
        updateProgressLocked(entity, manifest, onDisk.size)
        BgDownloadLog.log(
            "page.complete",
            "chapterId" to chapterId,
            "onDisk" to onDisk.size,
            "total" to manifest.pages.size,
        )
        if (manifest.pages.all { it.index in onDisk }) {
            markDownloadedAndMaybeFinalizeLocked(chapterId)
            if (currentCoroutineContext()[ReceiverFollowups] == null) {
                fillWindowLocked()
            }
        } else {
            val claim = attempts[chapterId]?.takeIf { it.token == manifest.attemptToken } ?: return
            runCatchingCancellable {
                refillRollingWindowLocked(entity, manifest, claim, onDisk)
            }.onFailure { failure ->
                BgDownloadLog.error(failure, "reconcile.refill.failed", "chapterId" to chapterId)
            }
        }
    }

    private suspend fun refillRollingWindowLocked(
        entity: ChapterDownloadEntity,
        manifest: DownloadManifest,
        claim: ChapterArtifactClaim,
        onDisk: Set<Int>,
    ) {
        if (entity.state != DownloadingState.RUNNING) return
        val inFlight = transport.inFlightPages(entity.chapterId, claim.token)
        val plan = BackgroundReconciler.plan(manifest, onDisk, inFlight, MAX_ATTEMPTS)
        val byIndex = manifest.pages.associateBy { it.index }
        val pendingPages = plan.toEnqueue.filter { mayReplacePage(claim, it) }.mapNotNull(byIndex::get)
        if (pendingPages.isNotEmpty()) {
            val live = freshSiteHeaders(manifest.api, chapterPageResolver.headerPolicy(manifest.api))
            BgDownloadLog.log("reconcile.refill", "chapterId" to entity.chapterId, "pages" to pendingPages.size)
            artifacts.ownership.publish(claim) {
                val headerPolicy = chapterPageResolver.headerPolicy(manifest.api)
                val requests =
                    pendingPages.map { mp ->
                        val headers =
                            HeaderRefreshRules.headersForPolicy(headerPolicy, frozen = mp.headers, fresh = live)
                        TransferRequest(
                            mangaId = entity.mangaId,
                            chapterId = entity.chapterId,
                            pageIndex = mp.index,
                            url = mp.url,
                            headers = headers,
                            attemptToken = claim.token,
                            api = manifest.api,
                        )
                    }
                transport.enqueue(requests)
            }
        }
    }

    private suspend fun handlePageFailedLocked(report: PageFailureReport) {
        val mangaId = report.mangaId
        val chapterId = report.chapterId
        val pageIndex = report.pageIndex
        val message = report.message
        val entity = runningFailedPageEntity(mangaId, chapterId, pageIndex)
        val claim = if (entity != null) attempts[chapterId] else null
        if (entity == null || claim == null) return
        val attemptCount = incrementPageAttemptLocked(entity, claim, pageIndex, message) ?: return
        manifestCache.remove(chapterId)
        BgDownloadLog.log(
            "retry.attemptIncremented",
            "chapterId" to chapterId,
            "pageIndex" to pageIndex,
            "attempt" to attemptCount,
            "max" to MAX_ATTEMPTS,
        )
        when (val decision = TransferRetryRules.decide(attemptCount, MAX_ATTEMPTS, message)) {
            is TransferRetryRules.Decision.FailChapter -> {
                BgDownloadLog.warn(
                    "retry.exhausted",
                    "chapterId" to chapterId,
                    "pageIndex" to pageIndex,
                    "attempt" to attemptCount,
                    "challenge" to decision.isChallenge,
                )
                val failMsg =
                    if (decision.isChallenge) {
                        CLOUDFLARE_CHALLENGE
                    } else {
                        message ?: "Page $pageIndex failed after $MAX_ATTEMPTS attempts"
                    }
                failChapterLocked(entity, failMsg)
                fillWindowLocked()
            }
            is TransferRetryRules.Decision.Retry -> {
                val enqueuedImmediately =
                    report.enqueueImmediately &&
                        tryImmediateRetryLocked(claim, mangaId, chapterId, pageIndex, decision.delayMs)
                if (!enqueuedImmediately) {
                    scheduleRetry(chapterId, pageIndex, attemptCount, decision.delayMs, claim.token)
                }
            }
        }
    }

    private suspend fun incrementPageAttemptLocked(
        entity: ChapterDownloadEntity,
        claim: ChapterArtifactClaim,
        pageIndex: Int,
        message: String?,
    ): Int? =
        try {
            artifacts.ownership.files(claim) {
                manifestStore.incrementAttempt(
                    entity.mangaId,
                    entity.chapterId,
                    pageIndex,
                    policyRejected = isPagePolicyRejection(message),
                    attemptToken = claim.token,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Do not keep retrying on a refusal that could not be persisted. Room's FAILED state
            // stops the chapter; the existing manifest/originals remain for explicit user recovery.
            failChapterLocked(entity, message ?: "Download retry state could not be saved")
            fillWindowLocked()
            null
        }

    private suspend fun tryImmediateRetryLocked(
        claim: ChapterArtifactClaim,
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        delayMs: Long,
    ): Boolean =
        try {
            artifacts.ownership.producing(claim) {
                retryPageLocked(mangaId, chapterId, pageIndex, claim, delayMs = delayMs)
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            BgDownloadLog.warn(
                "retry.immediateEnqueue.fallback",
                "chapterId" to chapterId,
                "pageIndex" to pageIndex,
                "delayMs" to delayMs,
            )
            BgDownloadLog.error(failure, "retry.immediateEnqueue.failed", "chapterId" to chapterId)
            false
        }

    private suspend fun runningFailedPageEntity(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
    ): ChapterDownloadEntity? {
        val entity = dao.getDownloadByChapter(chapterId) ?: return null
        return if (entity.state != DownloadingState.RUNNING) {
            BgDownloadLog.log("page.failed.ignored", "chapterId" to chapterId, "state" to logState(entity.state))
            null
        } else {
            val manifest = cachedManifest(mangaId, chapterId)
            entity.takeIf {
                manifest != null && it.mangaId == mangaId && manifest.pages.any { page -> page.index == pageIndex }
            }
        }
    }

    private suspend fun scheduleRetry(
        chapterId: Long,
        pageIndex: Int,
        attempts: Int,
        delayMs: Long,
        attemptToken: String,
    ) {
        val retry = PageRetry(chapterId, pageIndex, attempts, delayMs, attemptToken)
        val followups = currentCoroutineContext()[ReceiverFollowups]
        if (followups == null) scheduleRetry(retry) else followups.retries += retry
    }

    private fun scheduleRetry(retry: PageRetry) {
        BgDownloadLog.log(
            "retry.scheduled",
            "chapterId" to retry.chapterId,
            "pageIndex" to retry.pageIndex,
            "attempt" to retry.attempts,
            "delayMs" to retry.delayMs,
        )
        applicationScope.launch {
            delay(retry.delayMs)
            runCatalogContinuation("pageRetry") {
                mutex.withLock {
                    val row = dao.getDownloadByChapter(retry.chapterId) ?: return@withLock
                    val claim = callbackClaimLocked(row.mangaId, row.chapterId, retry.attemptToken) ?: return@withLock
                    artifacts.ownership.producing(claim) {
                        retryPageLocked(row.mangaId, row.chapterId, retry.pageIndex, claim)
                    }
                }
            }
        }
    }

    private suspend fun retryPageLocked(
        mangaId: Long,
        chapterId: Long,
        pageIndex: Int,
        claim: ChapterArtifactClaim,
        delayMs: Long = 0L,
    ) {
        val entity = currentAttempt(claim)
        if (entity != null && mayReplacePage(claim, pageIndex) && canRetryPageLocked(entity, mangaId, pageIndex)) {
            readManifest(mangaId, chapterId)?.let { manifest ->
                retryManifestPageLocked(entity, manifest, mangaId, pageIndex, delayMs)
            }
        }
    }

    private suspend fun canRetryPageLocked(
        entity: ChapterDownloadEntity,
        mangaId: Long,
        pageIndex: Int,
    ): Boolean {
        val chapterId = entity.chapterId
        return when {
            entity.state != DownloadingState.RUNNING -> {
                BgDownloadLog.log(
                    "retry.skip.notRunning",
                    "chapterId" to chapterId,
                    "pageIndex" to pageIndex,
                    "state" to logState(entity.state),
                )
                false
            }
            pageOnDisk(mangaId, chapterId, pageIndex) -> {
                BgDownloadLog.log("retry.skip.onDisk", "chapterId" to chapterId, "pageIndex" to pageIndex)
                false
            }
            pageIndex in transport.inFlightPages(chapterId, checkNotNull(attempts[chapterId]).token) -> {
                BgDownloadLog.log("retry.skip.inFlight", "chapterId" to chapterId, "pageIndex" to pageIndex)
                false
            }
            else -> true
        }
    }

    private suspend fun retryManifestPageLocked(
        entity: ChapterDownloadEntity,
        manifest: DownloadManifest,
        mangaId: Long,
        pageIndex: Int,
        delayMs: Long = 0L,
    ) {
        val claim = attempts[entity.chapterId]?.takeIf { it.token == manifest.attemptToken }
        val mp =
            if (claim != null && currentAttempt(claim)?.id == entity.id) {
                manifest.pages.firstOrNull { it.index == pageIndex }
            } else {
                null
            }
        if (claim == null || mp == null) return
        if (mp.policyRejected) {
            failChapterLocked(entity, "__page_policy_rejected__:ENCODED_OR_NATIVE_POLICY")
            fillWindowLocked()
        } else {
            // Retry overlays fresh cookies/UA only after the durable refusal check.
            val live = freshSiteHeaders(manifest.api, chapterPageResolver.headerPolicy(manifest.api))
            BgDownloadLog.log(
                "retry.enqueue",
                "chapterId" to entity.chapterId,
                "pageIndex" to pageIndex,
                "delayMs" to delayMs,
            )
            artifacts.ownership.publish(claim) {
                val headerPolicy = chapterPageResolver.headerPolicy(manifest.api)
                val headers = HeaderRefreshRules.headersForPolicy(headerPolicy, frozen = mp.headers, fresh = live)
                transport.enqueue(
                    listOf(
                        TransferRequest(
                            mangaId = mangaId,
                            chapterId = entity.chapterId,
                            pageIndex = pageIndex,
                            url = mp.url,
                            headers = headers,
                            attemptToken = claim.token,
                            api = manifest.api,
                            delayMs = delayMs,
                        ),
                    ),
                )
            }
        }
    }

    private suspend fun markDownloadedAndMaybeFinalizeLocked(chapterId: Long) {
        // First clause (2026-07 audit, same family as ChapterFinalizer's abandon gate): a cancel
        // that landed before this transfer-complete callback owns the row — flipping it to
        // DOWNLOADED would resurrect the cancelled chapter. Short-circuits BEFORE the once-guard so
        // a cancelled chapter is never marked (a later retry may legitimately mark it).
        // Second clause: run the DOWNLOADED-transition work (mark-readable + slot release +
        // finalize kick) ONCE per chapter. Repeat page-complete / reconcile passes for an
        // already-readable (CBZ-pending) chapter previously re-walked the dir + rewrote Room every
        // tick (log spam + redundant I/O). A deferred chapter's CBZ is retried by the pump's
        // finalize sweep, not by re-running this.
        val entity =
            dao
                .getDownloadByChapter(chapterId)
                ?.takeUnless { it.state == DownloadingState.FAILED || chapterId in readableMarked }
                ?: return
        // Check a full CURRENT manifest roster before any readable/state write. Never let a
        // filtered subset (or names alone) become a smaller but apparently complete chapter.
        val claim = attempts[chapterId] ?: return
        if (currentAttempt(claim)?.id != entity.id) return
        val loosePaths = artifacts.ownership.files(claim) { onDiskPagePaths(entity.mangaId, chapterId) } ?: return
        if (loosePaths.isEmpty()) {
            failChapterLocked(entity, "Incomplete or invalid downloaded page roster")
        } else {
            backgroundGuard.runGuarded("kira.bg.chapterComplete.$chapterId") {
                val cbzPending =
                    runCatchingCancellable {
                        chapterFinalizer.markReadable(entity, loosePaths, claim)
                    }.getOrElse { failure ->
                        failChapterLocked(entity, failure.message ?: "Downloaded pages could not be validated")
                        return@runGuarded
                    }
                completeReadableTransitionLocked(chapterId, entity, loosePaths, cbzPending)
            }
        }
    }

    private suspend fun completeReadableTransitionLocked(
        chapterId: Long,
        entity: ChapterDownloadEntity,
        loosePaths: List<String>,
        cbzPending: Boolean,
    ) {
        // Validation/bookkeeping can suspend: cancellation or deletion may now own the row.
        val claim = attempts[chapterId] ?: return
        val current = currentAttempt(claim) ?: return
        if (current.id != entity.id) return
        if (current.state != DownloadingState.RUNNING && current.state != DownloadingState.DOWNLOADED) return
        readableMarked.add(chapterId)
        val wasRunning = entity.state == DownloadingState.RUNNING
        artifacts.ownership.publish(claim) { dao.updateStateChId(chapterId, DownloadingState.DOWNLOADED) }
        if (wasRunning) {
            BgDownloadLog.log("state.transition", "chapterId" to chapterId, "from" to "RUNNING", "to" to "DOWNLOADED")
        }

        // All pages are on disk. Make the chapter READABLE from its loose pages RIGHT NOW (cheap DB writes,
        // no CPU window needed — sets isDownloaded + localImagePaths so the reader opens it offline) and
        // RELEASE the queue slot. The queue advances on "pages transferred", never on "CBZ built": a
        // CPU-gated CBZ must never hold the queue hostage when iOS grants no background window.
        BgDownloadLog.log(
            "downloaded.readable",
            "chapterId" to chapterId,
            "pages" to loosePaths.size,
            "cbzPending" to cbzPending,
        )

        // SILENT "finalizing"/"paused" update (readable, still being packaged) — the alerting "complete"
        // fires at finalize.success (see launchFinalize), so "complete" still means the durable CBZ is ready.
        // Posted once (the readableMarked guard above ensures this whole block runs once per chapter). When the
        // CBZ is deferred SPECIFICALLY by Low Power Mode (user opt-out), post the settled "paused (Low Power
        // Mode)" notice instead of "Finalizing…" — that defer can last the whole session, so it must never look
        // like an endless load. (A thermal defer is transient — the device cools — and keeps "Finalizing…".)
        val lowPowerDeferred =
            cbzPending &&
                !canCompressNow() &&
                CompressionGateRules.isLowPowerDeferred(
                    thermallyStressed = workSignal.thermallyStressed.value,
                    lowPowerMode = workSignal.lowPowerMode.value,
                    allowLowPowerCompression = allowLowPowerCompression,
                )
        if (lowPowerDeferred) {
            BgDownloadLog.log("notif.finalizeDeferred.posted", "chapterId" to chapterId, "reason" to "lowPowerMode")
            runCatching { downloadNotifier.onFinalizeDeferred(chapterId.toInt(), notifTitle(entity)) }
        } else {
            BgDownloadLog.log("notif.finalizing.posted", "chapterId" to chapterId)
            runCatching { downloadNotifier.onFinalizing(chapterId.toInt(), notifTitle(entity)) }
        }

        // Free the slot NOW (DOWNLOADED no longer occupies it) so the next QUEUED chapter starts transferring
        // — independent of whether this chapter's CBZ can be built yet. Inside a background event callback,
        // run fast manifest-backed continuation BEFORE acknowledge() so nsurlsessiond receives the next
        // chapter's tasks before UIKit suspends the app.
        if (currentCoroutineContext()[ReceiverFollowups] != null) {
            fillManifestBackedWindowLocked()
        } else {
            fillWindowLocked()
        }

        // CBZ archiving is decoupled post-processing (off the mutex, doesn't hold the slot). This is the
        // JUST-COMPLETED path → foreground compression is allowed (canFinalizeOnCompletion), so DOWNLOADED
        // stays transient and the UI never shows a stuck "finishing" row. (The launch-freeze risk is the
        // pre-existing-chapter SWEEP in pumpLocked, which stays background-only.)
        when {
            // CBZ off → the loose pages ARE the final artifact; reach terminal SUCCESS cheaply (no Skia).
            !cbzPending -> launchFinalize(chapterId)
            // CBZ on + compression admitted now (foreground settled+healthy, or a background window) → archive.
            canCompressNow() -> launchFinalize(chapterId)
            // No execution window at all (suspended, no BG-task) → leave it readable + pending; the
            // background sweep / next completion / manual Yami Compressor finishes it. Slot already free.
            // If the deferral is only the foreground settle window, arm the one-shot settle retry so a
            // chapter finishing seconds after a reopen doesn't stay "Finalizing…" for the whole session.
            else -> {
                BgDownloadLog.log(
                    "finalize.deferred",
                    "chapterId" to chapterId,
                    "reason" to "noExecutionWindow",
                    "readable" to true,
                )
                scheduleSettleRetryLocked()
            }
        }
    }

    /**
     * Admission control for the heavy CBZ encode — one gate for BOTH the just-completed path
     * ([markDownloadedAndMaybeFinalizeLocked]) and the catch-up sweep ([pumpLocked]). Pure decision in
     * [CompressionGateRules.canCompress]; this only feeds it the live inputs.
     *
     * - **Foreground** (`appActive`): allowed ONLY once the app is *settled* ([appSettled] — foreground for
     *   [FOREGROUND_SETTLE], so the encode never collides with launch/reopen warm-up: Compose first frame,
     *   Coil/Room init, a churning heap → K/N stop-the-world GC = the confirmed freeze) AND the device is not
     *   deferring: thermally serious/critical ALWAYS defers, and Low Power Mode defers UNLESS the user opted
     *   in ([allowLowPowerCompression]).
     * - **Background**: allowed only inside a real OS-granted window ([BackgroundWorkSignal.backgroundProcessingActive]);
     *   there's no UI to jank, so it runs full speed.
     *
     * When this returns false the chapter stays `DOWNLOADED` (readable from loose pages), NEVER a stuck
     * `COMPRESSING` (the row only flips to COMPRESSING inside `finalize()`, which runs only when this passed).
     * A deferred chapter compresses when the gate clears (the compression-gate watcher in `init` re-drives on
     * Low-Power-off / opt-in / thermal-cooled), on the next completion, the next background window, or a manual
     * Yami Compressor run. (`appActive` is false during background execution — didBecomeActive only fires
     * foreground — so a continued task that crosses into the background compresses there.)
     */
    private fun canCompressNow(): Boolean =
        CompressionGateRules.canCompress(
            appActive = appActive,
            appSettled = appSettled(),
            thermallyStressed = workSignal.thermallyStressed.value,
            lowPowerMode = workSignal.lowPowerMode.value,
            allowLowPowerCompression = allowLowPowerCompression,
            backgroundWindowActive = workSignal.backgroundProcessingActive,
        )

    /** True once the app has been foreground for at least [FOREGROUND_SETTLE] (launch/reopen warm-up done). */
    private fun appSettled(): Boolean = foregroundedAtMark?.let { it.elapsedNow() >= FOREGROUND_SETTLE } ?: false

    /** One settle-retry pump armed at a time. (Guarded by [mutex].) */
    private var settleRetryJob: Job? = null

    /**
     * One-shot re-pump at the [FOREGROUND_SETTLE] deadline, armed when finalize work was deferred while
     * the app is foreground but not yet settled. Without it a chapter that finishes (or a leftover
     * DOWNLOADED row found by the launch pump) inside the settle window stays readable-but-"Finalizing…"
     * for the whole session — no later event re-drives the sweep while the user stays foreground.
     * Deliberately NOT armed for the stress deferral (thermal/Low Power Mode has no deadline — that
     * re-kick is owned by the compression-gate watcher in `init`, which re-drives finalize when the
     * deferral clears) or in background (the BG-task window path owns that), so this can never poll in a loop.
     */
    private suspend fun scheduleSettleRetryLocked() {
        currentCoroutineContext()[ReceiverFollowups]?.let {
            it.settleRetry = true
            return
        }
        if (settleRetryJob?.isActive == true || !appActive) return
        val remaining = foregroundedAtMark?.let { FOREGROUND_SETTLE - it.elapsedNow() } ?: return
        if (remaining.isNegative()) return // already settled → the deferral was stress/background, not settle
        BgDownloadLog.log("finalize.settleRetry.armed", "inMs" to remaining.inWholeMilliseconds)
        val retry = applicationScope.launch(start = CoroutineStart.LAZY) { retryAfterSettle(remaining) }
        settleRetryJob = retry
        trackBackgroundJob(retry)
        retry.start()
    }

    private suspend fun retryAfterSettle(remaining: Duration) {
        val running = currentCoroutineContext()[Job]
        try {
            delay(remaining + SETTLE_RETRY_SLACK)
            runCatalogContinuation("settleRetry") {
                mutex.withLock {
                    settleRetryJob = null
                    pumpLocked("settleRetry")
                }
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { if (settleRetryJob === running) settleRetryJob = null }
            }
        }
    }

    /**
     * Finalize (CBZ + bookkeeping) in its OWN coroutine — **never holding [mutex]** — so the heavy Skia
     * encode can't stall page-completion processing or pumps. (A CBZ that froze mid-encode while the app
     * suspended previously held the lock for the entire background window, blocking everything.)
     * [finalizing] guards against a double-finalize of the same chapter; [finalizeSemaphore] serializes
     * encodes across chapters. On success it posts the alerting **completion** notification — the durable
     * CBZ being ready is the user-facing "complete", NOT the earlier transfer-complete (which only posted
     * the silent "finalizing" update). A deferred / failed / expired finalize therefore never shows
     * "complete"; the chapter stays DOWNLOADED and re-finalizes on the next window/foreground.
     */
    private suspend fun launchFinalize(chapterId: Long) {
        currentCoroutineContext()[ReceiverFollowups]?.let {
            it.finalizeChapterIds += chapterId
            return
        }
        // Called under the engine mutex: capture once, before semaphore waits or native work.
        if (chapterId in finalizing) return
        val entity = dao.getDownloadByChapter(chapterId) ?: return
        if (!FinalizeRules.canStartFinalize(entity.state)) return
        val claim = claimLocked(entity) ?: return
        finalizing.add(chapterId)
        val job =
            launchOwned(claim, finished = {
                val running = currentCoroutineContext()[Job]
                mutex.withLock {
                    finalizing.remove(chapterId)
                    if (finalizeJobs[chapterId] === running) finalizeJobs.remove(chapterId)
                    if (currentAttempt(claim) == null) forgetAttemptAuthorization(claim)
                    clearChapterCaches(chapterId)
                    fillWindowLocked()
                }
            }) {
                backgroundGuard.runGuarded("kira.bg.finalize.$chapterId") {
                    try {
                        val (paths, artifact) =
                            artifacts.ownership.files(claim) {
                                val paths = onDiskPagePaths(entity.mangaId, chapterId, claim.token)
                                paths to
                                    FinalizeRules.selectArtifact(
                                        loosePagesPresent = paths.isNotEmpty(),
                                        existingCbzPath = {
                                            // Only this manifest-bound interrupted encode may adopt a canonical CBZ.
                                            val manifestToken =
                                                manifestStore.read(entity.mangaId, chapterId)?.attemptToken
                                            if (entity.state == DownloadingState.COMPRESSING &&
                                                manifestToken == claim.token
                                            ) {
                                                existingCbzPath(entity.mangaId, chapterId)
                                            } else {
                                                null
                                            }
                                        },
                                    )
                            } ?: return@runGuarded
                        when (artifact) {
                            FinalizeRules.Artifact.Missing -> {
                                mutex.withLock { failChapterLocked(entity, "No pages on disk to finalize") }
                                return@runGuarded
                            }
                            is FinalizeRules.Artifact.AdoptCbz ->
                                chapterFinalizer.adoptExistingArchive(entity, artifact.cbzPath, claim)
                            FinalizeRules.Artifact.LoosePages -> {
                                val finalizeMark = TimeSource.Monotonic.markNow()
                                finalizeSemaphore.withPermit {
                                    chapterFinalizer.finalize(entity, paths, claim, backgroundMode = !appActive)
                                }
                                BgDownloadLog.dlperf(
                                    "finalize.ms",
                                    "chapterId" to chapterId,
                                    "ms" to finalizeMark.elapsedNow().inWholeMilliseconds,
                                )
                            }
                        }
                        // Completion remains alerting only after the original ledger actually committed.
                        val row = dao.getDownloadByChapter(chapterId)
                        if (row != null && row.id == claim.downloadId && row.state == DownloadingState.SUCCESS) {
                            runCatching { downloadNotifier.onComplete(chapterId.toInt(), notifTitle(entity)) }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        BgDownloadLog.error(failure, "finalize.failed", "chapterId" to chapterId)
                        val current = currentAttempt(claim)
                        if (current != null) {
                            val present =
                                runCatchingCancellable {
                                    artifacts.ownership.files(claim) {
                                        onDiskPagePaths(entity.mangaId, chapterId, claim.token).isNotEmpty() ||
                                            existingCbzPath(entity.mangaId, chapterId)?.let { path ->
                                                inspectPageArchive(
                                                    appFileSystem.fileSystem(),
                                                    path.toPath(),
                                                    mediaInspector,
                                                    pageBytePolicy,
                                                ) >
                                                    0
                                            } == true
                                    } == true
                                }.getOrDefault(false)
                            when (FinalizeRules.classifyFinalizeFailure(current.state, present)) {
                                FinalizeRules.FailureAction.FAIL ->
                                    mutex.withLock {
                                        failChapterLocked(entity, failure.message ?: "Finalize failed")
                                    }
                                // A verified complete roster remains readable and retains custody for retry.
                                FinalizeRules.FailureAction.KEEP_READABLE ->
                                    BgDownloadLog.warn("finalize.failed.keepReadable", "chapterId" to chapterId)
                                else -> Unit
                            }
                        }
                    }
                    // launchOwned releases the guards and settles after the actual producer unwinds.
                }
            }
        if (job.isActive) {
            finalizeJobs[chapterId] = job
            trackBackgroundJob(job)
        }
    }

    /**
     * Terminal handling for a failed page/link RESOLVE. The old path was a bare `dao.updateFailure`,
     * which left two gaps:
     *  - **queue stall**: the failed chapter had claimed the single transfer slot as RUNNING; without a
     *    [fillWindowLocked] the next QUEUED chapter never started until an unrelated pump (an app
     *    background/foreground cycle) — a resolve failure on chapter 1 of a batch stranded the rest.
     *  - **no terminal signal**: no FAILED notification was posted and the chapter's caches leaked
     *    (the legacy engine posts a terminal notification for every job outcome via NotifierRules).
     * Re-checks the row is still RUNNING first: a cancel/delete that landed during the (slow, off-mutex)
     * resolve has already written its own terminal state + cleared the notification — overwriting it
     * here would clobber the cancel sentinel and post a spurious "failed" banner.
     */
    private suspend fun failResolveLocked(
        chapterId: Long,
        message: String?,
    ) {
        val current = dao.getDownloadByChapter(chapterId)
        if (current == null || current.state != DownloadingState.RUNNING) {
            BgDownloadLog.log("prepare.resolve.failDiscarded", "chapterId" to chapterId, "state" to logState(current?.state))
            return
        }
        failChapterLocked(current, message)
        fillWindowLocked()
    }

    private suspend fun failChapterLocked(
        entity: ChapterDownloadEntity,
        message: String?,
    ) {
        val claim = attempts[entity.chapterId]?.takeIf { currentAttempt(it)?.id == entity.id } ?: return
        if (!artifacts.fail(claim, message)) return
        artifacts.ownership.revoke(claim)
        forgetAttemptAuthorization(claim)
        transport.cancelChapter(entity.chapterId, claim.token)
        clearChapterCaches(entity.chapterId)
        runCatching { downloadNotifier.onFailed(entity.chapterId.toInt(), notifTitle(entity)) }
        launchRetainedOperation(currentOperation()) { artifacts.settle(claim) }
    }

    private suspend fun updateProgressLocked(
        entity: ChapterDownloadEntity,
        manifest: DownloadManifest,
        onDiskCount: Int,
    ) {
        val total = manifest.pages.size
        if (total <= 0) return
        val percent = ((onDiskCount * 100) / total).coerceIn(0, 100)
        // Throttle to percent-change. Page completion fires per-page (hundreds of times), and reconcile
        // re-posts on every pump; without this guard a 360-page chapter wrote Room + posted a system
        // notification 360+ times (plus dozens of identical 100% reposts at the tail). The progress bar
        // (1% granularity) and the notification are unaffected — they only ever moved per-percent anyway.
        if (lastPostedPercent[entity.chapterId] == percent) return
        lastPostedPercent[entity.chapterId] = percent
        dao.updateProgressForArtifact(entity.chapterId, entity.id, checkNotNull(attempts[entity.chapterId]).token, percent)
        BgDownloadLog.log(
            "notif.progress.posted",
            "chapterId" to entity.chapterId,
            "current" to onDiskCount,
            "total" to total,
            "percent" to percent,
        )
        runCatching { downloadNotifier.onProgress(entity.chapterId.toInt(), notifTitle(entity), onDiskCount, total) }
    }

    // ---- hot-path caches ----

    /** Manifest for [chapterId] from the in-memory cache, falling back to disk (and populating) on a miss. */
    private fun cachedManifest(
        mangaId: Long,
        chapterId: Long,
    ): DownloadManifest? =
        manifestCache[chapterId]
            ?: readManifest(mangaId, chapterId)?.also { manifestCache[chapterId] = it }

    /** Mutable on-disk page-index set for [chapterId], seeded from the real directory on first access. */
    private suspend fun cachedOnDisk(
        mangaId: Long,
        chapterId: Long,
    ): MutableSet<Int>? {
        onDiskCache[chapterId]?.let { return it }
        val claim = attempts[chapterId] ?: return null
        val pages = artifacts.ownership.files(claim) { pagesOnDiskSet(mangaId, chapterId).toMutableSet() } ?: return null
        onDiskCache[chapterId] = pages
        return pages
    }

    /** Drop a chapter's hot-path caches — call when it leaves the active set (success/fail/cancel/re-enqueue). */
    private fun clearChapterCaches(chapterId: Long) {
        manifestCache.remove(chapterId)
        onDiskCache.remove(chapterId)
        verifiedPageCache.clear(chapterId)
        lastPostedPercent.remove(chapterId)
        readableMarked.remove(chapterId)
    }

    // ---- on-disk helpers ----

    private fun pagesOnDiskSet(
        mangaId: Long,
        chapterId: Long,
    ): Set<Int> {
        val manifest = cachedManifest(mangaId, chapterId) ?: return emptySet()
        return verifiedPageCache.pagesOnDiskSet(mangaId, chapterId, manifest)
    }

    private fun onDiskPagePaths(
        mangaId: Long,
        chapterId: Long,
        attemptToken: String? = attempts[chapterId]?.token,
    ): List<String> {
        // Finalize also calls this off the engine mutex: use the atomic durable snapshot, not the
        // mutable hot-path cache, and require the then-current manifest's complete roster.
        val manifest =
            manifestStore
                .read(mangaId, chapterId)
                ?.takeIf { attemptToken != null && it.attemptToken == attemptToken } ?: return emptyList()
        return inspectPageRoster(
            appFileSystem.fileSystem(),
            appFileSystem.chapterDir(mangaId, chapterId),
            manifest,
            mediaInspector,
            pageBytePolicy,
        ).completePaths
            .orEmpty()
    }

    private suspend fun pageOnDisk(
        mangaId: Long,
        chapterId: Long,
        index: Int,
    ): Boolean {
        val claim = attempts[chapterId] ?: return false
        return artifacts.ownership.files(claim) {
            val manifest = cachedManifest(mangaId, chapterId)
            manifest != null && verifiedPageCache.isPageOnDisk(mangaId, chapterId, index, manifest)
        } == true
    }

    /** The finalized `.cbz` path as a string if it exists, else null (B2-durable adopt-recovery). */
    private fun existingCbzPath(
        mangaId: Long,
        chapterId: Long,
    ): String? =
        (appFileSystem.chapterDir(mangaId, chapterId) / "chapter_$chapterId.cbz")
            .takeIf { appFileSystem.fileSystem().exists(it) }
            ?.toString()

    // Page-name parsing (`image_<n>.<ext>` → n) moved to the pure commonMain [PageFileNames]
    // (test hardening — the parsed index decides finalize page order + reconcile membership).

    private suspend fun freshSiteHeaders(
        api: String,
        policy: DownloadHeaderPolicy,
    ): Map<String, String> =
        HeaderRefreshRules.readCapturedHeaders(policy) {
            dataStoreHelper.getHeadersForApi(api).orEmpty()
        }

    private fun notifTitle(entity: ChapterDownloadEntity): String {
        val base = entity.mangaTitle?.takeIf { it.isNotBlank() } ?: notificationStrings.fallbackTitle()
        return notificationStrings.chapterTitle(base, entity.number)
    }

    // Logging-only tokens; the platform boundary never renders arbitrary downstream enum objects.
    private fun logState(state: DownloadingState?): String =
        when (state) {
            DownloadingState.QUEUED -> "QUEUED"
            DownloadingState.RUNNING -> "RUNNING"
            DownloadingState.DOWNLOADED -> "DOWNLOADED"
            DownloadingState.COMPRESSING -> "COMPRESSING"
            DownloadingState.SUCCESS -> "SUCCESS"
            DownloadingState.FAILED -> "FAILED"
            null -> "ABSENT"
        }

    // Retry-vs-fail + backoff policy moved to the pure commonMain [TransferRetryRules] (test
    // hardening — the decision also stamps the Cloudflare sentinel on a challenge-class exhaustion).

    private data class PageFailureReport(
        val mangaId: Long,
        val chapterId: Long,
        val pageIndex: Int,
        val attemptToken: String,
        val message: String?,
        val enqueueImmediately: Boolean,
    )

    private data class PageRetry(
        val chapterId: Long,
        val pageIndex: Int,
        val attempts: Int,
        val delayMs: Long,
        val attemptToken: String,
    )

    /** Receiver/producer-local hints only; no captured row, locator, manifest or artifact claim. */
    private class ReceiverFollowups : AbstractCoroutineContextElement(Key) {
        var pump = false
        var fillWindow = false
        var prefetch = false
        var settleRetry = false
        val finalizeChapterIds = linkedSetOf<Long>()
        val restoredChapterIds = linkedSetOf<Long>()
        val retries = mutableListOf<PageRetry>()

        companion object Key : CoroutineContext.Key<ReceiverFollowups>
    }

    private companion object {
        const val CANCELLED_BY_USER = "__cancelled_by_user__"
        const val COMPLETION_REFRESH_TIMEOUT_MS = 2_000L

        /** Mirrors [me.manga.kira.domain.model.downloads.DownloadedChapter.CLOUDFLARE_CHALLENGE_SENTINEL].
         *  Written into `errorMsg` when a resolve fails on a Cloudflare/anti-bot challenge so the Details
         *  VM can auto-route to the WebView solver. Kept as a local literal (no :domain dep), in sync with
         *  the domain const exactly like [CANCELLED_BY_USER]. */
        const val CLOUDFLARE_CHALLENGE = "__cloudflare_challenge__"

        /** Chapters allowed in the active lifecycle (RUNNING/DOWNLOADED/COMPRESSING) at once. Strict 1 =
         *  finish transfer + finalize + CBZ for one chapter before the next starts. Page-level concurrency
         *  inside a chapter is separate (the background session's HTTPMaximumConnectionsPerHost). */
        const val CHAPTER_CONCURRENCY = 1
        const val MAX_ATTEMPTS = 3

        /** Resolve-ahead window: manifests are prefetched for at most this many queued chapters
         *  (processing order) beyond the transferring one. 0 disables resolve-ahead entirely
         *  (instant rollback). Deliberately small — lookahead must never fan out a whole batch
         *  (scrapes stay serialized + spaced + pause-on-failure regardless of the window size).
         *  Owner-tuned 3 → 6 (2026-07-02) for longer background batch continuation. */
        const val RESOLVE_AHEAD_WINDOW = 6

        /** Minimum gap before each prefetch scrape — chained top-ups stay sequential AND spaced. */
        const val PREFETCH_SPACING_MS = 500L

        /** How long prefetching stays paused after ANY prefetch failure (Cloudflare/403/429/…):
         *  a struggling source is left alone; real (in-turn) resolves are unaffected. */
        val PREFETCH_FAILURE_BACKOFF = 10.minutes

        /** Foreground compression is admitted only after the app has been active this long — long enough to
         *  clear the launch/reopen warm-up (Compose first frame, Coil/Room init) that made the encode freeze. */
        val FOREGROUND_SETTLE = 6.seconds

        /** Settle-retry pump fires this much past the [FOREGROUND_SETTLE] deadline so [appSettled] is
         *  unambiguously true when it re-checks (monotonic-clock slack). */
        val SETTLE_RETRY_SLACK = 500.milliseconds
        // ACTIVE_STATES moved to the pure commonMain [WorkSignalRules] (B8 test hardening) —
        // single source for the signal computation, the enqueue dedup, and the cancel-all snapshot.
    }
}

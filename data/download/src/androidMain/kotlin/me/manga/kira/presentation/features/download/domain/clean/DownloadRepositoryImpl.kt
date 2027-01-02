package me.manga.kira.presentation.features.download.domain.clean

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkRequest
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import me.manga.kira.core.util.data_classes.HandelDataClasses.toChapterDownloadEntity
import me.manga.kira.data.download.artifacts.ChapterDownloadArtifacts
import me.manga.kira.data.local.dao.ChapterDownloadDao
import me.manga.kira.data.local.entity.ChapterDownloadEntity
import me.manga.kira.data.local.entity.SavedChapterEntity
import me.manga.kira.domain.model.downloads.DownloadedChapter
import me.manga.kira.platform.download.DownloadOperationExclusion
import me.manga.kira.presentation.features.download.data.DownloadingState
import me.manga.kira.presentation.features.download.domain.ChapterDownloadService
import me.manga.kira.presentation.features.download.ui.test2.DownloadWorkerV2
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Phase 8.14 port of upstream `presentation/features/download/domain/clean/DownloadRepositoryImpl`.
 *
 * Changes vs. upstream:
 *  - Hilt `@Inject` + `@ApplicationContext` annotations stripped (Koin handles wiring).
 *  - `getWorkInfosForUniqueWorkLiveData(...).map(...).asFlow()` replaced with the native
 *    Flow API `getWorkInfosForUniqueWorkFlow(...)` (WorkManager 2.10+). No
 *    `androidx.lifecycle.asFlow` import needed.
 *  - `R.string.cancelled_by_user` lookup uses `context.getString(...)`, identical to source.
 *
 * The `Application` constructor parameter from upstream is dropped — only `Context` is
 * needed (for `getString`); `WorkManager` is provided directly.
 *
 * Phase 9.x.downloadrepository.componentprune (Task #398): dropped 4 `override` impls
 * (`queuedCount`, `observeAllDownloadsPaged`, `observeDownloadsByStatePaged`,
 * `clearFailedAndQueued`) — interface methods retired in the same slice; see
 * `DownloadRepository.kt` audit header. `androidx.paging.PagingData` and `DownloadingState`
 * imports dropped — only the retired impls used them.
 *
 * Phase 9.x.downloadrepository.componentprune.cascade.interface (Task #440 slice A,
 * 2026-05-28): dropped 6 `override` impls (`observeRunningChapter`, `isDownloading`,
 * `queuedChapterIds`, `networkStatus`, `enqueueChaptersDownload`, `cancelAllDownloads`) —
 * interface methods retired in the same slice; see `DownloadRepository.kt` audit-trail
 * postscript. `WorkInfo`, `ConnectivityObserver.Status`, `kotlinx.coroutines.flow.map`, and
 * `toChapterDownloadEntities` imports dropped — only the retired impls used them.
 *
 * Phase 9.x.downloadrepository.componentprune.cascade.ctordep (Task #440 slice B,
 * 2026-05-28): dropped the `connectivityObserver: ConnectivityObserver` ctor parameter held
 * coupled-dead in slice A (its sole caller was `networkStatus`, retired in slice A). Matching
 * Koin ctor-arg drop in `PlatformModule.android.kt` lands in the same commit alongside the
 * cross-platform `CoroutineDownloadRepositoryImpl` ctor + `PlatformModule.ios.kt` +
 * `PlatformModule.desktop.kt` ctor-arg drops. `ConnectivityObserver` import dropped — no
 * remaining usage. `@Suppress("UNUSED_PARAMETER")` removed.
 */
class DownloadRepositoryImpl(
    private val workManager: WorkManager,
    private val dao: ChapterDownloadDao,
    private val chapterDownloadService: ChapterDownloadService,
    private val artifacts: ChapterDownloadArtifacts,
    private val operations: DownloadOperationExclusion,
) : DownloadRepository {
    private val log = Logger.withTag(TAG)

    private companion object {
        private const val TAG = "DownloadRepositoryImpl"
        private const val WORK_NAME = DownloadWorkerV2.WORK_NAME
    }

    override fun observeAllDownloads(): Flow<List<ChapterDownloadEntity>> = dao.observeAllDownloads()

    private suspend fun enqueueRequest(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        if (policy == ExistingWorkPolicy.APPEND_OR_REPLACE && hasPendingDownloadWork(workManager, log)) return
        OneTimeWorkRequestBuilder<DownloadWorkerV2>()
            .setConstraints(
                Constraints
                    .Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            ).setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS,
            ).build()
            .also { workManager.enqueueUniqueWork(WORK_NAME, policy, it) }
    }

    private suspend fun enqueueIfQueued() {
        if (dao.countByState(DownloadingState.QUEUED) > 0) {
            enqueueRequest(ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
    }

    override suspend fun enqueueChapterDownload(
        chapter: SavedChapterEntity,
        title: String,
        mangaApi: String,
    ): Unit =
        operations.withOperation {
            val claim = artifacts.enqueue(chapter, chapter.toChapterDownloadEntity(apiName = mangaApi, title = title))
            if (claim != null) enqueueRequest(ExistingWorkPolicy.APPEND_OR_REPLACE)
        }

    override suspend fun retryChapterDownload(expected: ChapterDownloadEntity): Boolean =
        operations.withOperation {
            if (artifacts.retry(expected) == null) return@withOperation false
            enqueueRequest(ExistingWorkPolicy.APPEND_OR_REPLACE)
            true
        }

    override suspend fun deleteDownload(chapterId: Long): Unit =
        operations.withOperation {
            val row = dao.getDownloadByChapter(chapterId) ?: return@withOperation
            var stopped = false
            try {
                check(
                    artifacts.deleteAttempt(row) { claim ->
                        artifacts.ownership.requestStopIfProducing(claim) {
                            stopped = true
                            workManager.cancelUniqueWork(WORK_NAME)
                        }
                    },
                ) { "Download cleanup could not be settled" }
            } finally {
                // One failed chapter must not strand other queued chapters after the shared worker stops.
                if (stopped) enqueueIfQueued()
            }
        }

    override suspend fun onCancel(chapterId: Long): Unit =
        operations.withOperation {
            val claim =
                artifacts.cancel(chapterId, DownloadedChapter.CANCELLED_BY_USER_SENTINEL)
                    ?: return@withOperation
            var stopped = false
            try {
                artifacts.ownership.requestStopIfProducing(claim) {
                    stopped = true
                    workManager.cancelUniqueWork(WORK_NAME)
                }
                check(artifacts.settleCancelled(claim)) { "Download cleanup could not be settled" }
            } finally {
                if (stopped) enqueueIfQueued()
            }
        }

    override suspend fun cancelARunningChapter(
        chapterId: Long,
        mangaId: Long,
    ) {
        onCancel(chapterId)
    }

    override suspend fun cancelAllDownloads(): Unit =
        operations.withOperation {
            val active =
                dao.observeAllDownloads().first().filter { DownloadRecovery.isActiveDownloadState(it.state) }
            val claims =
                active.mapNotNull {
                    artifacts.cancel(it.chapterId, DownloadedChapter.CANCELLED_BY_USER_SENTINEL)
                }
            workManager.cancelUniqueWork(WORK_NAME)
            var settled = true
            claims.forEach { if (!artifacts.settleCancelled(it)) settled = false }
            check(settled) { "Download cleanup could not be settled" }
        }

    // Restart-freeze fix (2026-06-02). Reset rows orphaned in RUNNING / COMPRESSING by a previous
    // process back to QUEUED, then re-post the unique download work so WorkManager drains the
    // now-QUEUED rows. Uses APPEND_OR_REPLACE (NOT KEEP): WorkManager persists work specs across
    // process death, so after a kill the "mangaDownloadv2" unique work can still be ENQUEUED/RUNNING
    // from its auto-rescheduled prior run. With KEEP this reconcile enqueue would be DROPPED, and if
    // that prior run already passed its final getNextQueuedChapter()==null it finishes without ever
    // seeing the row we just re-QUEUED — re-freezing the exact download BUG 1 fixes. APPEND_OR_REPLACE
    // guarantees a drain pass runs AFTER any current work (appended), and REPLACEs a terminal/failed
    // chain, without cancelling a legitimately in-flight download (which REPLACE would).
    override suspend fun reconcileInterruptedDownloads(): Unit =
        operations.withOperation {
            dao.reEnqueueInterrupted(excludeChapterId = ActiveAndroidDownload.current())
            enqueueIfQueued()
        }
}

private suspend fun hasPendingDownloadWork(
    workManager: WorkManager,
    log: Logger,
): Boolean =
    withContext(Dispatchers.IO) {
        try {
            workManager
                .getWorkInfosForUniqueWork(DownloadWorkerV2.WORK_NAME)
                .get(WORK_INFO_QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: ExecutionException) {
            log.w(e) { "Failed to inspect unique download work queue; proceeding with enqueue" }
            false
        } catch (e: InterruptedException) {
            log.w(e) { "Interrupted while inspecting unique download work queue; proceeding with enqueue" }
            false
        } catch (e: TimeoutException) {
            log.w(e) { "Timed out inspecting unique download work queue; proceeding with enqueue" }
            false
        } catch (e: IllegalStateException) {
            log.w(e) { "WorkManager unavailable while inspecting download queue; proceeding with enqueue" }
            false
        }
    }

private const val WORK_INFO_QUERY_TIMEOUT_SECONDS = 5L

/*
 * Audit-trail postscript (Phase 9.x.cluster255.staleKdocSweep.cascade, Task #712, 2026-05-29)
 * --------------------------------------------------------------------------------------------
 * Cluster255 leaf 1/2 OPENER — :shared/androidMain/presentation/features/download/domain/
 * clean/ legacy-tier 2-actual structural-divergence fan opens. Sibling 424 of the cluster57+
 * §253 wave. Cumulative §253-postscript count = 154 leaves with this commit.
 *
 * Cluster254-CLOSER stale prediction acknowledgement: cluster254's CLOSER postscript predicted
 * ScreenshotProvider (cluster220) OR AnalyticsClient (cluster223) as cluster255 candidates,
 * both already pre-swept. The actual cluster255 target — DownloadRepository 2-actual
 * structural-divergence fan via the nonAndroidMain source-set — was not listed because the
 * cluster254 scouting heuristic enumerated only :shared/(android/ios/desktop)Main/core/[sub-
 * tier] 3-actual fans, missing the :shared/(androidMain,nonAndroidMain)/presentation/features/
 * download/domain/clean/ 2-actual structural-divergence shape. Per audit-trail-preservation
 * convention, cluster254's stale prediction is NOT amended — the correction lives here.
 *
 * File-shape note: 98-line file — `DownloadRepositoryImpl` concrete class (NOT actual —
 * implements commonMain `DownloadRepository` INTERFACE, not expect-class) with 4 ctor-args
 * (context + workManager + dao + chapterDownloadService) + 4 fun overrides (observeAllDownloads
 * + enqueueChapterDownload + deleteDownload + onCancel + cancelARunningChapter) + 1 private
 * enqueueRequest helper + companion (WORK_NAME) + 33-line class-level KDoc prose containing
 * 4 historical entries (Phase 8.14 port + Phase 9.x.downloadrepository.componentprune Task
 * #398 + Phase 9.x.downloadrepository.componentprune.cascade.interface Task #440 slice A +
 * Phase 9.x.downloadrepository.componentprune.cascade.ctordep Task #440 slice B).
 *
 * Body-level deltas (cluster57+ taxonomy):
 *
 *   • LIVE-NOT-STALE + FULFILLED-CONTRACT — concrete impl of commonMain `DownloadRepository`
 *     interface. Twin-fulfilled by `CoroutineDownloadRepositoryImpl` (sibling 425, this
 *     cluster, nonAndroidMain leaf — iOS+Desktop shared). Wired via :shared
 *     PlatformModule.android.kt Koin binding. Reachable via `DownloadsRepositoryImpl` (NOTE:
 *     different file — :data/repository/DownloadsRepositoryImpl.kt is the rework-tier
 *     :data adapter; this :shared legacy-tier impl is the strangler-fig backing store for
 *     the rework adapter's strangler-fig reach into :shared).
 *
 *   • STRUCTURAL-DIVERGENCE-2-ACTUAL-FAN — distinct from the 3-actual platform-fan shape
 *     swept by clusters 214-253. The DownloadRepository interface is fulfilled by 2 concrete
 *     classes (NOT expect/actual) split across :shared/androidMain (this file, WorkManager-
 *     backed) + :shared/nonAndroidMain (CoroutineDownloadRepositoryImpl, ktor+okio coroutine-
 *     queue-backed). The nonAndroidMain source set is the iOS+Desktop sibling-shared compile
 *     target — the first appearance of this source-set pattern in the §253 wave. Twin-actual
 *     fan is structurally novel: most platform-actual fans in this project are 3-actual
 *     (android+ios+desktop) but here the iOS+Desktop pair shares a single implementation via
 *     nonAndroidMain because WorkManager has no JVM/Native equivalent.
 *
 *   • KDOC-DESIGN-RATIONALE-LOAD-BEARING — 33-line KDoc prose documents:
 *     (a) the Phase 8.14 upstream-port-of-record ("Phase 8.14 port of upstream presentation/
 *     features/download/domain/clean/DownloadRepositoryImpl");
 *     (b) the 3 upstream-divergences ("Hilt @Inject + @ApplicationContext annotations
 *     stripped (Koin handles wiring)" + "getWorkInfosForUniqueWorkLiveData(...).map(...)
 *     .asFlow() replaced with the native Flow API getWorkInfosForUniqueWorkFlow(...)
 *     (WorkManager 2.10+)" + "R.string.cancelled_by_user lookup uses context.getString(...),
 *     identical to source");
 *     (c) the constructor-shape divergence rationale ("The Application constructor parameter
 *     from upstream is dropped — only Context is needed (for getString); WorkManager is
 *     provided directly");
 *     (d) Phase 9.x.downloadrepository.componentprune Task #398 4-override-drop history
 *     (queuedCount + observeAllDownloadsPaged + observeDownloadsByStatePaged +
 *     clearFailedAndQueued + 2 imports dropped);
 *     (e) Phase 9.x.downloadrepository.componentprune.cascade.interface Task #440 slice A
 *     6-override-drop history (observeRunningChapter + isDownloading + queuedChapterIds +
 *     networkStatus + enqueueChaptersDownload + cancelAllDownloads + 4 imports dropped);
 *     (f) Phase 9.x.downloadrepository.componentprune.cascade.ctordep Task #440 slice B
 *     ctor-arg-drop history (connectivityObserver: ConnectivityObserver dropped + Koin ctor-
 *     arg drop in PlatformModule.android.kt + ConnectivityObserver import dropped). PRESERVE
 *     — design-intent doc + 4-historical-audit-entry chain; load-bearing for any future audit
 *     wishing to reconstruct the cumulative trim history of the DownloadRepository interface
 *     surface area.
 *
 *   • WORKMANAGER-PUSH-API-CONTRAST-WITH-SIBLING-LIVE — Android leaf uses WorkManager
 *     OneTimeWorkRequest + ExistingWorkPolicy.KEEP + NetworkType.CONNECTED constraint +
 *     enqueueUniqueWork(WORK_NAME="mangaDownloadv2") for queue management + DownloadWorkerV2
 *     handles the actual download work in a separate worker class. Contrast with sibling
 *     425 (nonAndroidMain) which uses a coroutine-channel-based worker loop in-process
 *     (Channel<Unit>(UNLIMITED) wake-ups + Mutex-guarded activeJob + workerLoop coroutine
 *     launched on applicationScope) because no WorkManager equivalent exists on JVM/Native.
 *     Both contracts deliver the same 5-fun observable+mutating surface but via radically
 *     different scheduling primitives. LIVE — load-bearing for the Android-side queue-
 *     scheduling-during-Doze-mode-survival behavior.
 *
 *   • CROSS-PACKAGE-DEPENDENCY-LIVE — 7 imports: android.content.Context + androidx.work
 *     (Constraints + ExistingWorkPolicy + NetworkType + OneTimeWorkRequestBuilder +
 *     WorkManager) + kotlinx.coroutines.flow.Flow + 5 me.manga.kira.* (HandelDataClasses
 *     .toChapterDownloadEntity + ChapterDownloadDao + ChapterDownloadEntity + SavedChapter
 *     Entity + ChapterDownloadService + DownloadWorkerV2). LIVE — Android-platform-only SPI;
 *     androidx.work is the load-bearing scheduling primitive; no Hilt annotations
 *     (Koin-migration verified by §253 postscript design-rationale audit).
 *
 *   • CLUSTER255 OPENER REGISTER — 2-leaf :shared (legacy-tier) 2-actual structural-
 *     divergence fan-out for the commonMain `DownloadRepository` interface OPENS. CLUSTER255
 *     CLOSER at sibling 425 (CoroutineDownloadRepositoryImpl.kt, nonAndroidMain). Posture-
 *     mix register: 2 LIVE-NOT-STALE + FULFILLED-CONTRACT (both actuals deliver the same
 *     interface contract — 5 fun overrides observeAllDownloads + enqueueChapterDownload +
 *     deleteDownload + onCancel + cancelARunningChapter — via 2 different platform-native
 *     mechanisms: Android WorkManager + DownloadWorkerV2 worker-class push-API,
 *     iOS+Desktop-shared coroutine-channel-based in-process worker loop).
 *
 *   • CLUSTER256 PIVOT PREDICTION — remaining un-swept :shared platform-actual candidates
 *     limited to: (a) HighQualitySkiaImageDecoder.kt (nonAndroidMain image-decoder, no
 *     Android counterpart — Coil ImageDecoderRegistry registers it on iOS+Desktop only since
 *     Android uses BitmapFactory directly); (b) CbzManager.kt + OptimizedCbzManager.kt
 *     (androidMain-only utility helpers, NOT expect/actual fans). The :shared platform-
 *     actual subtree §253 sweep is approaching saturation: cluster256 (HighQualitySkia
 *     ImageDecoder.kt nonAndroidMain solo-leaf) would close the nonAndroidMain source-set
 *     coverage; cluster257+ would scout the androidMain-only utility solo-leaves
 *     (CbzManager + OptimizedCbzManager) which are NOT structurally fan-shaped.
 */

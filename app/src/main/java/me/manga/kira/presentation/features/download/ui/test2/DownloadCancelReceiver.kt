package me.manga.kira.presentation.features.download.ui.test2

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.WorkManager
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.manga.kira.presentation.features.download.domain.clean.DownloadRepository
import org.koin.core.context.GlobalContext

/**
 * Handles the download-notification "Cancel all" / "Cancel chapter" action buttons.
 *
 * Ported from the native `DownloadCancelReceiver` (source of truth). The native receiver is a Hilt
 * `@AndroidEntryPoint` with an injected `DownloadRepository`; here the receiver is instantiated by
 * the OS, not by Koin, so dependencies are resolved from Koin's [GlobalContext] (the same idiom used
 * by `MainActivity` and `DownloadWorkerV2`, which are likewise not Koin-constructed).
 *
 * The two actions and their extras are emitted verbatim by [DownloadWorkerV2] in its foreground /
 * per-chapter progress notifications:
 *  - [DownloadWorkerV2.ACTION_CANCEL] (with [DownloadWorkerV2.EXTRA_WORK_ID]) → cancel the whole
 *    download queue.
 *  - [DownloadWorkerV2.ACTION_CANCEL_CHAPTER] (with [DownloadWorkerV2.EXTRA_CHAPTER_ID] /
 *    [DownloadWorkerV2.EXTRA_MANGA_ID]) → cancel a single running chapter.
 *
 * goAsync() keeps the receiver alive while the (suspending) cancellation work runs off the main
 * thread; `pendingResult.finish()` is always called from the coroutine's `finally`, mirroring native.
 *
 * Cancel-all parity note: native routes [DownloadWorkerV2.ACTION_CANCEL] through
 * `DownloadRepository.cancelAllDownloads()`, which (a) marks all running/queued rows as failed and
 * (b) cancels the unique WorkManager job. The KMP receiver now routes the same way — the
 * `cancelAllDownloads()` SPI member (and the backing `markAllRunningOrQueuedAsFailed()` DAO query),
 * previously pruned by Task #398 / #440, were restored for the DOWNLOAD "cancel-all marks rows
 * failed" backlog item (2026-06-01). Resolving the legacy [DownloadRepository] from Koin's
 * [GlobalContext] (rather than the rework `DownloadsActionRepository`) mirrors native, where the
 * Hilt-injected `DownloadRepository` is the bulk-cancel seam; the Android impl performs both the DB
 * "mark failed" and the WorkManager-cancel halves internally.
 */
class DownloadCancelReceiver : BroadcastReceiver() {
    private val log = Logger.withTag(TAG)

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val pendingResult = goAsync()

        when (intent.action) {
            DownloadWorkerV2.ACTION_CANCEL -> {
                clearAllNotificationsImmediately(context)
                cancelUniqueWorkImmediately(context)
                receiverScope.launch {
                    try {
                        val completed =
                            withTimeoutOrNull(CANCEL_SETTLEMENT_TIMEOUT_MS) {
                                GlobalContext.get().get<DownloadRepository>().cancelAllDownloads()
                            }
                        if (completed == null) {
                            log.w { "Timed out waiting for cancelAllDownloads settlement" }
                        }
                    } catch (e: Exception) {
                        log.w(e) { "Failed to cancel all downloads" }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            DownloadWorkerV2.ACTION_CANCEL_CHAPTER -> {
                val chapterId = intent.getLongExtra(DownloadWorkerV2.EXTRA_CHAPTER_ID, -1L)
                val mangaId = intent.getLongExtra(DownloadWorkerV2.EXTRA_MANGA_ID, -1L)

                if (chapterId >= 0 && mangaId >= 0) {
                    cancelChapterNotificationImmediately(context, chapterId)
                    receiverScope.launch {
                        try {
                            val completed =
                                withTimeoutOrNull(CANCEL_SETTLEMENT_TIMEOUT_MS) {
                                    GlobalContext
                                        .get()
                                        .get<DownloadRepository>()
                                        .cancelARunningChapter(chapterId, mangaId)
                                }
                            if (completed == null) {
                                log.w {
                                    "Timed out waiting for chapter cancel settlement (chapterId=$chapterId)"
                                }
                            }
                        } catch (e: Exception) {
                            log.w(e) {
                                "Failed to cancel chapter download (chapterId=$chapterId, mangaId=$mangaId)"
                            }
                        } finally {
                            pendingResult.finish()
                        }
                    }
                } else {
                    pendingResult.finish()
                }
            }

            else -> pendingResult.finish()
        }
    }

    private fun clearAllNotificationsImmediately(context: Context) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.cancel(DownloadWorkerV2.NOTIF_ALL_ID)
            manager.activeNotifications
                .filter {
                    it.id == DownloadWorkerV2.NOTIF_ALL_ID ||
                        it.notification.channelId == DownloadWorkerV2.CHANNEL_CHAPTER
                }.forEach { manager.cancel(it.id) }
        } catch (e: Exception) {
            log.w(e) { "Failed to clear download notifications immediately" }
        }
    }

    private fun cancelChapterNotificationImmediately(
        context: Context,
        chapterId: Long,
    ) {
        try {
            context
                .getSystemService(NotificationManager::class.java)
                ?.cancel(DownloadWorkerV2.chapterNotifId(chapterId))
        } catch (e: Exception) {
            log.w(e) { "Failed to clear chapter notification immediately (chapterId=$chapterId)" }
        }
    }

    private fun cancelUniqueWorkImmediately(context: Context) {
        try {
            val workManager = GlobalContext.getOrNull()?.getOrNull<WorkManager>() ?: WorkManager.getInstance(context)
            workManager.cancelUniqueWork(DownloadWorkerV2.WORK_NAME)
        } catch (e: Exception) {
            log.w(e) { "Failed to cancel download WorkManager work immediately" }
        }
    }

    private companion object {
        const val TAG = "DownloadCancelReceiver"
        const val CANCEL_SETTLEMENT_TIMEOUT_MS = 8_000L
        val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

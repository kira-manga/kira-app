package me.manga.kira.core.util.notification

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.manga.kira.MainActivity
import me.manga.kira.R
import me.manga.kira.core.result.AppResult
import me.manga.kira.core.result.map
import me.manga.kira.domain.model.library.LibraryChapterNotification
import me.manga.kira.domain.model.library.LibraryRefreshReceipt
import me.manga.kira.domain.model.library.LibraryRefreshRequest
import me.manga.kira.domain.repository.LibraryRepository
import me.manga.kira.navigation.push.PushPayloadParser
import me.manga.kira.platform.locale.localizedResourceSnapshot
import me.manga.kira.platform.notification.ensureLocalizedChannel

/**
 * Worker-owned Updates persistence followed by optional Android display. No independent scope:
 * a cancelled worker may leave committed Updates, but cannot schedule later cover work/posts.
 * The shared library writer owns retained-parent validation, atomic discovery and cross-worker dedup.
 */
class ChapterNotificationHelper(
    private val context: Context,
    private val library: LibraryRepository,
    private val covers: NotificationCovers,
) {
    /** Validate/persist even zero-new requests before any notification-service or cover decision. */
    suspend fun persistNewChapterNotifications(
        request: LibraryRefreshRequest,
    ): AppResult<LibraryRefreshReceipt> = library.refresh(listOf(request), notify = true).map { it.single() }

    /** Best effort only, joined by the worker outside its per-manga persistence timeout. */
    suspend fun displayNotifications(notifications: List<LibraryChapterNotification>) {
        val owner = currentCoroutineContext()
        owner.ensureActive()
        if (notifications.isEmpty()) return
        try {
            val selected = notifications.takeLast(DISPLAY_LIMIT).asReversed()
            covers.withCover(selected.first().manga.coverUrl, ::canPost) { bitmap ->
                selected.forEach { notification ->
                    owner.ensureActive()
                    if (canPost()) post(notification, bitmap)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            owner.ensureActive()
            Logger.withTag(TAG).w { "notification_display_unavailable" }
        }
    }

    private fun canPost(): Boolean {
        val manager = context.getSystemService<NotificationManager>() ?: return false
        return NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            hasPostPermission() &&
            channelAvailable(manager)
    }

    private fun hasPostPermission(): Boolean {
        val permission = Manifest.permission.POST_NOTIFICATIONS
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun channelAvailable(manager: NotificationManager): Boolean {
        val channel =
            manager.getNotificationChannel(CHANNEL_ID) ?: createChannel(manager, context.localizedResourceSnapshot())
        val groupBlocked =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                channel.group?.let { manager.getNotificationChannelGroup(it)?.isBlocked } == true
        return channel.importance != NotificationManager.IMPORTANCE_NONE && !groupBlocked
    }

    private fun createChannel(manager: NotificationManager, resources: Context): NotificationChannel {
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                resources.getString(R.string.new_chapters),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = resources.getString(R.string.notifications_for_new_manga_chapters)
                enableLights(true)
                enableVibration(true)
            }
        manager.ensureLocalizedChannel(channel)
        return checkNotNull(manager.getNotificationChannel(CHANNEL_ID))
    }

    private fun post(
        notification: LibraryChapterNotification,
        bitmap: Bitmap?,
    ) {
        val built = buildChapterNotification(notification) { bitmap }
        val postedId = chapterNotificationId(notification.notificationId)
        context.getSystemService<NotificationManager>()?.notify(postedId, built)
    }

    // Inline keeps posting synchronous inside NotificationCovers' bounded bitmap lifetime.
    internal inline fun buildChapterNotification(
        notification: LibraryChapterNotification,
        loadCover: () -> Bitmap?,
    ): Notification {
        val bitmap = loadCover()
        val resources = context.localizedResourceSnapshot()
        context.getSystemService<NotificationManager>()?.let { createChannel(it, resources) }
        val builder =
            NotificationCompat
                .Builder(resources, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(notification.manga.title)
                .setContentText(resources.getString(R.string.chapter_is_available, notification.chapter.number))
                .setContentIntent(createContentIntent(notification))
                .setAutoCancel(true)
        if (bitmap != null) builder.setLargeIcon(bitmap)
        return builder.build()
    }

    internal fun createContentIntent(notification: LibraryChapterNotification): PendingIntent {
        val postedId = chapterNotificationId(notification.notificationId)
        val manga = notification.manga
        val chapter = notification.chapter
        val canOpenReader =
            manga.api.isNotBlank() &&
                manga.language.isNotBlank() &&
                manga.url.isNotBlank() &&
                manga.title.isNotBlank() &&
                manga.coverUrl.isNotBlank() &&
                chapter.url.isNotBlank() &&
                chapter.number.isNotBlank()
        val launchIntent =
            Intent(context, MainActivity::class.java).apply {
                action = ACTION_OPEN_CHAPTER_NOTIFICATION
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (canOpenReader) {
                    putExtra(PushPayloadParser.KEY_SCREEN, "reader")
                    putExtra(PushPayloadParser.KEY_API, manga.api)
                    putExtra(PushPayloadParser.KEY_LANGUAGE, manga.language)
                    putExtra(PushPayloadParser.KEY_URL, manga.url)
                    putExtra(PushPayloadParser.KEY_CHAPTER_URL, chapter.url)
                    putExtra(PushPayloadParser.KEY_CHAPTER_NUMBER, chapter.number)
                    putExtra(PushPayloadParser.KEY_TITLE, manga.title)
                    putExtra(PushPayloadParser.KEY_COVER_URL, manga.coverUrl)
                    putExtra(PushPayloadParser.KEY_CHAPTER_NAME, chapter.name)
                } else if (manga.api.isNotBlank() && manga.url.isNotBlank()) {
                    putExtra(PushPayloadParser.KEY_SCREEN, "manga")
                    putExtra(PushPayloadParser.KEY_API, manga.api)
                    putExtra(PushPayloadParser.KEY_URL, manga.url)
                } else {
                    putExtra(PushPayloadParser.KEY_SCREEN, "updates")
                }
            }
        return PendingIntent.getActivity(
            context,
            postedId,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    internal companion object {
        const val CHANNEL_ID = "me.manga.kira.new_chapters"
        const val TAG = "ChapterNotifHelper"
        const val DISPLAY_LIMIT = 6
        const val CHAPTER_NOTIF_ID_BASE = 1_000_000
        const val ACTION_OPEN_CHAPTER_NOTIFICATION = "me.manga.kira.action.OPEN_CHAPTER_NOTIFICATION"

        fun chapterNotificationId(notificationId: Long): Int = CHAPTER_NOTIF_ID_BASE + notificationId.toInt()
    }
}

/*
 * §253 audit-trail postscript — cluster284 §253 sweep (2026-05-29)
 *
 * Classification: LIVE-HOST helper — Android-only NotificationManager fan-out collaborator, NOT a
 * registered Android component itself (no manifest entry; it is a plain Koin single).
 *
 * LIVE evidence:
 *  - Registered as a Koin single in app/.../di/AppKoinModule.kt:33 —
 *      single { ChapterNotificationHelper(androidContext(), get(), get()) }
 *    so the two trailing get() lookups resolve NotificationDao + LibraryRepository from the graph.
 *  - Sole consumer is LibraryRefreshWorker (constructor param chapterNotificationHelper,
 *    LibraryRefreshWorker.kt:74; invoked at LibraryRefreshWorker.kt:253 inside fetchMangaUpdates).
 *  - appKoinModule is layered into the live Koin graph at MyApp.kt:78 (modules(appKoinModule))
 *    inside the initKoin(allReworkModules()) block — this is the running Application onCreate path.
 *  - Class KDoc (lines 22-44) confirms it is a deliberate app-module resident: deeply tied to
 *    NotificationManager plus BitmapFactory, no iOS/Desktop background-refresh consumer exists.
 *
 * Status: LIVE-HOST (legacy-logic-bearing — Phase 12.x straight port from Hilt-era upstream, not a
 * thin delegate into the rework :composeApp/:shared graph; carries channel + bitmap + dedup logic).
 *
 * Delta-axes vs rework graph:
 *  1. Android component lifecycle — owns NotificationChannel "me.manga.kira.new_chapters"
 *     (IMPORTANCE_HIGH) created eagerly in init block (line 54-56); minSdk 26 means no SDK guard.
 *  2. Koin startKoin wiring — bound in app-scoped appKoinModule (cannot live in PlatformModule.
 *     android.kt: the app -> composeApp -> shared graph never resolves app-module classes backward).
 *  3. WorkManager integration — exercised only from the WorkManager-driven LibraryRefreshWorker; the
 *     own internal CoroutineScope(Dispatchers.IO) (line 52) is independent of any worker scope.
 *  4. Localization — channel name/description + content text localize via Android R.string.* in this
 *     :app module's res/values* (native-parity fix; keys mirror native verbatim). Compose-MP accessors
 *     remain unreachable from worker/Service context, so Android resources are read directly.
 *  5. Repository reconciliation — defensive rawId/realId fallback via libraryRepository.
 *     getChapterIdByUrl (line 85) preserved verbatim from upstream insert-returns--1L behavior.
 *
 * Nested-comment hazard check: this block contains no slash-star, no star-slash, no slash-star-star
 * sequence; the comment is balanced and compiles cleanly.
 */

package me.manga.kira.platform.download

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSBundle
import platform.Foundation.NSLock
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDelegateProtocol
import platform.Foundation.NSURLSessionTask
import kotlin.coroutines.resume

/** Serial, same-identifier session generations; a successor cannot overlap unfinished invalidation. */
@OptIn(ExperimentalForeignApi::class)
class IosBackgroundSessions internal constructor(
    private val initialLifetime: IosNativeSessionLifetime,
    private val prepareStaging: () -> Unit,
    private val delegate: (IosNativeSessionLifetime) -> NSURLSessionDelegateProtocol,
) {
    private val lock = NSLock()
    private var initial: Generation? = null
    private var current: Generation? = null
    private var attachmentFailure: Throwable? = null
    private var pendingEventWindow = false

    /** Marks a background URLSession event window open, pinning the current live generation if any. */
    internal fun markEventWindowPending() {
        lock.withLock {
            val generation = current
            if (generation != null && !generation.lifetime.isSettled() && generation.lifetime.pinEventWindow()) {
                pendingEventWindow = false
            } else {
                pendingEventWindow = true
            }
        }
    }

    /**
     * Clears pending event-window state and releases the pinned access on [lifetime] (or on the
     * current generation when [lifetime] is null, i.e. when no open event window remains).
     */
    internal fun clearPendingEventWindow(lifetime: IosNativeSessionLifetime? = null) {
        val target =
            lock.withLock {
                if (lifetime == null || current == null || current?.lifetime === lifetime) {
                    pendingEventWindow = false
                }
                lifetime ?: current?.lifetime
            }
        target?.releaseEventWindow()
    }

    /**
     * Synchronously attaches a live background `NSURLSession` generation (creating one if none is
     * active or the prior generation has settled) and pins its event window before returning to UIKit.
     */
    internal fun attachForBackgroundEvents(acquireOperation: () -> DownloadOperationExclusion.Operation?): Boolean {
        var attached = true
        val created =
            lock.withLock {
                attachmentFailure?.let { throw it }
                val generation = current
                when {
                    generation == null || generation.lifetime.isSettled() -> {
                        val operation = if (initial == null) null else acquireOperation()
                        if (initial != null && operation == null) {
                            pendingEventWindow = true
                            attached = false
                            BgDownloadLog.warn("session.attachEvents.deferred", "reason" to "exclusiveActive")
                            null
                        } else {
                            try {
                                val acquired = createGeneration(operation, pinEventWindow = true)
                                pendingEventWindow = false
                                acquired
                            } finally {
                                operation?.release()
                            }
                        }
                    }
                    generation.lifetime.pinEventWindow() -> {
                        pendingEventWindow = false
                        null
                    }
                    else -> {
                        pendingEventWindow = true
                        attached = false
                        BgDownloadLog.warn("session.attachEvents.draining")
                        null
                    }
                }
            }
        created?.access?.release()
        if (attached) {
            BgDownloadLog.log("session.attachedForBackgroundEvents", "created" to (created != null))
        }
        return attached
    }

    /**
     * Async follow-up for [attachForBackgroundEvents] when a prior generation was draining or an
     * exclusive operation was active. Awaits invalidation, re-checks [isWindowStillOpen], and
     * attaches a live session with a pinned event window only while the window remains open.
     */
    internal suspend fun attachForBackgroundEventsAsync(
        operation: DownloadOperationExclusion.Operation,
        isWindowStillOpen: () -> Boolean,
    ) {
        var done = false
        while (!done) {
            if (!isWindowStillOpen()) {
                clearPendingEventWindow()
                done = true
            } else {
                val outcome =
                    lock.withLock {
                        attachmentFailure?.let { throw it }
                        val generation = current
                        when {
                            !isWindowStillOpen() -> {
                                pendingEventWindow = false
                                null
                            }
                            generation == null || generation.lifetime.isSettled() ->
                                createGeneration(operation, pinEventWindow = true)
                            generation.lifetime.pinEventWindow() -> {
                                pendingEventWindow = false
                                null
                            }
                            else -> Acquisition.Draining(generation.lifetime)
                        }
                    }
                when (outcome) {
                    null -> done = true
                    is Acquisition.Draining -> outcome.lifetime.awaitInvalidation()
                    is Acquisition.Using -> {
                        outcome.access.release()
                        BgDownloadLog.log("session.attachedForBackgroundEvents.async")
                        done = true
                    }
                }
            }
        }
    }

    /** Once per process, independent of source/artifact readiness; an idle completed session stays closed. */
    internal suspend fun ensureReady(operation: DownloadOperationExclusion.Operation) {
        val (generation, access) =
            lock.withLock {
                initial?.let { return@withLock it to null }
                createGeneration(operation).let { it.generation to it.access }
            }
        try {
            generation.lifetime.awaitCensus()
        } finally {
            access?.release()
        }
    }

    internal suspend fun <T> withSession(
        operation: DownloadOperationExclusion.Operation,
        block: (NSURLSession, IosNativeSessionLifetime) -> T,
    ): T {
        while (true) {
            when (val acquired = lock.withLock { acquire(operation) }) {
                is Acquisition.Draining -> acquired.lifetime.awaitInvalidation()
                is Acquisition.Using ->
                    try {
                        acquired.generation.lifetime.awaitCensus()
                        return block(acquired.generation.session, acquired.generation.lifetime)
                    } finally {
                        acquired.access.release()
                    }
            }
        }
    }

    /** Snapshot for cancellation/progress, never a quiescence check; does not await invalidation or ACK. */
    internal suspend fun tasks(operation: DownloadOperationExclusion.Operation): List<NSURLSessionTask> {
        ensureReady(operation)
        val acquired =
            lock.withLock {
                val generation = checkNotNull(current)
                generation.lifetime.tryAccess()?.let { Acquisition.Using(generation, it) }
            } ?: return emptyList() // Closing/retired snapshot is informational, never a drain receipt.
        return snapshot(acquired)
    }

    private suspend fun snapshot(acquired: Acquisition.Using): List<NSURLSessionTask> =
        suspendCancellableCoroutine { continuation ->
            try {
                acquired.generation.session.getAllTasksWithCompletionHandler { result ->
                    try {
                        val tasks = (result ?: emptyList<Any?>()).filterIsInstance<NSURLSessionTask>()
                        acquired.generation.lifetime.observeTasks(tasks)
                        continuation.resume(tasks)
                    } finally {
                        // A cancelled caller is not the native completion of this session access.
                        acquired.access.release()
                    }
                }
            } catch (failure: Throwable) {
                acquired.access.release()
                throw failure
            }
        }

    private fun acquire(operation: DownloadOperationExclusion.Operation): Acquisition {
        attachmentFailure?.let { throw it }
        val generation = current
        if (generation == null || generation.lifetime.isSettled()) return createGeneration(operation)
        val access = generation.lifetime.tryAccess() ?: return Acquisition.Draining(generation.lifetime)
        return Acquisition.Using(generation, access)
    }

    private fun createGeneration(
        operation: DownloadOperationExclusion.Operation?,
        pinEventWindow: Boolean = false,
    ): Acquisition.Using {
        attachmentFailure?.let { throw it }
        val lifetime =
            if (initial == null) {
                initialLifetime
            } else {
                IosNativeSessionLifetime(checkNotNull(operation).retain())
            }
        val access = checkNotNull(lifetime.tryAccess())
        try {
            prepareStaging()
            val session = createBackgroundSession(lifetime, delegate)
            lifetime.bindSession(session)
            if (pinEventWindow || pendingEventWindow) {
                check(lifetime.pinEventWindow())
                pendingEventWindow = false
            }
            val generation = Generation(session, lifetime)
            current = generation
            if (initial == null) initial = generation
            startSessionCensus(generation.session, generation.lifetime)
            return Acquisition.Using(generation, access)
        } catch (failure: Throwable) {
            // A partially attached native session has unknown ownership. Never retry over it or release its root.
            attachmentFailure = failure
            access.release()
            throw failure
        }
    }

    private class Generation(
        val session: NSURLSession,
        val lifetime: IosNativeSessionLifetime,
    )

    private sealed interface Acquisition {
        class Using(
            val generation: Generation,
            val access: IosNativeSessionLifetime.Access,
        ) : Acquisition

        class Draining(
            val lifetime: IosNativeSessionLifetime,
        ) : Acquisition
    }

    companion object {
        val sessionIdentifier: String =
            "${NSBundle.mainBundle.bundleIdentifier ?: "me.manga.kira.debug"}.download.transfers"
        private val SESSION_ID = sessionIdentifier
        private const val MAX_CONNECTIONS_PER_HOST: Long = 4

        internal fun buildBackgroundConfiguration(identifier: String = SESSION_ID): NSURLSessionConfiguration =
            NSURLSessionConfiguration.backgroundSessionConfigurationWithIdentifier(identifier).apply {
                sessionSendsLaunchEvents = true
                discretionary = false
                HTTPMaximumConnectionsPerHost = MAX_CONNECTIONS_PER_HOST
                HTTPCookieStorage = null
                HTTPShouldSetCookies = false
                URLCache = null
                requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
                // Keep Apple's resource timeout; offline queued downloads must not acquire a new wall-clock budget.
            }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun createBackgroundSession(
    lifetime: IosNativeSessionLifetime,
    delegate: (IosNativeSessionLifetime) -> NSURLSessionDelegateProtocol,
): NSURLSession {
    val configuration = IosBackgroundSessions.buildBackgroundConfiguration()
    BgDownloadLog.log("session.created", "maxPerHost" to configuration.HTTPMaximumConnectionsPerHost)
    return NSURLSession.sessionWithConfiguration(configuration, delegate = delegate(lifetime), delegateQueue = null)
}

@OptIn(ExperimentalForeignApi::class)
private fun startSessionCensus(
    session: NSURLSession,
    lifetime: IosNativeSessionLifetime,
) {
    session.getAllTasksWithCompletionHandler { result ->
        val tasks = (result ?: emptyList<Any?>()).filterIsInstance<NSURLSessionTask>()
        lifetime.finishCensus(tasks)
        // Register before requesting cancellation. Invalid/tokenless tasks still need real terminal callbacks.
        tasks.filter { IosTransferIdentity.decode(it.taskDescription) == null }.forEach { it.cancel() }
    }
}

@OptIn(ExperimentalForeignApi::class)
private inline fun <T> NSLock.withLock(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}

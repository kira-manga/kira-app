@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package me.manga.kira.platform.download

import kotlinx.coroutines.test.runTest
import me.manga.kira.core.network.SourceHostTrust
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.platform.media.IosPageMediaInspector
import me.manga.kira.platform.media.PageBytePolicy
import me.manga.kira.platform.media.PageInspectionPolicy
import okio.FileSystem
import okio.Path
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSUUID
import platform.Foundation.setHTTPShouldHandleCookies
import platform.Foundation.setValue
import platform.Foundation.valueForHTTPHeaderField
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for iOS background download hardening:
 * - P0-1: Event-window access pinning on [IosNativeSessionLifetime] prevents premature invalidation.
 * - P1-2: [IosBackgroundSessions] cookie/cache isolation and `allowsSensitiveHeaders` redirect enforcement.
 * - Snapshot atomicity on [BackgroundWorkSignal].
 */
class IosBackgroundSessionHardeningTest {
    @Test
    fun pinnedEventWindowPreventsIdleInvalidationUntilReleased() =
        runTest {
            val recovery = DownloadOperationExclusion.recovering()
            val lifetime = IosNativeSessionLifetime(recovery.takeOperation())
            val queue =
                NSOperationQueue().apply {
                    suspended = true
                    maxConcurrentOperationCount = 1
                }
            val harness =
                TransportHarness(
                    PageBytePolicy(),
                    FileSystem.SYSTEM,
                    PageInspectionPolicy(bytePolicy = PageBytePolicy()),
                )
            val session =
                NSURLSession.sessionWithConfiguration(
                    NSURLSessionConfiguration.ephemeralSessionConfiguration,
                    delegate = IosBackgroundSessionDelegate(harness.transport, lifetime),
                    delegateQueue = queue,
                )
            lifetime.bindSession(session)
            try {
                assertTrue(lifetime.pinEventWindow())
                // Idempotent re-pin while the window is open.
                assertTrue(lifetime.pinEventWindow())
                lifetime.finishCensus(emptyList())
                // Must stay open even with an empty census while event window is pinned.
                assertNotNull(lifetime.tryAccess()).release()
                assertFalse(lifetime.isSettled())
                assertFailsWith<DownloadOperationBusy> { recovery.exclusion.withExclusive {} }

                // Releasing the event window now permits idle invalidation.
                lifetime.releaseEventWindow()
                assertNull(lifetime.tryAccess())
                assertFalse(lifetime.pinEventWindow(), "closing generation must reject new event-window pins")
                queue.suspended = false
                lifetime.awaitInvalidation()
                assertTrue(lifetime.isSettled())
                recovery.exclusion.withExclusive {}
            } finally {
                queue.suspended = false
                if (!lifetime.isSettled()) session.invalidateAndCancel()
                harness.close()
            }
        }

    @Test
    fun unpinnedEventWindowReleaseIsANoOp() {
        val recovery = DownloadOperationExclusion.recovering()
        val lifetime = IosNativeSessionLifetime(recovery.takeOperation())
        lifetime.releaseEventWindow()
        assertFalse(lifetime.isSettled())
        assertNotNull(lifetime.tryAccess()).release()
    }

    @Test
    fun backgroundConfigurationDisablesSharedCookiesAndUrlCache() {
        val identifier = "me.manga.kira.test.isolation.${NSUUID().UUIDString}"
        val configuration = IosBackgroundSessions.buildBackgroundConfiguration(identifier)
        assertTrue(configuration.sessionSendsLaunchEvents)
        assertFalse(configuration.discretionary)
        assertNull(configuration.HTTPCookieStorage)
        assertFalse(configuration.HTTPShouldSetCookies)
        assertNull(configuration.URLCache)
        assertEquals(NSURLRequestReloadIgnoringLocalCacheData, configuration.requestCachePolicy)
    }

    @Test
    fun redirectEnforcementUsesAllowsSensitiveHeadersNotOwnsHost() {
        val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "ios-redirect-trust-${NSUUID().UUIDString}"
        val files =
            object : AppFileSystem {
                override val filesDir: Path = root / "files"
                override val cacheDir: Path = root / "cache"

                override fun fileSystem(): FileSystem = FileSystem.SYSTEM
            }
        val hostTrust =
            object : SourceHostTrust {
                override fun ownsHost(
                    api: String,
                    host: String,
                ): Boolean = api == "TestApi" && host == "trusted.example"

                override fun allowsSensitiveHeaders(
                    api: String,
                    url: String,
                ): Boolean = api == "TestApi" && url.startsWith("https://trusted.example/")
            }
        val recovery = DownloadOperationExclusion.recovering()
        val transport =
            IosBackgroundTransport(
                appFileSystem = files,
                mediaInspector = IosPageMediaInspector(),
                recovery = recovery,
                hostTrust = hostTrust,
            )
        val session =
            NSURLSession.sessionWithConfiguration(
                NSURLSessionConfiguration.ephemeralSessionConfiguration,
                delegate = null,
                delegateQueue = null,
            )
        try {
            val originUrl = requireNotNull(NSURL.URLWithString("https://trusted.example/page.jpg"))
            val task =
                session.downloadTaskWithRequest(NSMutableURLRequest.requestWithURL(originUrl)).apply {
                    taskDescription = IosTransferIdentity(1L, 2L, 0, TEST_ATTEMPT_TOKEN, "TestApi").encode()
                }
            // Cleartext downgrade on owned host: ownsHost=true, allowsSensitiveHeaders=false -> MUST strip.
            val downgradeUrl = requireNotNull(NSURL.URLWithString("http://trusted.example/page.jpg"))
            val downgradeRequest =
                NSMutableURLRequest.requestWithURL(downgradeUrl).apply {
                    setValue("cf_clearance=secret", forHTTPHeaderField = "Cookie")
                    setValue("Bearer token", forHTTPHeaderField = "Authorization")
                    setHTTPShouldHandleCookies(true)
                }
            var observedDowngrade: NSURLRequest? = null
            transport.handleRedirect(task, downgradeRequest) { observedDowngrade = it }
            val sanitized = assertNotNull(observedDowngrade)
            assertNull(sanitized.valueForHTTPHeaderField("Cookie"))
            assertNull(sanitized.valueForHTTPHeaderField("Authorization"))
            assertFalse(sanitized.HTTPShouldHandleCookies)

            // Exact trusted HTTPS origin: allowsSensitiveHeaders=true -> keeps headers.
            val trustedUrl = requireNotNull(NSURL.URLWithString("https://trusted.example/page2.jpg"))
            val trustedRequest =
                NSMutableURLRequest.requestWithURL(trustedUrl).apply {
                    setValue("cf_clearance=secret", forHTTPHeaderField = "Cookie")
                    setHTTPShouldHandleCookies(false)
                }
            var observedTrusted: NSURLRequest? = null
            transport.handleRedirect(task, trustedRequest) { observedTrusted = it }
            val forwarded = assertNotNull(observedTrusted)
            assertEquals("cf_clearance=secret", forwarded.valueForHTTPHeaderField("Cookie"))
        } finally {
            session.invalidateAndCancel()
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    @Test
    fun backgroundWorkSignalPublishesAtomicImmutableSnapshot() {
        val signal = BackgroundWorkSignal()
        val mutableProgress = mutableMapOf(10L to 40, 11L to 80)
        signal.update(
            hasPendingWork = true,
            progressPercent = 120,
            chapterProgress = mutableProgress,
            leadChapterId = 11L,
            hasTransferWork = true,
        )
        // Mutating the caller's map must not mutate the published snapshot.
        mutableProgress[10L] = 0
        val snap = signal.snapshot
        assertTrue(snap.hasPendingWork)
        assertEquals(100, snap.progressPercent)
        assertEquals(mapOf(10L to 40, 11L to 80), snap.chapterProgress)
        assertEquals(11L, snap.leadChapterId)
        assertTrue(snap.hasTransferWork)
        assertEquals(snap.hasPendingWork, signal.hasPendingWork)
        assertEquals(snap.progressPercent, signal.progressPercent)
        assertEquals(snap.chapterProgress, signal.chapterProgress)
        assertEquals(snap.leadChapterId, signal.leadChapterId)
        assertEquals(snap.hasTransferWork, signal.hasTransferWork)
    }
}

package me.manga.kira.data.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.manga.kira.core.dispatchers.DispatcherProvider
import me.manga.kira.core.error.AppError
import me.manga.kira.core.error.TransportErrorMessages
import me.manga.kira.core.logging.FlowLog
import me.manga.kira.core.result.AppResult
import me.manga.kira.core.util.runCatchingCancellable
import me.manga.kira.data.download.artifacts.ChapterArtifactReference
import me.manga.kira.data.download.artifacts.ChapterArtifacts
import me.manga.kira.data.identity.SourceCanonicalIdentity
import me.manga.kira.data.identity.SourceIdentityProvider
import me.manga.kira.data.local.dao.ChapterDao
import me.manga.kira.data.local.entity.ChapterArtifactOperation
import me.manga.kira.data.local.entity.ChapterArtifactOwner
import me.manga.kira.domain.model.Chapter
import me.manga.kira.domain.model.Manga
import me.manga.kira.domain.model.reader.Page
import me.manga.kira.domain.repository.ChapterPagesRepository
import me.manga.kira.platform.cbz.CbzReader
import me.manga.kira.platform.download.DownloadOperationExclusion
import me.manga.kira.platform.filesystem.AppFileSystem
import me.manga.kira.sources.contracts.SourceRegistry
import okio.Path
import okio.Path.Companion.toPath
import kotlin.coroutines.cancellation.CancellationException

/**
 * Source-backed [ChapterPagesRepository] implementation.
 *
 * Online pages always resolve through the active generic [SourceRegistry]. An absent source fails
 * closed with [AppError.Validation.SourceUnavailable]; there is no legacy or inferred fallback.
 *
 * **Downloaded-chapter local-path lookup (native parity).** Before delegating to the source, the
 * impl checks whether the chapter has been downloaded for offline reading: it resolves the saved
 * `chapterId` via `ChapterDao.getChapterIdByUrl(manga.url, chapter.url)` and reads the saved entity.
 * If it is `isDownloaded` with non-empty `localImagePaths`, it serves the pages from local files
 * instead of the network — mirroring native `ReaderViewModel` (downloaded chapters read
 * `localImagePaths`). A single `chapter_<id>.cbz` path is extracted via [CbzReader.extractImages]
 * (okio-backed, all platforms); loose `image_<n>.<ext>` paths are used in their stored page order.
 * Each local path is emitted as a `file://` URL so Coil 3's `FileUriFetcher` resolves it uniformly
 * on JVM and Native (no per-page headers — local reads don't hit the network). If ANY local page is
 * missing, invalid, unreadable or above policy, try a validated CBZ then source recovery unchanged.
 *
 * Error classification keeps the surfaced [AppError] hierarchy consistent across `:data`:
 *  - HTTP status in 400..599 → [AppError.Network.Http].
 *  - code == 0 with a connectivity hint in the message → [AppError.Network.NoConnectivity].
 *  - code == 0 with a timeout hint → [AppError.Network.Timeout].
 *  - Anything else → [AppError.Unexpected] carrying the original message.
 *  - Unknown source api → [AppError.Validation.SourceUnavailable].
 *
 * Cancellation: [CancellationException] propagates unchanged through the catch operator
 * (structured-concurrency invariant). Any other [Throwable] thrown by the underlying flow lands
 * as a terminal `AppResult.Failure` emission.
 */
@Suppress("LongParameterList")
class ChapterPagesRepositoryImpl(
    private val dispatchers: DispatcherProvider,
    private val chapterDao: ChapterDao,
    private val cbzReader: CbzReader,
    private val sourceRegistry: SourceRegistry,
    private val pageFiles: DownloadedPageFiles,
    private val artifacts: ChapterArtifacts,
    private val appFileSystem: AppFileSystem,
    private val operations: DownloadOperationExclusion,
    private val identityProvider: SourceIdentityProvider = SourceIdentityProvider { null },
) : ChapterPagesRepository {
    // App-lifetime scope for fire-and-forget CBZ-extract cleanup. The repository is a Koin single,
    // so this scope outlives any reader ViewModel — letting cleanup be triggered from `onCleared()`
    // (where viewModelScope is already cancelled) and complete reliably off the main thread.
    private val cleanupScope = CoroutineScope(SupervisorJob() + dispatchers.io)

    // Per-chapter serialization between the fire-and-forget extract-cache cleanup and a re-extract of
    // the SAME chapter. The reader calls clearExtractedPages on every chapter change (and onCleared)
    // while a rapid Next->Prev / exit->reopen can re-enter localPagesOrNull for the just-left chapter;
    // both touch cacheDir/cbz_extract/<mangaId>/<chapterId>. Without this lock the recursive delete can
    // interleave with extraction (broken file:// pages, or a silent network re-fetch). The map is keyed
    // by Room chapterId; a missing key means "no cleanup ever scheduled" (the common streamed case).
    private val cleanupLocks = mutableMapOf<Long, Mutex>()
    private val cleanupLocksGuard = Mutex()

    // Per-chapter lease tracker so an outgoing Reader's fire-and-forget clearExtractedPages()
    // cannot delete files freshly extracted by an overlapping or immediately-following Reader
    // for the SAME chapter (e.g., switching reading modes or rapid exit -> reopen of a CBZ).
    //
    //
    private val chapterLeases = ChapterLeaseTracker()

    private fun bumpChapterEpoch(
        mangaUrl: String,
        chapterUrl: String,
    ) {
        chapterLeases.acquire(mangaUrl, chapterUrl)
    }

    private fun currentChapterEpoch(
        mangaUrl: String,
        chapterUrl: String,
    ): Long = chapterLeases.currentEpoch(mangaUrl, chapterUrl)

    // Preserve line alignment with existing baseline snapshot.
    //
    //
    //
    //
    //
    //

    private suspend fun cleanupLockFor(chapterId: Long): Mutex =
        cleanupLocksGuard.withLock {
            cleanupLocks.getOrPut(chapterId) { Mutex() }
        }

    override fun fetchPages(
        manga: Manga,
        chapter: Chapter,
    ): Flow<AppResult<List<Page>>> {
        bumpChapterEpoch(manga.url, chapter.url)
        return flow {
            // Downloaded-chapter fast path (native parity): serve local files instead of re-fetching
            // from the source when the chapter has been downloaded for offline reading. Falls through
            // to the network path when the chapter isn't downloaded or no readable local files exist.
            // Admission precedes the first local locator and lasts through actual extraction.
            // Emit in the flow's original context; returned URLs do not retain a reader-lifetime pin.
            val localPages = operations.withOperation { localPagesOrNull(manga, chapter) }
            if (localPages != null) {
                FlowLog.log("Reader", "resolve", "chapter=${chapter.url} source=downloaded pages=${localPages.size}")
                emit(AppResult.Success(localPages))
                return@flow
            }

            FlowLog.log("Reader", "resolve", "chapter=${chapter.url} source=catalog api=${manga.api}")
            val client = sourceRegistry.get(manga.api)
            if (client == null) {
                emit(
                    AppResult.Failure(
                        AppError.Validation.SourceUnavailable(api = manga.api),
                    ),
                )
                return@flow
            }
            emitAll(client.pages(manga, chapter))
        }.catch { t ->
            if (t is CancellationException) throw t
            emit(AppResult.Failure(classifyThrowable(t)))
        }.flowOn(dispatchers.io)
    }

    /** Only a complete validated local roster wins over source recovery. */
    private suspend fun localPagesOrNull(
        manga: Manga,
        chapter: Chapter,
    ): List<Page>? {
        val chapterId = resolveLocalChapterId(manga, chapter) ?: return null
        val local =
            cleanupLockFor(chapterId).withLock {
                artifacts.read(chapterId) { record ->
                    val entity =
                        chapterDao
                            .getChapterByIdSuspend(chapterId)
                            ?.takeIf { it.isDownloaded && it.localImagePaths.isNotEmpty() }
                            ?: return@read emptyList()
                    if (record != null &&
                        (record.mangaId != entity.mangaId || record.operation == ChapterArtifactOperation.DELETE)
                    ) {
                        return@read emptyList()
                    }
                    val relative = record?.committedRelativePath
                    if (relative != null) {
                        val archivePath =
                            ChapterArtifactReference.resolve(
                                appFileSystem,
                                ChapterArtifactOwner.of(entity),
                                relative,
                            )
                        resolveArchivePages(archivePath, entity.mangaId, entity.id)
                    } else {
                        val single = entity.localImagePaths.singleOrNull()
                        if (single != null && single.endsWith(".cbz", ignoreCase = true)) {
                            resolveLocalArchivePages(entity.mangaId, entity.id, single)
                        } else {
                            val loose = pageFiles.resolve(entity.mangaId, entity.id, entity.localImagePaths)
                            if (loose != null) {
                                loose.map { Page(url = toFileUrl(it.toString()), headers = emptyMap()) }
                            } else {
                                resolveLocalArchivePages(entity.mangaId, entity.id, stored = null)
                            }
                        }
                    }
                }
            }
        return local.takeIf { it.isNotEmpty() }
    }

    private suspend fun resolveLocalChapterId(
        manga: Manga,
        chapter: Chapter,
    ): Long? {
        val mangaKey = SourceCanonicalIdentity.canonicalKey(manga.api, manga.url, identityProvider)
        val chapterKey = SourceCanonicalIdentity.canonicalKey(manga.api, chapter.url, identityProvider)
        return chapterDao.getChapterIdByCanonicalKey(manga.api, mangaKey, chapterKey)
            ?: chapterDao.getChapterIdByUrl(manga.url, chapter.url)
    }

    private suspend fun resolveLocalArchivePages(
        mangaId: Long,
        chapterId: Long,
        stored: String?,
    ): List<Page> {
        val canonical = cbzReader.cbzPath(mangaId, chapterId)
        val candidates =
            buildList {
                if (runCatchingCancellable { cbzReader.cbzExists(mangaId, chapterId) }.getOrDefault(false)) {
                    add(canonical)
                }
                if (stored != null) {
                    val resolvedStored =
                        if (stored.startsWith("/")) stored.toPath() else appFileSystem.filesDir / stored
                    add(resolvedStored)
                }
            }.distinct()
        for (candidate in candidates) {
            val pages = resolveArchivePages(candidate, mangaId, chapterId)
            if (pages.isNotEmpty()) return pages
        }
        return emptyList()
    }

    /**
     * Streams STORE CBZ entries directly via `cbz://` refs with zero extraction to `cbz_extract/`,
     * falling back cleanly to [CbzReader.extractImages] for legacy DEFLATE-compressed archives.
     */
    private suspend fun resolveArchivePages(
        path: Path,
        mangaId: Long,
        chapterId: Long,
    ): List<Page> {
        val storeRefs =
            try {
                cbzReader.inspectStorePages(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        if (!storeRefs.isNullOrEmpty()) {
            return storeRefs.map { ref -> Page(url = ref.toUri(), headers = emptyMap()) }
        }
        return extractArchive(path, mangaId, chapterId)
            .map { extracted -> Page(url = toFileUrl(extracted.toString()), headers = emptyMap()) }
    }

    private suspend fun extractArchive(path: Path, mangaId: Long, chapterId: Long): List<Path> =
        try {
            cbzReader.extractImages(path, mangaId, chapterId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }

    /**
     * Build an RFC-8089 `file://` URL from a local path. A bare `"file://$path"` is malformed for
     * Windows Desktop (packageMsi): `C:\Users\…\chapter_5.cbz` would yield `file://C:\…` (authority
     * "C:", unescaped backslashes), and spaces / non-ASCII in the user-profile path go through
     * unencoded. okio normalizes separators to `/`; we then prefix `file://`, ensure a leading
     * slash so the authority is empty (Unix `/d/1` → `file:///d/1`, Windows `C:/…` → `file:///C:/…`),
     * and percent-encode each segment.
     */
    private fun toFileUrl(path: String): String {
        val normalized = path.toPath().toString().replace('\\', '/')
        val withLeadingSlash = if (normalized.startsWith("/")) normalized else "/$normalized"
        val encoded = withLeadingSlash.split("/").joinToString("/") { encodePathSegment(it) }
        return "file://$encoded"
    }

    /** Percent-encode a single path segment per RFC 3986 (unreserved + sub-delims kept). */
    private fun encodePathSegment(segment: String): String {
        if (segment.isEmpty()) return segment
        val sb = StringBuilder(segment.length)
        for (byte in segment.encodeToByteArray()) {
            val c = byte.toInt() and 0xFF
            val ch = c.toChar()
            val safe =
                ch in 'A'..'Z' ||
                    ch in 'a'..'z' ||
                    ch in '0'..'9' ||
                    ch in "-._~!$&'()*+,;=:@"
            if (safe) {
                sb.append(ch)
            } else {
                sb.append('%')
                sb.append(HEX[c shr 4])
                sb.append(HEX[c and 0x0F])
            }
        }
        return sb.toString()
    }

    override fun clearExtractedPages(
        manga: Manga,
        chapter: Chapter,
    ) {
        val requestedEpoch = chapterLeases.releaseForCleanup(manga.url, chapter.url) ?: return
        // Fire-and-forget on the app-lifetime scope (safe from onCleared). Resolve the chapter's
        // Room id/manga id the same way the local-read path does; [CbzReader.cleanupExtractedCache]
        // is itself a no-op when no extract dir exists, so chapters that were streamed (not a
        // downloaded CBZ) cost only two cheap DAO reads.
        cleanupScope.launch {
            // Best-effort cleanup runs during reader teardown (incl. app shutdown), exactly when Room
            // may be closing. cleanupScope has no exception handler, so an unguarded DAO throw would
            // reach the platform default handler and crash the process — wrap it (CancellationException
            // is rethrown by runCatchingCancellable, so structured cancellation still unwinds).
            runCatchingCancellable {
                // This independent root captures nothing from Room before fresh admission.
                operations.withOperation {
                    if (currentChapterEpoch(manga.url, chapter.url) != requestedEpoch) return@withOperation
                    val chapterId = resolveLocalChapterId(manga, chapter) ?: return@withOperation
                    val entity = chapterDao.getChapterByIdSuspend(chapterId) ?: return@withOperation
                    // Serialize against re-extraction of the same chapter through real cleanup.
                    cleanupLockFor(chapterId).withLock {
                        if (currentChapterEpoch(manga.url, chapter.url) != requestedEpoch) return@withLock
                        cbzReader.cleanupExtractedCache(entity.mangaId, chapterId)
                    }
                }
            }.onFailure { FlowLog.log("Reader", "clearExtractedPages", "cleanup failed: ${it.message}") }
        }
    }

    private fun classifyThrowable(t: Throwable): AppError {
        val raw = (t.message ?: "").lowercase()
        return when {
            // Same Cloudflare-challenge re-surfacing as [toAppError] (bug #2): a source that THROWS
            // on the interstitial (TLS quirk, parser choke on the challenge body, "403 forbidden"
            // in the exception message) loses its status code here. Map it back to 403 so the VM
            // offers the WebView solver rather than a non-recovering generic error.
            isChallengeMessage(raw) ->
                AppError.Network.Http(statusCode = 403)
            TransportErrorMessages.isConnectivityMessage(raw) ->
                AppError.Network.NoConnectivity(cause = t)
            TransportErrorMessages.isTimeoutMessage(raw) ->
                AppError.Network.Timeout(cause = t)
            else ->
                AppError.Unexpected(message = t.message ?: t::class.simpleName.orEmpty(), cause = t)
        }
    }

    /**
     * Heuristic: does a (lowercased) error/exception message look like a Cloudflare / anti-bot
     * interstitial the user can clear in a WebView? Kept conservative — only well-known challenge
     * signatures, not a bare "forbidden", so genuine 4xx/5xx app errors still surface normally.
     */
    private fun isChallengeMessage(raw: String): Boolean =
        raw.containsAny(
            "cloudflare",
            "just a moment",
            "checking your browser",
            "attention required",
            "cf-ray",
            "cf_chl",
            "ddos-guard",
            "ddos guard",
            "403 forbidden",
            "access denied",
        )

    private fun String.containsAny(vararg needles: String): Boolean = needles.any { this.contains(it) }

    private companion object {
        private const val HEX = "0123456789ABCDEF"
    }
}

package me.manga.kira.data.download.artifacts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Process-local file users complement durable fencing; a cancelled Job is not a drained user. */
internal class ChapterArtifactGates {
    private val registry = Mutex()
    private val chapters = mutableMapOf<Long, ChapterGate>()
    private val parents = mutableMapOf<Long, ParentArtifactGate>()

    suspend fun <T> withChapter(
        chapterId: Long,
        action: suspend (ChapterGate) -> T,
    ): T {
        val gate =
            registry.withLock {
                chapters.getOrPut(chapterId) { ChapterGate() }.also { it.refs++ }
            }
        return try {
            action(gate)
        } finally {
            withContext(NonCancellable) {
                registry.withLock {
                    if (--gate.refs == 0 && !gate.hasActiveUses && chapters[chapterId] === gate) {
                        chapters.remove(chapterId)
                    }
                }
            }
        }
    }

    suspend fun <T> withParent(
        mangaId: Long,
        action: suspend (ParentArtifactGate) -> T,
    ): T {
        val gate =
            registry.withLock {
                parents.getOrPut(mangaId) { ParentArtifactGate() }.also { it.refs++ }
            }
        return try {
            action(gate)
        } finally {
            withContext(NonCancellable) {
                registry.withLock {
                    if (--gate.refs == 0 && !gate.isBusy && parents[mangaId] === gate) {
                        parents.remove(mangaId)
                    }
                }
            }
        }
    }

    internal suspend fun chapterGateCountForTest(): Int = registry.withLock { chapters.size }

    internal suspend fun parentGateCountForTest(): Int = registry.withLock { parents.size }
}

/** Admission refuses a closing parent instead of parking a producer that removal must drain. */
internal class ParentArtifactGate {
    internal var refs: Int = 0
    private val state = Mutex()
    private val removal = Mutex()
    private var closing = false
    private var admissions = 0
    private var drained = CompletableDeferred<Unit>().also { it.complete(Unit) }
    private var reopened = CompletableDeferred<Unit>().also { it.complete(Unit) }

    val isBusy: Boolean get() = closing || admissions > 0

    suspend fun <T> admit(onClosed: (Deferred<Unit>) -> Unit = {}, action: suspend () -> T): T? {
        if (!state.withLock {
                if (closing) {
                    onClosed(reopened) // Captured atomically with refusal: reopening cannot lose a wake.
                    false
                } else {
                    if (admissions++ == 0) drained = CompletableDeferred()
                    true
                }
            }
        ) return null
        return try {
            action()
        } finally {
            withContext(NonCancellable) { state.withLock { if (--admissions == 0) drained.complete(Unit) } }
        }
    }

    suspend fun <T> remove(action: suspend () -> T): T = removal.withLock {
        val wait = state.withLock { closing = true; reopened = CompletableDeferred(); drained }
        try {
            wait.await()
            action()
        } finally {
            withContext(NonCancellable) { state.withLock { closing = false; reopened.complete(Unit) } }
        }
    }
}

internal class ChapterGate {
    internal var refs: Int = 0
    val transition = Mutex()
    val files = Mutex()
    private val uses = mutableMapOf<String, FileUsers>()

    val hasActiveUses: Boolean get() = uses.isNotEmpty()

    // These three methods run under transition, including before completing the deferred.
    fun acquire(token: String) {
        uses.getOrPut(token) { FileUsers() }.count++
    }

    fun release(token: String) {
        val current = checkNotNull(uses[token])
        check(current.count > 0)
        if (--current.count == 0) {
            uses.remove(token)
            current.drained.complete(Unit)
        }
    }

    fun drained(token: String): CompletableDeferred<Unit>? = uses[token]?.drained

    private class FileUsers(var count: Int = 0, val drained: CompletableDeferred<Unit> = CompletableDeferred())
}

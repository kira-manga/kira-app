package me.manga.kira.navigation.sourceaccess

import io.ktor.http.Url
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.manga.kira.domain.model.sources.SourceActivationLinkValidator
import me.manga.kira.sources.contracts.OpenSourceNamespace
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Typed action parsed from an incoming `kiramanga://` or `https://kiramanga.me/` deep link. */
sealed interface ExternalLinkAction {
    /** Backward-compatible Default Kira backend activation (`kiramanga://activate`, `/activate`). */
    data object ActivateDefaultBackend : ExternalLinkAction

    /**
     * Request to open the explicit confirmation dialog for adding an external HTTPS repository URL
     * (`kiramanga://add-repo?url=...` or `https://kiramanga.me/add-repo?url=...`). Never auto-installs.
     */
    data class AddExternalRepo(
        val repoUrl: String,
    ) : ExternalLinkAction
}

/** Seq-tagged pending external link so repeated deliveries never coalesce or race consumption. */
data class PendingExternalLink(
    val seq: Long,
    val action: ExternalLinkAction,
)

/**
 * In-memory seq-tagged bridge from Android/iOS deep links and universal links to the shared
 * navigation host. Keeps the `submit(link: String): Boolean` signature so Android `MainActivity`,
 * iOS `IosSourceActivationBridge`, and `iOSApp.swift` route both activation and add-repo links
 * uniformly.
 */
@OptIn(ExperimentalAtomicApi::class)
class SourceActivationRequestRouter {
    private val nextSeq = AtomicLong(0L)
    private val mutablePendingLink = MutableStateFlow<PendingExternalLink?>(null)
    private val mutablePending = MutableStateFlow(false)

    val pendingLink: StateFlow<PendingExternalLink?> = mutablePendingLink.asStateFlow()

    /** Boolean projection retained for legacy callers and bridge tests. */
    val pending: StateFlow<Boolean> = mutablePending.asStateFlow()

    /** Validate without retaining rejected input, then enqueue one seq-tagged external link action. */
    fun submit(link: String): Boolean {
        val action = parseAction(link) ?: return false
        val seq = nextSeq.addAndFetch(1L)
        mutablePendingLink.value = PendingExternalLink(seq = seq, action = action)
        mutablePending.value = true
        return true
    }

    /** Consumes the pending link unconditionally (legacy callers). */
    fun consume() {
        mutablePendingLink.value = null
        mutablePending.value = false
    }

    /** Sequence-checked consume so a newer link arriving mid-flight is never erased. */
    fun consume(seq: Long) {
        val current = mutablePendingLink.value
        if (current != null && current.seq == seq) {
            mutablePendingLink.value = null
            mutablePending.value = false
        }
    }

    private fun parseAction(rawLink: String): ExternalLinkAction? {
        val trimmed = rawLink.trim()
        if (trimmed.isEmpty()) return null
        if (SourceActivationLinkValidator.isValid(trimmed)) {
            return ExternalLinkAction.ActivateDefaultBackend
        }
        val repoUrl = parseAddRepoUrl(trimmed) ?: return null
        return ExternalLinkAction.AddExternalRepo(repoUrl)
    }

    @Suppress("ReturnCount")
    private fun parseAddRepoUrl(trimmed: String): String? {
        val parsed = runCatching { Url(trimmed) }.getOrNull() ?: return null
        val scheme = parsed.protocol.name.lowercase()
        val host = parsed.host.lowercase()
        val normalizedPath = parsed.encodedPath.trimEnd('/').lowercase()
        val isAddRepoRoute =
            when (scheme) {
                CUSTOM_SCHEME ->
                    host == ADD_REPO_SEGMENT ||
                        (host.isEmpty() && normalizedPath == "/$ADD_REPO_SEGMENT")
                HTTPS_SCHEME ->
                    (host == OFFICIAL_HOST || host == "www.$OFFICIAL_HOST") &&
                        (normalizedPath == "/$ADD_REPO_SEGMENT" || normalizedPath == "/ar/$ADD_REPO_SEGMENT")
                else -> false
            }
        if (!isAddRepoRoute) return null
        val rawRepoUrl = parsed.parameters[REPO_URL_PARAM]?.trim().orEmpty()
        if (rawRepoUrl.isEmpty()) return null
        return OpenSourceNamespace.normalizeRepoUrl(rawRepoUrl)
    }

    private companion object {
        const val CUSTOM_SCHEME = "kiramanga"
        const val HTTPS_SCHEME = "https"
        const val OFFICIAL_HOST = "kiramanga.me"
        const val ADD_REPO_SEGMENT = "add-repo"
        const val REPO_URL_PARAM = "url"
    }
}

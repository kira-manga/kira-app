package me.manga.kira.presentation.sources

import me.manga.kira.core.error.AppError
import me.manga.kira.domain.model.sources.CustomSourceRepo
import me.manga.kira.domain.model.sources.Source
import me.manga.kira.presentation.mvi.MviState
import me.manga.kira.presentation.sourceaccess.RepoUrlValidationError

/**
 * Sources screen MVI state.
 *
 * Phase 7.x.sources rework. Holds the per-source snapshot rendered by the screen plus an
 * [isLoading] flag covering the gap between subscription and the first `List<Source>` emission.
 * No `error` field — the Sources upstream is Room's `allSources` flow which does not throw at
 * the observe site (matches the [me.manga.kira.presentation.updates.UpdatesState] /
 * [me.manga.kira.presentation.history.HistoryState] no-`error` posture); the toggle
 * mutations are `UPDATE sources SET isEnabled` writes whose runtime-failure modes are
 * vanishingly small.
 *
 * The state is **flow-driven**: the VM's `init {}` collector projects each upstream
 * `List<Source>` snapshot into a fresh [items] list. Toggle mutations propagate naturally — the
 * legacy `SourcesDao` re-emits the table on every write, so the screen is reactive without
 * needing an `OnRefresh` intent or imperative state mutation in the reducer.
 *
 * Two derived getters live here ([groupedByLanguage], [enabledCount]) rather than recomputing in
 * the `:ui` composable — same locality posture as [UpdatesState]'s `hasUnreadItems`. The
 * [enabledCount] is intentionally surfaced even though no current call site renders it; the
 * future "x of N enabled" header line is a one-line append (OCP — see [PLAN_sources.md]).
 *
 * **`complaintDialogOpen` + `isSubmittingComplaint`** (Phase 7.x.sources.complaint): the
 * Request-Source dialog's open/closed flag and its in-flight-submission flag. The dialog's
 * body text field is LOCAL to the `:ui` composable (`remember { mutableStateOf("") }`),
 * matching the [me.manga.kira.presentation.settings.SettingsState]'s feedback-dialog
 * field pair — payloads ride along with the submit intent rather than being mirrored into
 * MVI state. This keeps the state surface narrow (2 fields, not 3) and preserves "user can
 * resume their typing mid-edit" behaviour without needing OnComplaintBodyChange intents that
 * fire per-keystroke. The complaint TYPE is fixed at SITES_ADD (pinned by the row label
 * "Request adding source"), so no `complaintType` field is needed — that's a VM-internal
 * constant. `isSubmittingComplaint` gates the Submit button's enabled state and the
 * dismiss path (the dialog refuses to close mid-submission to avoid orphaning the in-flight
 * use-case call).
 *
 * Contract §6 SRP: one rule — "what the Sources screen renders right now". No business logic,
 * no derivation that lives in the use case or repository.
 *
 * Contract §17: no `Any`, no `!!`. `items: List<Source>` is read-only (the public interface —
 * the underlying list might be a `MutableList` but consumers can never call `add` etc.).
 *
 * **Audit-trail postscript** (Phase 9.x.cluster30.staleKdocSweep.cascade,
 * Task #486, 2026-05-28): one fulfilled-forecast / stale citation
 * appears in a member KDoc below:
 *  - Line 95 ([groupedByLanguage] KDoc, "the legacy onboarding
 *    screen iterates the same way"). STALE-SYMBOL-REFERENCE —
 *    Phase 9.x.onboarding.legacy_retire (§307) DELETED the legacy
 *    onboarding chain (including the cited legacy onboarding screen
 *    that iterated `repoMap.values` the same way as [groupedByLanguage]
 *    iterates the Room snapshot) in its entirety; a recursive search
 *    of the legacy onboarding folder for an onboarding-sources screen
 *    iterating per-language returns NO MATCHES. HOWEVER — the
 *    supporting argument that the legacy `saveSources` seed iterates
 *    `repoMap.values` SURVIVES through the LIVE `:shared`
 *    `SourcesRepository` seed path (the seed-iteration that drives
 *    insertion-order in the Room `sources` table is unchanged by the
 *    onboarding retire). NOTE: the original "raw `SELECT FROM sources`
 *    flow with no explicit `ORDER BY` yields insertion-order" rationale
 *    is now stale — `SourcesDao.getAllSources()` is
 *    `SELECT * FROM sources ORDER BY priority`, so rows arrive priority-
 *    ordered and the getter's `sortedBy { it.priority }` is a defensive
 *    re-assertion. The [SourcesState] class remains LIVE as
 *    the canonical Sources-screen state ADT consumed by
 *    [SourcesViewModel] + the rework `:ui` `SourcesScreen`. Original
 *    §253-era prose preserved verbatim per the audit-trail-
 *    preservation convention — the citation is historical record of
 *    the design lineage including the parallel-iteration-pattern
 *    forecast that was subsequently fulfilled (legacy onboarding
 *    retired) across §307.
 */
data class SourcesState(
    val isLoading: Boolean = true,
    val items: List<Source> = emptyList(),
    val complaintDialogOpen: Boolean = false,
    val isSubmittingComplaint: Boolean = false,
    /** Candidate selection permanently retires legacy source requests for this retained VM. */
    val legacyRequestRetired: Boolean = false,
    // Part 2: Default Kira catalog & external JSON repository management.
    val defaultCatalogEnabled: Boolean = true,
    val customRepos: List<CustomSourceRepo> = emptyList(),
    val addRepoDialogOpen: Boolean = false,
    val addRepoUrlInput: String = "",
    val addRepoValidationError: RepoUrlValidationError? = null,
    val isAddingRepo: Boolean = false,
    val addRepoError: AppError? = null,
    val refreshingRepoIds: Set<String> = emptySet(),
    val isRefreshingAllRepos: Boolean = false,
    val pendingRemoveRepo: CustomSourceRepo? = null,
    val pendingDeepLinkRepoUrl: String? = null,
) : MviState {

    /** Convenience: true when the snapshot is empty and we're not still loading. */
    val isEmpty: Boolean get() = !isLoading && items.isEmpty()

    /**
     * Sources bucketed by [Source.language], with each bucket sorted by [Source.priority]
     * (lower comes first). Cached via [lazy] on this immutable snapshot to avoid per-recomposition
     * sorting and map allocations.
     */
    val groupedByLanguage: Map<String, List<Source>> by lazy {
        items.sortedBy { it.priority }.groupBy { it.language }
    }

    /** Convenience: count of currently-enabled sources (lazily cached per state instance). */
    val enabledCount: Int by lazy { items.count { it.isEnabled } }
}

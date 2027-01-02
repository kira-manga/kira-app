package me.manga.kira.presentation.backup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.manga.kira.core.error.AppError
import me.manga.kira.core.result.AppResult
import me.manga.kira.core.util.runCatchingCancellable
import me.manga.kira.domain.model.backup.BackupScope
import me.manga.kira.domain.model.backup.isValid
import me.manga.kira.domain.usecase.settings.ObserveCbzConversionUseCase
import me.manga.kira.presentation.mvi.MviViewModel

/**
 * Backup & restore (export / merge-import of the library, or of the mangas a scoped route
 * carries).
 *
 * Picker round-trip: [BackupIntent.OnExport] runs the export and, on success, emits
 * [BackupEffect.LaunchExportPicker] with the finished cache artifact; the route layer runs the
 * platform save-picker and reports back via [BackupIntent.OnExportDelivered] (the artifact is
 * discarded on every outcome). Import mirrors it: [BackupIntent.OnImport] emits
 * [BackupEffect.LaunchImportPicker]; [BackupIntent.OnImportFilePicked] returns a bounded mobile
 * snapshot (or a Desktop original), while acquisition errors use [BackupIntent.OnImportFilePickFailed].
 *
 * Subscriptions start in `init` (pure-display posture): the progress dialog must reflect a run
 * that outlives a recreated screen, and the CBZ-conversion busy flag must be current before the
 * user can tap anything. Long-running work executes inside `handle` — leaving the screen cancels
 * the run cooperatively (the repository resets its hot flow on cancellation; a cancelled import
 * is a consistent partial merge and re-running the same file converges).
 */
class BackupViewModel(
    scope: BackupScope,
    private val files: BackupFileOperations,
    private val progressActions: BackupProgressOperations,
    observeCbzConversion: ObserveCbzConversionUseCase,
) : MviViewModel<BackupState, BackupIntent, BackupEffect>(
    BackupState(scope = scope, error = if (scope.isValid) null else AppError.Validation.Format("backup_scope")),
) {
    private var runInFlight = false
    private var pendingExportArchivePath: String? = null

    init {
        launchSafely {
            progressActions.observe().collect { snapshot ->
                updateState { it.copy(progress = snapshot) }
            }
        }
        launchSafely {
            observeCbzConversion().collect { conversion ->
                updateState { it.copy(isCbzConversionRunning = conversion.isConverting) }
            }
        }
    }

    override suspend fun handle(intent: BackupIntent) {
        when (intent) {
            BackupIntent.OnToggleIncludeDownloads ->
                updateState {
                    it.copy(includeDownloads = !it.includeDownloads)
                }
            BackupIntent.OnExport -> startExport()
            is BackupIntent.OnExportDelivered -> finishExportHandoff(intent.success)
            BackupIntent.OnImport -> requestImportPicker()
            is BackupIntent.OnImportFilePicked -> startImport(intent.localPath)
            is BackupIntent.OnImportFilePickFailed -> showFailure(intent.error)
            BackupIntent.OnStop -> progressActions.stop()
            BackupIntent.OnDismissResult -> dismissResult()
            BackupIntent.OnBack -> emit(BackupEffect.NavigateBack)
        }
    }

    private suspend fun startExport() {
        if (runInFlight) return
        val current = state.value
        if (!current.canStartRun) return
        runInFlight = true
        try {
            updateState { it.copy(error = null) }
            when (val result = files.exportBackup(current.scope, current.includeDownloads)) {
                is AppResult.Success -> {
                    pendingExportArchivePath = result.value.archivePath
                    emit(
                        BackupEffect.LaunchExportPicker(
                            archivePath = result.value.archivePath,
                            suggestedName = result.value.suggestedName,
                        ),
                    )
                }
                is AppResult.Failure ->
                    if (result.error !is AppError.Cancelled) {
                        updateState { it.copy(error = result.error) }
                    }
            }
        } finally {
            runInFlight = false
        }
    }

    private suspend fun finishExportHandoff(success: Boolean) {
        // The picker copied (or abandoned) the cache artifact — it is garbage on every outcome.
        val archivePath = pendingExportArchivePath ?: state.value.progress.exportResult?.archivePath
        pendingExportArchivePath = null
        archivePath?.let { files.discardExport(it) }
        if (!success) {
            // Save-picker dismissed: nothing was delivered, drop the terminal summary silently.
            progressActions.clear()
        }
    }

    private suspend fun requestImportPicker() {
        val current = state.value
        if (runInFlight || !current.canStartRun || current.isScoped) return
        emit(BackupEffect.LaunchImportPicker)
    }

    private suspend fun startImport(localPath: String?) {
        if (localPath == null) return // picker cancelled
        var claimedRun = false
        try {
            if (runInFlight || !state.value.canStartRun || state.value.isScoped) return
            runInFlight = true
            claimedRun = true
            updateState { it.copy(error = null) }
            val result = files.importBackup(localPath)
            if (result is AppResult.Failure) showFailure(result.error)
        } finally {
            if (claimedRun) runInFlight = false
            // If the importer claimed the snapshot this is a no-op. Otherwise the busy/error/
            // cancellation path must not strand the picker capability or its acquisition slot.
            withContext(NonCancellable) {
                val cleanup = files.discardImport(localPath)
                if (cleanup is AppResult.Failure && state.value.error == null) showFailure(cleanup.error)
            }
        }
    }

    private fun showFailure(error: AppError) {
        if (error !is AppError.Cancelled) updateState { it.copy(error = error) }
    }

    private fun dismissResult() {
        if (state.value.progress.isRunning) return
        progressActions.clear()
        updateState { it.copy(error = null) }
    }

    override fun onCleared() {
        val pending = pendingExportArchivePath
        pendingExportArchivePath = null
        if (pending != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                runCatchingCancellable { files.discardExport(pending) }
            }
        }
        super.onCleared()
    }
}

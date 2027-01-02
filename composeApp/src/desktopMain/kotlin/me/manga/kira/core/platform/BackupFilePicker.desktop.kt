package me.manga.kira.core.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.manga.kira.core.result.AppResult
import me.manga.kira.core.result.appFailure
import me.manga.kira.core.result.appSuccess
import me.manga.kira.platform.backup.backupImportError
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/** Desktop actual: best-effort AWT [FileDialog] (compile-parity target, not shipping). */
@Composable
actual fun rememberBackupFilePicker(): BackupFilePicker = remember { DesktopBackupFilePicker() }

actual fun backupPlatformName(): String = "desktop"

private class DesktopBackupFilePicker : BackupFilePicker {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun launchExport(
        sourcePath: String,
        suggestedName: String,
        onResult: (Boolean) -> Unit,
    ) {
        val dialog = FileDialog(null as Frame?, "Save backup", FileDialog.SAVE)
        val selection =
            try {
                dialog.file = suggestedName
                dialog.isVisible = true
                val dir = dialog.directory
                val name = dialog.file
                if (dir != null && name != null) File(dir, name) else null
            } finally {
                dialog.dispose()
            }
        if (selection == null) {
            onResult(false)
            return
        }
        ioScope.launch {
            val delivered =
                runCatching {
                    File(sourcePath).copyTo(selection, overwrite = true)
                    true
                }.getOrDefault(false)
            onResult(delivered)
        }
    }

    override fun launchImport(onResult: (AppResult<String?>) -> Unit) {
        val result = try {
            appSuccess(selectImportPath())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            appFailure(backupImportError(failure))
        }
        onResult(result)
    }

    private fun selectImportPath(): String? {
        val dialog = FileDialog(null as Frame?, "Open backup", FileDialog.LOAD)
        return try {
            dialog.isVisible = true
            val dir = dialog.directory
            val name = dialog.file
            // The repository takes its own bounded snapshot and never deletes this original.
            if (dir != null && name != null) File(dir, name).absolutePath else null
        } finally {
            dialog.dispose()
        }
    }
}

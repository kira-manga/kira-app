package me.manga.kira.navigation.routes

import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.manga.kira.core.webview.WebViewController
import me.manga.kira.core.webview.WebViewInitialization
import me.manga.kira.navigation.safePopBackStack

internal class WebViewRouteActions(
    private val navController: NavController,
    private val browser: NavBackStackEntry,
    private val controller: WebViewController,
    private val scope: CoroutineScope,
    private val persist: suspend (Map<String, String>?, String, String) -> Boolean,
) {
    private var closing = false
    private var lastSaveJob: Job? = null

    fun save(
        headers: Map<String, String>?,
        api: String,
        sourceUrl: String,
    ) {
        if (controller.state.value.initialization != WebViewInitialization.Ready) return
        val prior = lastSaveJob
        lastSaveJob =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                prior?.join()
                persist(headers, api, sourceUrl)
            }
    }

    fun close(
        headers: Map<String, String>?,
        api: String,
        sourceUrl: String,
    ) {
        if (closing || navController.currentBackStackEntry !== browser) return
        closing = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                lastSaveJob?.join()
                val ready = controller.state.value.initialization == WebViewInitialization.Ready
                val persisted = if (ready) persist(headers, api, sourceUrl) else false
                if (navController.currentBackStackEntry !== browser) return@launch
                val result = navController.previousBackStackEntry?.let(::WebViewSolverReturn)
                val marker =
                    if (ready && persisted) {
                        result?.clearFailure(browser)
                        null
                    } else {
                        result?.fail(browser)
                    }
                if (!navController.safePopBackStack()) marker?.rollback()
            } finally {
                closing = false
            }
        }
    }
}

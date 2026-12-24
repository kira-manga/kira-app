package me.manga.kira.presentation.features.webview.ui.screens

/** Route-owned capture callbacks, separate from controller and toolbar actions. */
data class WebViewScreenCallbacks(
    val onSaveHeaders: (headers: Map<String, String>?, api: String, sourceUrl: String) -> Unit,
    val onClose: (headers: Map<String, String>?, api: String, sourceUrl: String) -> Unit,
)

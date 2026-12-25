package me.manga.kira.core.platform

import androidx.compose.runtime.Composable

@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
actual fun SystemBarsEffect(darkTheme: Boolean) {
    // Desktop windows do not have mobile status or navigation bar chrome.
}

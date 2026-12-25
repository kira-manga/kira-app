package me.manga.kira.core.platform

import androidx.compose.runtime.Composable

/**
 * Keeps platform system-bar icon/scrim polarity in sync with Kira's active [darkTheme] setting.
 */
@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
expect fun SystemBarsEffect(darkTheme: Boolean)

package me.manga.kira.semantics

import androidx.compose.ui.Modifier

/**
 * Exposes Compose `Modifier.testTag(...)` values as Android UIAutomator resource IDs so automated
 * UI tests can target stable identifiers across English and Arabic locales. On iOS and Desktop,
 * `testTag` is already mapped natively by Compose Multiplatform.
 */
expect fun Modifier.enableTestTagsAsResourceId(): Modifier

package me.manga.kira.ui.util

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.pluralStringResource

/**
 * Resolves a count-bearing `<plurals>` resource using CLDR quantity rules for [count] and
 * formats the `%1$s` placeholder with [formatLocalizedInt] so digit shaping stays consistent
 * across Android, iOS, and Desktop.
 */
@Composable
internal fun localizedPlural(
    resource: PluralStringResource,
    count: Int,
): String = pluralStringResource(resource, count, formatLocalizedInt(count))

/**
 * Two-placeholder variant (e.g. `details_downloaded_header` = `"%1$s • %2$s downloaded"`):
 * passes [firstArg] as `%1$s` and `formatLocalizedInt(count)` as `%2$s`.
 */
@Composable
internal fun localizedPlural(
    resource: PluralStringResource,
    count: Int,
    firstArg: String,
): String = pluralStringResource(resource, count, firstArg, formatLocalizedInt(count))

/** Suspending counterpart to [localizedPlural] for coroutine/effect collectors (e.g. snackbars). */
internal suspend fun getLocalizedPlural(
    resource: PluralStringResource,
    count: Int,
): String = getPluralString(resource, count, formatLocalizedInt(count))

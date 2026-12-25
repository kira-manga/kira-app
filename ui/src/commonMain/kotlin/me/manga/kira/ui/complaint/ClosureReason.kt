package me.manga.kira.ui.complaint

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Update
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.manga.kira.ui.generated.resources.Res
import me.manga.kira.ui.generated.resources.np_closure_reason
import me.manga.kira.ui.generated.resources.np_closure_reason_done
import me.manga.kira.ui.generated.resources.np_closure_reason_done_wait_update
import me.manga.kira.ui.generated.resources.np_closure_reason_label
import me.manga.kira.ui.generated.resources.np_closure_reason_other
import me.manga.kira.ui.generated.resources.np_closure_reason_pinned
import org.jetbrains.compose.resources.stringResource

/**
 * `:ui`-side port of the native `ClosureReasonType` enum (GAP-CMP-02 / GAP-CMP-23).
 *
 * Mirrors `app/.../complaint/model/ClosureReasonType.kt` 1:1 — the [key] prefix and [fromString]
 * heuristic are byte-for-byte identical so the rework re-derives the same type from a stored
 * `"${key}: ${reason}"` reason string the admin closure dialog writes (and the legacy data the
 * `:data` mapper surfaces via [me.manga.kira.domain.model.complaint.ComplaintSummary.reason]).
 *
 * Lives in `:ui` (not `:domain`/`:presentation`) because it is purely a presentation concern:
 * the colour scheme + display text + icon are Compose/Material types, and the reason string
 * itself round-trips through `:domain` as a plain `String?`. No banned `Any`, no platform reach.
 */
/**
 * Result of parsing a stored complaint closure reason into its [ClosureReasonType] and body text.
 */
data class ParsedClosureReason(
    val type: ClosureReasonType,
    val body: String,
)

enum class ClosureReasonType(val key: String) {
    DONE("done"),
    DONE_WAIT_UPDATE("done_and_wait_update"),
    PINNED("pinned"),
    OTHER("other"),
    ;

    companion object {
        private val PREFIX_PATTERN =
            Regex(
                pattern =
                    "^(done_and_wait_update|done\\s+and\\s+wait\\s+update|done|pinned|other)" +
                        "(?:\\s*:\\s*|\\s+-\\s+|$)(.*)$",
                options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            )

        /**
         * Parses a stored closure reason from its anchored leading token (`done_and_wait_update`,
         * `done and wait update`, `done`, `pinned`, or `other`) followed by `:`, ` - `, or
         * end-of-string (exact single-token legacy forms). Any free-form text whose body happens to
         * contain those words without an anchored prefix resolves to [OTHER].
         */
        fun parse(reason: String?): ParsedClosureReason {
            val trimmed = reason?.trim().orEmpty()
            val match = if (trimmed.isEmpty()) null else PREFIX_PATTERN.matchEntire(trimmed)
            return if (match == null) {
                ParsedClosureReason(OTHER, trimmed)
            } else {
                val token = match.groupValues[1].lowercase().replace(Regex("\\s+"), "_")
                val body = match.groupValues[2].trim()
                val type =
                    when (token) {
                        DONE_WAIT_UPDATE.key -> DONE_WAIT_UPDATE
                        DONE.key -> DONE
                        PINNED.key -> PINNED
                        else -> OTHER
                    }
                ParsedClosureReason(type = type, body = body)
            }
        }

        /**
         * Resolves [ClosureReasonType] from a stored closure reason string via [parse].
         */
        fun fromString(reason: String?): ClosureReasonType = parse(reason).type
    }
}

/**
 * Localized display label for a [ClosureReasonType] — mirrors the native `getDisplayText()`.
 */
@Composable
fun ClosureReasonType.displayText(): String = when (this) {
    ClosureReasonType.DONE -> stringResource(Res.string.np_closure_reason_done)
    ClosureReasonType.DONE_WAIT_UPDATE -> stringResource(Res.string.np_closure_reason_done_wait_update)
    ClosureReasonType.PINNED -> stringResource(Res.string.np_closure_reason_pinned)
    ClosureReasonType.OTHER -> stringResource(Res.string.np_closure_reason_other)
}

/**
 * Luminance-aware container + content colour pair for a [ClosureReasonType] that preserves
 * WCAG AA (>= 4.5:1) contrast for both the card surface and its inner type pill across light,
 * dark, and pure-black surfaces.
 */
internal fun ClosureReasonType.colorScheme(
    surface: Color,
    colorScheme: ColorScheme,
): Pair<Color, Color> {
    val isLightSurface = surface.luminance() > LIGHT_SURFACE_LUMINANCE_THRESHOLD
    return if (isLightSurface) {
        when (this) {
            ClosureReasonType.DONE ->
                Color(LIGHT_DONE_TINT_HEX).copy(alpha = TINT_ALPHA_LIGHT) to Color(LIGHT_DONE_CONTENT_HEX)
            ClosureReasonType.DONE_WAIT_UPDATE ->
                Color(LIGHT_WAIT_TINT_HEX).copy(alpha = TINT_ALPHA_LIGHT) to Color(LIGHT_WAIT_CONTENT_HEX)
            ClosureReasonType.PINNED ->
                Color(LIGHT_PINNED_TINT_HEX).copy(alpha = PINNED_ALPHA_LIGHT) to Color(LIGHT_PINNED_CONTENT_HEX)
            ClosureReasonType.OTHER ->
                colorScheme.errorContainer.copy(alpha = OTHER_ALPHA) to colorScheme.onErrorContainer
        }
    } else {
        when (this) {
            ClosureReasonType.DONE ->
                Color(DARK_DONE_TINT_HEX).copy(alpha = TINT_ALPHA_DARK) to Color(DARK_DONE_CONTENT_HEX)
            ClosureReasonType.DONE_WAIT_UPDATE ->
                Color(DARK_WAIT_TINT_HEX).copy(alpha = TINT_ALPHA_DARK) to Color(DARK_WAIT_CONTENT_HEX)
            ClosureReasonType.PINNED ->
                Color.White.copy(alpha = PINNED_ALPHA_DARK) to Color(DARK_PINNED_CONTENT_HEX)
            ClosureReasonType.OTHER ->
                colorScheme.errorContainer.copy(alpha = OTHER_ALPHA) to colorScheme.onErrorContainer
        }
    }
}

/**
 * Container + content colour pair for a [ClosureReasonType] resolved against the active theme's
 * [MaterialTheme.colorScheme] surface.
 */
@Composable
fun ClosureReasonType.colorScheme(): Pair<Color, Color> =
    colorScheme(
        surface = MaterialTheme.colorScheme.surface,
        colorScheme = MaterialTheme.colorScheme,
    )

private const val LIGHT_SURFACE_LUMINANCE_THRESHOLD = 0.5f
private const val TINT_ALPHA_LIGHT = 0.12f
private const val TINT_ALPHA_DARK = 0.16f
private const val PINNED_ALPHA_LIGHT = 0.08f
private const val PINNED_ALPHA_DARK = 0.85f
private const val OTHER_ALPHA = 0.35f

private const val LIGHT_DONE_TINT_HEX = 0xFF2E7D32L
private const val LIGHT_DONE_CONTENT_HEX = 0xFF145218L
private const val LIGHT_WAIT_TINT_HEX = 0xFF1565C0L
private const val LIGHT_WAIT_CONTENT_HEX = 0xFF0D47A1L
private const val LIGHT_PINNED_TINT_HEX = 0xFF15171CL
private const val LIGHT_PINNED_CONTENT_HEX = 0xFF15171CL

private const val DARK_DONE_TINT_HEX = 0xFF4CAF50L
private const val DARK_DONE_CONTENT_HEX = 0xFF9BE7A0L
private const val DARK_WAIT_TINT_HEX = 0xFF2196F3L
private const val DARK_WAIT_CONTENT_HEX = 0xFF9CD4FFL
private const val DARK_PINNED_CONTENT_HEX = 0xFF111318L

/**
 * Closure-reason card — port of the native `ComplaintComponents.kt` `ClosureReasonCard`
 * (GAP-CMP-02). Renders on user-side CLOSED / PINNED complaint cards (and the dialog preview)
 * when a [reason] is present in metadata.
 *
 * Layout matches native: a `Card` (r8, colour by [ClosureReasonType.colorScheme]) with a leading
 * icon (DONE→CheckCircle, DONE_WAIT_UPDATE→Update, PINNED→PushPin, OTHER→Info), the
 * `closure_reason_label` heading, an optional non-OTHER type chip, and the reason text (maxLines
 * 10). The type is re-derived from [reason] via [ClosureReasonType.fromString].
 */
@Composable
fun ClosureReasonCard(reason: String, modifier: Modifier = Modifier) {
    val parsed = ClosureReasonType.parse(reason)
    val type = parsed.type
    val displayReason = parsed.body.ifBlank { reason.trim() }
    val (containerColor, contentColor) = type.colorScheme()
    val icon: ImageVector = when (type) {
        ClosureReasonType.DONE -> Icons.Default.CheckCircle
        ClosureReasonType.DONE_WAIT_UPDATE -> Icons.Default.Update
        ClosureReasonType.PINNED -> Icons.Default.PushPin
        ClosureReasonType.OTHER -> Icons.Default.Info
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        shape = RoundedCornerShape(8.dp),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = stringResource(Res.string.np_closure_reason),
                tint = contentColor,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(Res.string.np_closure_reason_label),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                    )
                    if (type != ClosureReasonType.OTHER) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = contentColor.copy(alpha = 0.2f),
                        ) {
                            Text(
                                text = type.displayText(),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = displayReason,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor,
                    maxLines = 10,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

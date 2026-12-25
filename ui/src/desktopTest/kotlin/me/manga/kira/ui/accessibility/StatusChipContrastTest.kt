package me.manga.kira.ui.accessibility

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import me.manga.kira.domain.model.complaint.ComplaintStatus
import me.manga.kira.ui.complaint.ClosureReasonType
import me.manga.kira.ui.complaint.colorScheme
import me.manga.kira.ui.complaint.complaintChipColors
import me.manga.kira.ui.complaint.statusContrastColors
import me.manga.kira.ui.downloads.downloadCompletedChipColors
import me.manga.kira.ui.theme.KiraDarkColorScheme
import me.manga.kira.ui.theme.KiraLightColorScheme
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertTrue

class StatusChipContrastTest {
    private val themeSchemes: List<Pair<String, ColorScheme>> =
        listOf(
            "light" to KiraLightColorScheme,
            "dark" to KiraDarkColorScheme,
            "pureBlack" to
                KiraDarkColorScheme.copy(
                    background = Color.Black,
                    surface = Color.Black,
                    surfaceTint = Color.Black,
                    surfaceContainerLowest = Color.Black,
                    surfaceContainerLow = Color.Black,
                    surfaceContainer = Color.Black,
                    surfaceContainerHigh = Color.Black,
                    surfaceContainerHighest = Color.Black,
                ),
        )

    @Test
    fun downloadsCompletedChipMeetsWcagAaAcrossAllThemes() {
        themeSchemes.forEach { (themeName, scheme) ->
            val colors = downloadCompletedChipColors(scheme.surface)
            val effectiveBg = colors.container.compositeOver(scheme.surface)
            val ratio = contrastRatio(colors.content, effectiveBg)
            assertTrue(
                ratio >= WCAG_AA_NORMAL_TEXT,
                "Downloads completed chip failed contrast on $themeName: $ratio",
            )
        }
    }

    @Test
    fun complaintStatusChipsAndBadgesMeetWcagAaAcrossAllThemes() {
        themeSchemes.forEach { (themeName, scheme) ->
            ComplaintStatus.entries.forEach { status ->
                val (chipContainer, chipContent) = complaintChipColors(status, scheme)
                val chipBg = chipContainer.compositeOver(scheme.surface)
                val chipRatio = contrastRatio(chipContent, chipBg)
                assertTrue(
                    chipRatio >= WCAG_AA_NORMAL_TEXT,
                    "ComplaintStatusChip($status) failed contrast on $themeName: $chipRatio",
                )

                val (badgeContainer, badgeContent) = statusContrastColors(status)
                val badgeBg = badgeContainer.compositeOver(scheme.surface)
                val badgeRatio = contrastRatio(badgeContent, badgeBg)
                assertTrue(
                    badgeRatio >= WCAG_AA_NORMAL_TEXT,
                    "ComplaintStatusBadge($status) failed contrast on $themeName: $badgeRatio",
                )
            }
        }
    }

    @Test
    fun closureReasonCardAndInnerPillMeetWcagAaAcrossAllThemes() {
        themeSchemes.forEach { (themeName, scheme) ->
            ClosureReasonType.entries.forEach { type ->
                val (container, content) = type.colorScheme(scheme.surface, scheme)
                val cardBg = container.compositeOver(scheme.surface)
                val cardRatio = contrastRatio(content, cardBg)
                assertTrue(
                    cardRatio >= WCAG_AA_NORMAL_TEXT,
                    "ClosureReasonCard($type) failed contrast on $themeName: $cardRatio",
                )

                val pillBg = content.copy(alpha = INNER_PILL_ALPHA).compositeOver(cardBg)
                val pillRatio = contrastRatio(content, pillBg)
                assertTrue(
                    pillRatio >= WCAG_AA_NORMAL_TEXT,
                    "ClosureReasonCard inner pill($type) failed contrast on $themeName: $pillRatio",
                )
            }
        }
    }

    private fun contrastRatio(
        foreground: Color,
        background: Color,
    ): Double {
        val fgLum = foreground.luminance().toDouble()
        val bgLum = background.luminance().toDouble()
        val lighter = max(fgLum, bgLum)
        val darker = min(fgLum, bgLum)
        return (lighter + LUMINANCE_OFFSET) / (darker + LUMINANCE_OFFSET)
    }

    private companion object {
        const val WCAG_AA_NORMAL_TEXT = 4.5
        const val INNER_PILL_ALPHA = 0.2f
        const val LUMINANCE_OFFSET = 0.05
    }
}

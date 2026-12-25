package me.manga.kira.ui.accessibility

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import me.manga.kira.ui.theme.KiraBrand
import me.manga.kira.ui.theme.KiraDarkColorScheme
import me.manga.kira.ui.theme.KiraLightColorScheme
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertTrue

class ThemeAndBrandContrastTest {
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
    fun themePrimarySecondaryTertiaryAndContainerPairsMeetWcagAaAcrossAllThemes() {
        themeSchemes.forEach { (themeName, scheme) ->
            val pairs =
                listOf(
                    "onPrimary/primary" to (scheme.onPrimary to scheme.primary),
                    "onPrimaryContainer/primaryContainer" to (scheme.onPrimaryContainer to scheme.primaryContainer),
                    "onSecondary/secondary" to (scheme.onSecondary to scheme.secondary),
                    "onSecondaryContainer/secondaryContainer" to
                        (scheme.onSecondaryContainer to scheme.secondaryContainer),
                    "onTertiary/tertiary" to (scheme.onTertiary to scheme.tertiary),
                    "onTertiaryContainer/tertiaryContainer" to
                        (scheme.onTertiaryContainer to scheme.tertiaryContainer),
                    "onError/error" to (scheme.onError to scheme.error),
                    "onErrorContainer/errorContainer" to (scheme.onErrorContainer to scheme.errorContainer),
                    "onBackground/background" to (scheme.onBackground to scheme.background),
                    "onSurface/surface" to (scheme.onSurface to scheme.surface),
                )
            pairs.forEach { (label, colors) ->
                val ratio = contrastRatio(colors.first, colors.second)
                assertTrue(
                    ratio >= WCAG_AA_NORMAL_TEXT,
                    "$label failed WCAG AA contrast on $themeName: $ratio",
                )
            }
        }
    }

    @Test
    fun primaryAccentTextMeetsWcagAaAcrossAllThemeSurfaces() {
        themeSchemes.forEach { (themeName, scheme) ->
            val surfaces =
                listOf(
                    "background" to scheme.background,
                    "surface" to scheme.surface,
                    "surfaceContainerLowest" to scheme.surfaceContainerLowest,
                    "surfaceContainerLow" to scheme.surfaceContainerLow,
                    "surfaceContainer" to scheme.surfaceContainer,
                    "surfaceContainerHigh" to scheme.surfaceContainerHigh,
                    "surfaceContainerHighest" to scheme.surfaceContainerHighest,
                )
            surfaces.forEach { (surfaceName, surfaceColor) ->
                val ratio = contrastRatio(scheme.primary, surfaceColor)
                assertTrue(
                    ratio >= WCAG_AA_NORMAL_TEXT,
                    "primary on $surfaceName failed WCAG AA contrast on $themeName: $ratio",
                )
            }
        }
    }

    @Test
    fun brandOnGradientMeetsWcagAaAcrossEntireCoralToAmberGradient() {
        GRADIENT_STOPS.forEach { stop ->
            val background = lerp(KiraBrand.Coral, KiraBrand.Amber, stop)
            val ratio = contrastRatio(KiraBrand.OnGradient, background)
            assertTrue(
                ratio >= WCAG_AA_NORMAL_TEXT,
                "KiraBrand.OnGradient failed WCAG AA contrast at gradient stop t=$stop: $ratio",
            )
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
        const val LUMINANCE_OFFSET = 0.05
        const val STOP_QUARTER = 0.25f
        const val STOP_HALF = 0.5f
        const val STOP_THREE_QUARTERS = 0.75f
        val GRADIENT_STOPS = listOf(0f, STOP_QUARTER, STOP_HALF, STOP_THREE_QUARTERS, 1f)
    }
}

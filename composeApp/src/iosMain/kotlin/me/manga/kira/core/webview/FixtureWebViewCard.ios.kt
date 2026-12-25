package me.manga.kira.core.webview

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private const val FIXTURE_CARD_RADIUS_DP = 16
private const val FIXTURE_CARD_PADDING_DP = 20
private const val FIXTURE_OUTER_PADDING_DP = 24
private const val FIXTURE_PILL_RADIUS_DP = 999
private const val FIXTURE_SPACING_XS_DP = 4
private const val FIXTURE_SPACING_SM_DP = 8
private const val FIXTURE_SPACING_MD_DP = 12
private const val FIXTURE_PILL_BG_ALPHA = 0.16f

/**
 * Debug-only offline visual-QA surface rendered for [me.manga.kira.fixture.UiFixtureRuntime.FIXTURE_WEBVIEW_URL]
 * on iOS headless simulators where WKWebView's out-of-process WebContent daemon does not composite
 * into software framebuffers. Real URLs always render through `WKWebView`.
 */
@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
internal fun FixtureWebViewCard(
    url: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Box(
            modifier = Modifier.fillMaxSize().padding(FIXTURE_OUTER_PADDING_DP.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(FIXTURE_CARD_RADIUS_DP.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(
                    modifier = Modifier.padding(FIXTURE_CARD_PADDING_DP.dp),
                    verticalArrangement = Arrangement.spacedBy(FIXTURE_SPACING_SM_DP.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(FIXTURE_PILL_RADIUS_DP.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = FIXTURE_PILL_BG_ALPHA),
                    ) {
                        Text(
                            text = "OFFLINE FIXTURE",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier =
                                Modifier.padding(
                                    horizontal = FIXTURE_SPACING_MD_DP.dp,
                                    vertical = FIXTURE_SPACING_XS_DP.dp,
                                ),
                        )
                    }
                    Text(
                        text = "Kira Source WebView",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text =
                            "Sandboxed same-host verification page rendered locally for offline " +
                                "visual QA.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(FIXTURE_SPACING_XS_DP.dp))
                    Text(
                        text = "Source: Kira Fixture EN",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "URL: $url",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Status: Ready & Sandboxed",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

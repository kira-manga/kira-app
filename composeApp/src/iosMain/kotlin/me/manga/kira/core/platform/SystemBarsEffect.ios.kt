package me.manga.kira.core.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import platform.UIKit.UIApplication
import platform.UIKit.UIUserInterfaceStyle
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene

@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
actual fun SystemBarsEffect(darkTheme: Boolean) {
    SideEffect {
        val style =
            if (darkTheme) {
                UIUserInterfaceStyle.UIUserInterfaceStyleDark
            } else {
                UIUserInterfaceStyle.UIUserInterfaceStyleLight
            }
        UIApplication.sharedApplication.connectedScenes
            .filterIsInstance<UIWindowScene>()
            .forEach { scene ->
                scene.windows.filterIsInstance<UIWindow>().forEach { window ->
                    window.overrideUserInterfaceStyle = style
                }
            }
    }
}

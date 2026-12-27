package ai.okou.android

import ai.okou.android.core.ui.R
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat

/**
 * Configures Okou's shared edge-to-edge system-bar policy on an Activity window: transparent status
 * and navigation bars, no system contrast scrim on 3-button navigation, and icon appearance driven
 * by the resolved [dark] theme.
 */
fun ComponentActivity.enableOkouEdgeToEdge(dark: Boolean = isSystemNightMode()) {
    val style =
        if (dark) SystemBarStyle.dark(Color.TRANSPARENT)
        else SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK)
    enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
}

private fun ComponentActivity.isSystemNightMode(): Boolean =
    resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES

@Composable
internal fun SyncOkouDialogAppearance(edgeToEdge: Boolean) {
    val window = (LocalView.current.parent as DialogWindowProvider).window
    val dark = LocalOkouDarkMode.current
    DisposableEffect(window, dark, edgeToEdge) {
        // A sheet has its own platform dialog theme. Update the selection toolbar's input
        // in place so switching appearance keeps the open editor and its selection.
        window.context.theme.applyStyle(
            if (dark) R.style.OkouDialogDark else R.style.OkouDialogLight,
            true,
        )
        window.applyOkouSystemBars(dark, edgeToEdge)
        onDispose {}
    }
}

internal fun Window.applyOkouSystemBars(dark: Boolean, edgeToEdge: Boolean) {
    if (edgeToEdge) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            clearLegacySystemBarColors()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            isNavigationBarContrastEnforced = false
        }
    }
    val light = !dark
    WindowCompat.getInsetsController(this, decorView).apply {
        isAppearanceLightStatusBars = light
        isAppearanceLightNavigationBars = light
    }
}

@Suppress("DEPRECATION")
private fun Window.clearLegacySystemBarColors() {
    statusBarColor = Color.TRANSPARENT
    navigationBarColor = Color.TRANSPARENT
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        isStatusBarContrastEnforced = false
    }
}

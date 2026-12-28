package ai.okou.android

import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.drawable.toDrawable

@Composable
internal fun AppCompatActivity.OkouActivityTheme(
    mode: OkouThemeMode,
    palette: OkouColorPalette,
    content: @Composable () -> Unit,
) {
    // Android's floating text selection toolbar reads the window's DayNight theme.
    LaunchedEffect(mode) {
        delegate.localNightMode =
            when (mode) {
                OkouThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                OkouThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
                OkouThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
    }
    val dark = mode.resolveDark(isSystemInDarkTheme())
    LaunchedEffect(dark) { enableOkouEdgeToEdge(dark) }
    OkouTheme(dark, palette) {
        val windowBackground = MaterialTheme.colorScheme.background.toArgb()
        LaunchedEffect(windowBackground) {
            // The native window can expose its backdrop at the system insets after recreation.
            window.setBackgroundDrawable(windowBackground.toDrawable())
        }
        content()
    }
}

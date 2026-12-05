package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesTheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight

internal val LocalOkouDarkMode = staticCompositionLocalOf { false }

internal val GeistFontFamily =
    FontFamily(
        Font(
            R.font.geist,
            weight = FontWeight.Normal,
            variationSettings = FontVariation.Settings(FontVariation.weight(400)),
        ),
        Font(
            R.font.geist,
            weight = FontWeight.Medium,
            variationSettings = FontVariation.Settings(FontVariation.weight(500)),
        ),
        Font(
            R.font.geist,
            weight = FontWeight.SemiBold,
            variationSettings = FontVariation.Settings(FontVariation.weight(600)),
        ),
        Font(
            R.font.geist,
            weight = FontWeight.Bold,
            variationSettings = FontVariation.Settings(FontVariation.weight(700)),
        ),
    )

internal val OkouTypography = Typography(fontFamily = GeistFontFamily)

internal fun UserPreferencesTheme.resolveDark(systemDark: Boolean): Boolean =
    when (this) {
        UserPreferencesTheme.SYSTEM -> systemDark
        UserPreferencesTheme.LIGHT -> false
        UserPreferencesTheme.DARK -> true
    }

/** Uses the Android Tonal Spot palette selected by the synced workspace preference. */
@Composable
fun OkouTheme(
    dark: Boolean = isSystemInDarkTheme(),
    palette: UserPreferencesColorTheme = UserPreferencesColorTheme.DEFAULT,
    content: @Composable () -> Unit,
) {
    val colors = remember(dark, palette) { resolvePalette(palette, dark) }
    MaterialTheme(
        colorScheme = colors,
        typography = OkouTypography,
        content = {
            CompositionLocalProvider(LocalOkouDarkMode provides dark, content = content)
        },
    )
}

package ai.okou.android.preferences

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesTheme

fun UserPreferencesTheme.toUiThemeMode(): OkouThemeMode =
    when (this) {
        UserPreferencesTheme.LIGHT -> OkouThemeMode.LIGHT
        UserPreferencesTheme.DARK -> OkouThemeMode.DARK
        UserPreferencesTheme.SYSTEM -> OkouThemeMode.SYSTEM
    }

fun UserPreferencesColorTheme.toUiColorPalette(): OkouColorPalette =
    when (this) {
        UserPreferencesColorTheme.DEFAULT -> OkouColorPalette.DEFAULT
        UserPreferencesColorTheme.GOLDEN_HOUR -> OkouColorPalette.GOLDEN_HOUR
        UserPreferencesColorTheme.CITRUS_SPARK -> OkouColorPalette.CITRUS_SPARK
        UserPreferencesColorTheme.BERRY_BLUSH -> OkouColorPalette.BERRY_BLUSH
        UserPreferencesColorTheme.COTTON_SKY -> OkouColorPalette.COTTON_SKY
        UserPreferencesColorTheme.BLUE_HORIZON -> OkouColorPalette.BLUE_HORIZON
        UserPreferencesColorTheme.DAYDREAM -> OkouColorPalette.DAYDREAM
        UserPreferencesColorTheme.DEEP_LAGOON -> OkouColorPalette.DEEP_LAGOON
    }

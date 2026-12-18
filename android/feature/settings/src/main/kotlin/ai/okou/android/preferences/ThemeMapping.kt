package ai.okou.android.preferences

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode

fun MemberTheme.toUiThemeMode(): OkouThemeMode =
    when (this) {
        MemberTheme.LIGHT -> OkouThemeMode.LIGHT
        MemberTheme.DARK -> OkouThemeMode.DARK
        MemberTheme.SYSTEM -> OkouThemeMode.SYSTEM
    }

fun MemberColorTheme.toUiColorPalette(): OkouColorPalette =
    when (this) {
        MemberColorTheme.DEFAULT -> OkouColorPalette.DEFAULT
        MemberColorTheme.GOLDEN_HOUR -> OkouColorPalette.GOLDEN_HOUR
        MemberColorTheme.CITRUS_SPARK -> OkouColorPalette.CITRUS_SPARK
        MemberColorTheme.BERRY_BLUSH -> OkouColorPalette.BERRY_BLUSH
        MemberColorTheme.COTTON_SKY -> OkouColorPalette.COTTON_SKY
        MemberColorTheme.BLUE_HORIZON -> OkouColorPalette.BLUE_HORIZON
        MemberColorTheme.DAYDREAM -> OkouColorPalette.DAYDREAM
        MemberColorTheme.DEEP_LAGOON -> OkouColorPalette.DEEP_LAGOON
    }

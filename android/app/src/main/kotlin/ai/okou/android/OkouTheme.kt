package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesTheme
import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font as PlatformFont
import android.graphics.fonts.FontFamily as PlatformFontFamily
import android.graphics.fonts.FontStyle as PlatformFontStyle
import android.os.Build
import androidx.annotation.FontRes
import androidx.annotation.RequiresApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.font.AndroidFont
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontLoadingStrategy
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.res.ResourcesCompat

internal val LocalOkouDarkMode = staticCompositionLocalOf { false }

private val GeistRegisteredWeights =
    listOf(
        FontWeight.Thin,
        FontWeight.ExtraLight,
        FontWeight.Light,
        FontWeight.Normal,
        FontWeight.Medium,
        FontWeight.SemiBold,
        FontWeight.Bold,
        FontWeight.ExtraBold,
        FontWeight.Black,
    )

internal class GeistVariableFont(@FontRes val resId: Int, override val weight: FontWeight) :
    AndroidFont(
        loadingStrategy = FontLoadingStrategy.Blocking,
        typefaceLoader = GeistTypefaceLoader,
        variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
    ) {
    override val style: FontStyle = FontStyle.Normal

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GeistVariableFont) return false
        return resId == other.resId && weight == other.weight && style == other.style
    }

    override fun hashCode(): Int {
        var result = resId
        result = 31 * result + weight.hashCode()
        result = 31 * result + style.hashCode()
        return result
    }

    override fun toString(): String =
        "GeistVariableFont(resId=$resId, weight=$weight, style=$style)"
}

private object GeistTypefaceLoader : AndroidFont.TypefaceLoader {
    override fun loadBlocking(context: Context, font: AndroidFont): Typeface {
        require(font is GeistVariableFont) { "Unsupported font: $font" }
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                loadVariableGeistApi29(context, font.resId, font.weight.weight)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                loadWeightedGeistApi28(context, font.resId, font.weight.weight)
            else -> loadLegacyGeist(context, font.resId)
        }
    }

    override suspend fun awaitLoad(context: Context, font: AndroidFont): Typeface =
        loadBlocking(context, font)

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun loadVariableGeistApi29(
        context: Context,
        @FontRes resId: Int,
        weight: Int,
    ): Typeface {
        // Isolate `wght` to Geist.ttf and attach the untouched "sans-serif" system fallback chain
        // with matching FontStyle weight so static and OEM-calibrated variable CJK fallback fonts
        // preserve native weight matching without Paint.setFontVariationSettings pollution.
        val platformFont =
            PlatformFont.Builder(context.resources, resId)
                .setWeight(weight)
                .setSlant(PlatformFontStyle.FONT_SLANT_UPRIGHT)
                .setFontVariationSettings("'wght' $weight")
                .build()
        val family = PlatformFontFamily.Builder(platformFont).build()
        return Typeface.CustomFallbackBuilder(family)
            .setSystemFallback("sans-serif")
            .setStyle(PlatformFontStyle(weight, PlatformFontStyle.FONT_SLANT_UPRIGHT))
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun loadWeightedGeistApi28(
        context: Context,
        @FontRes resId: Int,
        weight: Int,
    ): Typeface {
        val base =
            checkNotNull(ResourcesCompat.getFont(context, resId)) { "Missing font resource $resId" }
        return Typeface.create(base, weight, false)
    }

    private fun loadLegacyGeist(context: Context, @FontRes resId: Int): Typeface =
        checkNotNull(ResourcesCompat.getFont(context, resId)) { "Missing font resource $resId" }
}

internal val GeistFontFamily =
    FontFamily(
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GeistRegisteredWeights
            else listOf(FontWeight.Normal))
            .map { weight -> GeistVariableFont(R.font.geist, weight) },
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
            CompositionLocalProvider(
                LocalOkouDarkMode provides dark,
                LocalPlatformAnimationScale provides rememberPlatformAnimationScale(),
                content = content,
            )
        },
    )
}

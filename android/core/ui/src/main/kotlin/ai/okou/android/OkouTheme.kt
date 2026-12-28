package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouColors
import ai.okou.android.designsystem.foundations.OkouShapes
import ai.okou.android.designsystem.foundations.darkColorTokens
import ai.okou.android.designsystem.foundations.lightColorTokens
import ai.okou.android.designsystem.foundations.okouCallout
import ai.okou.android.designsystem.foundations.okouCode
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.designsystem.foundations.okouLargeTitle
import ai.okou.android.designsystem.foundations.okouStyle
import ai.okou.android.designsystem.foundations.okouTitle3
import ai.okou.android.designsystem.foundations.okouTypography
import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font as PlatformFont
import android.graphics.fonts.FontFamily as PlatformFontFamily
import android.graphics.fonts.FontStyle as PlatformFontStyle
import android.os.Build
import androidx.annotation.FontRes
import androidx.annotation.RequiresApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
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
import java.util.concurrent.ConcurrentHashMap

val LocalOkouDarkMode = staticCompositionLocalOf { false }
private val LocalOkouPalette = staticCompositionLocalOf { OkouColorPalette.DEFAULT }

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

class GeistVariableFont(@FontRes val resId: Int, override val weight: FontWeight) :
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

private val BrandPrewarmWeights = listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold)

internal object GeistTypefaceLoader : AndroidFont.TypefaceLoader {
    private val cache = ConcurrentHashMap<Pair<Int, Int>, Typeface>()

    override fun loadBlocking(context: Context, font: AndroidFont): Typeface {
        require(font is GeistVariableFont) { "Unsupported font: $font" }
        return load(context, font.resId, font.weight.weight)
    }

    override suspend fun awaitLoad(context: Context, font: AndroidFont): Typeface =
        loadBlocking(context, font)

    fun load(context: Context, @FontRes resId: Int, weight: Int): Typeface =
        cache.computeIfAbsent(resId to weight) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                loadVariableGeistApi29(context, resId, weight)
            } else {
                loadWeightedGeistApi28(context, resId, weight)
            }
        }

    fun cached(@FontRes resId: Int, weight: FontWeight): Typeface? = cache[resId to weight.weight]

    fun clearCache() {
        cache.clear()
    }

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

    private fun loadWeightedGeistApi28(
        context: Context,
        @FontRes resId: Int,
        weight: Int,
    ): Typeface {
        val base =
            checkNotNull(ResourcesCompat.getFont(context, resId)) { "Missing font resource $resId" }
        return Typeface.create(base, weight, false)
    }
}

val GeistFontFamily =
    FontFamily(GeistRegisteredWeights.map { weight -> GeistVariableFont(R.font.geist, weight) })

val OkouTypography: Typography = okouTypography(GeistFontFamily)

/** Geist Mono, the variable face iOS bundles for code, copied from `ios/Okou/Resources/Fonts`. */
val OkouMonoFontFamily: FontFamily =
    FontFamily(
        GeistRegisteredWeights.map { weight -> GeistVariableFont(R.font.geist_mono, weight) },
    )

/**
 * Pre-builds the most common Geist and Geist Mono weights into [GeistTypefaceLoader]'s
 * process-level cache so the first conversation frame does not block on typeface creation.
 */
fun prewarmBrandTypefaces(context: Context) {
    for (weight in BrandPrewarmWeights) {
        GeistTypefaceLoader.load(context, R.font.geist, weight.weight)
        GeistTypefaceLoader.load(context, R.font.geist_mono, weight.weight)
    }
}

/**
 * The iOS text styles Material has no slot for. Every other iOS role is a
 * `MaterialTheme.typography` slot (see `okouTypography`): Title → headlineMedium, Title 2 →
 * titleLarge, Headline → titleMedium, Body → bodyLarge, Subheadline → bodyMedium, Footnote →
 * bodySmall, Caption → labelMedium, Caption 2 → labelSmall.
 */
object OkouTextStyles {
    /** iOS Large title 34 semibold. */
    val largeTitle = okouLargeTitle(GeistFontFamily)
    /** iOS Title 3 20 semibold. */
    val title3 = okouTitle3(GeistFontFamily)
    /** iOS Callout 16. */
    val callout = okouCallout(GeistFontFamily)
    /** Code in Markdown and code blocks: 14.45 sp mono on a 1.45 line. */
    val code = okouCode(OkouMonoFontFamily)
    /** iOS `.okou(.body, design: .monospaced)`: 17 sp mono. */
    val bodyMono = okouStyle(OkouMonoFontFamily, 17)
    /** iOS `.okou(.caption, design: .monospaced)`: 12 sp mono. */
    val captionMono = okouStyle(OkouMonoFontFamily, 12)
}

enum class OkouThemeMode {
    LIGHT,
    DARK,
    SYSTEM;

    fun resolveDark(systemDark: Boolean): Boolean =
        when (this) {
            SYSTEM -> systemDark
            LIGHT -> false
            DARK -> true
        }
}

enum class OkouColorPalette {
    DEFAULT,
    GOLDEN_HOUR,
    CITRUS_SPARK,
    BERRY_BLUSH,
    COTTON_SKY,
    BLUE_HORIZON,
    DAYDREAM,
    DEEP_LAGOON;

    internal val lightColors by lazy { OkouColors(lightColorTokens(this), dark = false) }
    internal val darkColors by lazy { OkouColors(darkColorTokens(this), dark = true) }
}

fun resolvePalette(palette: OkouColorPalette, dark: Boolean): ColorScheme =
    okouColors(dark, palette).scheme

/** Material and custom controls share the workspace's Web palette and appearance. */
@Composable
fun OkouTheme(
    dark: Boolean = isSystemInDarkTheme(),
    palette: OkouColorPalette = LocalOkouPalette.current,
    content: @Composable () -> Unit,
) {
    val okou = okouColors(dark, palette)
    val colors = okou.scheme
    val parentAnimationClock = LocalOkouAnimationClock.current
    val ownAnimationClock =
        if (parentAnimationClock == null) remember { OkouAnimationClock() } else null
    val animationClock = parentAnimationClock ?: checkNotNull(ownAnimationClock)
    MaterialTheme(
        colorScheme = colors,
        motionScheme = MotionScheme.standard(),
        shapes = OkouShapes,
        typography = OkouTypography,
        content = {
            CompositionLocalProvider(
                LocalOkouDarkMode provides dark,
                LocalOkouPalette provides palette,
                LocalOkouColors provides okou,
                LocalContentColor provides colors.onSurface,
                LocalTextSelectionColors provides okou.textSelection,
                LocalPlatformAnimationScale provides rememberPlatformAnimationScale(),
                LocalOkouAnimationClock provides animationClock,
            ) {
                if (ownAnimationClock != null) OkouAnimationClockDriver(ownAnimationClock)
                WithButtonFocusOutline(colors.onSurface) { ProvideTextSelectionDropdown(content) }
            }
        },
    )
}

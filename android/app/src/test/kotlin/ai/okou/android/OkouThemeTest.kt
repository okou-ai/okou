package ai.okou.android

import ai.okou.android.chat.renderHistoryMarkdown
import ai.okou.android.instructions.styleInstructionsMarkdown
import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = TestOkouApplication::class)
class OkouThemeTest {
    @Test
    fun geistFontFamilyRegistersStandardVariableWeights() {
        val fonts =
            (GeistFontFamily as FontListFontFamily).fonts.filterIsInstance<GeistVariableFont>()
        val expectedWeights =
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
        assertEquals(expectedWeights, fonts.map { it.weight })
        val density = Density(1f)
        for (font in fonts) {
            assertEquals(R.font.geist, font.resId)
            val wght = font.variationSettings.settings.single { it.axisName == "wght" }
            assertEquals(font.weight.weight.toFloat(), wght.toVariationValue(density), 0f)
        }
        assertEquals(
            GeistVariableFont(R.font.geist, FontWeight.Medium),
            GeistVariableFont(R.font.geist, FontWeight.Medium),
        )
        assertEquals(
            GeistVariableFont(R.font.geist, FontWeight.Medium).hashCode(),
            GeistVariableFont(R.font.geist, FontWeight.Medium).hashCode(),
        )
        assertNotEquals(
            GeistVariableFont(R.font.geist, FontWeight.Normal),
            GeistVariableFont(R.font.geist, FontWeight.Medium),
        )
    }

    @Test
    fun geistFontFamilyResolvesMatchingTypefaceWeightsAndItalic() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = createFontFamilyResolver(context)
        val checkedWeights =
            listOf(
                FontWeight.Normal,
                FontWeight.Medium,
                FontWeight.SemiBold,
                FontWeight.Bold,
                FontWeight.ExtraBold,
                FontWeight.Black,
            )
        for (weight in checkedWeights) {
            val upright =
                resolver.resolve(GeistFontFamily, weight, FontStyle.Normal).value as Typeface
            assertEquals(weight.weight, upright.weight)
            assertEquals(weight >= FontWeight.SemiBold, upright.isBold)
            assertFalse(upright.isItalic)

            val italic =
                resolver.resolve(GeistFontFamily, weight, FontStyle.Italic).value as Typeface
            assertEquals(weight.weight, italic.weight)
            assertEquals(weight >= FontWeight.SemiBold, italic.isBold)
            assertTrue(italic.isItalic)
        }
    }

    @Test
    fun geistFontFamilyAppliesSystemFontWeightAdjustmentWithoutCollapse() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val adjustedConfig =
            Configuration(base.resources.configuration).apply { fontWeightAdjustment = 300 }
        val adjustedContext = base.createConfigurationContext(adjustedConfig)
        val resolver = createFontFamilyResolver(adjustedContext)

        val expected =
            listOf(
                FontWeight.Normal to 700,
                FontWeight.Medium to 800,
                FontWeight.SemiBold to 900,
                FontWeight.Bold to 900,
            )
        for ((requested, expectedWeight) in expected) {
            val resolved = resolver.resolve(GeistFontFamily, requested).value as Typeface
            assertEquals(expectedWeight, resolved.weight)
            assertTrue(resolved.isBold)
        }
    }

    @Test
    @Config(sdk = [24], application = TestOkouApplication::class)
    fun geistFontFamilyResolvesLegacyWeightsOnApi24() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = createFontFamilyResolver(context)

        val normal = resolver.resolve(GeistFontFamily, FontWeight.Normal).value as Typeface
        val medium = resolver.resolve(GeistFontFamily, FontWeight.Medium).value as Typeface
        val semiBold = resolver.resolve(GeistFontFamily, FontWeight.SemiBold).value as Typeface
        val bold = resolver.resolve(GeistFontFamily, FontWeight.Bold).value as Typeface
        val italic =
            resolver.resolve(GeistFontFamily, FontWeight.Normal, FontStyle.Italic).value as Typeface
        val semiBoldItalic =
            resolver.resolve(GeistFontFamily, FontWeight.SemiBold, FontStyle.Italic).value
                as Typeface
        val boldItalic =
            resolver.resolve(GeistFontFamily, FontWeight.Bold, FontStyle.Italic).value as Typeface

        assertEquals(Typeface.NORMAL, normal.style)
        assertEquals(Typeface.NORMAL, medium.style)
        assertEquals(Typeface.BOLD, semiBold.style)
        assertEquals(Typeface.BOLD, bold.style)
        assertEquals(Typeface.ITALIC, italic.style)
        assertEquals(Typeface.BOLD_ITALIC, semiBoldItalic.style)
        assertEquals(Typeface.BOLD_ITALIC, boldItalic.style)
    }

    @Test
    fun okouTypographyPreservesMaterial3DefaultsWithGeistFont() {
        val defaults = Typography()
        val pairs =
            listOf(
                defaults.displayLarge to OkouTypography.displayLarge,
                defaults.displayMedium to OkouTypography.displayMedium,
                defaults.displaySmall to OkouTypography.displaySmall,
                defaults.headlineLarge to OkouTypography.headlineLarge,
                defaults.headlineMedium to OkouTypography.headlineMedium,
                defaults.headlineSmall to OkouTypography.headlineSmall,
                defaults.titleLarge to OkouTypography.titleLarge,
                defaults.titleMedium to OkouTypography.titleMedium,
                defaults.titleSmall to OkouTypography.titleSmall,
                defaults.bodyLarge to OkouTypography.bodyLarge,
                defaults.bodyMedium to OkouTypography.bodyMedium,
                defaults.bodySmall to OkouTypography.bodySmall,
                defaults.labelLarge to OkouTypography.labelLarge,
                defaults.labelMedium to OkouTypography.labelMedium,
                defaults.labelSmall to OkouTypography.labelSmall,
            )
        for ((expected, actual) in pairs) {
            assertEquals(GeistFontFamily, actual.fontFamily)
            assertEquals(expected.fontSize, actual.fontSize)
            assertEquals(expected.lineHeight, actual.lineHeight)
            assertEquals(expected.letterSpacing, actual.letterSpacing)
            assertEquals(expected.fontWeight, actual.fontWeight)
        }
    }

    @Test
    fun instructionsMarkdownSpansUseBoldMaterial3HeadingRoles() {
        val headings = (1..6).map { level -> "${"#".repeat(level)} Heading $level" }
        val source = headings.joinToString("\n\n")
        val instructions = styleInstructionsMarkdown(source)
        assertEquals(source, instructions.text)
        assertEquals(headings.size, instructions.spanStyles.size)
        for ((index, span) in instructions.spanStyles.withIndex()) {
            val expected = if (index == 0) OkouTypography.titleLarge else OkouTypography.titleMedium
            assertEquals(headings[index], source.substring(span.start, span.end))
            assertEquals(FontWeight.Bold, span.item.fontWeight)
            assertEquals(expected.fontSize, span.item.fontSize)
            assertEquals(expected.letterSpacing, span.item.letterSpacing)
        }
    }

    @Test
    fun historyMarkdownHeadingsUseMaterial3StandardHeadingSizes() {
        val source = "# Main\n\n## Sub\n\n### Third"
        val history = renderHistoryMarkdown(source, compactLists = true)
        val historyHeadings =
            history.spanStyles
                .filter { it.item.fontWeight == FontWeight.Bold }
                .map { it.item.fontSize to it.item.letterSpacing }
        assertEquals(
            listOf(
                OkouTypography.titleLarge.fontSize to OkouTypography.titleLarge.letterSpacing,
                TextUnit.Unspecified to TextUnit.Unspecified,
                TextUnit.Unspecified to TextUnit.Unspecified,
            ),
            historyHeadings,
        )
    }
}

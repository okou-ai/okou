package ai.okou.android

import ai.okou.android.chat.renderHistoryMarkdown
import ai.okou.android.instructions.styleInstructionsMarkdown
import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.ResourceFont
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import org.junit.Assert.assertEquals
import org.junit.Test

class OkouThemeTest {
    @Test
    fun geistFontFamilyRegistersStandardVariableWeights() {
        val fonts = (GeistFontFamily as FontListFontFamily).fonts.filterIsInstance<ResourceFont>()
        val expectedWeights =
            listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold)
        assertEquals(expectedWeights, fonts.map { it.weight })
        val density = Density(1f)
        for (font in fonts) {
            assertEquals(R.font.geist, font.resId)
            val wght = font.variationSettings.settings.single { it.axisName == "wght" }
            assertEquals(font.weight.weight.toFloat(), wght.toVariationValue(density), 0f)
        }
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
    fun markdownHeadingsUseMaterial3StandardHeadingSizes() {
        val source = "# Main\n\n## Sub\n\n### Third"
        val instructions = styleInstructionsMarkdown(source)
        val instructionHeadings =
            instructions.spanStyles
                .filter { it.item.fontWeight == FontWeight.Bold }
                .map { it.item.fontSize to it.item.letterSpacing }
        assertEquals(
            listOf(
                OkouTypography.titleLarge.fontSize to OkouTypography.titleLarge.letterSpacing,
                TextUnit.Unspecified to TextUnit.Unspecified,
                TextUnit.Unspecified to TextUnit.Unspecified,
            ),
            instructionHeadings,
        )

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

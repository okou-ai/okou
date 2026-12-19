package ai.okou.android

import ai.okou.android.core.ui.R
import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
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

class OkouThemeModeTest {
    @Test
    fun okouThemeModeResolvesDarkSettingForEachMode() {
        assertFalse(OkouThemeMode.LIGHT.resolveDark(systemDark = true))
        assertFalse(OkouThemeMode.LIGHT.resolveDark(systemDark = false))
        assertTrue(OkouThemeMode.DARK.resolveDark(systemDark = true))
        assertTrue(OkouThemeMode.DARK.resolveDark(systemDark = false))
        assertTrue(OkouThemeMode.SYSTEM.resolveDark(systemDark = true))
        assertFalse(OkouThemeMode.SYSTEM.resolveDark(systemDark = false))
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class OkouThemeTest {
    @Test
    fun geistVariableFontUsesResourceAndWeightForEquality() {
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
    @Config(sdk = [28, 35])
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
}

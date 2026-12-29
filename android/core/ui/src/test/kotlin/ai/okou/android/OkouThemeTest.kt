package ai.okou.android

import android.content.Context
import android.graphics.Typeface
import androidx.compose.ui.text.font.*
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class OkouThemeTest {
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
}

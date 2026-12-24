package ai.okou.android

import ai.okou.android.core.ui.R
import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import androidx.annotation.FontRes
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
        val first = GeistVariableFont(R.font.geist, FontWeight.Medium)
        val same = GeistVariableFont(R.font.geist, FontWeight.Medium)
        assertEquals(first, same)
        assertEquals(first.hashCode(), same.hashCode())
        assertNotEquals(first, GeistVariableFont(R.font.geist, FontWeight.Bold))
        assertFalse(OkouThemeMode.LIGHT.resolveDark(systemDark = true))
        assertFalse(OkouThemeMode.LIGHT.resolveDark(systemDark = false))
        assertTrue(OkouThemeMode.DARK.resolveDark(systemDark = true))
        assertTrue(OkouThemeMode.DARK.resolveDark(systemDark = false))
        assertTrue(OkouThemeMode.SYSTEM.resolveDark(systemDark = true))
        assertFalse(OkouThemeMode.SYSTEM.resolveDark(systemDark = false))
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
        val unadjustedNormal = resolveTypeface(base, GeistFontFamily, FontWeight.Normal)
        val adjustedNormal = resolveTypeface(adjustedContext, GeistFontFamily, FontWeight.Normal)
        assertNotSame(unadjustedNormal, adjustedNormal)
        assertSame(resolveTypeface(base, GeistFontFamily, FontWeight.Bold), adjustedNormal)
        for ((requested, expectedWeight) in expected) {
            val resolved = resolver.resolve(GeistFontFamily, requested).value as Typeface
            assertEquals(expectedWeight, resolved.weight)
            assertTrue(resolved.isBold)
        }
    }

    @Test
    @Config(sdk = [28, 35])
    fun cachedTypefacesAreReusedAcrossLoadsForGeistAndMono() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        GeistTypefaceLoader.clearCache()
        try {
            val weights =
                listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold)
            for (weight in weights) {
                val geistFirst = loadTypeface(context, R.font.geist, weight)
                val geistSecond = loadTypeface(context, R.font.geist, weight)
                assertSame(geistFirst, geistSecond)
                assertEquals(weight.weight, geistFirst.weight)

                val monoFirst = loadTypeface(context, R.font.geist_mono, weight)
                val monoSecond = loadTypeface(context, R.font.geist_mono, weight)
                assertSame(monoFirst, monoSecond)
                assertEquals(weight.weight, monoFirst.weight)
                assertNotSame(geistFirst, monoFirst)
            }
        } finally {
            GeistTypefaceLoader.clearCache()
        }
    }

    @Test
    @Config(sdk = [28, 35])
    fun prewarmBrandTypefacesPopulatesHotWeightsAndLoaderReusesThem() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        GeistTypefaceLoader.clearCache()
        try {
            val hotWeights = listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold)
            val coldWeights = listOf(FontWeight.Thin, FontWeight.Bold, FontWeight.Black)
            for (weight in hotWeights) {
                assertNull(GeistTypefaceLoader.cached(R.font.geist, weight))
                assertNull(GeistTypefaceLoader.cached(R.font.geist_mono, weight))
            }

            prewarmBrandTypefaces(context)

            for (weight in hotWeights) {
                val geist = checkNotNull(GeistTypefaceLoader.cached(R.font.geist, weight))
                val mono = checkNotNull(GeistTypefaceLoader.cached(R.font.geist_mono, weight))
                assertEquals(weight.weight, geist.weight)
                assertEquals(weight.weight, mono.weight)
                assertSame(geist, loadTypeface(context, R.font.geist, weight))
                assertSame(mono, loadTypeface(context, R.font.geist_mono, weight))
                assertEquals(
                    weight.weight,
                    resolveTypeface(context, OkouMonoFontFamily, weight).weight,
                )
            }
            for (weight in coldWeights) {
                assertNull(GeistTypefaceLoader.cached(R.font.geist, weight))
                assertNull(GeistTypefaceLoader.cached(R.font.geist_mono, weight))
            }

            GeistTypefaceLoader.clearCache()
            val workers = Executors.newFixedThreadPool(4)
            val start = CyclicBarrier(4)
            try {
                val tasks =
                    List(4) {
                        workers.submit {
                            start.await(5, TimeUnit.SECONDS)
                            prewarmBrandTypefaces(context)
                        }
                    }
                tasks.forEach { it.get(10, TimeUnit.SECONDS) }
            } finally {
                workers.shutdownNow()
            }
            for (weight in hotWeights) {
                val cachedGeist = checkNotNull(GeistTypefaceLoader.cached(R.font.geist, weight))
                val cachedMono = checkNotNull(GeistTypefaceLoader.cached(R.font.geist_mono, weight))
                assertSame(cachedGeist, loadTypeface(context, R.font.geist, weight))
                assertSame(cachedMono, loadTypeface(context, R.font.geist_mono, weight))
            }
        } finally {
            GeistTypefaceLoader.clearCache()
        }
    }

    private fun loadTypeface(context: Context, @FontRes resId: Int, weight: FontWeight): Typeface =
        GeistTypefaceLoader.loadBlocking(context, GeistVariableFont(resId, weight))

    private fun resolveTypeface(
        context: Context,
        family: FontFamily,
        weight: FontWeight,
    ): Typeface = createFontFamilyResolver(context).resolve(family, weight).value as Typeface
}

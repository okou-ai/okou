package ai.okou.android

import ai.okou.android.designsystem.components.statusandfeedback.*
import ai.okou.android.designsystem.foundations.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

private val BADGE_HOST_COLOR = Color.White
private val BADGE_GLYPH_COLOR = Color(0xFFB71C1C)
private const val BADGE_COLOR_TOLERANCE = 0.04f

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouBadgesTest : CoreUiActivityFixture() {
    private val running = OkouLightColors.running

    @Test
    fun runningBadgeTracksScaledSpinnerCutoutAtLargeFontScaleInLtrAndRtl() {
        var direction by mutableStateOf(LayoutDirection.Ltr)
        val scaledDensity = Density(density = 2f, fontScale = 2f)
        renderBadge(direction = { direction }, density = scaledDensity) {
            OkouActivityBadge(OkouBadgeKind.Running) {
                Box(Modifier.size(32.dp).background(BADGE_GLYPH_COLOR))
            }
        }
        for (current in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { direction = current }
            val pixels = captureHost(expectedSize = 96)
            // Measure the gap from the rendered arc, including nonlinear font scaling.
            val rtl = current == LayoutDirection.Rtl
            val arc = if (rtl) 10..46 else 50..86
            pixels.assertRegionHasColor(arc, 10..15, "Spinner overflow ($current)")
            val bottom = (16..79).last { y -> arc.any { x -> colorsNear(pixels[x, y], running) } }
            assertTrue("Arc should extend past the normal-size cutout", bottom > 34)
            val x = arc.first { colorsNear(pixels[it, bottom], running) }
            pixels.assertPixelColor(x, bottom + 2, BADGE_HOST_COLOR, "Clear gap ($current)")
            pixels.assertPixelColor(x, bottom + 8, BADGE_GLYPH_COLOR, "Below gap ($current)")
            pixels.assertPixelColor(
                if (rtl) 76 else 20,
                20,
                BADGE_GLYPH_COLOR,
                "Opposite intact ($current)",
            )
        }
    }

    private fun renderBadge(
        direction: () -> LayoutDirection,
        density: Density? = null,
        animationScale: FloatState? = null,
        content: @Composable () -> Unit,
    ) = compose.setContent {
        val reducedMotion = remember { mutableFloatStateOf(0f) }
        OkouTheme(dark = false) {
            CompositionLocalProvider(
                LocalLayoutDirection provides direction(),
                LocalPlatformAnimationScale provides (animationScale ?: reducedMotion),
                LocalDensity provides (density ?: LocalDensity.current),
            ) {
                val hostModifier =
                    Modifier.testTag("badge_host").background(BADGE_HOST_COLOR).padding(8.dp)
                Box(hostModifier) { content() }
            }
        }
    }

    private fun captureHost(expectedSize: Int = 72): PixelMap {
        val pixels = compose.onNodeWithTag("badge_host").captureToImage().toPixelMap()
        assertEquals(expectedSize, pixels.width)
        assertEquals(expectedSize, pixels.height)
        return pixels
    }

    private fun PixelMap.assertPixelColor(x: Int, y: Int, expected: Color, label: String) {
        val actual = this[x, y]
        val diagnostic = "$label at ($x, $y): expected $expected but was $actual"
        assertTrue(diagnostic, colorsNear(actual, expected))
    }

    private fun PixelMap.assertRegionHasColor(
        xRange: IntRange,
        yRange: IntRange,
        label: String,
        expected: Color = running,
        present: Boolean = true,
    ) {
        var found = false
        for (y in yRange.first.coerceAtLeast(0)..yRange.last.coerceAtMost(height - 1)) {
            for (x in xRange.first.coerceAtLeast(0)..xRange.last.coerceAtMost(width - 1)) {
                if (colorsNear(this[x, y], expected)) {
                    found = true
                    break
                }
            }
            if (found) break
        }
        if (present) assertTrue(label, found) else assertFalse(label, found)
    }

    private fun colorsNear(actual: Color, expected: Color): Boolean =
        isColorClose(actual, expected, BADGE_COLOR_TOLERANCE)
}

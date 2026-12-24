package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningBadge
import ai.okou.android.designsystem.components.statusandfeedback.OkouUnreadBadge
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouLightColors
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val BADGE_HOST_COLOR = Color.White
private val BADGE_GLYPH_COLOR = Color(0xFFB71C1C)
private const val BADGE_COLOR_TOLERANCE = 0.04f

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouBadgesTest : CoreUiActivityFixture() {

    @Test
    fun unreadBadgeCentersCutoutOnTopEndCornerInLtrAndRtl() {
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var useFolder by mutableStateOf(false)
        renderBadge(direction = { direction }) {
            OkouUnreadBadge(visible = true) { BadgeGlyph(useFolder) }
        }
        val running = OkouLightColors.running
        // At xhdpi (1dp = 2px) with 8dp (16px) host padding and a 20dp (40px) glyph, the badge
        // center sits at (52, 20) in LTR and (20, 20) in RTL, with a 6px dot and 10px cut radius.
        for (current in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle {
                direction = current
                useFolder = false
            }
            val solid = captureHost()
            val rtl = current == LayoutDirection.Rtl
            val centerX = if (rtl) 20 else 52
            val oppositeX = if (rtl) 52 else 20
            val inwardGapX = if (rtl) 28 else 44
            val oppositeGapX = if (rtl) 44 else 28
            solid.assertPixelColor(centerX, 20, running, "Unread dot center ($current)")
            solid.assertPixelColor(inwardGapX, 20, BADGE_HOST_COLOR, "Horizontal gap ($current)")
            solid.assertPixelColor(centerX, 28, BADGE_HOST_COLOR, "Vertical gap ($current)")
            solid.assertPixelColor(oppositeX, 20, BADGE_GLYPH_COLOR, "Opposite corner ($current)")
            solid.assertPixelColor(oppositeGapX, 20, BADGE_GLYPH_COLOR, "Opposite edge ($current)")
            solid.assertPixelColor(oppositeX, 28, BADGE_GLYPH_COLOR, "Opposite side ($current)")

            compose.runOnIdle { useFolder = true }
            val folder = captureHost()
            assertFolderBadgeCutout(folder, rtl, running)
        }
    }

    @Test
    fun runningBadgeCentersCutoutAndKeepsOverflowUnclippedInLtrAndRtl() {
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var useFolder by mutableStateOf(false)
        renderBadge(direction = { direction }) {
            OkouRunningBadge(visible = true) { BadgeGlyph(useFolder) }
        }
        val running = OkouLightColors.running
        // At xhdpi (1dp = 2px), the 10dp (20px) spinner has 10px outer radius and 14px cut radius,
        // centered at (52, 20) in LTR and (20, 20) in RTL, overflowing 6px above/beside the glyph.
        for (current in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle {
                direction = current
                useFolder = false
            }
            val solid = captureHost()
            val rtl = current == LayoutDirection.Rtl
            val centerX = if (rtl) 20 else 52
            val oppositeX = if (rtl) 52 else 20
            val inwardGapX = if (rtl) 32 else 40
            val oppositeGapX = if (rtl) 44 else 28
            solid.assertPixelColor(centerX, 20, BADGE_HOST_COLOR, "Spinner center ($current)")
            solid.assertRegionHasColor(
                running,
                xRange = (centerX - 10)..(centerX + 10),
                yRange = 10..15,
                present = true,
                label = "Unclipped spinner overflow above glyph ($current)",
            )
            solid.assertPixelColor(inwardGapX, 20, BADGE_HOST_COLOR, "Horizontal gap ($current)")
            solid.assertPixelColor(centerX, 32, BADGE_HOST_COLOR, "Vertical gap ($current)")
            solid.assertPixelColor(oppositeX, 20, BADGE_GLYPH_COLOR, "Opposite corner ($current)")
            solid.assertPixelColor(oppositeGapX, 20, BADGE_GLYPH_COLOR, "Opposite edge ($current)")

            compose.runOnIdle { useFolder = true }
            val folder = captureHost()
            assertFolderBadgeCutout(folder, rtl, running)
        }
    }

    @Test
    fun hiddenBadgesLeaveBothUpperCornersIntact() {
        var runningBadge by mutableStateOf(false)
        renderBadge(direction = { LayoutDirection.Rtl }) {
            if (runningBadge) {
                OkouRunningBadge(visible = false) { BadgeGlyph(useFolder = false) }
            } else {
                OkouUnreadBadge(visible = false) { BadgeGlyph(useFolder = false) }
            }
        }
        val running = OkouLightColors.running
        for (isRunning in listOf(false, true)) {
            compose.runOnIdle { runningBadge = isRunning }
            val pixels = captureHost()
            pixels.assertPixelColor(20, 20, BADGE_GLYPH_COLOR, "Top-left intact ($isRunning)")
            pixels.assertPixelColor(52, 20, BADGE_GLYPH_COLOR, "Top-right intact ($isRunning)")
            pixels.assertRegionHasColor(
                running,
                xRange = 0 until pixels.width,
                yRange = 0 until pixels.height,
                present = false,
                label = "No badge pixels when hidden ($isRunning)",
            )
        }
    }

    @Test
    fun runningBadgeTracksScaledSpinnerCutoutAtLargeFontScaleInLtrAndRtl() {
        var direction by mutableStateOf(LayoutDirection.Ltr)
        val scaledDensity = Density(density = 2f, fontScale = 2f)
        renderBadge(direction = { direction }, density = scaledDensity) {
            OkouRunningBadge(visible = true) {
                Box(Modifier.size(32.dp).background(BADGE_GLYPH_COLOR))
            }
        }
        val running = OkouLightColors.running
        // Android 14+ nonlinear font scaling maps 17sp at fontScale=2f to ~29dp (~1.71x), so
        // derive the scaled spinner geometry from the same Density conversion as scaledWithBody.
        val bodyScale = with(scaledDensity) { 17.sp.toDp().value / 17f }
        val scaledSide = OkouIconSize.runningBadge * bodyScale
        assertTrue("Expected large font scale to grow spinner ($scaledSide)", scaledSide > 15.dp)
        val halfSidePx = with(scaledDensity) { (scaledSide / 2).toPx() }
        val offsetPx = with(scaledDensity) { (scaledSide / 2 - 3.dp).toPx() }
        val gapDistPx = halfSidePx + with(scaledDensity) { 1.dp.toPx() }
        val outsideCutPx = halfSidePx + with(scaledDensity) { 3.5.dp.toPx() }
        val topArcRadius = halfSidePx.roundToInt()
        val cutCenterY = 16f + offsetPx
        val centerY = (cutCenterY - 0.5f).roundToInt()
        val gapY = (cutCenterY + gapDistPx - 0.5f).roundToInt()
        for (current in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { direction = current }
            val pixels = captureHost(expectedSize = 96)
            val rtl = current == LayoutDirection.Rtl
            val dir = if (rtl) 1f else -1f
            val cutCenterX = if (rtl) 16f + offsetPx else 80f - offsetPx
            val centerX = (cutCenterX - 0.5f).roundToInt()
            val gapX = (cutCenterX + dir * gapDistPx - 0.5f).roundToInt()
            val outsideX = (cutCenterX + dir * outsideCutPx - 0.5f).roundToInt()
            val oppositeX = if (rtl) 76 else 20
            pixels.assertPixelColor(centerX, centerY, BADGE_HOST_COLOR, "Scaled center ($current)")
            pixels.assertRegionHasColor(
                running,
                xRange = (centerX - topArcRadius)..(centerX + topArcRadius),
                yRange = 10..15,
                present = true,
                label = "Scaled spinner top arc ($current)",
            )
            pixels.assertPixelColor(gapX, centerY, BADGE_HOST_COLOR, "Scaled X gap ($current)")
            pixels.assertPixelColor(centerX, gapY, BADGE_HOST_COLOR, "Scaled Y gap ($current)")
            pixels.assertPixelColor(outsideX, centerY, BADGE_GLYPH_COLOR, "Past cut ($current)")
            pixels.assertPixelColor(oppositeX, 20, BADGE_GLYPH_COLOR, "Opposite intact ($current)")
        }
    }

    @Composable
    private fun BadgeGlyph(useFolder: Boolean) {
        if (useFolder) {
            Icon(
                painterResource(UiR.drawable.okou_ic_folder),
                contentDescription = null,
                tint = BADGE_GLYPH_COLOR,
                modifier = Modifier.size(OkouIconSize.standard),
            )
        } else {
            Box(Modifier.size(OkouIconSize.standard).background(BADGE_GLYPH_COLOR))
        }
    }

    private fun renderBadge(
        direction: () -> LayoutDirection,
        density: Density? = null,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            val reducedMotion = remember { mutableFloatStateOf(0f) }
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides direction(),
                    LocalPlatformAnimationScale provides reducedMotion,
                    LocalDensity provides (density ?: LocalDensity.current),
                ) {
                    val hostModifier =
                        Modifier.testTag("badge_host").background(BADGE_HOST_COLOR).padding(8.dp)
                    Box(hostModifier) { content() }
                }
            }
        }
    }

    private fun captureHost(expectedSize: Int = 72): PixelMap {
        val pixels = compose.onNodeWithTag("badge_host").captureToImage().toPixelMap()
        assertEquals(expectedSize, pixels.width)
        assertEquals(expectedSize, pixels.height)
        return pixels
    }

    private fun assertFolderBadgeCutout(pixels: PixelMap, rtl: Boolean, running: Color) {
        val badgeX = if (rtl) 10..30 else 42..62
        val cutoutX = if (rtl) 16..22 else 48..54
        val oppositeX = if (rtl) 46..54 else 18..30
        val oppositeY = if (rtl) 24..32 else 20..28
        pixels.assertRegionHasColor(
            running,
            xRange = badgeX,
            yRange = 10..30,
            present = true,
            label = "Folder badge pixels (rtl=$rtl)",
        )
        pixels.assertRegionHasColor(
            BADGE_GLYPH_COLOR,
            xRange = cutoutX,
            yRange = 16..26,
            present = false,
            label = "Folder stroke cleared under badge cutout (rtl=$rtl)",
        )
        pixels.assertRegionHasColor(
            BADGE_GLYPH_COLOR,
            xRange = oppositeX,
            yRange = oppositeY,
            present = true,
            label = "Opposite upper folder corner intact (rtl=$rtl)",
        )
        pixels.assertRegionHasColor(
            running,
            xRange = oppositeX,
            yRange = oppositeY,
            present = false,
            label = "No badge on opposite folder corner (rtl=$rtl)",
        )
    }

    private fun PixelMap.assertPixelColor(x: Int, y: Int, expected: Color, label: String) {
        val actual = this[x, y]
        assertTrue(
            "$label at ($x, $y): expected $expected but was $actual",
            colorsNear(actual, expected),
        )
    }

    private fun PixelMap.assertRegionHasColor(
        expected: Color,
        xRange: IntRange,
        yRange: IntRange,
        present: Boolean,
        label: String,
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
        abs(actual.red - expected.red) <= BADGE_COLOR_TOLERANCE &&
            abs(actual.green - expected.green) <= BADGE_COLOR_TOLERANCE &&
            abs(actual.blue - expected.blue) <= BADGE_COLOR_TOLERANCE &&
            abs(actual.alpha - expected.alpha) <= BADGE_COLOR_TOLERANCE
}

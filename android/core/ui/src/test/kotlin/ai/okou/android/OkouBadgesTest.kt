package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.statusandfeedback.*
import ai.okou.android.designsystem.foundations.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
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
    fun activityBadgesClearOnlyTheFolderCornerAtTheReadingEnd() {
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var kind by mutableStateOf(OkouBadgeKind.Unread)
        renderBadge(direction = { direction }) {
            OkouActivityBadge(kind) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_folder),
                    contentDescription = null,
                    tint = BADGE_GLYPH_COLOR,
                    modifier = Modifier.size(OkouIconSize.standard),
                )
            }
        }
        for (layout in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            for (badge in listOf(OkouBadgeKind.Unread, OkouBadgeKind.Running)) {
                compose.runOnIdle {
                    direction = layout
                    kind = badge
                }
                assertFolderBadgeCutout(captureHost(), layout == LayoutDirection.Rtl)
            }
        }
    }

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

    @Test
    fun unreadBadgeAnimatesVisibilityWithPressAndSnapsWithReducedMotion() {
        val animationScale = mutableFloatStateOf(1f)
        var visible by mutableStateOf(true)
        renderBadge(direction = { LayoutDirection.Ltr }, animationScale = animationScale) {
            OkouUnreadBadge(visible = visible) { BadgeGlyph() }
        }
        // Starts settled on initial composition without an entrance animation.
        val initial = captureHost()
        initial.assertPixelColor(52, 20, running, "Initial unread dot settled")
        initial.assertPixelColor(44, 20, BADGE_HOST_COLOR, "Initial unread cutout settled")

        compose.withManualClock {
            stepSnapshot { visible = false }
            compose.mainClock.advanceTimeBy(64L)
            val midExit = captureHost()
            midExit.assertPixelColor(44, 20, BADGE_GLYPH_COLOR, "Cutout shrinks mid-exit")
            val hasColor =
                colorsNear(midExit[52, 20], running) ||
                    colorsNear(midExit[52, 20], BADGE_GLYPH_COLOR)
            assertFalse("Unread dot should fade mid-exit", hasColor)

            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis.toLong())
            val hidden = captureHost()
            hidden.assertPixelColor(52, 20, BADGE_GLYPH_COLOR, "Hidden badge restores glyph")
            hidden.assertNoBadge("No badge pixels after exit settles")

            stepSnapshot { visible = true }
            compose.mainClock.advanceTimeBy(64L)
            val midEnter = captureHost()
            midEnter.assertPixelColor(44, 20, BADGE_GLYPH_COLOR, "Cutout narrower mid-enter")
            assertFalse("Unread dot still fading mid-enter", colorsNear(midEnter[52, 20], running))

            stepSnapshot { animationScale.floatValue = 0f }
            val snapped = captureHost()
            snapped.assertPixelColor(52, 20, running, "Reduced motion snaps dot")
            snapped.assertPixelColor(44, 20, BADGE_HOST_COLOR, "Reduced motion snaps cutout")
        }
    }

    @Test
    fun activityBadgeCrossfadesRunningToUnreadKeepsContentSlotAndUnmountsSpinner() {
        val animationScale = mutableFloatStateOf(1f)
        var kind by mutableStateOf(OkouBadgeKind.Running)
        var contentMounts = 0

        compose.withManualClock {
            renderBadge(direction = { LayoutDirection.Ltr }, animationScale = animationScale) {
                OkouActivityBadge(kind = kind) {
                    DisposableEffect(Unit) {
                        contentMounts++
                        onDispose {}
                    }
                    BadgeGlyph()
                }
            }
            compose.drawFrame()
            assertEquals(1, contentMounts)
            val spinA = compose.onNodeWithTag("badge_host").captureToImage().asAndroidBitmap()
            compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
            compose.drawFrame()
            val spinB = compose.onNodeWithTag("badge_host").captureToImage().asAndroidBitmap()
            assertFalse("Running spinner should rotate while mounted", spinA.sameAs(spinB))

            stepSnapshot { kind = OkouBadgeKind.Unread }
            compose.mainClock.advanceTimeBy(64L)
            assertEquals(1, contentMounts)
            val mid = captureHost()
            mid.assertPixelColor(20, 20, BADGE_GLYPH_COLOR, "Opposite corner intact mid-crossfade")
            val hasColor =
                colorsNear(mid[52, 20], BADGE_HOST_COLOR) || colorsNear(mid[52, 20], running)
            assertFalse("Unread dot should be fading in mid-crossfade", hasColor)

            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis.toLong())
            compose.drawFrame()
            val settledUnread = captureHost()
            settledUnread.assertPixelColor(52, 20, running, "Settled unread dot center")
            settledUnread.assertPixelColor(44, 20, BADGE_HOST_COLOR, "Settled 5 dp unread cutout")
            settledUnread.assertPixelColor(40, 20, BADGE_GLYPH_COLOR, "Running cutout shrank")
            // Check above the 6 dp unread dot (y = 14..26), where only the 10 dp spinner overflows.
            settledUnread.assertRegionHasColor(
                42..62,
                10..12,
                "No spinner overflow after settling to unread",
                present = false,
            )
            val staticA = compose.onNodeWithTag("badge_host").captureToImage().asAndroidBitmap()
            compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
            compose.drawFrame()
            val staticB = compose.onNodeWithTag("badge_host").captureToImage().asAndroidBitmap()
            assertTrue("Spinner must stop animating once unmounted", staticA.sameAs(staticB))

            stepSnapshot { kind = OkouBadgeKind.None }
            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis + 50L)
            compose.drawFrame()
            assertEquals(1, contentMounts)
            val cleared = captureHost()
            cleared.assertPixelColor(52, 20, BADGE_GLYPH_COLOR, "Cleared badge restores corner")
        }
        compose.waitForIdle()
    }

    @Test
    fun activityBadgeScalesBadgeAndCutoutFromVisibilityLambda() {
        var visibility by mutableFloatStateOf(1f)
        renderBadge(direction = { LayoutDirection.Ltr }) {
            OkouActivityBadge(kind = OkouBadgeKind.Running, visibility = { visibility }) {
                BadgeGlyph()
            }
        }
        val full = captureHost()
        full.assertPixelColor(40, 20, BADGE_HOST_COLOR, "Full 7 dp cutout clears 6 dp offset")
        full.assertRegionHasColor(42..62, 10..15, "Full spinner overflow present")

        compose.runOnIdle { visibility = 0.5f }
        val half = captureHost()
        half.assertPixelColor(40, 20, BADGE_GLYPH_COLOR, "Half cutout restores 6 dp offset")
        half.assertPixelColor(46, 20, BADGE_HOST_COLOR, "Half cutout clears 3 dp ring")
        half.assertPixelColor(52, 20, BADGE_HOST_COLOR, "Half spinner center remains hollow")
        half.assertPixelColor(52, 11, BADGE_HOST_COLOR, "Half spinner stays inside overflow")
        half.assertRegionHasColor(
            47..57,
            14..26,
            "Half-scaled spinner arc rendered with half alpha",
            expected = running.copy(alpha = 0.5f).compositeOver(BADGE_HOST_COLOR),
        )

        compose.runOnIdle { visibility = 0f }
        val hidden = captureHost()
        hidden.assertPixelColor(52, 20, BADGE_GLYPH_COLOR, "Zero visibility restores corner")
        hidden.assertPixelColor(20, 20, BADGE_GLYPH_COLOR, "Opposite corner stays intact")
        hidden.assertNoBadge("Zero visibility hides badge pixels")
    }

    private fun stepSnapshot(update: () -> Unit) {
        compose.runOnUiThread { Snapshot.withMutableSnapshot { update() } }
        compose.drawFrame()
    }

    @Composable
    private fun BadgeGlyph() =
        Box(Modifier.size(OkouIconSize.standard).background(BADGE_GLYPH_COLOR))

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

    private fun assertFolderBadgeCutout(pixels: PixelMap, rtl: Boolean) {
        val badgeX = if (rtl) 10..30 else 42..62
        val cutoutX = if (rtl) 16..22 else 48..54
        val oppositeX = if (rtl) 46..54 else 18..30
        val oppositeY = if (rtl) 24..32 else 20..28
        pixels.assertRegionHasColor(badgeX, 10..30, "Folder badge pixels (rtl=$rtl)")
        pixels.assertRegionHasColor(
            cutoutX,
            16..26,
            "Folder stroke cleared under badge cutout (rtl=$rtl)",
            expected = BADGE_GLYPH_COLOR,
            present = false,
        )
        val message = "Opposite upper folder corner intact (rtl=$rtl)"
        pixels.assertRegionHasColor(oppositeX, oppositeY, message, expected = BADGE_GLYPH_COLOR)
        val label = "No badge on opposite folder corner (rtl=$rtl)"
        pixels.assertRegionHasColor(oppositeX, oppositeY, label, present = false)
    }

    private fun PixelMap.assertPixelColor(x: Int, y: Int, expected: Color, label: String) {
        val actual = this[x, y]
        val diagnostic = "$label at ($x, $y): expected $expected but was $actual"
        assertTrue(diagnostic, colorsNear(actual, expected))
    }

    private fun PixelMap.assertNoBadge(label: String) =
        assertRegionHasColor(0 until width, 0 until height, label, present = false)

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

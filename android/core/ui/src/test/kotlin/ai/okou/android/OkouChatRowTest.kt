package ai.okou.android

import ai.okou.android.designsystem.components.listsandrows.OkouChatTrailing
import ai.okou.android.designsystem.components.listsandrows.OkouChatTrailingMark
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val MARK_HOST_COLOR = Color.White
private const val MARK_COLOR_TOLERANCE = 0.04f

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouChatRowTest : CoreUiActivityFixture() {
    private val animationScale = mutableFloatStateOf(1f)

    @Test
    fun midFlightInterruptionReversesAndRedirectsSmoothlyWithoutLeaks() {
        var trailing by mutableStateOf(OkouChatTrailing.Working)

        compose.withManualClock {
            val clock = renderMark {
                OkouChatTrailingMark(trailing = trailing)
            }

            clock.assertSubscribers(1)

            // Redirect Working -> Unread -> None before the 35 ms enter delay: the still-visible
            // Working spinner keeps fading smoothly instead of snapping out immediately.
            stepSnapshot { trailing = OkouChatTrailing.Unread }
            compose.mainClock.advanceTimeBy(16L)
            stepSnapshot { trailing = OkouChatTrailing.None }
            clock.assertSubscribers(1)
            assertTrue(
                "Redirected early swap keeps departing spinner visible while exiting",
                captureMarkHost().hasOuterRingTint(),
            )
            advanceAndDraw()
            clock.assertSubscribers(0)
            captureMarkHost().assertNoMark("Redirected exit settles blank")

            stepSnapshot { trailing = OkouChatTrailing.Working }
            advanceAndDraw()
            clock.assertSubscribers(1)

            stepSnapshot { trailing = OkouChatTrailing.Unread }
            compose.mainClock.advanceTimeBy(48L)
            stepSnapshot { trailing = OkouChatTrailing.Working }
            clock.assertSubscribers(1)
            advanceAndDraw()
            clock.assertSubscribers(1)
            val restored = captureMarkHost()
            restored.assertCenterColor(MARK_HOST_COLOR, "Reversed Working center is hollow")
            assertTrue("Reversed Working spinner ring restored", restored.hasOuterRingTint())
        }
        compose.waitForIdle()
    }

    private fun stepSnapshot(update: () -> Unit) {
        compose.runOnUiThread { Snapshot.withMutableSnapshot { update() } }
        compose.drawFrame()
    }

    private fun renderMark(content: @Composable () -> Unit): OkouAnimationClock {
        var clock: OkouAnimationClock? = null
        compose.setOkouContent {
            clock = LocalOkouAnimationClock.current
            CompositionLocalProvider(LocalPlatformAnimationScale provides animationScale) {
                Box(
                    Modifier.testTag("mark_host").size(36.dp).background(MARK_HOST_COLOR),
                    contentAlignment = Alignment.Center,
                ) {
                    content()
                }
            }
        }
        compose.drawFrame()
        return requireNotNull(clock)
    }

    private fun advanceAndDraw(millis: Long = OkouMotion.pressMillis + 32L) {
        compose.mainClock.advanceTimeBy(millis)
        compose.drawFrame()
    }

    private fun captureMarkHost(): PixelMap {
        val pixels = compose.onNodeWithTag("mark_host").captureToImage().toPixelMap()
        assertEquals(72, pixels.width)
        assertEquals(72, pixels.height)
        return pixels
    }

    private fun PixelMap.assertCenterColor(expected: Color, label: String) {
        val x = width / 2
        val y = height / 2
        val actual = this[x, y]
        val diagnostic = "$label at ($x, $y): expected $expected but was $actual"
        assertTrue(diagnostic, colorsNear(actual, expected))
    }

    private fun PixelMap.assertNoMark(label: String) {
        for (y in 0 until height) {
            for (x in 0 until width) {
                val actual = this[x, y]
                assertTrue("$label at ($x, $y): found $actual", colorsNear(actual, MARK_HOST_COLOR))
            }
        }
    }

    private fun PixelMap.hasOuterRingTint(): Boolean {
        for (y in 18..54) {
            for (x in 18..54) {
                val dist = hypot((x - 36).toDouble(), (y - 36).toDouble())
                if (dist in 10.5..14.5 && this[x, y].blue - this[x, y].red > 0.03f) {
                    return true
                }
            }
        }
        return false
    }

    private fun colorsNear(actual: Color, expected: Color): Boolean =
        isColorClose(actual, expected, MARK_COLOR_TOLERANCE)
}

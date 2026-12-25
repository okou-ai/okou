package ai.okou.android

import ai.okou.android.designsystem.components.listsandrows.OkouChatRowLabel
import ai.okou.android.designsystem.components.listsandrows.OkouChatStatusColumn
import ai.okou.android.designsystem.components.listsandrows.OkouChatTrailing
import ai.okou.android.designsystem.components.listsandrows.OkouChatTrailingMark
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.FloatState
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val MARK_HOST_COLOR = Color.White
private const val MARK_COLOR_TOLERANCE = 0.04f

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouChatRowTest : CoreUiActivityFixture() {
    private val running = OkouLightColors.running

    @Test
    fun workingToUnreadStaggersSwapUnmountsSpinnerEarlyAndPreservesClockContinuity() {
        val animationScale = mutableFloatStateOf(1f)
        var trailing by mutableStateOf(OkouChatTrailing.Working)
        var capturedClock: OkouAnimationClock? = null

        compose.withManualClock {
            renderMark(animationScale = animationScale, onClock = { capturedClock = it }) {
                OkouChatTrailingMark(trailing = trailing)
            }
            compose.drawFrame()
            val clock = requireNotNull(capturedClock)
            clock.assertSubscribers(1)
            val initial = captureMarkHost()
            initial.assertPixelColor(36, 36, MARK_HOST_COLOR, "Working spinner center is hollow")
            assertTrue("Initial working spinner ring drawn", initial.hasOuterRingTint())

            compose.mainClock.advanceTimeBy(OkouMotion.runningSpinMillis / 4L)
            compose.drawFrame()
            val frameBeforeSwap = clock.frameMillisState.longValue
            assertTrue("Spinner clock should advance while mounted", frameBeforeSwap > 0L)

            // Working -> Unread keeps the departing spinner in the same slot (no clock reset)
            // and delays the incoming unread dot by 35 ms.
            stepSnapshot { trailing = OkouChatTrailing.Unread }
            clock.assertSubscribers(1)
            assertTrue(
                "Departing spinner must not reset shared clock on transition start",
                clock.frameMillisState.longValue >= frameBeforeSwap,
            )
            compose.mainClock.advanceTimeBy(16L)
            val beforeDelay = captureMarkHost()
            beforeDelay.assertPixelColor(
                36,
                36,
                MARK_HOST_COLOR,
                "Unread dot stays hidden during 35 ms swap delay",
            )
            clock.assertSubscribers(1)

            // Past 65 ms exit and before 150 ms settle: spinner unmounted early, dot fading in.
            compose.mainClock.advanceTimeBy(80L)
            compose.drawFrame()
            clock.assertSubscribers(0)
            val midSwap = captureMarkHost()
            assertFalse("Departing spinner ring cleared after 65 ms", midSwap.hasOuterRingTint())
            assertTrue("Incoming unread dot is tinted mid-swap", midSwap.isMidFadeSky(36, 36))

            // Settled at 150 ms: full sky unread dot, zero clock subscribers.
            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis.toLong())
            compose.drawFrame()
            clock.assertSubscribers(0)
            val settledUnread = captureMarkHost()
            settledUnread.assertPixelColor(36, 36, running, "Settled unread dot center")
            assertFalse(
                "No spinner pixels after settling to unread",
                settledUnread.hasOuterRingTint(),
            )

            // Unread -> Working mounts the spinner after the enter delay and keeps clock continuity
            // when settling at 150 ms.
            stepSnapshot { trailing = OkouChatTrailing.Working }
            compose.mainClock.advanceTimeBy(96L)
            compose.drawFrame()
            clock.assertSubscribers(1)
            val frameDuringEnter = clock.frameMillisState.longValue
            assertTrue("Entering spinner should run shared clock", frameDuringEnter > 0L)

            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis.toLong())
            compose.drawFrame()
            clock.assertSubscribers(1)
            assertTrue(
                "Settling spinner must not reset shared clock",
                clock.frameMillisState.longValue >= frameDuringEnter,
            )

            // Working -> None keeps the spinner clock continuous during exit, then unmounts.
            val frameBeforeExit = clock.frameMillisState.longValue
            stepSnapshot { trailing = OkouChatTrailing.None }
            clock.assertSubscribers(1)
            assertTrue(
                "Exiting spinner must keep clock continuity on frame 0",
                clock.frameMillisState.longValue >= frameBeforeExit,
            )
            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis + 32L)
            compose.drawFrame()
            clock.assertSubscribers(0)
            captureMarkHost().assertNoMark("Cleared trailing mark leaves host blank")
        }
        compose.waitForIdle()
    }

    @Test
    fun chatRowLabelPreservesDynamicSlotOnExitAndHandlesPinnedSwapsAndFontScale() {
        val animationScale = mutableFloatStateOf(1f)
        var trailing by mutableStateOf(OkouChatTrailing.Unread)
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var density by mutableStateOf(Density(density = 2f, fontScale = 1f))
        var capturedClock: OkouAnimationClock? = null
        val longTitle = "Long chat title that truncates when the trailing column is occupied"

        compose.withManualClock {
            compose.setContent {
                OkouTheme(dark = false) {
                    capturedClock = LocalOkouAnimationClock.current
                    CompositionLocalProvider(
                        LocalPlatformAnimationScale provides animationScale,
                        LocalLayoutDirection provides direction,
                        LocalDensity provides density,
                    ) {
                        Box(Modifier.width(240.dp).background(MARK_HOST_COLOR)) {
                            OkouChatRowLabel(
                                title = longTitle,
                                trailing = trailing,
                                unread = trailing == OkouChatTrailing.Unread,
                                titleKey = "thread-1",
                            ) {
                                OkouChatStatusColumn(null)
                            }
                        }
                    }
                }
            }
            compose.drawFrame()
            val clock = requireNotNull(capturedClock)
            clock.assertSubscribers(0)
            val widthWithUnread = compose.onNodeWithText(longTitle).bounds().width

            // Exit retains the trailing slot during the 150 ms fade so text does not overlap,
            // then unmounts the slot on settle and returns the 30 dp width to the title.
            stepSnapshot { trailing = OkouChatTrailing.None }
            compose.mainClock.advanceTimeBy(64L)
            compose.drawFrame()
            assertEquals(widthWithUnread, compose.onNodeWithText(longTitle).bounds().width)

            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis.toLong())
            compose.drawFrame()
            val widthWithoutMark = compose.onNodeWithText(longTitle).bounds().width
            val diagnostic =
                "Settled None should release trailing slot ($widthWithUnread -> $widthWithoutMark)"
            assertTrue(diagnostic, widthWithoutMark - widthWithUnread >= 25.dp)

            // Pinned -> Working -> Pinned works in RTL and at 200% font scale without clock leaks.
            stepSnapshot {
                direction = LayoutDirection.Rtl
                density = Density(density = 2f, fontScale = 2f)
                trailing = OkouChatTrailing.Pinned
            }
            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis + 32L)
            compose.drawFrame()
            clock.assertSubscribers(0)

            stepSnapshot { trailing = OkouChatTrailing.Working }
            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis + 32L)
            compose.drawFrame()
            clock.assertSubscribers(1)

            stepSnapshot { trailing = OkouChatTrailing.Pinned }
            compose.mainClock.advanceTimeBy(96L)
            compose.drawFrame()
            clock.assertSubscribers(0)
            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis.toLong())
            compose.drawFrame()
            clock.assertSubscribers(0)
        }
        compose.waitForIdle()
    }

    @Test
    fun midFlightInterruptionReversesAndRedirectsSmoothlyWithoutLeaks() {
        val animationScale = mutableFloatStateOf(1f)
        var trailing by mutableStateOf(OkouChatTrailing.Working)
        var capturedClock: OkouAnimationClock? = null

        compose.withManualClock {
            renderMark(animationScale = animationScale, onClock = { capturedClock = it }) {
                OkouChatTrailingMark(trailing = trailing)
            }
            compose.drawFrame()
            val clock = requireNotNull(capturedClock)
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
            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis + 32L)
            compose.drawFrame()
            clock.assertSubscribers(0)
            captureMarkHost().assertNoMark("Redirected exit settles blank")

            // Reversing None -> Unread -> None before frame 1 advances settles immediately.
            stepSnapshot { trailing = OkouChatTrailing.Unread }
            stepSnapshot { trailing = OkouChatTrailing.None }
            clock.assertSubscribers(0)
            captureMarkHost().assertNoMark("Pre-frame-1 None -> Unread -> None settles blank")

            // Settle back to Working, verify pre-frame-1 Working -> None -> Working keeps clock
            // continuity without resetting, then start Working -> Unread and reverse mid-overlap
            // back to Working, confirming no unread pixels remain.
            stepSnapshot { trailing = OkouChatTrailing.Working }
            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis + 32L)
            compose.drawFrame()
            clock.assertSubscribers(1)
            val frameBeforeBounce = clock.frameMillisState.longValue
            stepSnapshot { trailing = OkouChatTrailing.None }
            stepSnapshot { trailing = OkouChatTrailing.Working }
            clock.assertSubscribers(1)
            assertTrue(
                "Pre-frame-1 Working -> None -> Working keeps spinner clock continuity",
                clock.frameMillisState.longValue >= frameBeforeBounce,
            )

            stepSnapshot { trailing = OkouChatTrailing.Unread }
            compose.mainClock.advanceTimeBy(48L)
            stepSnapshot { trailing = OkouChatTrailing.Working }
            clock.assertSubscribers(1)
            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis + 32L)
            compose.drawFrame()
            clock.assertSubscribers(1)
            val restored = captureMarkHost()
            restored.assertPixelColor(36, 36, MARK_HOST_COLOR, "Reversed Working center is hollow")
            assertTrue("Reversed Working spinner ring restored", restored.hasOuterRingTint())
        }
        compose.waitForIdle()
    }

    @Test
    fun identityChangeAnimateFalseAndReducedMotionSettleImmediately() {
        val animationScale = mutableFloatStateOf(1f)
        var trailing by mutableStateOf(OkouChatTrailing.Unread)
        var animate by mutableStateOf(true)
        var key by mutableStateOf<Any?>("chat-a")
        var capturedClock: OkouAnimationClock? = null

        compose.withManualClock {
            renderMark(animationScale = animationScale, onClock = { capturedClock = it }) {
                OkouChatTrailingMark(
                    trailing = trailing,
                    animate = animate,
                    transitionKey = key,
                )
            }
            compose.drawFrame()
            val clock = requireNotNull(capturedClock)
            captureMarkHost().assertPixelColor(36, 36, running, "Initial unread settled")

            // Switching transitionKey settles immediately without playing the old chat's exit.
            stepSnapshot {
                key = "chat-b"
                trailing = OkouChatTrailing.None
            }
            captureMarkHost().assertNoMark("Identity change settles immediately to None")

            // animate = false settles immediately on frame 0 (e.g., filter-leaving swipe).
            stepSnapshot {
                animate = false
                trailing = OkouChatTrailing.Unread
            }
            captureMarkHost().assertPixelColor(36, 36, running, "animate=false settles to Unread")
            stepSnapshot { trailing = OkouChatTrailing.None }
            captureMarkHost().assertNoMark("animate=false settles immediately to None")

            // Enabling reduced motion mid-flight snaps immediately and keeps spinner clock idle.
            stepSnapshot {
                animate = true
                trailing = OkouChatTrailing.Unread
            }
            compose.mainClock.advanceTimeBy(OkouMotion.pressMillis + 32L)
            compose.drawFrame()
            stepSnapshot { trailing = OkouChatTrailing.None }
            compose.mainClock.advanceTimeBy(48L)
            assertTrue(
                "Unread dot mid-exit before reduced motion",
                captureMarkHost().isMidFadeSky(36, 36),
            )

            stepSnapshot { animationScale.floatValue = 0f }
            captureMarkHost().assertNoMark("Reduced motion mid-exit snaps immediately to None")

            stepSnapshot { trailing = OkouChatTrailing.Working }
            clock.assertSubscribers(0)
            assertTrue(
                "Reduced motion Working renders static arc immediately",
                captureMarkHost().hasOuterRingTint(),
            )
        }
        compose.waitForIdle()
    }

    private fun stepSnapshot(update: () -> Unit) {
        compose.runOnUiThread { Snapshot.withMutableSnapshot { update() } }
        compose.drawFrame()
    }

    private fun renderMark(
        animationScale: FloatState,
        onClock: (OkouAnimationClock?) -> Unit,
        content: @Composable () -> Unit,
    ) = compose.setContent {
        OkouTheme(dark = false) {
            onClock(LocalOkouAnimationClock.current)
            CompositionLocalProvider(LocalPlatformAnimationScale provides animationScale) {
                Box(
                    Modifier.testTag("mark_host").size(36.dp).background(MARK_HOST_COLOR),
                    contentAlignment = Alignment.Center,
                ) {
                    content()
                }
            }
        }
    }

    private fun captureMarkHost(): PixelMap {
        val pixels = compose.onNodeWithTag("mark_host").captureToImage().toPixelMap()
        assertEquals(72, pixels.width)
        assertEquals(72, pixels.height)
        return pixels
    }

    private fun PixelMap.assertPixelColor(x: Int, y: Int, expected: Color, label: String) {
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

    private fun PixelMap.isMidFadeSky(x: Int, y: Int): Boolean {
        val pixel = this[x, y]
        return pixel.blue - pixel.red > 0.04f &&
            !colorsNear(pixel, running) &&
            !colorsNear(pixel, MARK_HOST_COLOR)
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
        abs(actual.red - expected.red) <= MARK_COLOR_TOLERANCE &&
            abs(actual.green - expected.green) <= MARK_COLOR_TOLERANCE &&
            abs(actual.blue - expected.blue) <= MARK_COLOR_TOLERANCE &&
            abs(actual.alpha - expected.alpha) <= MARK_COLOR_TOLERANCE
}

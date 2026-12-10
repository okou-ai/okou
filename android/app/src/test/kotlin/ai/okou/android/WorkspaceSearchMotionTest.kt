package ai.okou.android

import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspaceSearchMotionTest {
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor = 1f
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))
    private val search = mutableStateOf(false)

    @Test
    fun toolbarAndBodiesFadeInOrderAndOutgoingContentCannotTakeFocusOrClicks() {
        val homeFocus = FocusRequester()
        var homeClicks = 0
        render {
            Box(Modifier.size(64.dp).focusGroup()) {
                Box(
                    Modifier.fillMaxSize()
                        .focusRequester(homeFocus)
                        .focusable()
                        .clickable { homeClicks++ }
                        .testTag("home control"),
                )
            }
        }
        val home = compose.onNodeWithTag("home control")
        home.performTouchInput { click() }
        assertEquals(1, homeClicks)
        assertTrue(compose.runOnIdle { homeFocus.requestFocus() })
        val homeControl = centerOf("home control")
        val leading = centerOf("leading")
        val firstAction = centerOf("first action")
        val lastAction = centerOf("last action")
        val body = DpOffset(200.dp, 180.dp)
        assertEquals(Color.Red, pixel(frame(), body))
        compose.mainClock.autoAdvance = false

        moveTo(searching = true)
        compose.mainClock.advanceTimeBy(32)
        val leaving = frame()
        val leavingBody = pixel(leaving, body)
        val leavingIcon = pixel(leaving, leading)
        assertFading(leavingBody)
        assertEquals(1f, leavingBody.red, 0.02f)
        assertFading(leavingIcon)
        assertEquals(1f, leavingIcon.blue, 0.02f)
        assertFading(pixel(leaving, firstAction))
        assertFading(pixel(leaving, lastAction))
        home.assertDoesNotExist()
        assertFalse(compose.runOnIdle { homeFocus.requestFocus() })
        compose.onNodeWithTag("pane").performTouchInput {
            click(Offset(homeControl.x.toPx(), homeControl.y.toPx()))
        }
        assertEquals(1, homeClicks)

        compose.mainClock.advanceTimeBy(112)
        val entering = frame()
        val enteringBody = pixel(entering, body)
        assertFading(enteringBody)
        assertEquals(1f, enteringBody.blue, 0.02f)
        assertEquals(Color.White, pixel(entering, lastAction))
        compose.mainClock.advanceTimeBy(256)
        assertEquals(Color.Blue, pixel(frame(), body))

        moveTo(searching = false)
        compose.mainClock.advanceTimeBy(48)
        val closing = frame()
        assertFading(pixel(closing, body))
        assertEquals(Color.White, pixel(closing, firstAction))
        assertEquals(Color.White, pixel(closing, lastAction))
        compose.mainClock.advanceTimeBy(96)
        val returning = frame()
        assertFading(pixel(returning, body))
        assertFading(pixel(returning, firstAction))
        assertFading(pixel(returning, lastAction))
        compose.mainClock.advanceTimeBy(256)
        assertEquals(Color.Red, pixel(frame(), body))
    }

    @Test
    fun rtlKeepsTheRightEdgeFixedAndExpandsTowardTheLeft() {
        render(direction = LayoutDirection.Rtl)
        val closed = compose.onNodeWithTag("entry").getUnclippedBoundsInRoot()
        val startMarker = centerOf("entry marker")
        assertEquals(Color.Blue, pixel(frame(), startMarker))
        compose.mainClock.autoAdvance = false
        moveTo(searching = true)
        compose.mainClock.advanceTimeBy(32)
        val leavingMarker = pixel(frame(), startMarker)
        assertFading(leavingMarker)
        assertEquals(1f, leavingMarker.blue, 0.02f)
        compose.mainClock.advanceTimeBy(64)
        val field = compose.onNodeWithTag("input")
        val midway = field.getUnclippedBoundsInRoot()
        compose.mainClock.advanceTimeBy(256)
        val open = field.getUnclippedBoundsInRoot()
        assertEquals(closed.right, midway.right)
        assertEquals(closed.right, open.right)
        assertEquals(closed.top, open.top)
        assertEquals(closed.bottom, open.bottom)
        assertTrue(open.left < midway.left && midway.left < closed.left)

        val openMarker = centerOf("input marker")
        assertEquals(Color.Red, pixel(frame(), openMarker))
        moveTo(searching = false)
        compose.mainClock.advanceTimeBy(32)
        val closingMarker = pixel(frame(), openMarker)
        assertFading(closingMarker)
        assertEquals(1f, closingMarker.red, 0.02f)
    }

    private fun render(
        direction: LayoutDirection = LayoutDirection.Ltr,
        home: @Composable () -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                MaterialTheme(colorScheme = lightColorScheme(surfaceContainerHigh = Color.White)) {
                    val transition = updateTransition(search.value)
                    WorkspaceSearchPane(
                        transition,
                        Modifier.size(400.dp, 320.dp).background(Color.White).testTag("pane"),
                        toolbar = {
                            WorkspaceListSearchToolbar(
                                widthDp = 400,
                                listWidth = null,
                                transition = it,
                                avatar = { Swatch(Color.Blue, "leading") },
                                searchBack = { Swatch(Color.Red, "back") },
                                field = { modifier, searching ->
                                    Box(
                                        modifier
                                            .fillMaxWidth()
                                            .height(48.dp)
                                            .testTag(if (searching) "input" else "entry"),
                                    ) {
                                        Box(
                                            Modifier.align(Alignment.CenterStart)
                                                .size(16.dp)
                                                .background(
                                                    if (searching) Color.Red else Color.Blue,
                                                )
                                                .testTag(
                                                    if (searching) "input marker"
                                                    else "entry marker",
                                                ),
                                        )
                                    }
                                },
                                actions = {
                                    Swatch(Color.Magenta, "first action")
                                    Swatch(Color.Magenta, "last action")
                                },
                            )
                        },
                    ) { searching ->
                        Box(
                            Modifier.fillMaxSize()
                                .background(if (searching) Color.Blue else Color.Red),
                        ) {
                            if (!searching) home()
                        }
                    }
                }
            }
        }
    }

    private fun moveTo(searching: Boolean) {
        val tag = if (searching) "input" else "entry"
        compose.runOnIdle { search.value = searching }
        repeat(5) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            if (compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()) return
        }
        error("The toolbar did not switch to $tag within five frames")
    }

    private fun frame() = compose.onNodeWithTag("pane").captureToImage().toPixelMap()

    private fun centerOf(tag: String): DpOffset {
        val bounds = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        return DpOffset((bounds.left + bounds.right) / 2f, (bounds.top + bounds.bottom) / 2f)
    }

    private fun pixel(frame: PixelMap, point: DpOffset): Color =
        with(compose.density) { frame[point.x.roundToPx(), point.y.roundToPx()] }

    private fun assertFading(color: Color) {
        assertTrue(
            "Expected a partially transparent swatch, saw $color",
            color.green in 0.02f..0.98f,
        )
    }
}

@Composable
private fun Swatch(color: Color, tag: String) {
    Box(Modifier.size(48.dp).background(color).testTag(tag))
}

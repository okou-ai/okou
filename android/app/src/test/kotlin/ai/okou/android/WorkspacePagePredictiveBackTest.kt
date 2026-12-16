package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import org.junit.Assert.assertEquals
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
internal class WorkspacePagePredictiveBackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val back = DirectNavigationEventInput()
    private var page by mutableIntStateOf(0)
    private var hostWidth by mutableStateOf(400.dp)
    private var primary by mutableStateOf(Color.Green)
    private var rootBacks = 0

    @Test
    fun cancelledDragKeepsTheEditorAndTheSourceIsOnlyPixels() {
        render()
        navigate(1)
        val editor = compose.onNodeWithTag("editor-1")
        editor.performTextReplacement("Draft")
        compose.mainClock.autoAdvance = false

        drag()
        assertRed(pixel(0.02f))
        compose.onNodeWithTag("page-0").assertDoesNotExist()
        editor.assertTextContains("Draft")
        compose.runOnIdle { back.backCancelled() }
        compose.mainClock.advanceTimeByFrame()
        assertRed(pixel(0.02f))
        compose.mainClock.advanceTimeBy(256)
        assertEquals(Color.Blue, pixel(0.02f))
        editor.assertTextContains("Draft")
        assertEquals(0, rootBacks)
    }

    @Test
    fun imageViewerKeepsPageGestureCompletionTimingAfterAShortDrag() {
        render(pageMotion = WorkspacePageMotion.ImageViewer)
        navigate(1)
        compose.mainClock.autoAdvance = false
        try {
            drag(progress = 0.05f)
            compose.runOnIdle { back.backCompleted() }
            awaitLivePage(0)
            val releaseCenter = pixel(0.5f)
            assertTrue(
                "Expected exiting blue page on release frame, saw $releaseCenter",
                releaseCenter.blue > 0.75f,
            )

            compose.mainClock.advanceTimeBy(160)
            val finishing = pixel(0.5f)
            assertTrue(
                "Expected the release transition to still be visible, saw $finishing",
                finishing.blue > 0.15f && finishing.blue < releaseCenter.blue,
            )

            compose.mainClock.advanceTimeBy(96)
            assertEquals(Color.Red, pixel(0.5f))
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun noOpBackReboundsAndAnotherGestureCanTakeOver() {
        render(allowPop = false)
        navigate(1)
        compose.mainClock.autoAdvance = false
        drag(progress = 0.55f)
        awaitPixel(0.02f, ::isRed)
        compose.runOnIdle { back.backCompleted() }
        compose.mainClock.advanceTimeByFrame()
        assertRed(pixel(0.02f))
        drag(edge = NavigationEvent.EDGE_RIGHT, progress = 0.55f)
        assertRed(pixel(0.94f))
        val oppositeEdgeCenter = pixel(0.5f)
        assertTrue(
            "Expected opposite-edge takeover to keep fade synchronized, saw $oppositeEdgeCenter",
            oppositeEdgeCenter.blue > 0.35f && oppositeEdgeCenter.red > 0.25f,
        )
        compose.runOnIdle { back.backCancelled() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(Color.Blue, pixel(0.02f))
        compose.onNodeWithTag("page-1").assertIsDisplayed()
    }

    @Test
    fun aSecondBackDuringCommitCompletesCleanlyToNewPagesAncestor() {
        render()
        navigate(1)
        navigate(2)
        compose.mainClock.autoAdvance = false
        try {
            drag()
            compose.runOnIdle { back.backCompleted() }
            awaitLivePage(1)
            drag()
            compose.runOnIdle { back.backCompleted() }
            awaitLivePage(0)
            compose.mainClock.advanceTimeBy(256)
            compose.onNodeWithTag("page-0").assertIsDisplayed()
            assertEquals(Color.Red, pixel(0.5f))
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun viewportAndThemeChangesUpdateTheLiveUnderlay() {
        render(useThemeColor = true)
        navigate(1)
        compose.runOnIdle { hostWidth = 399.dp }
        drag()
        val green = pixel(0.02f)
        assertTrue(
            "Expected green live underlay, saw $green",
            green.green > 0.75f && green.red < 0.1f,
        )
        compose.runOnIdle { back.backCancelled() }

        compose.runOnIdle { primary = Color.Yellow }
        drag()
        val yellow = pixel(0.02f)
        assertTrue(
            "Expected yellow live underlay, saw $yellow",
            yellow.red > 0.75f && yellow.green > 0.75f && yellow.blue < 0.1f,
        )
        compose.runOnIdle { back.backCancelled() }
    }

    @Test
    fun rtlUsesPhysicalSwipeEdgesAndIgnoresEdgeFreeProgress() {
        render(direction = LayoutDirection.Rtl)
        navigate(1)
        drag(edge = NavigationEvent.EDGE_NONE, progress = 0.9f)
        assertEquals(Color.Blue, pixel(0.94f))
        assertEquals(Color.Blue, pixel(0.06f))
        compose.runOnIdle { back.backCancelled() }

        drag(edge = NavigationEvent.EDGE_RIGHT, progress = 0.55f)
        assertRed(pixel(0.94f))
        val rightSwipeCenter = pixel(0.06f)
        assertTrue(
            "Expected EDGE_RIGHT drag to blend blue over red on left side, saw $rightSwipeCenter",
            rightSwipeCenter.blue > 0.35f && rightSwipeCenter.red > 0.25f,
        )
        compose.runOnIdle { back.backCancelled() }

        drag(edge = NavigationEvent.EDGE_LEFT, progress = 0.55f)
        assertRed(pixel(0.06f))
        val leftSwipeCenter = pixel(0.94f)
        assertTrue(
            "Expected EDGE_LEFT drag to blend blue over red on right side, saw $leftSwipeCenter",
            leftSwipeCenter.blue > 0.35f && leftSwipeCenter.red > 0.25f,
        )
        compose.runOnIdle { back.backCancelled() }
    }

    @Test
    fun fadeKeepsPageBoundsAndFinishesFromTheReleaseOpacity() {
        render(fadeOnly = true)
        navigate(1)
        val page = compose.onNodeWithTag("page-1")
        val bounds = page.fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        drag(progress = 0.45f)
        val released = awaitPixel(0.5f) { it.red > 0.25f && it.blue > 0.5f }
        assertEquals(released, pixel(0.02f))
        assertEquals(bounds, page.fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { back.backCancelled() }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(256)
        awaitPixel(0.5f) { it == Color.Blue }

        drag(progress = 0.45f)
        val secondRelease = awaitPixel(0.5f) { it.red > 0.25f && it.blue > 0.5f }
        compose.runOnIdle { back.backCompleted() }
        awaitLivePage(0)
        val finishing = awaitPixel(0.5f) { it.blue in 0.15f..(secondRelease.blue + 0.03f) }
        assertEquals(finishing, pixel(0.02f))
        compose.mainClock.advanceTimeBy(256)
        awaitPixel(0.5f) { it == Color.Red }
    }

    @Test
    fun edgeFreeShortTapRunsStandardSharedAxisPopInsteadOfPredictivePop() {
        render()
        navigate(1)
        compose.mainClock.autoAdvance = false
        try {
            // 3-button Back touch-down dispatches EDGE_NONE at 0f; do not mount underlay or lock
            // predictivePopTransitionSpec before real drag progress arrives.
            compose.runOnIdle {
                back.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_NONE))
                Snapshot.sendApplyNotifications()
            }
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            compose.onNodeWithTag("page-0", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(Color.Blue, pixel(0.02f))

            compose.runOnIdle {
                back.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            awaitLivePage(0)
            compose.mainClock.advanceTimeBy(32)
            val zeroProgressEdge = pixel(0.02f)
            assertTrue(
                "Expected standard pop delayed enter over white background, saw $zeroProgressEdge",
                zeroProgressEdge.green > 0.5f || zeroProgressEdge.blue > 0.5f,
            )
            compose.mainClock.advanceTimeBy(300)
            assertEquals(Color.Red, pixel(0.5f))
            compose.onNodeWithTag("page-1", useUnmergedTree = true).assertDoesNotExist()

            // Unrendered EDGE_NONE progress completing between frames also uses standard pop.
            compose.mainClock.autoAdvance = true
            navigate(1)
            compose.mainClock.autoAdvance = false
            compose.runOnIdle {
                back.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_NONE))
                back.backProgressed(
                    NavigationEvent(swipeEdge = NavigationEvent.EDGE_NONE, progress = 0.05f),
                )
                back.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            awaitLivePage(0)
            compose.mainClock.advanceTimeBy(32)
            val unrenderedEdge = pixel(0.02f)
            assertTrue(
                "Expected unrendered EDGE_NONE release to use standard pop, saw $unrenderedEdge",
                unrenderedEdge.green > 0.5f || unrenderedEdge.blue > 0.5f,
            )
            compose.mainClock.advanceTimeBy(300)
            assertEquals(Color.Red, pixel(0.5f))
            compose.onNodeWithTag("page-1", useUnmergedTree = true).assertDoesNotExist()

            // Rendered EDGE_NONE with non-zero progress (e.g. Android 16 3-button Back hold) also
            // skips predictive drag and runs standard pop on release.
            compose.mainClock.autoAdvance = true
            navigate(1)
            compose.mainClock.autoAdvance = false
            compose.runOnIdle {
                back.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_NONE))
                back.backProgressed(
                    NavigationEvent(swipeEdge = NavigationEvent.EDGE_NONE, progress = 0.5f),
                )
                Snapshot.sendApplyNotifications()
            }
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            compose.onNodeWithTag("page-0", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(Color.Blue, pixel(0.02f))

            compose.runOnIdle {
                back.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            awaitLivePage(0)
            compose.mainClock.advanceTimeBy(32)
            val heldEdgeFree = pixel(0.02f)
            assertTrue(
                "Expected held EDGE_NONE release to use standard pop, saw $heldEdgeFree",
                heldEdgeFree.green > 0.5f || heldEdgeFree.blue > 0.5f,
            )
            compose.mainClock.advanceTimeBy(300)
            assertEquals(Color.Red, pixel(0.5f))
            compose.onNodeWithTag("page-1", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun zeroProgressEdgeStartCommitStillFadesSmoothlyBeforeRemoval() {
        render()
        navigate(1)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                back.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
                Snapshot.sendApplyNotifications()
            }
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            compose.onNodeWithTag("page-0", useUnmergedTree = true).assertExists()

            compose.runOnIdle {
                back.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            var sawBlend = false
            repeat(25) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val center = pixel(0.5f)
                if (center.blue in 0.05f..0.95f && center.red in 0.05f..0.95f) {
                    sawBlend = true
                }
            }
            assertTrue("Expected zero-progress edge commit to fade smoothly", sawBlend)
            compose.mainClock.advanceTimeBy(200)
            compose.waitForIdle()
            assertEquals(Color.Red, pixel(0.5f))
            compose.onNodeWithTag("page-1", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun render(
        direction: LayoutDirection = LayoutDirection.Ltr,
        allowPop: Boolean = true,
        fadeOnly: Boolean = false,
        useThemeColor: Boolean = false,
        pageMotion: WorkspacePageMotion = WorkspacePageMotion.Standard,
    ) {
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(back) }
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                MaterialTheme(
                    colorScheme = lightColorScheme(background = Color.White, primary = primary),
                ) {
                    BackHandler { rootBacks++ }
                    val resolvedMotion =
                        if (fadeOnly) WorkspacePageMotion.FadeThrough else pageMotion
                    val parent = if (page > 0) page - 1 else null
                    OkouNavDisplay(
                        backStack = if (parent != null) listOf(parent, page) else listOf(page),
                        modifier =
                            Modifier.size(hostWidth, 320.dp)
                                .background(Color.White)
                                .testTag("host"),
                        transition = { from, to ->
                            WorkspacePageTransition(
                                if (to > from) WorkspacePageDirection.Push
                                else WorkspacePageDirection.Pop,
                                resolvedMotion,
                            )
                        },
                        onBack =
                            if (parent != null) {
                                { if (allowPop) page = parent }
                            } else null,
                    ) { entryPage ->
                        val text = remember { TextFieldState() }
                        val color =
                            when (entryPage) {
                                0 ->
                                    if (useThemeColor) MaterialTheme.colorScheme.primary
                                    else Color.Red
                                1 -> Color.Blue
                                else -> Color.Green
                            }
                        Box(
                            Modifier.fillMaxSize().background(color).testTag("page-$entryPage"),
                        ) {
                            BasicTextField(
                                text,
                                Modifier.align(Alignment.TopCenter).testTag("editor-$entryPage"),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun navigate(to: Int) {
        compose.runOnIdle { page = to }
        compose.onNodeWithTag("page-$to").assertIsDisplayed()
    }

    private fun drag(edge: Int = NavigationEvent.EDGE_LEFT, progress: Float = 0.9f) {
        compose.runOnIdle {
            back.backStarted(NavigationEvent(swipeEdge = edge, progress = 0f))
            back.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
        }
        if (!compose.mainClock.autoAdvance) compose.mainClock.advanceTimeBy(64)
        compose.waitForIdle()
    }

    private fun awaitLivePage(index: Int) {
        repeat(5) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            if (compose.onAllNodesWithTag("page-$index").fetchSemanticsNodes().isNotEmpty()) return
        }
        error("Page $index did not become live after Back")
    }

    private fun pixel(x: Float): Color {
        val frame = compose.onNodeWithTag("host").captureToImage().toPixelMap()
        return frame[(frame.width * x).toInt(), frame.height / 2]
    }

    private fun assertRed(color: Color) {
        assertTrue("Expected the red preview, saw $color", isRed(color))
    }

    private fun isRed(color: Color): Boolean =
        color.red > 0.75f && color.green < 0.1f && color.blue < 0.1f

    private fun awaitPixel(x: Float, matches: (Color) -> Boolean): Color {
        repeat(5) {
            val color = pixel(x)
            if (matches(color)) return color
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        val color = pixel(x)
        assertTrue("Expected the transition at $x, saw $color", matches(color))
        return color
    }
}

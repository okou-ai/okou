package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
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
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouNavDisplayMotionTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor
                get() = scale.floatValue
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    private val backInput = DirectNavigationEventInput()
    private var backStack by mutableStateOf(listOf(0))
    private var containerWidth by mutableStateOf(300.dp)

    @Test
    fun standardPushAndPopUseFixed30DpTravelAcrossContainerWidths() {
        render()
        compose.onNodeWithTag("motion-page-0").assertIsDisplayed()

        fun measureInitialPushOffset(): Float {
            val initialLeft = unclippedBounds("motion-page-0").left.value
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle {
                    backStack = listOf(0, 1)
                    Snapshot.sendApplyNotifications()
                }
                compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                    compose.onAllNodesWithTag("motion-page-1").fetchSemanticsNodes().isNotEmpty()
                }
                val enterOffset = unclippedBounds("motion-page-1").left.value - initialLeft
                compose.mainClock.advanceTimeBy(48)
                val exitingOffset =
                    initialLeft -
                        compose
                            .onNodeWithTag("motion-page-0", useUnmergedTree = true)
                            .getUnclippedBoundsInRoot()
                            .left
                            .value
                assertTrue(
                    "Expected exiting page to slide left within 30dp, saw ${exitingOffset}dp",
                    exitingOffset in 1f..30.5f,
                )
                compose.mainClock.advanceTimeBy(300)
                compose.onNodeWithTag("motion-page-1").assertIsDisplayed()
                return enterOffset
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }

        val narrowOffset = measureInitialPushOffset()
        assertTrue(
            "Expected ~30dp standard enter travel at 300dp width, saw ${narrowOffset}dp",
            narrowOffset in 20f..30.5f,
        )

        compose.runOnIdle {
            backStack = listOf(0)
            containerWidth = 400.dp
        }
        compose.onNodeWithTag("motion-page-0").assertIsDisplayed()

        val wideOffset = measureInitialPushOffset()
        assertTrue(
            "Expected fixed ~30dp standard enter travel at 400dp width, saw ${wideOffset}dp",
            wideOffset in 20f..30.5f,
        )
        assertEquals(narrowOffset, wideOffset, 2f)
    }

    @Test
    fun predictiveBackUsesFixed30DpTravelAcrossContainerWidths() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("motion-page-1").assertIsDisplayed()
        val narrowInitial = unclippedBounds("motion-page-1")

        drag(progress = 0.8f, edge = NavigationEvent.EDGE_LEFT)
        val narrowTravel = (unclippedBounds("motion-page-1").left - narrowInitial.left).value
        assertTrue(
            "Expected ~30dp predictive travel at 300dp width, saw ${narrowTravel}dp",
            narrowTravel in 28f..30.5f,
        )
        compose.runOnIdle { backInput.backCancelled() }
        compose.waitForIdle()

        compose.runOnIdle { containerWidth = 400.dp }
        compose.waitForIdle()
        val wideInitial = unclippedBounds("motion-page-1")

        drag(progress = 0.8f, edge = NavigationEvent.EDGE_LEFT)
        val wideTravel = (unclippedBounds("motion-page-1").left - wideInitial.left).value
        assertTrue(
            "Expected fixed ~30dp predictive travel at 400dp width, saw ${wideTravel}dp",
            wideTravel in 28f..30.5f,
        )
        assertEquals(narrowTravel, wideTravel, 1f)
        compose.runOnIdle { backInput.backCancelled() }
        compose.waitForIdle()
    }

    @Test
    fun edgeFreeBackWithProgressSkipsPredictiveDragAndRunsStandardPop() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("motion-page-1").assertIsDisplayed()
        val initial = unclippedBounds("motion-page-1")

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backInput.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_NONE))
                backInput.backProgressed(
                    NavigationEvent(swipeEdge = NavigationEvent.EDGE_NONE, progress = 0.5f),
                )
                Snapshot.sendApplyNotifications()
            }
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            assertEquals(initial, unclippedBounds("motion-page-1"))
            compose.onNodeWithTag("motion-page-0", useUnmergedTree = true).assertDoesNotExist()
            val holdFrame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            assertEquals(
                Color.Blue,
                holdFrame[(holdFrame.width * 0.02f).toInt(), holdFrame.height / 2],
            )
            assertEquals(Color.Blue, holdFrame[holdFrame.width / 2, holdFrame.height / 2])

            compose.runOnIdle {
                backInput.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("motion-page-0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(32)
            val popFrame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            val leftEdge = popFrame[(popFrame.width * 0.02f).toInt(), popFrame.height / 2]
            assertTrue(
                "Expected standard pop delayed enter instead of red underlay, saw $leftEdge",
                leftEdge.green > 0.5f || leftEdge.blue > 0.5f,
            )
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("motion-page-0").assertIsDisplayed()
            compose.onNodeWithTag("motion-page-1", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun unclippedBounds(tag: String) =
        compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun render() {
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                Box(Modifier.size(containerWidth, 240.dp).testTag("motion-container")) {
                    OkouNavDisplay(
                        backStack = backStack,
                        modifier = Modifier.fillMaxSize(),
                        onBack =
                            if (backStack.size > 1) {
                                { backStack = backStack.dropLast(1) }
                            } else {
                                null
                            },
                        transition = { from, to ->
                            WorkspacePageTransition(
                                if (to > from) WorkspacePageDirection.Push
                                else WorkspacePageDirection.Pop,
                            )
                        },
                    ) { page ->
                        Box(
                            Modifier.fillMaxSize()
                                .background(if (page == 0) Color.Red else Color.Blue)
                                .testTag("motion-page-$page"),
                        ) {
                            Text("Page $page")
                        }
                    }
                }
            }
        }
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(backInput) }
    }

    private fun drag(progress: Float, edge: Int = NavigationEvent.EDGE_LEFT) {
        compose.runOnIdle {
            backInput.backStarted(NavigationEvent(swipeEdge = edge))
            backInput.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
        }
        compose.waitForIdle()
    }
}

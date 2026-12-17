package ai.okou.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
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
    private var layoutDirection by mutableStateOf(LayoutDirection.Ltr)
    private var hostTick by mutableIntStateOf(0)

    @Test
    fun standardPushAndPopSlideFullWidthWithUnderlayParallaxAndScrimAcrossWidths() {
        render()
        compose.onNodeWithTag("motion-page-0").assertIsDisplayed()

        fun measurePushTravel(widthDp: Float): Pair<Float, Float> {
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
                val initialEnterOffset = unclippedBounds("motion-page-1").left.value - initialLeft
                compose.mainClock.advanceTimeBy(48)
                val exitingParallax =
                    initialLeft -
                        compose
                            .onNodeWithTag("motion-page-0", useUnmergedTree = true)
                            .getUnclippedBoundsInRoot()
                            .left
                            .value
                val frame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
                val underlayPixel = frame[(frame.width * 0.02f).toInt(), frame.height / 2]
                val topPixel = frame[(frame.width * 0.95f).toInt(), frame.height / 2]
                assertTrue(
                    "Expected dimmed red underlay during push, saw $underlayPixel",
                    underlayPixel.red in 0.8f..0.99f && underlayPixel.blue < 0.05f,
                )
                assertEquals(Color.Blue, topPixel)
                assertTrue(
                    "Expected underlay parallax within 25% of ${widthDp}dp, " +
                        "saw ${exitingParallax}dp",
                    exitingParallax in (widthDp * 0.05f)..(widthDp * 0.255f),
                )
                compose.mainClock.advanceTimeBy(300)
                compose.onNodeWithTag("motion-page-1").assertIsDisplayed()
                return initialEnterOffset to exitingParallax
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }

        fun measurePopParallax(widthDp: Float): Float {
            // Symmetric standard pop slides opaque page 1 right while returning page 0 from -25%
            // to 0.
            val settledLeft = unclippedBounds("motion-page-1").left.value
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle {
                    backStack = listOf(0)
                    Snapshot.sendApplyNotifications()
                }
                compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                    compose.onAllNodesWithTag("motion-page-0").fetchSemanticsNodes().isNotEmpty()
                }
                val initialUnderlayOffset =
                    settledLeft - unclippedBounds("motion-page-0").left.value
                assertTrue(
                    "Expected returning underlay to start near 25% of ${widthDp}dp during pop, " +
                        "saw ${initialUnderlayOffset}dp",
                    initialUnderlayOffset in (widthDp * 0.15f)..(widthDp * 0.255f),
                )
                compose.mainClock.advanceTimeBy(48)
                val exitingTopOffset =
                    compose
                        .onNodeWithTag("motion-page-1", useUnmergedTree = true)
                        .getUnclippedBoundsInRoot()
                        .left
                        .value - settledLeft
                val returningUnderlayShift =
                    settledLeft - unclippedBounds("motion-page-0").left.value
                assertTrue(
                    "Expected opaque exiting page 1 to slide far right during pop, " +
                        "saw ${exitingTopOffset}dp",
                    exitingTopOffset > 100f,
                )
                assertTrue(
                    "Expected returning underlay to parallax within 25% of ${widthDp}dp toward " +
                        "rest during pop, saw ${returningUnderlayShift}dp " +
                        "(initial=${initialUnderlayOffset}dp)",
                    returningUnderlayShift in 5f..(widthDp * 0.255f) &&
                        returningUnderlayShift < initialUnderlayOffset,
                )
                val frame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
                assertTrue(
                    "Expected dimmed red underlay at left edge during pop",
                    frame[(frame.width * 0.02f).toInt(), frame.height / 2].red in 0.8f..0.99f,
                )
                assertEquals(Color.Blue, frame[(frame.width * 0.95f).toInt(), frame.height / 2])
                compose.mainClock.advanceTimeBy(300)
                assertEquals(settledLeft, unclippedBounds("motion-page-0").left.value, 0.5f)
                return returningUnderlayShift
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }

        val (narrowEnter, narrowPushParallax) = measurePushTravel(300f)
        assertTrue(
            "Expected full-width push start near 300dp, saw ${narrowEnter}dp",
            narrowEnter in 220f..301f,
        )
        val narrowPopParallax = measurePopParallax(300f)

        compose.runOnIdle { containerWidth = 400.dp }
        compose.onNodeWithTag("motion-page-0").assertIsDisplayed()

        val (wideEnter, widePushParallax) = measurePushTravel(400f)
        assertTrue(
            "Expected wider container to scale full-width push travel (400dp vs 300dp), " +
                "saw narrow=${narrowEnter}dp wide=${wideEnter}dp",
            wideEnter > narrowEnter + 60f,
        )
        assertTrue(
            "Expected wider container to scale 25% push underlay parallax, " +
                "saw narrow=${narrowPushParallax}dp wide=${widePushParallax}dp",
            widePushParallax > narrowPushParallax + 5f,
        )
        val widePopParallax = measurePopParallax(400f)
        assertTrue(
            "Expected wider container to scale 25% pop underlay parallax, " +
                "saw narrow=${narrowPopParallax}dp wide=${widePopParallax}dp",
            widePopParallax > narrowPopParallax + 2f,
        )
    }

    @Test
    fun predictiveBackSlidesFullWidthWithUnderlayParallaxAndScrimAcrossWidths() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("motion-page-1").assertIsDisplayed()
        val narrowInitial = unclippedBounds("motion-page-1")

        drag(progress = 0.2f, edge = NavigationEvent.EDGE_LEFT)
        val narrowUnderlayAt02 =
            compose
                .onNodeWithTag("motion-page-0", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
                .left
                .value
        assertEquals(60f, narrowInitial.left.value - narrowUnderlayAt02, 2f)
        compose.runOnIdle {
            backInput.backProgressed(
                NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.5f),
            )
        }
        compose.waitForIdle()
        val narrowTravel = (unclippedBounds("motion-page-1").left - narrowInitial.left).value
        val narrowUnderlayAt05 =
            compose
                .onNodeWithTag("motion-page-0", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
                .left
                .value
        val narrowUnderlayShift = narrowInitial.left.value - narrowUnderlayAt05
        assertEquals(150f, narrowTravel, 2f)
        assertEquals(37.5f, narrowUnderlayShift, 2f)
        assertTrue(
            "Expected EDGE_LEFT underlay to move right toward rest as progress increases " +
                "(at0.2=$narrowUnderlayAt02, at0.5=$narrowUnderlayAt05)",
            narrowUnderlayAt05 > narrowUnderlayAt02 + 15f,
        )
        val narrowFrame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
        val narrowUnderlay =
            narrowFrame[(narrowFrame.width * 0.02f).toInt(), narrowFrame.height / 2]
        assertTrue(
            "Expected 6% scrim on red underlay at 0.5 progress, saw $narrowUnderlay",
            narrowUnderlay.red in 0.88f..0.97f && narrowUnderlay.blue < 0.05f,
        )
        assertEquals(
            Color.Blue,
            narrowFrame[(narrowFrame.width * 0.75f).toInt(), narrowFrame.height / 2],
        )
        compose.runOnIdle { backInput.backCancelled() }
        compose.waitForIdle()

        compose.runOnIdle { containerWidth = 400.dp }
        compose.waitForIdle()
        val wideInitial = unclippedBounds("motion-page-1")

        drag(progress = 0.5f, edge = NavigationEvent.EDGE_LEFT)
        val wideTravel = (unclippedBounds("motion-page-1").left - wideInitial.left).value
        val wideUnderlayShift =
            (wideInitial.left -
                    compose
                        .onNodeWithTag("motion-page-0", useUnmergedTree = true)
                        .getUnclippedBoundsInRoot()
                        .left)
                .value
        assertEquals(200f, wideTravel, 2f)
        assertEquals(50f, wideUnderlayShift, 2f)
        compose.runOnIdle { backInput.backCancelled() }
        compose.waitForIdle()
    }

    @Test
    fun predictiveBackFromRightEdgeSlidesLeftWithMirroredUnderlayParallax() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("motion-page-1").assertIsDisplayed()
        val initial = unclippedBounds("motion-page-1")

        drag(progress = 0.2f, edge = NavigationEvent.EDGE_RIGHT)
        val underlayAt02 =
            compose
                .onNodeWithTag("motion-page-0", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
                .left
                .value
        assertEquals(60f, underlayAt02 - initial.left.value, 2f)
        compose.runOnIdle {
            backInput.backProgressed(
                NavigationEvent(swipeEdge = NavigationEvent.EDGE_RIGHT, progress = 0.5f),
            )
        }
        compose.waitForIdle()
        val topShiftLeft = (initial.left - unclippedBounds("motion-page-1").left).value
        val underlayAt05 =
            compose
                .onNodeWithTag("motion-page-0", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
                .left
                .value
        val underlayShiftRight = underlayAt05 - initial.left.value
        assertEquals(150f, topShiftLeft, 2f)
        assertEquals(37.5f, underlayShiftRight, 2f)
        assertTrue(
            "Expected EDGE_RIGHT underlay to move left toward rest as progress increases " +
                "(at0.2=$underlayAt02, at0.5=$underlayAt05)",
            underlayAt05 < underlayAt02 - 15f,
        )
        val frame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
        assertEquals(Color.Blue, frame[(frame.width * 0.25f).toInt(), frame.height / 2])
        val rightEdge = frame[(frame.width * 0.98f).toInt(), frame.height / 2]
        assertTrue(
            "Expected dimmed red underlay on right edge during EDGE_RIGHT drag, saw $rightEdge",
            rightEdge.red in 0.88f..0.97f && rightEdge.blue < 0.05f,
        )

        compose.runOnIdle { backInput.backCompleted() }
        compose.waitForIdle()
        assertEquals(initial, unclippedBounds("motion-page-0"))
        val settled = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
        assertEquals(Color.Red, settled[settled.width / 2, settled.height / 2])
    }

    @Test
    fun rtlMirrorsStandardSlideOverPushAndPopDirections() {
        layoutDirection = LayoutDirection.Rtl
        render()
        compose.onNodeWithTag("motion-page-0").assertIsDisplayed()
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
            compose.mainClock.advanceTimeBy(48)
            val pushTopLeft = unclippedBounds("motion-page-1").left.value
            val pushUnderlayLeft =
                compose
                    .onNodeWithTag("motion-page-0", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
                    .left
                    .value
            assertTrue(
                "Expected RTL push to enter from left of $initialLeft, saw $pushTopLeft",
                pushTopLeft < initialLeft - 20f,
            )
            assertTrue(
                "Expected RTL underlay to parallax right of $initialLeft, saw $pushUnderlayLeft",
                pushUnderlayLeft > initialLeft + 10f,
            )
            compose.mainClock.advanceTimeBy(300)
            assertEquals(initialLeft, unclippedBounds("motion-page-1").left.value, 0.5f)

            compose.runOnIdle {
                backStack = listOf(0)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("motion-page-0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(48)
            val popTopLeft =
                compose
                    .onNodeWithTag("motion-page-1", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
                    .left
                    .value
            val popUnderlayLeft = unclippedBounds("motion-page-0").left.value
            assertTrue(
                "Expected RTL pop to exit left of $initialLeft, saw $popTopLeft",
                popTopLeft < initialLeft - 100f,
            )
            assertTrue(
                "Expected RTL returning underlay to parallax from right of $initialLeft within " +
                    "25%, saw $popUnderlayLeft",
                (popUnderlayLeft - initialLeft) in 5f..75.5f,
            )
            compose.mainClock.advanceTimeBy(300)
            assertEquals(initialLeft, unclippedBounds("motion-page-0").left.value, 0.5f)
        } finally {
            compose.mainClock.autoAdvance = true
        }

        // Physical predictive-back swipe edges still drive opposite underlay parallax directions
        // in RTL (EDGE_LEFT moves right from -25%, EDGE_RIGHT moves left from +25%).
        backStack = listOf(0, 1)
        compose.onNodeWithTag("motion-page-1").assertIsDisplayed()
        drag(progress = 0.5f, edge = NavigationEvent.EDGE_LEFT)
        val rtlLeftEdgeUnderlayShift =
            initialLeft -
                compose
                    .onNodeWithTag("motion-page-0", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
                    .left
                    .value
        assertEquals(37.5f, rtlLeftEdgeUnderlayShift, 2f)
        compose.runOnIdle { backInput.backCancelled() }
        compose.waitForIdle()

        drag(progress = 0.5f, edge = NavigationEvent.EDGE_RIGHT)
        val rtlRightEdgeUnderlayShift =
            compose
                .onNodeWithTag("motion-page-0", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
                .left
                .value - initialLeft
        assertEquals(37.5f, rtlRightEdgeUnderlayShift, 2f)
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
            val exitingLeft =
                compose
                    .onNodeWithTag("motion-page-1", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
                    .left
            val returningLeft = unclippedBounds("motion-page-0").left
            assertTrue(
                "Expected EDGE_NONE release to run standard slide-over pop past 25% width, " +
                    "saw ${exitingLeft - initial.left}",
                (exitingLeft - initial.left) > containerWidth * 0.25f,
            )
            assertTrue(
                "Expected returning underlay to parallax from left of ${initial.left} within " +
                    "25%, saw $returningLeft",
                (initial.left - returningLeft).value in 5f..75.5f,
            )
            val popFrame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            val leftEdge = popFrame[(popFrame.width * 0.02f).toInt(), popFrame.height / 2]
            assertTrue(
                "Expected dimmed red underlay at left edge during standard pop, saw $leftEdge",
                leftEdge.red in 0.75f..0.99f && leftEdge.blue < 0.05f,
            )
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("motion-page-0").assertIsDisplayed()
            compose.onNodeWithTag("motion-page-1", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun leadingEdgeShadowDarkensAdjacentUnderlayDuringDragAndClearsAtRest() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("motion-page-1").assertIsDisplayed()

        drag(progress = 0.5f, edge = NavigationEvent.EDGE_LEFT)
        val draggedFrame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
        val midY = draggedFrame.height / 2
        val farUnderlay = draggedFrame[(draggedFrame.width * 0.05f).toInt(), midY]
        val adjacentShadow = draggedFrame[(draggedFrame.width * 0.5f).toInt() - 2, midY]
        assertTrue(
            "Expected leading-edge shadow next to top page to darken underlay beyond scrim " +
                "(far=$farUnderlay, adjacent=$adjacentShadow)",
            adjacentShadow.red < farUnderlay.red - 0.02f && adjacentShadow.blue < 0.05f,
        )

        compose.runOnIdle { backInput.backCompleted() }
        compose.waitForIdle()
        val settled = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
        assertEquals(Color.Red, settled[settled.width / 2, midY])
    }

    @Test
    fun nonPrefixStandardPopSlidesReturningPageFullWidthOverParallaxedUnderlay() {
        backStack = listOf(1, 2)
        render()
        compose.onNodeWithTag("motion-page-2").assertIsDisplayed()
        val initialLeft = unclippedBounds("motion-page-2").left.value

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backStack = listOf(0, 1)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("motion-page-1").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(48)
            val enteringLeft = unclippedBounds("motion-page-1").left.value
            val exitingUnderlayLeft =
                compose
                    .onNodeWithTag("motion-page-2", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
                    .left
                    .value
            assertTrue(
                "Expected non-prefix standard pop to slide returning page from left of " +
                    "$initialLeft, saw $enteringLeft",
                enteringLeft < initialLeft - 20f,
            )
            assertTrue(
                "Expected departing underlay to parallax right of $initialLeft within 25%, " +
                    "saw $exitingUnderlayLeft",
                (exitingUnderlayLeft - initialLeft) in 5f..75.5f,
            )
            val frame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            val midY = frame.height / 2
            assertEquals(Color.Blue, frame[(frame.width * 0.05f).toInt(), midY])
            val rightUnderlay = frame[(frame.width * 0.95f).toInt(), midY]
            assertTrue(
                "Expected dimmed green exiting underlay on right during non-prefix pop, " +
                    "saw $rightUnderlay",
                rightUnderlay.green in 0.8f..0.99f && rightUnderlay.blue < 0.05f,
            )
            compose.mainClock.advanceTimeBy(300)
            assertEquals(initialLeft, unclippedBounds("motion-page-1").left.value, 0.5f)
            val settled = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            assertEquals(Color.Blue, settled[settled.width / 2, midY])
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun standardPopKeepsSlideOverGeometryWhenHostRecomposesMidTransition() {
        backStack = listOf(0, 1)
        render()
        compose.onNodeWithTag("motion-page-1").assertIsDisplayed()
        val settledLeft = unclippedBounds("motion-page-1").left.value

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backStack = listOf(0)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("motion-page-0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(16)
            // Recompose OkouNavDisplay with an unchanged back stack mid-pop; NavDisplay's own
            // isPop flag flips to false on recomposition, so slide-over direction and z-order must
            // stay locked to the active pop rather than inverting into a full-width enter.
            compose.runOnIdle {
                hostTick++
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(48)
            val exitingTopOffset =
                compose
                    .onNodeWithTag("motion-page-1", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
                    .left
                    .value - settledLeft
            val returningUnderlayShift = settledLeft - unclippedBounds("motion-page-0").left.value
            assertTrue(
                "Expected exiting top page to keep sliding right past 25% after host " +
                    "recomposition, saw ${exitingTopOffset}dp",
                exitingTopOffset > 75f,
            )
            assertTrue(
                "Expected returning underlay to stay within 25% parallax after host " +
                    "recomposition, saw ${returningUnderlayShift}dp",
                returningUnderlayShift in 1f..75.5f,
            )
            val frame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            val midY = frame.height / 2
            val leftUnderlay = frame[(frame.width * 0.02f).toInt(), midY]
            assertTrue(
                "Expected dimmed red underlay at left edge after host recomposition, " +
                    "saw $leftUnderlay",
                leftUnderlay.red in 0.8f..0.99f && leftUnderlay.blue < 0.05f,
            )
            assertEquals(Color.Blue, frame[(frame.width * 0.95f).toInt(), midY])
            compose.mainClock.advanceTimeBy(300)
            assertEquals(settledLeft, unclippedBounds("motion-page-0").left.value, 0.5f)
            val settled = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            assertEquals(Color.Red, settled[settled.width / 2, midY])
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun popInterruptingNonPrefixPopSuppressesSupersededUnderlay() {
        backStack = listOf(1, 2)
        render()
        compose.onNodeWithTag("motion-page-2").assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        try {
            // Non-prefix pop [1, 2] -> [0, 1] places page 1 above page 2, leaving page 2 as an
            // opaque parallaxing underlay.
            compose.runOnIdle {
                backStack = listOf(0, 1)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("motion-page-1").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(48)

            // Interrupt with prefix pop [0, 1] -> [0]; page 0 sits below page 2 in NavDisplay's
            // z-order, so superseded page 2 must stay suppressed instead of painting over page 0.
            compose.runOnIdle {
                backStack = listOf(0)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("motion-page-0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(64)
            val midFrame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            val midY = midFrame.height / 2
            val leftMid = midFrame[(midFrame.width * 0.35f).toInt(), midY]
            assertTrue(
                "Expected red page 0 under exiting blue page 1 without green page 2 ghost, " +
                    "saw $leftMid",
                leftMid.red > 0.75f && leftMid.green < 0.05f && leftMid.blue < 0.05f,
            )
            assertEquals(Color.Blue, midFrame[(midFrame.width * 0.95f).toInt(), midY])

            compose.mainClock.advanceTimeBy(256)
            val endFrame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            assertEquals(Color.Red, endFrame[endFrame.width / 2, midY])
            assertEquals(Color.Red, endFrame[(endFrame.width * 0.95f).toInt(), midY])
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun secondPopDuringPredictiveCommitSuppressesInterruptedTopPage() {
        backStack = listOf(0, 1, 2)
        render()
        compose.onNodeWithTag("motion-page-2").assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backInput.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
                backInput.backProgressed(
                    NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.5f),
                )
                Snapshot.sendApplyNotifications()
            }
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            compose.runOnIdle {
                backInput.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()

            // Trigger a second pop before page 2 finishes its predictive commit; page 2 uses
            // ExitTransition.None and must not snap back to x = 0 over page 1 and page 0.
            compose.runOnIdle {
                backStack = listOf(0)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("motion-page-0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(64)
            val midFrame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            val midY = midFrame.height / 2
            val leftMid = midFrame[(midFrame.width * 0.35f).toInt(), midY]
            assertTrue(
                "Expected red page 0 without green predictive page 2 snapping back, saw $leftMid",
                leftMid.red > 0.75f && leftMid.green < 0.05f && leftMid.blue < 0.05f,
            )
            assertEquals(Color.Blue, midFrame[(midFrame.width * 0.95f).toInt(), midY])

            compose.mainClock.advanceTimeBy(256)
            val endFrame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            assertEquals(Color.Red, endFrame[endFrame.width / 2, midY])
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reducedMotionDuringPredictiveDragClearsStaleSlideOffset() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("motion-page-1").assertIsDisplayed()
        val initial = unclippedBounds("motion-page-1")

        val dragEdges = listOf(NavigationEvent.EDGE_LEFT to 1f, NavigationEvent.EDGE_RIGHT to -1f)
        for ((edge, expectedSign) in dragEdges) {
            drag(progress = 0.6f, edge = edge)
            assertEquals(
                "Expected dragged left for edge=$edge",
                initial.left.value + containerWidth.value * 0.6f * expectedSign,
                unclippedBounds("motion-page-1").left.value,
                2f,
            )

            compose.runOnIdle {
                scale.floatValue = 0f
                Snapshot.sendApplyNotifications()
            }
            compose.waitForIdle()

            val page1 = compose.onNodeWithTag("motion-page-1")
            val resetUnclippedLeft = page1.getUnclippedBoundsInRoot().left
            val resetBoundsLeft =
                with(compose.density) { page1.fetchSemanticsNode().boundsInRoot.left.toDp() }
            assertEquals(
                "Expected unclipped left to return to ${initial.left} after edge=$edge reduced " +
                    "motion",
                initial.left.value,
                resetUnclippedLeft.value,
                0.5f,
            )
            assertEquals(
                "Expected unclipped left to match boundsInRoot left after edge=$edge reduced " +
                    "motion",
                resetBoundsLeft.value,
                resetUnclippedLeft.value,
                0.5f,
            )
            val frame = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            assertEquals(Color.Blue, frame[(frame.width * 0.1f).toInt(), frame.height / 2])
            assertEquals(Color.Blue, frame[frame.width / 2, frame.height / 2])

            compose.runOnIdle {
                backInput.backCancelled()
                Snapshot.sendApplyNotifications()
            }
            compose.waitForIdle()
            compose.runOnIdle {
                scale.floatValue = 1f
                Snapshot.sendApplyNotifications()
            }
            compose.waitForIdle()
            assertEquals(
                "Expected restored motion after edge=$edge abort to keep page 1 at " +
                    "${initial.left}",
                initial.left.value,
                unclippedBounds("motion-page-1").left.value,
                0.5f,
            )
            val restored = compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()
            assertEquals(Color.Blue, restored[restored.width / 2, restored.height / 2])
        }
    }

    private fun unclippedBounds(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun render() {
        compose.setContent {
            val tick = hostTick
            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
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
                            val color =
                                when (page) {
                                    0 -> Color.Red
                                    1 -> Color.Blue
                                    else -> Color.Green
                                }
                            Box(
                                Modifier.fillMaxSize()
                                    .background(color)
                                    .testTag("motion-page-$page"),
                            ) {
                                Text("Page $page #$tick")
                            }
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

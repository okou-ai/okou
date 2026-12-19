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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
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
        pageNode(0).assertIsDisplayed()

        fun measurePushTravel(widthDp: Float): Pair<Float, Float> {
            val initialLeft = pageLeft(0)
            return withManualClock {
                navigateAndAwait(0, 1)
                val initialEnterOffset = pageLeft(1) - initialLeft
                compose.mainClock.advanceTimeBy(48)
                val exitingParallax = initialLeft - pageLeft(0, unmerged = true)
                val frame = captureContainer()
                val underlayPixel = frame.midPixel(0.02f)
                assertTrue(
                    "Expected dimmed red underlay during push, saw $underlayPixel",
                    underlayPixel.red in 0.8f..0.99f && underlayPixel.blue < 0.05f,
                )
                assertEquals(Color.Blue, frame.midPixel(0.95f))
                assertTrue(
                    "Expected underlay parallax within 25% of ${widthDp}dp, " +
                        "saw ${exitingParallax}dp",
                    exitingParallax in (widthDp * 0.05f)..(widthDp * 0.255f),
                )
                compose.mainClock.advanceTimeBy(300)
                pageNode(1).assertIsDisplayed()
                initialEnterOffset to exitingParallax
            }
        }

        fun measurePopParallax(widthDp: Float): Float {
            // Symmetric standard pop slides opaque page 1 right while returning page 0 from -25%
            // to 0.
            val settledLeft = pageLeft(1)
            return withManualClock {
                navigateAndAwait(0)
                val initialUnderlayOffset = settledLeft - pageLeft(0)
                assertTrue(
                    "Expected returning underlay to start near 25% of ${widthDp}dp during pop, " +
                        "saw ${initialUnderlayOffset}dp",
                    initialUnderlayOffset in (widthDp * 0.15f)..(widthDp * 0.255f),
                )
                compose.mainClock.advanceTimeBy(48)
                val exitingTopOffset = pageLeft(1, unmerged = true) - settledLeft
                val returningUnderlayShift = settledLeft - pageLeft(0)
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
                val frame = captureContainer()
                assertTrue(
                    "Expected dimmed red underlay at left edge during pop",
                    frame.midPixel(0.02f).red in 0.8f..0.99f,
                )
                assertEquals(Color.Blue, frame.midPixel(0.95f))
                compose.mainClock.advanceTimeBy(300)
                assertEquals(settledLeft, pageLeft(0), 0.5f)
                returningUnderlayShift
            }
        }

        val (narrowEnter, narrowPushParallax) = measurePushTravel(300f)
        assertTrue(
            "Expected full-width push start near 300dp, saw ${narrowEnter}dp",
            narrowEnter in 220f..301f,
        )
        val narrowPopParallax = measurePopParallax(300f)

        compose.runOnIdle { containerWidth = 400.dp }
        pageNode(0).assertIsDisplayed()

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
        renderOnPage1()
        val narrowInitial = pageLeft(1)

        drag(progress = 0.2f, edge = NavigationEvent.EDGE_LEFT)
        val narrowUnderlayAt02 = pageLeft(0, unmerged = true)
        assertEquals(60f, narrowInitial - narrowUnderlayAt02, 2f)
        progressBack(0.5f, NavigationEvent.EDGE_LEFT)
        val narrowTravel = pageLeft(1) - narrowInitial
        val narrowUnderlayAt05 = pageLeft(0, unmerged = true)
        val narrowUnderlayShift = narrowInitial - narrowUnderlayAt05
        assertEquals(150f, narrowTravel, 2f)
        assertEquals(37.5f, narrowUnderlayShift, 2f)
        assertTrue(
            "Expected EDGE_LEFT underlay to move right toward rest as progress increases " +
                "(at0.2=$narrowUnderlayAt02, at0.5=$narrowUnderlayAt05)",
            narrowUnderlayAt05 > narrowUnderlayAt02 + 15f,
        )
        val narrowFrame = captureContainer()
        val narrowUnderlay = narrowFrame.midPixel(0.02f)
        assertTrue(
            "Expected 6% scrim on red underlay at 0.5 progress, saw $narrowUnderlay",
            narrowUnderlay.red in 0.88f..0.97f && narrowUnderlay.blue < 0.05f,
        )
        assertEquals(Color.Blue, narrowFrame.midPixel(0.75f))
        cancelBack()

        compose.runOnIdle { containerWidth = 400.dp }
        compose.waitForIdle()
        val wideInitial = pageLeft(1)

        drag(progress = 0.5f, edge = NavigationEvent.EDGE_LEFT)
        assertEquals(200f, pageLeft(1) - wideInitial, 2f)
        assertEquals(50f, wideInitial - pageLeft(0, unmerged = true), 2f)
        cancelBack()
    }

    @Test
    fun predictiveBackFromRightEdgeSlidesLeftWithMirroredUnderlayParallax() {
        renderOnPage1()
        val initial = unclippedBounds(1)

        drag(progress = 0.2f, edge = NavigationEvent.EDGE_RIGHT)
        val underlayAt02 = pageLeft(0, unmerged = true)
        assertEquals(60f, underlayAt02 - initial.left.value, 2f)
        progressBack(0.5f, NavigationEvent.EDGE_RIGHT)
        val topShiftLeft = initial.left.value - pageLeft(1)
        val underlayAt05 = pageLeft(0, unmerged = true)
        val underlayShiftRight = underlayAt05 - initial.left.value
        assertEquals(150f, topShiftLeft, 2f)
        assertEquals(37.5f, underlayShiftRight, 2f)
        assertTrue(
            "Expected EDGE_RIGHT underlay to move left toward rest as progress increases " +
                "(at0.2=$underlayAt02, at0.5=$underlayAt05)",
            underlayAt05 < underlayAt02 - 15f,
        )
        val frame = captureContainer()
        assertEquals(Color.Blue, frame.midPixel(0.25f))
        val rightEdge = frame.midPixel(0.98f)
        assertTrue(
            "Expected dimmed red underlay on right edge during EDGE_RIGHT drag, saw $rightEdge",
            rightEdge.red in 0.88f..0.97f && rightEdge.blue < 0.05f,
        )

        compose.runOnIdle { backInput.backCompleted() }
        compose.waitForIdle()
        assertEquals(initial, unclippedBounds(0))
        assertEquals(Color.Red, captureContainer().midPixel())
    }

    @Test
    fun rtlMirrorsStandardSlideOverPushAndPopDirections() {
        layoutDirection = LayoutDirection.Rtl
        render()
        pageNode(0).assertIsDisplayed()
        val initialLeft = pageLeft(0)

        withManualClock {
            navigateAndAwait(0, 1)
            compose.mainClock.advanceTimeBy(48)
            val pushTopLeft = pageLeft(1)
            val pushUnderlayLeft = pageLeft(0, unmerged = true)
            assertTrue(
                "Expected RTL push to enter from left of $initialLeft, saw $pushTopLeft",
                pushTopLeft < initialLeft - 20f,
            )
            assertTrue(
                "Expected RTL underlay to parallax right of $initialLeft, saw $pushUnderlayLeft",
                pushUnderlayLeft > initialLeft + 10f,
            )
            compose.mainClock.advanceTimeBy(300)
            assertEquals(initialLeft, pageLeft(1), 0.5f)

            navigateAndAwait(0)
            compose.mainClock.advanceTimeBy(48)
            val popTopLeft = pageLeft(1, unmerged = true)
            val popUnderlayLeft = pageLeft(0)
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
            assertEquals(initialLeft, pageLeft(0), 0.5f)
        }

        // Physical predictive-back swipe edges still drive opposite underlay parallax directions
        // in RTL (EDGE_LEFT moves right from -25%, EDGE_RIGHT moves left from +25%).
        backStack = listOf(0, 1)
        pageNode(1).assertIsDisplayed()
        drag(progress = 0.5f, edge = NavigationEvent.EDGE_LEFT)
        assertEquals(37.5f, initialLeft - pageLeft(0, unmerged = true), 2f)
        cancelBack()

        drag(progress = 0.5f, edge = NavigationEvent.EDGE_RIGHT)
        assertEquals(37.5f, pageLeft(0, unmerged = true) - initialLeft, 2f)
        cancelBack()
    }

    @Test
    fun edgeFreeBackWithProgressSkipsPredictiveDragAndRunsStandardPop() {
        renderOnPage1()
        val initial = unclippedBounds(1)

        withManualClock {
            applyOnIdle { startBackDrag(0.5f, NavigationEvent.EDGE_NONE) }
            advanceFrames(3)
            assertEquals(initial, unclippedBounds(1))
            pageNode(0, unmerged = true).assertDoesNotExist()
            val holdFrame = captureContainer()
            assertEquals(Color.Blue, holdFrame.midPixel(0.02f))
            assertEquals(Color.Blue, holdFrame.midPixel())

            applyOnIdle { backInput.backCompleted() }
            awaitPage(0)
            compose.mainClock.advanceTimeBy(32)
            val exitingLeft = pageNode(1, unmerged = true).getUnclippedBoundsInRoot().left
            val returningLeft = unclippedBounds(0).left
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
            val leftEdge = captureContainer().midPixel(0.02f)
            assertTrue(
                "Expected dimmed red underlay at left edge during standard pop, saw $leftEdge",
                leftEdge.red in 0.75f..0.99f && leftEdge.blue < 0.05f,
            )
            compose.mainClock.advanceTimeBy(300)
            pageNode(0).assertIsDisplayed()
            pageNode(1, unmerged = true).assertDoesNotExist()
        }
    }

    @Test
    fun leadingEdgeShadowDarkensAdjacentUnderlayDuringDragAndClearsAtRest() {
        renderOnPage1()

        drag(progress = 0.5f, edge = NavigationEvent.EDGE_LEFT)
        val draggedFrame = captureContainer()
        val midY = draggedFrame.height / 2
        val farUnderlay = draggedFrame.midPixel(0.05f)
        val adjacentShadow = draggedFrame[(draggedFrame.width * 0.5f).toInt() - 2, midY]
        assertTrue(
            "Expected leading-edge shadow next to top page to darken underlay beyond scrim " +
                "(far=$farUnderlay, adjacent=$adjacentShadow)",
            adjacentShadow.red < farUnderlay.red - 0.02f && adjacentShadow.blue < 0.05f,
        )

        compose.runOnIdle { backInput.backCompleted() }
        compose.waitForIdle()
        assertEquals(Color.Red, captureContainer().midPixel())
    }

    @Test
    fun nonPrefixStandardPopSlidesDepartingPageFullWidthOverParallaxedReturningUnderlay() {
        renderStack(1, 2)
        val initialLeft = pageLeft(2)

        withManualClock {
            navigateAndAwait(0, 1)
            compose.mainClock.advanceTimeBy(48)
            val exitingTopOffset = pageLeft(2, unmerged = true) - initialLeft
            val returningUnderlayShift = initialLeft - pageLeft(1)
            assertTrue(
                "Expected non-prefix standard pop to slide departing top page right past 25% of " +
                    "width, saw ${exitingTopOffset}dp",
                exitingTopOffset > 75f,
            )
            assertTrue(
                "Expected returning underlay to parallax from left of $initialLeft within 25%, " +
                    "saw ${returningUnderlayShift}dp",
                returningUnderlayShift in 5f..75.5f,
            )
            val frame = captureContainer()
            val leftUnderlay = frame.midPixel(0.02f)
            assertTrue(
                "Expected dimmed blue returning underlay on left during non-prefix pop, " +
                    "saw $leftUnderlay",
                leftUnderlay.blue in 0.8f..0.99f && leftUnderlay.green < 0.05f,
            )
            assertEquals(Color.Green, frame.midPixel(0.95f))
            compose.mainClock.advanceTimeBy(300)
            assertEquals(initialLeft, pageLeft(1), 0.5f)
            assertEquals(Color.Blue, captureContainer().midPixel())
        }
    }

    @Test
    fun defaultStackDerivedTransitionPushesPopsAndSnapsNonPrefixInPlace() {
        var stack by mutableStateOf(listOf(0))
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                Box(Modifier.size(300.dp, 240.dp).background(Color.White).testTag("stack-dir")) {
                    OkouNavDisplay(
                        backStack = stack,
                        modifier = Modifier.fillMaxSize(),
                        onBack = if (stack.size > 1) ({ stack = stack.dropLast(1) }) else null,
                    ) { page ->
                        Box(
                            Modifier.fillMaxSize()
                                .background(if (page == 0) Color.Red else Color.Blue)
                                .testTag("stack-dir-page-$page"),
                        ) {
                            Text("Page $page")
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("stack-dir-page-0").assertIsDisplayed()
        assertEquals(WorkspacePageDirection.Push, resolveStackDirection(listOf(0), listOf(0, 1)))
        assertEquals(WorkspacePageDirection.Pop, resolveStackDirection(listOf(0, 1), listOf(0)))
        assertEquals(null, resolveStackDirection(listOf(0), listOf(2)))

        val initialLeft =
            compose.onNodeWithTag("stack-dir-page-0").getUnclippedBoundsInRoot().left.value
        withManualClock {
            // Prefix Push [0] -> [0, 1] animates from right on top of page 0.
            applyOnIdle { stack = listOf(0, 1) }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("stack-dir-page-1").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(48)
            assertTrue(
                compose.onNodeWithTag("stack-dir-page-1").getUnclippedBoundsInRoot().left.value >
                    initialLeft + 20f,
            )
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("stack-dir-page-0", useUnmergedTree = true).assertDoesNotExist()

            // Prefix Pop [0, 1] -> [0] slides page 1 right over parallaxed page 0.
            applyOnIdle { stack = listOf(0) }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("stack-dir-page-0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(48)
            assertTrue(
                compose
                    .onNodeWithTag("stack-dir-page-1", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
                    .left
                    .value > initialLeft + 20f,
            )
            assertTrue(
                compose.onNodeWithTag("stack-dir-page-0").getUnclippedBoundsInRoot().left.value <
                    initialLeft,
            )
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("stack-dir-page-1", useUnmergedTree = true).assertDoesNotExist()

            // Non-prefix replacement [0] -> [2] resolves to null and snaps directly to rest.
            applyOnIdle { stack = listOf(2) }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("stack-dir-page-2").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(
                initialLeft,
                compose.onNodeWithTag("stack-dir-page-2").getUnclippedBoundsInRoot().left.value,
                0.5f,
            )
            compose.onNodeWithTag("stack-dir-page-0", useUnmergedTree = true).assertDoesNotExist()
        }
    }

    @Test
    fun standardPopKeepsSlideOverGeometryWhenHostRecomposesMidTransition() {
        renderStack(0, 1)
        val settledLeft = pageLeft(1)

        withManualClock {
            navigateAndAwait(0)
            compose.mainClock.advanceTimeBy(16)
            // Recompose OkouNavDisplay with an unchanged back stack mid-pop; NavDisplay's own
            // isPop flag flips to false on recomposition, so slide-over direction and z-order must
            // stay locked to the active pop rather than inverting into a full-width enter.
            applyOnIdle { hostTick++ }
            compose.mainClock.advanceTimeBy(48)
            val exitingTopOffset = pageLeft(1, unmerged = true) - settledLeft
            val returningUnderlayShift = settledLeft - pageLeft(0)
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
            val frame = captureContainer()
            val leftUnderlay = frame.midPixel(0.02f)
            assertTrue(
                "Expected dimmed red underlay at left edge after host recomposition, " +
                    "saw $leftUnderlay",
                leftUnderlay.red in 0.8f..0.99f && leftUnderlay.blue < 0.05f,
            )
            assertEquals(Color.Blue, frame.midPixel(0.95f))
            compose.mainClock.advanceTimeBy(300)
            assertEquals(settledLeft, pageLeft(0), 0.5f)
            assertEquals(Color.Red, captureContainer().midPixel())
        }
    }

    @Test
    fun popInterruptingNonPrefixPopSuppressesSupersededUnderlay() {
        renderStack(1, 2)

        withManualClock {
            // Non-prefix pop [1, 2] -> [0, 1] places departing page 2 above returning page 1.
            navigateAndAwait(0, 1)
            compose.mainClock.advanceTimeBy(48)

            // Interrupt with prefix pop [0, 1] -> [0]; page 0 sits below page 1 while superseded
            // page 2 stays suppressed instead of painting over page 1 and page 0.
            navigateAndAwait(0)
            compose.mainClock.advanceTimeBy(64)
            val midFrame = captureContainer()
            val leftMid = midFrame.midPixel(0.35f)
            assertTrue(
                "Expected red page 0 under exiting blue page 1 without green page 2 ghost, " +
                    "saw $leftMid",
                leftMid.red > 0.75f && leftMid.green < 0.05f && leftMid.blue < 0.05f,
            )
            assertEquals(Color.Blue, midFrame.midPixel(0.95f))

            compose.mainClock.advanceTimeBy(256)
            val endFrame = captureContainer()
            assertEquals(Color.Red, endFrame.midPixel())
            assertEquals(Color.Red, endFrame.midPixel(0.95f))
        }
    }

    @Test
    fun supersededAndSnapExitingScenesReleaseSharedSaveableStateHolderKeys() {
        var stack by mutableStateOf(listOf(0))
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                val holder = rememberSaveableStateHolder()
                Box(Modifier.size(300.dp, 240.dp)) {
                    OkouNavDisplay(
                        backStack = stack,
                        modifier = Modifier.fillMaxSize(),
                        transition = { from, to, stackDirection ->
                            if (from % 2 == 0 && to % 2 == 0) null
                            else stackDirection?.let(::WorkspacePageTransition)
                        },
                    ) { page ->
                        val sharedKey = if (page % 2 == 0) "shared-even" else "page-$page"
                        holder.SaveableStateProvider(sharedKey) {
                            Box(Modifier.fillMaxSize().testTag("shared-page-$page")) {
                                Text("Page $page")
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("shared-page-0").assertIsDisplayed()

        withManualClock {
            // Rapidly advance 0 -> 1 -> 2 -> 3 without letting AnimatedContent settle so page 0
            // (superseded) and page 2 (actively exiting to 3) share the same SaveableStateHolder
            // key without colliding.
            applyOnIdle { stack = listOf(0, 1) }
            compose.mainClock.advanceTimeBy(32)
            applyOnIdle { stack = listOf(0, 1, 2) }
            compose.mainClock.advanceTimeBy(32)
            applyOnIdle { stack = listOf(0, 1, 2, 3) }
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithTag("shared-page-3").assertIsDisplayed()
            compose.onNodeWithTag("shared-page-2", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("shared-page-0", useUnmergedTree = true).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("shared-page-3").assertIsDisplayed()
            compose.onNodeWithTag("shared-page-2", useUnmergedTree = true).assertDoesNotExist()

            // Return to settled page 2, then snap directly from 2 -> 0 (null transition) while
            // both routes share the same SaveableStateHolder key.
            applyOnIdle { stack = listOf(0, 1, 2) }
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("shared-page-2").assertIsDisplayed()

            applyOnIdle { stack = listOf(0) }
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithTag("shared-page-0").assertIsDisplayed()
            compose.onNodeWithTag("shared-page-2", useUnmergedTree = true).assertDoesNotExist()
        }
    }

    @Test
    fun secondPopDuringPredictiveCommitSuppressesInterruptedTopPage() {
        renderStack(0, 1, 2)

        withManualClock {
            applyOnIdle { startBackDrag(0.5f) }
            advanceFrames(3)
            applyOnIdle { backInput.backCompleted() }
            advanceFrames(1)

            // Trigger a second pop before page 2 finishes its predictive commit; page 2 uses
            // ExitTransition.None and must not snap back to x = 0 over page 1 and page 0.
            navigateAndAwait(0)
            compose.mainClock.advanceTimeBy(64)
            val midFrame = captureContainer()
            val leftMid = midFrame.midPixel(0.35f)
            assertTrue(
                "Expected red page 0 without green predictive page 2 snapping back, saw $leftMid",
                leftMid.red > 0.75f && leftMid.green < 0.05f && leftMid.blue < 0.05f,
            )
            assertEquals(Color.Blue, midFrame.midPixel(0.95f))

            compose.mainClock.advanceTimeBy(256)
            assertEquals(Color.Red, captureContainer().midPixel())
        }
    }

    @Test
    fun reducedMotionDuringPredictiveDragClearsStaleSlideOffset() {
        renderOnPage1()
        val initial = unclippedBounds(1)

        val dragEdges = listOf(NavigationEvent.EDGE_LEFT to 1f, NavigationEvent.EDGE_RIGHT to -1f)
        for ((edge, expectedSign) in dragEdges) {
            drag(progress = 0.6f, edge = edge)
            assertEquals(
                "Expected dragged left for edge=$edge",
                initial.left.value + containerWidth.value * 0.6f * expectedSign,
                pageLeft(1),
                2f,
            )

            applyOnIdle { scale.floatValue = 0f }
            compose.waitForIdle()

            val page1 = pageNode(1)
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
            val frame = captureContainer()
            assertEquals(Color.Blue, frame.midPixel(0.1f))
            assertEquals(Color.Blue, frame.midPixel())

            applyOnIdle { backInput.backCancelled() }
            compose.waitForIdle()
            applyOnIdle { scale.floatValue = 1f }
            compose.waitForIdle()
            assertEquals(
                "Expected restored motion after edge=$edge abort to keep page 1 at " +
                    "${initial.left}",
                initial.left.value,
                pageLeft(1),
                0.5f,
            )
            assertEquals(Color.Blue, captureContainer().midPixel())
        }
    }

    private fun pageNode(page: Int, unmerged: Boolean = false) =
        compose.onNodeWithTag("motion-page-$page", useUnmergedTree = unmerged)

    private fun unclippedBounds(page: Int) = pageNode(page).getUnclippedBoundsInRoot()

    private fun pageLeft(page: Int, unmerged: Boolean = false) =
        pageNode(page, unmerged).getUnclippedBoundsInRoot().left.value

    private fun captureContainer() =
        compose.onNodeWithTag("motion-container").captureToImage().toPixelMap()

    private fun PixelMap.midPixel(xFraction: Float = 0.5f) =
        this[(width * xFraction).toInt(), height / 2]

    private fun <T> withManualClock(block: () -> T): T {
        compose.mainClock.autoAdvance = false
        return try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun applyOnIdle(block: () -> Unit) = compose.runOnIdle {
        block()
        Snapshot.sendApplyNotifications()
    }

    private fun awaitPage(page: Int) {
        compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
            compose.onAllNodesWithTag("motion-page-$page").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun navigateAndAwait(vararg pages: Int) {
        applyOnIdle { backStack = pages.toList() }
        awaitPage(pages.last())
    }

    private fun advanceFrames(count: Int) {
        repeat(count) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
    }

    private fun renderOnPage1() {
        render()
        backStack = listOf(0, 1)
        pageNode(1).assertIsDisplayed()
    }

    private fun renderStack(vararg pages: Int) {
        backStack = pages.toList()
        render()
        pageNode(pages.last()).assertIsDisplayed()
    }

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
                            transition = { from, to, stackDirection ->
                                WorkspacePageTransition(
                                    stackDirection
                                        ?: if (to > from) WorkspacePageDirection.Push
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

    private fun startBackDrag(progress: Float, edge: Int = NavigationEvent.EDGE_LEFT) {
        backInput.backStarted(NavigationEvent(swipeEdge = edge))
        backInput.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
    }

    private fun drag(progress: Float, edge: Int = NavigationEvent.EDGE_LEFT) {
        compose.runOnIdle { startBackDrag(progress, edge) }
        compose.waitForIdle()
    }

    private fun progressBack(progress: Float, edge: Int) {
        compose.runOnIdle {
            backInput.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
        }
        compose.waitForIdle()
    }

    private fun cancelBack() {
        compose.runOnIdle { backInput.backCancelled() }
        compose.waitForIdle()
    }
}

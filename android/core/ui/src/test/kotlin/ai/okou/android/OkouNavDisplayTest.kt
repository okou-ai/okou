package ai.okou.android

import android.graphics.Insets
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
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
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouNavDisplayTest {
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
    private var containerHeight by mutableStateOf(240.dp)
    private var label by mutableStateOf("Initial")
    private var pauseOnDrag by mutableStateOf(false)
    private var allowBack by mutableStateOf(true)
    private var outerBacks = 0
    private val lifecycles = mutableMapOf<Int, Lifecycle.State>()
    private val interactiveByPage = mutableMapOf<Int, Boolean>()
    private val firstCompositionResumed = mutableMapOf<Int, Boolean>()
    private val firstCompositionLifecycle = mutableMapOf<Int, Lifecycle.State>()
    private val clicksByPage = mutableMapOf<Int, Int>()
    private val drawsByPage = mutableMapOf<Int, Int>()

    @Test
    fun synchronousResumedStateOnInitialMount() {
        render()
        pageNode(0).assertIsDisplayed()
        assertEquals(true, firstCompositionResumed[0])
        assertEquals(Lifecycle.State.RESUMED, firstCompositionLifecycle[0])
    }

    @Test
    fun pushAndPopCapExitingEntryLifecycleToCreatedWhileForegroundIsResumed() {
        render()
        pageNode(0).assertIsDisplayed()
        assertPageState(0, Lifecycle.State.RESUMED, interactive = true)

        withManualClock {
            fun verifyTransition(active: Int, exiting: Int, vararg stack: Int) {
                applyStack(*stack)
                compose.mainClock.advanceTimeBy(64)
                pageNode(active).assertIsDisplayed()
                pageNode(exiting).assertDoesNotExist()
                pageNode(exiting, unmerged = true).assertExists()
                assertPageState(active, Lifecycle.State.RESUMED, interactive = true)
                assertPageState(exiting, Lifecycle.State.CREATED, interactive = false)
                compose.mainClock.advanceTimeBy(300)
                pageNode(exiting, unmerged = true).assertDoesNotExist()
            }
            verifyTransition(active = 1, exiting = 0, 0, 1)
            verifyTransition(active = 0, exiting = 1, 0)
        }
    }

    @Test
    fun midPopAndPredictiveCommitKeepExitingControlsNonInteractiveAndSettleInteractiveTarget() {
        renderOnPage1()

        // Normal Pop keeps the exiting page non-interactive and excluded from merged semantics,
        // and restores interactive clicks on the target once exit completes.
        withManualClock {
            applyStack(0)
            compose.mainClock.advanceTimeBy(48)
            pageNode(1).assertDoesNotExist()
            pageNode(1, unmerged = true).assertExists()
            assertPageState(1, Lifecycle.State.CREATED, interactive = false)
            assertPageState(0, Lifecycle.State.RESUMED, interactive = true)
            compose.mainClock.advanceTimeBy(300)
        }
        pageNode(1, unmerged = true).assertDoesNotExist()
        pageNode(0).performClick()
        assertEquals(1, clicksByPage[0])
        assertEquals(null, clicksByPage[1])

        // Predictive back commit keeps the exiting page non-interactive while finishing its exit,
        // then leaves the returning destination interactive without triggering exiting controls.
        backStack = listOf(0, 1)
        pageNode(1).assertIsDisplayed()
        drag(progress = 0.5f)
        withManualClock {
            compose.runOnIdle { backInput.backCompleted() }
            advanceUntilExists("nav-page-0")
            pageNode(1).assertDoesNotExist()
            pageNode(1, unmerged = true).assertExists()
            assertPageState(1, Lifecycle.State.CREATED, interactive = false)
            compose.mainClock.advanceTimeBy(300)
        }
        compose.waitForIdle()
        pageNode(1, unmerged = true).assertDoesNotExist()
        pageNode(0).performClick()
        assertEquals(2, clicksByPage[0])
        assertEquals(null, clicksByPage[1])
    }

    @Test
    fun predictiveBackSlidesForegroundRevealsStartedUnderlayAndSupportsCancelAndCommit() {
        renderOnPage1()
        val original = pageUnclipped(1)

        drag(progress = 0.8f)
        val dragged = pageUnclipped(1)
        assertTrue(
            "Expected page 1 to slide right from $original, saw $dragged",
            dragged.left > original.left,
        )
        assertEquals(original.width.value, dragged.width.value, 0.5f)
        assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
        pageNode(0, unmerged = true).assertExists()
        pageNode(0).assertDoesNotExist()
        assertPageState(0, Lifecycle.State.STARTED, interactive = false)

        cancelBack()
        assertEquals(original, pageUnclipped(1))
        pageNode(0, unmerged = true).assertDoesNotExist()
        assertEquals(listOf(0, 1), backStack)

        drag(progress = 0.8f)
        assertTrue(pageUnclipped(1).left > original.left)
        withManualClock {
            compose.runOnIdle { backInput.backCompleted() }
            advanceUntilExists("nav-page-0")
            pageNode(1, unmerged = true).assertExists()
            assertEquals(listOf(0), backStack)
            assertPageState(0, Lifecycle.State.RESUMED, interactive = true)
            assertEquals(Lifecycle.State.CREATED, lifecycles[1])
            compose.mainClock.advanceTimeBy(250)
        }
        pageNode(0).assertIsDisplayed()
        pageNode(1, unmerged = true).assertDoesNotExist()
    }

    @Test
    fun pauseOnDragPausesForegroundToStartedDuringDragAndResumesOnCancel() {
        pauseOnDrag = true
        renderOnPage1()
        assertEquals(Lifecycle.State.RESUMED, lifecycles[1])

        drag(progress = 0.8f)
        assertEquals(Lifecycle.State.STARTED, lifecycles[1])
        assertEquals(Lifecycle.State.STARTED, lifecycles[0])

        cancelBack()
        assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
        assertEquals(listOf(0, 1), backStack)
    }

    @Test
    fun imeVisibilitySuppressesPredictiveDragWhileDeliveringBackOnCommit() {
        assertPredictiveDragSuppressedAndCommits {
            compose.runOnIdle {
                val ime = WindowInsets.Type.ime()
                compose.activity.window.decorView.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setVisible(ime, true)
                        .setInsets(ime, Insets.of(0, 0, 0, 240))
                        .build(),
                )
            }
        }
    }

    @Test
    fun reducedMotionSuppressesPredictiveDragWhileDeliveringBackOnCommit() {
        scale.floatValue = 0f
        assertPredictiveDragSuppressedAndCommits()
    }

    @Test
    fun guardedBackWithNullOnBackLeavesEntryStillAndDefersToOuterHandler() {
        allowBack = false
        renderOnPage1()
        val original = pageBounds("nav-page-1")

        drag(progress = 0.8f)
        assertEquals(original, pageBounds("nav-page-1"))
        pageNode(0, unmerged = true).assertDoesNotExist()

        compose.runOnIdle { backInput.backCompleted() }
        compose.waitForIdle()
        assertEquals(1, outerBacks)
        assertEquals(listOf(0, 1), backStack)
        pageNode(1).assertIsDisplayed()
    }

    @Test
    fun outerStateUpdatesRecomposeCachedActiveNavEntryWithoutChangingBackStack() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithText("Page 1: Initial").assertIsDisplayed()

        label = "Updated"
        compose.onNodeWithText("Page 1: Updated").assertIsDisplayed()
        assertFalse(backStack.size != 2)
    }

    @Test
    fun containerResizePreservesCleanAnimatedTransitions() {
        render()
        pageNode(0).assertIsDisplayed()

        withManualClock {
            applyOnIdle {
                containerWidth = 360.dp
                containerHeight = 280.dp
                backStack = listOf(0, 1)
            }
            compose.mainClock.advanceTimeBy(300)
            pageNode(1).assertIsDisplayed()
            pageNode(0, unmerged = true).assertDoesNotExist()

            // Verify subsequent navigation animates cleanly after container resize.
            assertTransitionSettles(active = 0, exiting = 1, 0)
        }
    }

    @Test
    fun cancelledPredictiveBackRewindsCleanlyAndAllowsSubsequentNavigation() {
        renderOnPage1()
        val original = pageUnclipped(1)

        drag(progress = 0.6f)
        val dragged = pageUnclipped(1)
        assertTrue(dragged.left > original.left)
        assertEquals(original.width.value, dragged.width.value, 0.5f)
        withManualClock {
            applyOnIdle { backInput.backCancelled() }
            compose.mainClock.advanceTimeBy(64)
            val rewinding = pageUnclipped(1)
            assertTrue(
                "Expected page 1 to rewind from $dragged toward $original, saw $rewinding",
                rewinding.left > original.left && rewinding.left < dragged.left,
            )
            pageNode(0, unmerged = true).assertExists()

            compose.mainClock.advanceTimeBy(300)
            assertEquals(original, pageUnclipped(1))
            pageNode(0, unmerged = true).assertDoesNotExist()

            assertTransitionSettles(active = 2, exiting = 1, 0, 1, 2)
        }
    }

    @Test
    fun backGestureDuringInFlightTransitionSkipsPreviewSeekAndStillCompletesBack() {
        render()
        pageNode(0).assertIsDisplayed()
        val fullBounds = pageUnclipped(0)

        withManualClock {
            // Mid-Push (0 -> 1): starting predictive back while the transition is still settling
            // skips preview seeking instead of corrupting the in-flight transition, and cancelling
            // lets page 1 settle cleanly.
            applyStack(0, 1)
            compose.mainClock.advanceTimeBy(64)
            pageNode(1).assertIsDisplayed()
            pageNode(0, unmerged = true).assertExists()

            applyOnIdle { startBackDrag(0.6f) }
            compose.mainClock.advanceTimeBy(64)
            pageNode(1).assertIsDisplayed()
            assertEquals(fullBounds.width.value, pageUnclipped(1).width.value, 0.5f)
            assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
            assertEquals(Lifecycle.State.CREATED, lifecycles[0])

            applyOnIdle { backInput.backCancelled() }
            compose.mainClock.advanceTimeBy(300)
            assertEquals(fullBounds, pageUnclipped(1))
            pageNode(0, unmerged = true).assertDoesNotExist()
            assertEquals(listOf(0, 1), backStack)

            // Mid-Pop (2 -> 1): starting predictive back while unsettled skips preview seeking
            // without reviving exiting page 2, and completing Back still pops cleanly to page 0.
            applyStack(0, 1, 2)
            compose.mainClock.advanceTimeBy(300)
            pageNode(2).assertIsDisplayed()

            applyStack(0, 1)
            compose.mainClock.advanceTimeBy(64)
            pageNode(1).assertIsDisplayed()
            pageNode(2, unmerged = true).assertExists()

            applyOnIdle { startBackDrag(0.6f) }
            compose.mainClock.advanceTimeBy(64)
            pageNode(1).assertIsDisplayed()
            assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
            pageNode(0, unmerged = true).assertDoesNotExist()

            applyOnIdle { backInput.backCompleted() }
            compose.mainClock.advanceTimeBy(300)
            assertEquals(listOf(0), backStack)
            pageNode(0).assertIsDisplayed()
            pageNode(1, unmerged = true).assertDoesNotExist()
            pageNode(2, unmerged = true).assertDoesNotExist()
        }
    }

    @Test
    fun predictiveBackAtZeroProgressSkipsUnderlayDrawUntilDragged() {
        backStack = listOf(0, 1)
        render()
        pageNode(1).assertIsDisplayed()
        drawsByPage.clear()

        compose.runOnIdle {
            backInput.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
        }
        compose.waitForIdle()
        pageNode(0, unmerged = true).assertExists()
        assertEquals(Lifecycle.State.STARTED, lifecycles[0])
        compose.onRoot().captureToImage()
        assertEquals(0, drawsByPage[0] ?: 0)

        compose.runOnIdle {
            backInput.backProgressed(
                NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.4f),
            )
        }
        compose.waitForIdle()
        compose.onRoot().captureToImage()
        assertTrue((drawsByPage[0] ?: 0) > 0)

        cancelBack()
        pageNode(0, unmerged = true).assertDoesNotExist()
    }

    @Test
    fun consecutiveBackStepsInvokeUpdatedLocalFunctionReferenceClosure() {
        var step by mutableIntStateOf(2)
        val poppedFrom = mutableListOf<Int>()
        setThemedContent {
            val current = step
            fun pop() {
                poppedFrom += current
                step = (current - 1).coerceAtLeast(0)
            }
            Box(Modifier.size(300.dp, 240.dp)) {
                OkouNavDisplay(
                    backStack = nonPrefixStack(current),
                    modifier = Modifier.fillMaxSize(),
                    onBack = if (current > 0) ::pop else null,
                    transition = ::pushPopTransition,
                ) { page ->
                    Box(Modifier.fillMaxSize().testTag("local-ref-page-$page")) {
                        Text("Local ref page $page")
                    }
                }
            }
        }
        compose.onNodeWithTag("local-ref-page-2").assertIsDisplayed()

        compose.runOnIdle { backInput.backCompleted() }
        compose.onNodeWithTag("local-ref-page-1").assertIsDisplayed()

        compose.runOnIdle { backInput.backCompleted() }
        compose.onNodeWithTag("local-ref-page-0").assertIsDisplayed()
        assertEquals(listOf(2, 1), poppedFrom)
    }

    @Test
    fun duplicateSceneKeyBackStackDisablesPredictiveBackAndDefersToOuterHandler() {
        var duplicateStack by mutableStateOf(listOf(0, 1))
        var navBacks = 0
        var outerDuplicateBacks = 0
        val duplicateLifecycles = mutableMapOf<Int, Lifecycle.State>()
        setThemedContent {
            BackHandler { outerDuplicateBacks++ }
            Box(Modifier.size(300.dp, 240.dp)) {
                OkouNavDisplay(
                    backStack = duplicateStack,
                    modifier = Modifier.fillMaxSize(),
                    contentKey = { "shared" },
                    onBack = {
                        navBacks++
                        duplicateStack = duplicateStack.dropLast(1)
                    },
                    pauseOnDrag = true,
                    transition = { _, _, _ -> null },
                ) { page ->
                    ObservePageLifecycle(page, duplicateLifecycles)
                    Box(Modifier.fillMaxSize().testTag("dup-page-$page")) {
                        Text("Duplicate $page")
                    }
                }
            }
        }
        compose.onNodeWithTag("dup-page-1").assertIsDisplayed()
        val original = pageBounds("dup-page-1")

        drag(progress = 0.8f)
        assertEquals(original, pageBounds("dup-page-1"))
        assertEquals(Lifecycle.State.RESUMED, duplicateLifecycles[1])
        compose.onNodeWithTag("dup-page-0", useUnmergedTree = true).assertDoesNotExist()

        compose.runOnIdle { backInput.backCompleted() }
        compose.waitForIdle()
        assertEquals(0, navBacks)
        assertEquals(1, outerDuplicateBacks)
        assertEquals(listOf(0, 1), duplicateStack)
        compose.onNodeWithTag("dup-page-1").assertIsDisplayed()
    }

    @Test
    fun renderedPredictiveBackOnNonPrefixStackKeepsExitingPageAboveUnderlayAndCommits() {
        var step by mutableIntStateOf(2)
        setThemedContent {
            Box(Modifier.size(300.dp, 240.dp).background(Color.White).testTag("non-prefix")) {
                OkouNavDisplay(
                    backStack = nonPrefixStack(step),
                    modifier = Modifier.fillMaxSize(),
                    onBack = if (step > 0) ({ step = (step - 1).coerceAtLeast(0) }) else null,
                    transition = ::pushPopTransition,
                ) { page ->
                    val color =
                        when (page) {
                            0 -> Color.Green
                            1 -> Color.Red
                            else -> Color.Blue
                        }
                    Box(
                        Modifier.fillMaxSize().background(color).testTag("non-prefix-page-$page"),
                    ) {
                        Text("Non-prefix $page")
                    }
                }
            }
        }
        compose.onNodeWithTag("non-prefix-page-2").assertIsDisplayed()

        // A rendered interactive drag on a non-prefix pop ([1, 2] -> [0, 1]) keeps the sliding
        // exiting page above the underlay on release and commits cleanly.
        withManualClock {
            applyOnIdle { startBackDrag(0.55f) }
            compose.mainClock.advanceTimeBy(64)
            applyOnIdle { backInput.backCompleted() }
            advanceUntilExists("non-prefix-page-1")
            val frame = capturePixels("non-prefix")
            val edge = frame.sample(0.02f)
            val rightSide = frame.sample(0.85f)
            assertTrue(
                "Expected dimmed red underlay at left edge, saw $edge",
                edge.red > 0.75f && edge.blue < 0.1f,
            )
            assertTrue(
                "Expected opaque exiting blue page above red underlay on right side, " +
                    "saw $rightSide",
                rightSide.blue > 0.95f && rightSide.red < 0.05f,
            )
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("non-prefix-page-1").assertIsDisplayed()
            compose.onNodeWithTag("non-prefix-page-2", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(Color.Red, capturePixels("non-prefix").sample(0.5f))
        }
    }

    @Test
    fun nonPredictiveNavigationDuringRewindClearsStaleDragState() {
        renderOnPage1()

        drag(progress = 0.6f)
        withManualClock {
            applyOnIdle { backInput.backCancelled() }
            compose.mainClock.advanceTimeBy(32)
            val rewindContainerLeft = unclippedPageBounds("nav-container").left.value
            val rewindPage0Left = pageUnclipped(0, unmerged = true).left.value
            assertTrue(
                "Expected rewinding underlay to remain parallaxed left of $rewindContainerLeft " +
                    "within 25%, saw $rewindPage0Left",
                (rewindContainerLeft - rewindPage0Left) in 1f..75.5f,
            )

            // Non-predictive Push mid-rewind must clear drag-tracking state even before settling.
            applyStack(0, 1, 2)
            compose.mainClock.advanceTimeBy(48)
            pageNode(2).assertIsDisplayed()

            // Popping back to page 1 mid-push must not revive page 0 as a STARTED underlay.
            applyStack(0, 1)
            compose.mainClock.advanceTimeBy(32)
            pageNode(1).assertIsDisplayed()
            val page0Mounted =
                compose
                    .onAllNodesWithTag("nav-page-0", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            if (page0Mounted) {
                assertEquals(Lifecycle.State.CREATED, lifecycles[0])
            }

            // Advance well into page 1's return while keeping page 1 unsettled (page 2 still
            // mounted in transition), confirm page 1 cleared its stale predictive drag offset in
            // RectManager, then perform a programmatic non-drag Pop 1 -> 0; it must use standard
            // slide-over easing rather than the stale predictive pop with linear seek.
            compose.mainClock.advanceTimeBy(176)
            pageNode(2, unmerged = true).assertExists()
            val containerLeft = unclippedPageBounds("nav-container").left
            val returnedPage1Left = pageUnclipped(1).left
            val returnedPage1BoundsLeft =
                with(compose.density) { pageBounds("nav-page-1").left.toDp() }
            assertEquals(
                "Expected active page 1 unclipped left to return to $containerLeft after rewind " +
                    "interruption",
                containerLeft.value,
                returnedPage1Left.value,
                0.5f,
            )
            assertEquals(
                "Expected active page 1 unclipped left to match boundsInRoot left",
                returnedPage1BoundsLeft.value,
                returnedPage1Left.value,
                0.5f,
            )
            applyStack(0)
            advanceUntilExists("nav-page-0")
            // Page 0 stayed mounted since the interrupted rewind so advanceTimeUntil returns on
            // frame 0; 48ms advances past the SeekableTransitionState start frame to 32ms of
            // animation play time, where OkouMotion.Standard accelerates past 25% width (~26.8%)
            // while linear seek would be at 12.8%.
            compose.mainClock.advanceTimeBy(48)
            pageNode(0).assertIsDisplayed()
            val page1Node = pageNode(1, unmerged = true)
            page1Node.assertExists()
            val page1Left = page1Node.getUnclippedBoundsInRoot().left
            val page1BoundsLeft =
                with(compose.density) { page1Node.fetchSemanticsNode().boundsInRoot.left.toDp() }
            assertEquals(
                "Expected exiting page 1 unclipped left to match boundsInRoot left",
                page1BoundsLeft.value,
                page1Left.value,
                0.5f,
            )
            assertTrue(
                "Expected standard slide-over pop to accelerate past 25% width, " +
                    "saw ${page1Left - containerLeft}",
                (page1Left - containerLeft) > containerWidth * 0.25f,
            )
            val page0Left = pageUnclipped(0).left
            assertTrue(
                "Expected returning underlay page 0 to parallax from left of $containerLeft, " +
                    "saw $page0Left",
                page0Left < containerLeft,
            )
            val frame = capturePixels()
            val bottomCenter = frame.sample(0.5f, 0.99f)
            assertTrue(
                "Expected opaque exiting blue page 1 at center, saw $bottomCenter",
                bottomCenter.blue > 0.95f && bottomCenter.red < 0.05f && bottomCenter.green < 0.05f,
            )
            val leftEdge = frame.sample(0.02f)
            assertTrue(
                "Expected dimmed red underlay revealed at left edge, saw $leftEdge",
                leftEdge.red in 0.75f..0.99f && leftEdge.blue < 0.05f,
            )
            val revealedQuarter = frame.sample(0.2f)
            assertTrue(
                "Expected dimmed red underlay revealed past 20% width, saw $revealedQuarter",
                revealedQuarter.red in 0.75f..0.99f && revealedQuarter.blue < 0.05f,
            )
        }
        compose.waitForIdle()
        pageNode(0).assertIsDisplayed()
        assertEquals(
            unclippedPageBounds("nav-container").left.value,
            pageUnclipped(0).left.value,
            0.5f,
        )
        pageNode(1, unmerged = true).assertDoesNotExist()
        pageNode(2, unmerged = true).assertDoesNotExist()
        assertEquals(Lifecycle.State.RESUMED, lifecycles[0])
    }

    @Test
    fun reducedMotionNavigationDoesNotRemountNavDisplayOrLoseRetainedState() {
        scale.floatValue = 0f
        var stack by mutableStateOf(listOf("same:1"))
        var mountCount = 0
        var retainedCounter by mutableIntStateOf(0)
        setThemedContent(registerBackInput = false) {
            Box(Modifier.size(300.dp, 240.dp)) {
                OkouNavDisplay(
                    backStack = stack,
                    modifier = Modifier.fillMaxSize(),
                    contentKey = { route -> route.substringBefore(':') },
                    onBack = if (stack.size > 1) ({ stack = stack.dropLast(1) }) else null,
                    transition = { from, to, _ ->
                        if (from == to) null
                        else WorkspacePageTransition(WorkspacePageDirection.Push)
                    },
                ) { route ->
                    val localToken = remember { ++mountCount }
                    retainedCounter = localToken
                    Box(Modifier.fillMaxSize().testTag("reduced-$route")) {
                        Text("$route:$localToken")
                    }
                }
            }
        }
        compose.onNodeWithTag("reduced-same:1").assertIsDisplayed()
        assertEquals(1, mountCount)
        assertEquals(1, retainedCounter)

        compose.runOnIdle { stack = listOf("same:2") }
        compose.onNodeWithTag("reduced-same:2").assertIsDisplayed()
        assertEquals(1, mountCount)
        assertEquals(1, retainedCounter)

        compose.runOnIdle { stack = listOf("same:2", "other:1") }
        compose.onNodeWithTag("reduced-other:1").assertIsDisplayed()
        compose.onNodeWithTag("reduced-same:2", useUnmergedTree = true).assertDoesNotExist()

        compose.runOnIdle { stack = listOf("same:2") }
        compose.onNodeWithTag("reduced-same:2").assertIsDisplayed()
        compose.onNodeWithTag("reduced-other:1", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun predictiveBackCommitSlidesExitingPageSmoothlyBeforeRemoval() {
        renderOnPage1()
        val initial = pageUnclipped(1)

        // During the edge drag, the foreground remains opaque while the 25%-parallaxed red
        // underlay appears under a subtle darkening scrim on the left.
        drag(progress = 0.5f)
        val draggedLeft = pageUnclipped(1).left
        val draggedUnderlayLeft = pageUnclipped(0, unmerged = true).left
        assertEquals(initial.left.value + containerWidth.value * 0.5f, draggedLeft.value, 2f)
        assertEquals(
            "Expected underlay to parallax left by 12.5% at 0.5 progress",
            initial.left.value - containerWidth.value * 0.125f,
            draggedUnderlayLeft.value,
            2f,
        )
        val revealedLeft = capturePixels().sample(0.02f)
        assertTrue(
            "Expected dimmed red underlay at left edge, saw $revealedLeft",
            revealedLeft.red in 0.8f..0.98f && revealedLeft.blue < 0.05f,
        )
        assertEquals(Color.Blue, capturePixels().sample(0.75f))

        // On commit, the opaque top page continues sliding right from its release offset while the
        // underlay finishes parallaxing back to rest and lifts its scrim.
        withManualClock {
            applyOnIdle { backInput.backCompleted() }
            var sawIntermediateSlide = false
            repeat(20) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val page1Nodes =
                    compose
                        .onAllNodesWithTag("nav-page-1", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                if (page1Nodes.isNotEmpty()) {
                    val currentLeft = pageUnclipped(1, unmerged = true).left
                    if (
                        currentLeft > draggedLeft + 5.dp &&
                            currentLeft < initial.right - 5.dp &&
                            capturePixels().sample(0.95f) == Color.Blue
                    ) {
                        sawIntermediateSlide = true
                    }
                }
            }
            assertTrue(
                "Expected predictive-back commit to continue sliding smoothly from release",
                sawIntermediateSlide,
            )
            compose.mainClock.advanceTimeBy(200)
            compose.waitForIdle()
            assertEquals(initial, pageUnclipped(0))
            assertEquals(Color.Red, capturePixels().sample(0.5f))
            pageNode(1, unmerged = true).assertDoesNotExist()
        }
    }

    @Test
    fun predictiveBackClipsHorizontalSlideToContainerViewport() {
        renderOnPage1()
        val containerBounds = pageBounds("nav-container")
        val initial = pageUnclipped(1)

        drag(progress = 0.8f, edge = NavigationEvent.EDGE_LEFT)
        val rightSlide = pageUnclipped(1)
        assertTrue(rightSlide.left > initial.left)
        assertTrue(rightSlide.right > initial.right)
        assertTrue(
            "Expected right slide to stay clipped inside $containerBounds, saw ${pageBounds("nav-page-1")}",
            pageBounds("nav-page-1").right <= containerBounds.right + 0.5f,
        )
        cancelBack()

        drag(progress = 0.8f, edge = NavigationEvent.EDGE_RIGHT)
        val leftSlide = pageUnclipped(1)
        assertTrue(leftSlide.left < initial.left)
        assertTrue(
            "Expected left slide to stay clipped inside $containerBounds, saw ${pageBounds("nav-page-1")}",
            pageBounds("nav-page-1").left >= containerBounds.left - 0.5f,
        )
        cancelBack()
    }

    private fun pageNode(page: Int, unmerged: Boolean = false) =
        compose.onNodeWithTag("nav-page-$page", useUnmergedTree = unmerged)

    private fun pageBounds(tag: String) =
        compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun pageUnclipped(page: Int, unmerged: Boolean = false) =
        pageNode(page, unmerged).getUnclippedBoundsInRoot()

    private fun nonPrefixStack(step: Int) =
        when (step) {
            2 -> listOf(1, 2)
            1 -> listOf(0, 1)
            else -> listOf(0)
        }

    private fun assertTransitionSettles(active: Int, exiting: Int, vararg stack: Int) {
        applyStack(*stack)
        compose.mainClock.advanceTimeBy(64)
        pageNode(active).assertIsDisplayed()
        pageNode(exiting, unmerged = true).assertExists()
        compose.mainClock.advanceTimeBy(300)
        pageNode(exiting, unmerged = true).assertDoesNotExist()
    }

    private fun unclippedPageBounds(tag: String) =
        compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun capturePixels(tag: String = "nav-container") =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()

    private fun PixelMap.sample(xFraction: Float, yFraction: Float = 0.5f): Color =
        this[(width * xFraction).toInt(), (height * yFraction).toInt()]

    private fun withManualClock(block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun applyOnIdle(block: () -> Unit) = compose.runOnIdle {
        block()
        Snapshot.sendApplyNotifications()
    }

    private fun applyStack(vararg pages: Int) = applyOnIdle { backStack = pages.toList() }

    private fun advanceUntilExists(tag: String) {
        compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertPageState(page: Int, lifecycle: Lifecycle.State, interactive: Boolean) {
        assertEquals(lifecycle, lifecycles[page])
        assertEquals(interactive, interactiveByPage[page])
    }

    private fun assertPredictiveDragSuppressedAndCommits(beforeDrag: () -> Unit = {}) {
        renderOnPage1()
        beforeDrag()
        val original = pageBounds("nav-page-1")
        drag(progress = 0.8f)
        assertEquals(original, pageBounds("nav-page-1"))
        pageNode(0, unmerged = true).assertDoesNotExist()
        compose.runOnIdle { backInput.backCompleted() }
        pageNode(0).assertIsDisplayed()
        assertEquals(listOf(0), backStack)
    }

    @Test
    fun supersededAndSnapExitingScenesReleaseSharedSaveableStateHolderKeys() {
        var stack by mutableStateOf(listOf(0))
        setThemedContent(registerBackInput = false) {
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

    private fun pushPopTransition(
        from: Int,
        to: Int,
        stackDirection: WorkspacePageDirection?,
    ) =
        WorkspacePageTransition(
            stackDirection
                ?: if (to > from) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
        )

    private fun setThemedContent(
        registerBackInput: Boolean = true,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) { content() }
        }
        if (registerBackInput) {
            compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(backInput) }
        }
    }

    @Composable
    private fun ObservePageLifecycle(page: Int, target: MutableMap<Int, Lifecycle.State>) {
        val owner = LocalLifecycleOwner.current
        DisposableEffect(owner, page) {
            target[page] = owner.lifecycle.currentState
            val observer = LifecycleEventObserver { _, _ ->
                target[page] = owner.lifecycle.currentState
            }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer) }
        }
    }

    private fun renderOnPage1() {
        render()
        backStack = listOf(0, 1)
        pageNode(1).assertIsDisplayed()
    }

    private fun render() {
        setThemedContent {
            BackHandler { outerBacks++ }
            Box(Modifier.size(containerWidth, containerHeight).testTag("nav-container")) {
                OkouNavDisplay(
                    backStack = backStack,
                    modifier = Modifier.fillMaxSize(),
                    onBack =
                        if (allowBack && backStack.size > 1) {
                            { backStack = backStack.dropLast(1) }
                        } else {
                            null
                        },
                    pauseOnDrag = pauseOnDrag,
                    transition = ::pushPopTransition,
                ) { page ->
                    val owner = LocalLifecycleOwner.current
                    val lifecycleState by owner.lifecycle.currentStateAsState()
                    val interactive = LocalDestinationInteractive.current
                    val destinationResumed = rememberDestinationResumed()
                    firstCompositionResumed.putIfAbsent(page, destinationResumed)
                    firstCompositionLifecycle.putIfAbsent(page, lifecycleState)
                    interactiveByPage[page] = interactive
                    ObservePageLifecycle(page, lifecycles)
                    Box(
                        Modifier.fillMaxSize()
                            .drawBehind { drawsByPage[page] = (drawsByPage[page] ?: 0) + 1 }
                            .background(if (page == 0) Color.Red else Color.Blue)
                            .clickable { clicksByPage[page] = (clicksByPage[page] ?: 0) + 1 }
                            .testTag("nav-page-$page"),
                    ) {
                        Text("Page $page: $label")
                    }
                }
            }
        }
    }

    private fun startBackDrag(progress: Float, edge: Int = NavigationEvent.EDGE_LEFT) {
        backInput.backStarted(NavigationEvent(swipeEdge = edge))
        backInput.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
    }

    private fun drag(progress: Float, edge: Int = NavigationEvent.EDGE_LEFT) {
        compose.runOnIdle { startBackDrag(progress, edge) }
        compose.waitForIdle()
    }

    private fun cancelBack() {
        compose.runOnIdle { backInput.backCancelled() }
        compose.waitForIdle()
    }
}

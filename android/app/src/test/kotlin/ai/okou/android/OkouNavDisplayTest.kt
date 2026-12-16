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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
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
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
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
        compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
        assertEquals(true, firstCompositionResumed[0])
        assertEquals(Lifecycle.State.RESUMED, firstCompositionLifecycle[0])
    }

    @Test
    fun pushAndPopCapExitingEntryLifecycleToCreatedWhileForegroundIsResumed() {
        render()
        compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
        assertEquals(Lifecycle.State.RESUMED, lifecycles[0])
        assertEquals(true, interactiveByPage[0])

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backStack = listOf(0, 1)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
            compose.onNodeWithTag("nav-page-0").assertDoesNotExist()
            compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertExists()
            assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
            assertEquals(true, interactiveByPage[1])
            assertEquals(Lifecycle.State.CREATED, lifecycles[0])
            assertEquals(false, interactiveByPage[0])

            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertDoesNotExist()

            compose.runOnIdle {
                backStack = listOf(0)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
            compose.onNodeWithTag("nav-page-1").assertDoesNotExist()
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertExists()
            assertEquals(Lifecycle.State.RESUMED, lifecycles[0])
            assertEquals(true, interactiveByPage[0])
            assertEquals(Lifecycle.State.CREATED, lifecycles[1])
            assertEquals(false, interactiveByPage[1])

            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun midPopAndPredictiveCommitClicksHitActiveDestinationWithoutTriggeringExitingControls() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("nav-page-1").assertIsDisplayed()

        // Normal Pop keeps the exiting page non-interactive and lets clicks reach the live
        // destination beneath it immediately.
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backStack = listOf(0)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("nav-page-0").performClick()
            compose.mainClock.advanceTimeBy(300)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        assertEquals(1, clicksByPage[0])
        assertEquals(null, clicksByPage[1])
        compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertDoesNotExist()

        // Predictive back commit keeps the exiting page visually on top while letting touches
        // hit the returning destination beneath it without cancelling if the exit finishes
        // mid-press.
        backStack = listOf(0, 1)
        compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
        drag(progress = 0.5f)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { backInput.backCompleted() }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("nav-page-0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("nav-page-0").performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(250)
            compose.onNodeWithTag("nav-page-0").performTouchInput { up() }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        assertEquals(2, clicksByPage[0])
        assertEquals(null, clicksByPage[1])
        compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun predictiveBackShrinksForegroundRevealsStartedUnderlayAndSupportsCancelAndCommit() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
        val original = pageBounds("nav-page-1")

        drag(progress = 0.8f)
        val dragged = pageBounds("nav-page-1")
        assertTrue(
            "Expected page 1 to shrink from $original, saw $dragged",
            dragged.width < original.width,
        )
        assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
        compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("nav-page-0").assertDoesNotExist()
        assertEquals(Lifecycle.State.STARTED, lifecycles[0])
        assertEquals(false, interactiveByPage[0])

        compose.runOnIdle { backInput.backCancelled() }
        compose.waitForIdle()
        assertEquals(original, pageBounds("nav-page-1"))
        compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(listOf(0, 1), backStack)

        drag(progress = 0.8f)
        assertTrue(pageBounds("nav-page-1").width < original.width)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { backInput.backCompleted() }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("nav-page-0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertExists()
            assertEquals(listOf(0), backStack)
            assertEquals(Lifecycle.State.RESUMED, lifecycles[0])
            assertEquals(true, interactiveByPage[0])
            assertEquals(Lifecycle.State.CREATED, lifecycles[1])
            compose.mainClock.advanceTimeBy(250)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
        compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun pauseOnDragPausesForegroundToStartedDuringDragAndResumesOnCancel() {
        pauseOnDrag = true
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
        assertEquals(Lifecycle.State.RESUMED, lifecycles[1])

        drag(progress = 0.8f)
        assertEquals(Lifecycle.State.STARTED, lifecycles[1])
        assertEquals(Lifecycle.State.STARTED, lifecycles[0])

        compose.runOnIdle { backInput.backCancelled() }
        compose.waitForIdle()
        assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
        assertEquals(listOf(0, 1), backStack)
    }

    @Test
    fun imeVisibilitySuppressesPredictiveDragWhileDeliveringBackOnCommit() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
        compose.runOnIdle {
            val ime = WindowInsets.Type.ime()
            compose.activity.window.decorView.dispatchApplyWindowInsets(
                WindowInsets.Builder()
                    .setVisible(ime, true)
                    .setInsets(ime, Insets.of(0, 0, 0, 240))
                    .build(),
            )
        }
        val original = pageBounds("nav-page-1")

        drag(progress = 0.8f)
        assertEquals(original, pageBounds("nav-page-1"))
        compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertDoesNotExist()

        compose.runOnIdle { backInput.backCompleted() }
        compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
        assertEquals(listOf(0), backStack)
    }

    @Test
    fun reducedMotionSuppressesPredictiveDragWhileDeliveringBackOnCommit() {
        scale.floatValue = 0f
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
        val original = pageBounds("nav-page-1")

        drag(progress = 0.8f)
        assertEquals(original, pageBounds("nav-page-1"))
        compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertDoesNotExist()

        compose.runOnIdle { backInput.backCompleted() }
        compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
        assertEquals(listOf(0), backStack)
    }

    @Test
    fun guardedBackWithNullOnBackLeavesEntryStillAndDefersToOuterHandler() {
        allowBack = false
        render()
        backStack = listOf(0, 1)
        val page1 = compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
        val original = pageBounds("nav-page-1")

        drag(progress = 0.8f)
        assertEquals(original, pageBounds("nav-page-1"))
        compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertDoesNotExist()

        compose.runOnIdle { backInput.backCompleted() }
        compose.waitForIdle()
        assertEquals(1, outerBacks)
        assertEquals(listOf(0, 1), backStack)
        page1.assertIsDisplayed()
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
        compose.onNodeWithTag("nav-page-0").assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                containerWidth = 360.dp
                containerHeight = 280.dp
                backStack = listOf(0, 1)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
            compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertDoesNotExist()

            // Verify subsequent navigation animates cleanly after container resize.
            compose.runOnIdle {
                backStack = listOf(0)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertExists()
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun cancelledPredictiveBackRewindsCleanlyAndAllowsSubsequentNavigation() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
        val original = pageBounds("nav-page-1")

        drag(progress = 0.6f)
        val dragged = pageBounds("nav-page-1")
        assertTrue(dragged.width < original.width)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backInput.backCancelled()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(64)
            val rewinding = pageBounds("nav-page-1")
            assertTrue(
                "Expected page 1 to rewind from $dragged toward $original, saw $rewinding",
                rewinding.width > dragged.width && rewinding.width < original.width,
            )
            compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertExists()

            compose.mainClock.advanceTimeBy(300)
            assertEquals(original, pageBounds("nav-page-1"))
            compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertDoesNotExist()

            compose.runOnIdle {
                backStack = listOf(0, 1, 2)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithTag("nav-page-2").assertIsDisplayed()
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertExists()
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun predictiveBackDuringInFlightTransitionSettlesForegroundAndSupportsCancelAndCommit() {
        render()
        compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
        val fullBounds = pageBounds("nav-page-0")

        compose.mainClock.autoAdvance = false
        try {
            // Mid-Push (0 -> 1): starting predictive back keeps page 1 as foreground, shrinks it
            // over a STARTED underlay, and cancels cleanly.
            compose.runOnIdle {
                backStack = listOf(0, 1)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
            compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertExists()

            compose.runOnIdle {
                backInput.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
                backInput.backProgressed(
                    NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.6f),
                )
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
            val midPushDragged = pageBounds("nav-page-1")
            assertTrue(
                "Expected page 1 to shrink from $fullBounds during mid-push back, saw $midPushDragged",
                midPushDragged.width < fullBounds.width,
            )
            assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
            compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertExists()
            assertEquals(Lifecycle.State.STARTED, lifecycles[0])
            assertEquals(false, interactiveByPage[0])

            compose.runOnIdle {
                backInput.backCancelled()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(300)
            assertEquals(fullBounds, pageBounds("nav-page-1"))
            compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(listOf(0, 1), backStack)

            // Mid-Pop (2 -> 1): starting predictive back keeps page 1 as foreground instead of
            // reverting to exiting page 2, reveals page 0 at STARTED, and commits cleanly to 0.
            compose.runOnIdle {
                backStack = listOf(0, 1, 2)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("nav-page-2").assertIsDisplayed()

            compose.runOnIdle {
                backStack = listOf(0, 1)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
            compose.onNodeWithTag("nav-page-2", useUnmergedTree = true).assertExists()

            compose.runOnIdle {
                backInput.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
                backInput.backProgressed(
                    NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.6f),
                )
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
            val midPopDragged = pageBounds("nav-page-1")
            assertTrue(
                "Expected page 1 to shrink from $fullBounds during mid-pop back, saw $midPopDragged",
                midPopDragged.width < fullBounds.width,
            )
            assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
            compose.onNodeWithTag("nav-page-2", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertExists()
            assertEquals(Lifecycle.State.STARTED, lifecycles[0])

            compose.runOnIdle {
                backInput.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(300)
            assertEquals(listOf(0), backStack)
            compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("nav-page-2", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun predictiveBackAtZeroProgressSkipsUnderlayDrawUntilDragged() {
        backStack = listOf(0, 1)
        render()
        compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
        drawsByPage.clear()

        compose.runOnIdle {
            backInput.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertExists()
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

        compose.runOnIdle { backInput.backCancelled() }
        compose.waitForIdle()
        compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun consecutiveBackStepsInvokeUpdatedLocalFunctionReferenceClosure() {
        var step by mutableIntStateOf(2)
        val poppedFrom = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                val current = step
                fun pop() {
                    poppedFrom += current
                    step = (current - 1).coerceAtLeast(0)
                }
                val stack =
                    when (current) {
                        2 -> listOf(1, 2)
                        1 -> listOf(0, 1)
                        else -> listOf(0)
                    }
                Box(Modifier.size(300.dp, 240.dp)) {
                    OkouNavDisplay(
                        backStack = stack,
                        modifier = Modifier.fillMaxSize(),
                        onBack = if (current > 0) ::pop else null,
                        transition = { from, to ->
                            WorkspacePageTransition(
                                if (to > from) WorkspacePageDirection.Push
                                else WorkspacePageDirection.Pop,
                            )
                        },
                    ) { page ->
                        Box(Modifier.fillMaxSize().testTag("local-ref-page-$page")) {
                            Text("Local ref page $page")
                        }
                    }
                }
            }
        }
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(backInput) }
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
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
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
                        transition = { _, _ -> null },
                    ) { page ->
                        val owner = LocalLifecycleOwner.current
                        DisposableEffect(owner, page) {
                            duplicateLifecycles[page] = owner.lifecycle.currentState
                            val observer = LifecycleEventObserver { _, _ ->
                                duplicateLifecycles[page] = owner.lifecycle.currentState
                            }
                            owner.lifecycle.addObserver(observer)
                            onDispose { owner.lifecycle.removeObserver(observer) }
                        }
                        Box(Modifier.fillMaxSize().testTag("dup-page-$page")) {
                            Text("Duplicate $page")
                        }
                    }
                }
            }
        }
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(backInput) }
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
    fun nonPrefixPopKeepsExitingPageVisibleOnBetweenFrameAndDraggedPredictiveCommits() {
        var step by mutableIntStateOf(2)
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                val stack =
                    when (step) {
                        2 -> listOf(1, 2)
                        1 -> listOf(0, 1)
                        else -> listOf(-1, 0)
                    }
                Box(Modifier.size(300.dp, 240.dp).background(Color.White).testTag("non-prefix")) {
                    OkouNavDisplay(
                        backStack = stack,
                        modifier = Modifier.fillMaxSize(),
                        onBack = if (step > 0) ({ step = (step - 1).coerceAtLeast(0) }) else null,
                        transition = { from, to ->
                            WorkspacePageTransition(
                                if (to > from) WorkspacePageDirection.Push
                                else WorkspacePageDirection.Pop,
                            )
                        },
                    ) { page ->
                        val color =
                            when (page) {
                                0 -> Color.Green
                                1 -> Color.Red
                                else -> Color.Blue
                            }
                        Box(
                            Modifier.fillMaxSize()
                                .background(color)
                                .testTag("non-prefix-page-$page"),
                        ) {
                            Text("Non-prefix $page")
                        }
                    }
                }
            }
        }
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(backInput) }
        compose.onNodeWithTag("non-prefix-page-2").assertIsDisplayed()

        fun samplePixel(xFraction: Float, yFraction: Float = 0.5f): Color {
            val frame = compose.onNodeWithTag("non-prefix").captureToImage().toPixelMap()
            return frame[(frame.width * xFraction).toInt(), (frame.height * yFraction).toInt()]
        }

        // Between-frame predictive release on a non-prefix pop ([1, 2] -> [0, 1]) falls back to
        // standard exit/enter timing so the opaque target does not occlude the exiting page.
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backInput.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
                backInput.backProgressed(
                    NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.5f),
                )
                backInput.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("non-prefix-page-1").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeByFrame()
            val midExitCenter = samplePixel(0.5f)
            assertTrue(
                "Expected exiting blue page to remain visible mid-exit, saw $midExitCenter",
                midExitCenter.blue > 0.7f && midExitCenter.red < 0.5f,
            )
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("non-prefix-page-1").assertIsDisplayed()
            compose.onNodeWithTag("non-prefix-page-2", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(Color.Red, samplePixel(0.5f))
        } finally {
            compose.mainClock.autoAdvance = true
        }

        // A rendered interactive drag on the same non-prefix pop already placed the target below
        // the exiting page in NavDisplay zIndices, so release keeps the shrinking page on top.
        compose.runOnIdle { step = 2 }
        compose.onNodeWithTag("non-prefix-page-2").assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backInput.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
                backInput.backProgressed(
                    NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.6f),
                )
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(64)
            compose.runOnIdle {
                backInput.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("non-prefix-page-1").fetchSemanticsNodes().isNotEmpty()
            }
            val edge = samplePixel(0.02f)
            val center = samplePixel(0.5f)
            assertTrue(
                "Expected red underlay at edge, saw $edge",
                edge.red > 0.75f && edge.blue < 0.1f,
            )
            assertEquals(Color.Blue, center)
            // Interrupting mid-exit with a between-frame non-prefix pop ([0, 1] -> [-1, 0]) must
            // not reuse the prior drag's seeked state for the unseeked target scene.
            compose.runOnIdle {
                backInput.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
                backInput.backProgressed(
                    NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.5f),
                )
                backInput.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("non-prefix-page-0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeByFrame()
            // Page 2 is vertically scaled inside [~4%, ~96%] while exiting page 1 slides
            // horizontally only, so bottom-center isolates exiting page 1 from both page 2 and
            // page 1's rightward exit shift.
            val chainedMidExitBottom = samplePixel(0.5f, 0.98f)
            val chainedMidExitCenter = samplePixel(0.5f)
            assertTrue(
                "Expected exiting red page to remain visible at bottom edge, " +
                    "saw $chainedMidExitBottom",
                chainedMidExitBottom.red > 0.7f && chainedMidExitBottom.green < 0.5f,
            )
            assertTrue(
                "Expected unseeked green target not to occlude center mid-exit, " +
                    "saw $chainedMidExitCenter",
                chainedMidExitCenter.green < 0.5f,
            )
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("non-prefix-page-0").assertIsDisplayed()
            compose.onNodeWithTag("non-prefix-page-1", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("non-prefix-page-2", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(Color.Green, samplePixel(0.5f))
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun nonPredictiveNavigationDuringRewindClearsStaleDragState() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("nav-page-1").assertIsDisplayed()

        drag(progress = 0.6f)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backInput.backCancelled()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(32)

            // Non-predictive Push mid-rewind must clear drag-tracking state even before settling.
            compose.runOnIdle {
                backStack = listOf(0, 1, 2)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithTag("nav-page-2").assertIsDisplayed()

            // Popping back to page 1 mid-push must not revive page 0 as a STARTED underlay.
            compose.runOnIdle {
                backStack = listOf(0, 1)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
            val page0Mounted =
                compose
                    .onAllNodesWithTag("nav-page-0", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            if (page0Mounted) {
                assertEquals(Lifecycle.State.CREATED, lifecycles[0])
            }

            // Advance past page 2's 90ms exit and well into page 1's 90ms..250ms fade-in while
            // keeping page 1 unsettled (page 2 still mounted in transition), then perform a
            // programmatic non-drag Pop 1 -> 0; it must use standard exit/enter timing rather than
            // the stale predictive pop scale-out with EnterTransition.None.
            compose.mainClock.advanceTimeBy(176)
            compose.onNodeWithTag("nav-page-2", useUnmergedTree = true).assertExists()
            compose.runOnIdle {
                backStack = listOf(0)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("nav-page-0").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertExists()
            val frame = compose.onNodeWithTag("nav-container").captureToImage().toPixelMap()
            val bottomCenter = frame[(frame.width * 0.5f).toInt(), (frame.height * 0.99f).toInt()]
            assertTrue(
                "Expected standard non-scaled exit of blue page 1 over hidden red page 0, " +
                    "saw $bottomCenter",
                bottomCenter.blue > 0.7f && bottomCenter.red < 0.5f && bottomCenter.green < 0.5f,
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        compose.onNodeWithTag("nav-page-0").assertIsDisplayed()
        compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("nav-page-2", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(Lifecycle.State.RESUMED, lifecycles[0])
    }

    @Test
    fun cancelledRewindToReusedSceneKeyRespectsInstantAndPushTransitions() {
        var stack by mutableStateOf(listOf("detail:c1", "hub:c1"))
        val routeLifecycles = mutableMapOf<String, Lifecycle.State>()
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                Box(Modifier.size(300.dp, 240.dp).testTag("rewind-reused-container")) {
                    OkouNavDisplay(
                        backStack = stack,
                        modifier = Modifier.fillMaxSize(),
                        contentKey = { route ->
                            if (route.startsWith("hub:") || route.startsWith("start:")) "list"
                            else "detail"
                        },
                        onBack =
                            if (stack.size > 1) {
                                { stack = stack.dropLast(1) }
                            } else {
                                null
                            },
                        transition = { from, to ->
                            when {
                                from == "hub:c1" && to == "detail:c1" ->
                                    WorkspacePageTransition(WorkspacePageDirection.Pop)
                                from == "hub:c1" && to == "detail:c2" -> null
                                from == "detail:c2" && to == "start:c2" ->
                                    WorkspacePageTransition(WorkspacePageDirection.Pop)
                                from == "detail:c2" && to == "hub:c2" ->
                                    WorkspacePageTransition(WorkspacePageDirection.Push)
                                from == "hub:c2" && to == "detail:c2" ->
                                    WorkspacePageTransition(WorkspacePageDirection.Pop)
                                else -> null
                            }
                        },
                    ) { route ->
                        val owner = LocalLifecycleOwner.current
                        DisposableEffect(owner, route) {
                            routeLifecycles[route] = owner.lifecycle.currentState
                            val observer = LifecycleEventObserver { _, _ ->
                                routeLifecycles[route] = owner.lifecycle.currentState
                            }
                            owner.lifecycle.addObserver(observer)
                            onDispose { owner.lifecycle.removeObserver(observer) }
                        }
                        Box(
                            Modifier.fillMaxSize()
                                .background(
                                    if (route.startsWith("hub:")) Color.Blue else Color.Red,
                                )
                                .testTag("reused-$route"),
                        ) {
                            Text(route)
                        }
                    }
                }
            }
        }
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(backInput) }
        compose.onNodeWithTag("reused-hub:c1").assertIsDisplayed()

        // 1) Cancelled back drag on hub:c1 (seeking "detail" / detail:c1) followed mid-rewind by
        // an instant (null) switch to detail:c2 (same "detail" scene key) must snap immediately
        // instead of playing a predictive-pop exit of hub:c1 over detail:c2.
        drag(progress = 0.6f)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backInput.backCancelled()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithTag("reused-detail:c1", useUnmergedTree = true).assertExists()

            compose.runOnIdle {
                stack = listOf("start:c2", "detail:c2")
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithTag("reused-detail:c2").assertIsDisplayed()
            compose.onNodeWithTag("reused-hub:c1", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(Lifecycle.State.RESUMED, routeLifecycles["detail:c2"])
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()

        // 2) Cancelled back drag on detail:c2 (seeking "list" / start:c2) followed mid-rewind by a
        // forward Push to hub:c2 (same "list" scene key) must reset the seeked rewind instead of
        // playing a backwards predictive-pop exit of detail:c2 over hub:c2.
        drag(progress = 0.6f)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backInput.backCancelled()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithTag("reused-start:c2", useUnmergedTree = true).assertExists()

            compose.runOnIdle {
                stack = listOf("detail:c2", "hub:c2")
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithTag("reused-hub:c2").assertIsDisplayed()
            compose.onNodeWithTag("reused-detail:c2", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(Lifecycle.State.RESUMED, routeLifecycles["hub:c2"])
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()

        // 3) A genuine predictive-back commit on the reused scene keys still finishes its exit.
        drag(progress = 0.6f)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backInput.backCompleted()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
                compose.onAllNodesWithTag("reused-detail:c2").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("reused-hub:c2", useUnmergedTree = true).assertExists()
            assertEquals(listOf("detail:c2"), stack)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        compose.onNodeWithTag("reused-detail:c2").assertIsDisplayed()
        compose.onNodeWithTag("reused-hub:c2", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(Lifecycle.State.RESUMED, routeLifecycles["detail:c2"])
    }

    private fun pageBounds(tag: String) =
        compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun render() {
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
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
                        transition = { from, to ->
                            WorkspacePageTransition(
                                if (to > from) WorkspacePageDirection.Push
                                else WorkspacePageDirection.Pop,
                            )
                        },
                    ) { page ->
                        val owner = LocalLifecycleOwner.current
                        val lifecycleState by owner.lifecycle.currentStateAsState()
                        val interactive = LocalDestinationInteractive.current
                        val destinationResumed = rememberDestinationResumed()
                        firstCompositionResumed.putIfAbsent(page, destinationResumed)
                        firstCompositionLifecycle.putIfAbsent(page, lifecycleState)
                        interactiveByPage[page] = interactive
                        DisposableEffect(owner, page) {
                            lifecycles[page] = owner.lifecycle.currentState
                            val observer = LifecycleEventObserver { _, _ ->
                                lifecycles[page] = owner.lifecycle.currentState
                            }
                            owner.lifecycle.addObserver(observer)
                            onDispose { owner.lifecycle.removeObserver(observer) }
                        }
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

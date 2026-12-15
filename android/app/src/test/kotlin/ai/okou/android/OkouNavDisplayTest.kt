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
    fun midPopAndPredictiveCommitBlockExitingControlsAndAcceptClicksOnceSettled() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithTag("nav-page-1").assertIsDisplayed()

        // Normal Pop keeps the exiting page on top and non-interactive until exit finishes.
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                backStack = listOf(0)
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("nav-page-0").performClick()
            assertEquals(null, clicksByPage[1])
            compose.mainClock.advanceTimeBy(300)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("nav-page-0").performClick()
        assertEquals(1, clicksByPage[0])
        assertEquals(null, clicksByPage[1])

        // Predictive back commit keeps the exiting page non-interactive until it unmounts,
        // then hands clicks cleanly to the returning destination.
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
            compose.onNodeWithTag("nav-page-0").performTouchInput { up() }
            assertEquals(null, clicksByPage[1])
            compose.mainClock.advanceTimeBy(250)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        compose.onNodeWithTag("nav-page-1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("nav-page-0").performClick()
        assertEquals(2, clicksByPage[0])
        assertEquals(null, clicksByPage[1])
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
            // Mid-Push (0 -> 1): predictive back waits for the Push to settle without corrupting
            // foreground state, cancels cleanly, and works once settled.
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
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
            assertEquals(Lifecycle.State.RESUMED, lifecycles[1])

            compose.runOnIdle {
                backInput.backCancelled()
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(300)
            assertEquals(fullBounds, pageBounds("nav-page-1"))
            compose.onNodeWithTag("nav-page-0", useUnmergedTree = true).assertDoesNotExist()
            assertEquals(listOf(0, 1), backStack)

            // Once settled, predictive back shrinks page 1 and reveals a STARTED underlay.
            compose.runOnIdle {
                backInput.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
                backInput.backProgressed(
                    NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.6f),
                )
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(32)
            val settledDragged = pageBounds("nav-page-1")
            assertTrue(
                "Expected settled page 1 to shrink from $fullBounds, saw $settledDragged",
                settledDragged.width < fullBounds.width,
            )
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

            // Mid-Pop (2 -> 1): predictive back keeps page 1 as foreground instead of reverting to
            // exiting page 2, and commits Back cleanly to page 0.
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
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithTag("nav-page-1").assertIsDisplayed()
            assertEquals(Lifecycle.State.RESUMED, lifecycles[1])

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

    private fun pageBounds(tag: String) =
        compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun render() {
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                BackHandler { outerBacks++ }
                Box(Modifier.size(containerWidth, containerHeight)) {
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

package ai.okou.android

import ai.okou.android.WorkspacePageDirection as Direction
import android.graphics.Insets
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.width
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SceneStrategy
import androidx.navigation3.scene.SceneStrategyScope
import androidx.navigationevent.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

/** A push or pop well on its way: past its settle frames and a quarter of the width. */
internal const val MidSlideMillis = 144L
/** Longer than a whole slide with its settle frames. */
internal const val WholeSlideMillis = 480L

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouNavDisplayTest : OkouNavDisplayFixture() {
    private val lifecycles = mutableMapOf<Int, Lifecycle.State>()
    private val interactiveByPage = mutableMapOf<Int, Boolean>()
    private val firstCompositionResumed = mutableMapOf<Int, Boolean>()
    private val firstCompositionLifecycle = mutableMapOf<Int, Lifecycle.State>()
    private val drawsByPage = mutableMapOf<Int, Int>()
    override val pageModifier: (Int) -> Modifier = { page ->
        Modifier.drawBehind { drawsByPage[page] = (drawsByPage[page] ?: 0) + 1 }
    }
    override val observePage: @Composable (Int) -> Unit = { page ->
        val owner = LocalLifecycleOwner.current
        val lifecycleState by owner.lifecycle.currentStateAsState()
        val interactive = LocalDestinationInteractive.current
        firstCompositionResumed.putIfAbsent(page, rememberDestinationResumed())
        firstCompositionLifecycle.putIfAbsent(page, lifecycleState)
        interactiveByPage[page] = interactive
        ObservePageLifecycle(page, lifecycles)
    }

    @Test
    fun pushAndPopCapExitingEntryLifecycleToCreatedWhileForegroundIsResumed() {
        render()
        pageNode(0).assertIsDisplayed()
        assertEquals(true, firstCompositionResumed[0])
        assertEquals(Lifecycle.State.RESUMED, firstCompositionLifecycle[0])
        assertPageState(0, Lifecycle.State.RESUMED, interactive = true)
        withManualClock {
            fun verifyTransition(active: Int, exiting: Int, vararg stack: Int) {
                applyStack(*stack)
                compose.mainClock.advanceTimeBy(MidSlideMillis)
                pageNode(active).assertIsDisplayed()
                pageNode(exiting).assertDoesNotExist()
                pageNode(exiting, unmerged = true).assertExists()
                assertPageState(active, Lifecycle.State.RESUMED, interactive = true)
                assertPageState(exiting, Lifecycle.State.CREATED, interactive = false)
                compose.mainClock.advanceTimeBy(WholeSlideMillis)
                pageNode(exiting, unmerged = true).assertDoesNotExist()
            }
            verifyTransition(active = 1, exiting = 0, 0, 1)
            verifyTransition(active = 0, exiting = 1, 0)
        }
    }

    @Test
    fun predictiveBackSlidesForegroundRevealsStartedUnderlayAndSupportsCancelAndCommit() {
        renderOnPage1()
        val original = pageUnclipped(1)
        drag(progress = 0.8f)
        val dragged = pageUnclipped(1)
        val diagnostic = "Expected page 1 to slide right from $original, saw $dragged"
        assertTrue(diagnostic, dragged.left > original.left)
        assertEquals(original.width.value, dragged.width.value, 0.5f)
        assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
        pageNode(0, unmerged = true).assertExists()
        pageNode(0).assertDoesNotExist()
        assertPageState(0, Lifecycle.State.STARTED, interactive = false)
        withManualClock {
            applyOnIdle { backInput.backCancelled() }
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            val rewinding = pageUnclipped(1)
            val message = "Expected page 1 to rewind from $dragged toward $original, saw $rewinding"
            assertTrue(message, rewinding.left > original.left && rewinding.left < dragged.left)
            pageNode(0, unmerged = true).assertExists()
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
        }
        assertEquals(original, pageUnclipped(1))
        pageNode(0, unmerged = true).assertDoesNotExist()
        assertEquals(listOf(0, 1), backStack)
        drag(progress = 0.8f)
        assertTrue(pageUnclipped(1).left > original.left)
        withManualClock {
            compose.runOnIdle { backInput.backCompleted() }
            advanceUntilExists("nav-page-0")
            pageNode(1).assertDoesNotExist()
            pageNode(1, unmerged = true).assertExists()
            assertEquals(listOf(0), backStack)
            assertPageState(0, Lifecycle.State.RESUMED, interactive = true)
            assertPageState(1, Lifecycle.State.CREATED, interactive = false)
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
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
    fun imeVisibilitySuppressesPredictiveDragWhileDeliveringBackOnCommit() =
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
        completeBack()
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
    fun backGestureDuringInFlightTransitionSkipsPreviewSeekAndStillCompletesBack() {
        render()
        pageNode(0).assertIsDisplayed()
        val fullBounds = pageUnclipped(0)
        withManualClock {
            // Mid-Push (0 -> 1): starting predictive back while the transition is still settling
            // skips preview seeking instead of corrupting the in-flight transition, and cancelling
            // lets page 1 settle cleanly.
            applyStack(0, 1)
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            pageNode(1).assertIsDisplayed()
            pageNode(0, unmerged = true).assertExists()
            applyOnIdle { startBackDrag(0.6f) }
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            pageNode(1).assertIsDisplayed()
            assertEquals(fullBounds.width.value, pageUnclipped(1).width.value, 0.5f)
            assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
            assertEquals(Lifecycle.State.CREATED, lifecycles[0])
            applyOnIdle { backInput.backCancelled() }
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            assertEquals(fullBounds, pageUnclipped(1))
            pageNode(0, unmerged = true).assertDoesNotExist()
            assertEquals(listOf(0, 1), backStack)
            // Mid-Pop (2 -> 1): starting predictive back while unsettled skips preview seeking
            // without reviving exiting page 2, and completing Back still pops cleanly to page 0.
            applyStack(0, 1, 2)
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            pageNode(2).assertIsDisplayed()
            applyStack(0, 1)
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            pageNode(1).assertIsDisplayed()
            pageNode(2, unmerged = true).assertExists()
            applyOnIdle { startBackDrag(0.6f) }
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            pageNode(1).assertIsDisplayed()
            assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
            pageNode(0, unmerged = true).assertDoesNotExist()
            applyOnIdle { backInput.backCompleted() }
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
            assertEquals(listOf(0), backStack)
            pageNode(0).assertIsDisplayed()
            pageNode(1, unmerged = true).assertDoesNotExist()
            pageNode(2, unmerged = true).assertDoesNotExist()
        }
    }

    @Test
    fun predictiveBackAtZeroProgressSkipsUnderlayDrawUntilDragged() {
        renderStack(0, 1)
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
            val event = NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.4f)
            backInput.backProgressed(event)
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
        completeBack()
        compose.onNodeWithTag("local-ref-page-1").assertIsDisplayed()
        completeBack()
        compose.onNodeWithTag("local-ref-page-0").assertIsDisplayed()
        assertEquals(listOf(2, 1), poppedFrom)
    }

    @Test
    fun backReturnsToThePageAsItWasLeftAndAPoppedPageStartsOver() {
        // A route a Bundle cannot hold, as most of the app's are.
        class Route(val name: String) {
            override fun toString() = name
        }
        val index = Route("index")
        val detail = Route("detail")
        var stack by mutableStateOf(listOf(index))
        setThemedContent {
            Box(Modifier.size(300.dp, 240.dp)) {
                OkouNavDisplay(backStack = stack, onBack = { stack = stack.dropLast(1) }) { route ->
                    LazyColumn(Modifier.fillMaxSize().testTag(route.name)) {
                        items(100) { Text("${route.name} $it", Modifier.height(48.dp)) }
                    }
                }
            }
        }
        compose.onNodeWithTag("index").performScrollToIndex(40)
        compose.onNodeWithText("index 40").assertIsDisplayed()
        compose.runOnIdle { stack = listOf(index, detail) }
        compose.onNodeWithTag("detail").performScrollToIndex(60)
        compose.onNodeWithText("detail 60").assertIsDisplayed()
        compose.onNodeWithTag("index").assertDoesNotExist()
        compose.runOnIdle { backInput.backCompleted() }
        compose.onNodeWithText("index 40").assertIsDisplayed()
        compose.runOnIdle { stack = listOf(index, detail) }
        compose.onNodeWithText("detail 0").assertIsDisplayed()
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
        completeBack()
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
                    Box(Modifier.fillMaxSize().background(color).testTag("non-prefix-page-$page")) {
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
            compose.mainClock.advanceTimeBy(MidSlideMillis)
            applyOnIdle { backInput.backCompleted() }
            advanceUntilExists("non-prefix-page-1")
            val frame = capturePixels("non-prefix")
            assertDimmedRed(frame.sample(0.02f), 0.75f..1.0f, maxBlue = 0.1f)
            val rightSide = frame.sample(0.85f)
            val diagnostic = "Expected opaque exiting blue page above red underlay, saw $rightSide"
            assertTrue(diagnostic, rightSide.blue > 0.95f && rightSide.red < 0.05f)
            compose.mainClock.advanceTimeBy(WholeSlideMillis)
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
            val message =
                "Expected rewinding underlay to remain parallaxed left of $rewindContainerLeft " +
                    "within 25%, saw $rewindPage0Left"
            assertTrue(message, (rewindContainerLeft - rewindPage0Left) in 1f..75.5f)
            // Non-predictive Push mid-rewind must clear drag-tracking state even before settling.
            applyStack(0, 1, 2)
            compose.mainClock.advanceTimeBy(MidSlideMillis)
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
            if (page0Mounted) assertEquals(Lifecycle.State.CREATED, lifecycles[0])
            // Advance well into page 1's return while keeping page 1 unsettled (page 2 still
            // mounted in transition), confirm page 1 cleared its stale predictive drag offset in
            // RectManager, then perform a programmatic non-drag Pop 1 -> 0; it must use standard
            // slide-over easing rather than the stale predictive pop with linear seek.
            compose.mainClock.advanceTimeBy(176)
            pageNode(2, unmerged = true).assertExists()
            val containerLeft = unclippedPageBounds("nav-container").left
            assertLeftMatchesBounds(1, expectedLeft = containerLeft)
            navigateAndAwait(0)
            // Page 0 stayed mounted since the interrupted rewind so advanceTimeUntil returns on
            // frame 0; by the middle of the slide OkouMotion.pageEasing is past 25% width.
            compose.mainClock.advanceTimeBy(MidSlideMillis - PageSettleFrames * 16)
            pageNode(0).assertIsDisplayed()
            pageNode(1, unmerged = true).assertExists()
            val page1Left = assertLeftMatchesBounds(1, unmerged = true)
            val reason =
                "Expected standard slide-over pop to accelerate past 25% width, " +
                    "saw ${page1Left - containerLeft}"
            assertTrue(reason, (page1Left - containerLeft) > containerWidth * 0.25f)
            val page0Left = pageUnclipped(0).left
            val failureMessage =
                "Expected returning underlay page 0 to parallax from left of $containerLeft, " +
                    "saw $page0Left"
            assertTrue(failureMessage, page0Left < containerLeft)
            val frame = capturePixels()
            val bottomCenter = frame.sample(0.5f, 0.99f)
            assertTrue(
                "Expected opaque exiting blue page 1 at center, saw $bottomCenter",
                bottomCenter.blue > 0.95f && bottomCenter.red < 0.05f && bottomCenter.green < 0.05f,
            )
            assertDimmedRed(frame.sample(0.02f), 0.75f..0.995f)
            assertDimmedRed(frame.sample(0.2f), 0.75f..0.995f)
        }
        compose.waitForIdle()
        pageNode(0).assertIsDisplayed()
        val expected = unclippedPageBounds("nav-container").left.value
        assertEquals(expected, pageUnclipped(0).left.value, 0.5f)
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
                    transition = { from, to, _ -> if (from == to) null else Direction.Push },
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
        drag(progress = 0.5f)
        val draggedLeft = pageUnclipped(1).left
        // On commit, the opaque top page continues sliding right from its release offset while the
        // underlay finishes parallaxing back to rest and lifts its scrim.
        withManualClock {
            applyOnIdle { backInput.backCompleted() }
            var sawIntermediateSlide = false
            repeat(20) {
                compose.drawFrame()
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
                    )
                        sawIntermediateSlide = true
                }
            }
            val message =
                "Expected predictive-back commit to continue sliding smoothly from release"
            assertTrue(message, sawIntermediateSlide)
            compose.advanceAndSettle(200)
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
        val message =
            "Expected right slide to stay clipped inside $containerBounds, saw ${pageBounds("nav-page-1")}"
        assertTrue(message, pageBounds("nav-page-1").right <= containerBounds.right + 0.5f)
        cancelBack()
        drag(progress = 0.8f, edge = NavigationEvent.EDGE_RIGHT)
        assertTrue(pageUnclipped(1).left < initial.left)
        val reason =
            "Expected left slide to stay clipped inside $containerBounds, saw ${pageBounds("nav-page-1")}"
        assertTrue(reason, pageBounds("nav-page-1").left >= containerBounds.left - 0.5f)
        cancelBack()
    }

    @Test
    fun multiPaneSceneScopedLiveTransitionLayerIsNotOverwrittenBySceneLifecycleDecorator() {
        var coverFirstEntry by mutableStateOf(false)
        val observedLifecycle = mutableMapOf<Int, Lifecycle.State>()
        val observedEffective = mutableMapOf<Int, Lifecycle.State>()
        val observedResumed = mutableMapOf<Int, Boolean>()
        val observedInteractive = mutableMapOf<Int, Boolean>()

        val twoEntryStrategy =
            object : SceneStrategy<Int> {
                override fun SceneStrategyScope<Int>.calculateScene(
                    entries: List<NavEntry<Int>>,
                ): Scene<Int>? {
                    if (entries.size < 2) return null
                    val first = entries[0]
                    val second = entries[1]
                    return object : Scene<Int> {
                        override val key: Any = "two-entry"
                        override val entries: List<NavEntry<Int>> = listOf(first, second)
                        override val previousEntries: List<NavEntry<Int>> = emptyList()
                        override val content: @Composable () -> Unit = {
                            Box(Modifier.fillMaxSize()) {
                                LiveTransitionLayer(
                                    active = !coverFirstEntry,
                                    maxLifecycle =
                                        if (coverFirstEntry) Lifecycle.State.CREATED
                                        else Lifecycle.State.RESUMED,
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    first.Content()
                                }
                                Box(Modifier.fillMaxSize()) { second.Content() }
                            }
                        }
                    }
                }
            }

        setThemedContent(registerBackInput = false) {
            val strategies = remember { listOf(twoEntryStrategy) }
            Box(Modifier.size(300.dp, 240.dp)) {
                OkouNavDisplay(
                    backStack = listOf(0, 1),
                    modifier = Modifier.fillMaxSize(),
                    sceneStrategies = strategies,
                ) { page ->
                    val owner = LocalLifecycleOwner.current
                    val state by owner.lifecycle.currentStateAsState()
                    observedLifecycle[page] = state
                    observedEffective[page] = rememberEffectiveLifecycleState()
                    observedResumed[page] = rememberDestinationResumed()
                    observedInteractive[page] = LocalDestinationInteractive.current
                    Box(Modifier.fillMaxSize().testTag(pageTag(page)))
                }
            }
        }

        assertEquals(Lifecycle.State.RESUMED, observedLifecycle[0])
        assertEquals(Lifecycle.State.RESUMED, observedEffective[0])
        assertEquals(true, observedResumed[0])
        assertEquals(true, observedInteractive[0])
        assertEquals(Lifecycle.State.RESUMED, observedLifecycle[1])
        assertEquals(true, observedInteractive[1])

        applyOnIdle { coverFirstEntry = true }
        compose.waitForIdle()
        assertEquals(Lifecycle.State.CREATED, observedLifecycle[0])
        assertEquals(Lifecycle.State.CREATED, observedEffective[0])
        assertEquals(false, observedResumed[0])
        assertEquals(false, observedInteractive[0])
        assertEquals(Lifecycle.State.RESUMED, observedLifecycle[1])
        assertEquals(Lifecycle.State.RESUMED, observedEffective[1])
        assertEquals(true, observedResumed[1])
        assertEquals(true, observedInteractive[1])

        applyOnIdle { coverFirstEntry = false }
        compose.waitForIdle()
        assertEquals(Lifecycle.State.RESUMED, observedLifecycle[0])
        assertEquals(Lifecycle.State.RESUMED, observedEffective[0])
        assertEquals(true, observedResumed[0])
        assertEquals(true, observedInteractive[0])
    }

    @Test
    fun nonAnimatedSceneHandoffPreservesMovedEntryLifecycleOwnerAndInteractivity() {
        var wide by mutableStateOf(false)
        val detailOwners = mutableListOf<LifecycleOwner>()
        var detailPauseCount = 0
        var detailDisposals = 0
        var detailSawInactive = false
        var listMounted = false

        val twoPaneStrategy =
            object : SceneStrategy<String> {
                override fun SceneStrategyScope<String>.calculateScene(
                    entries: List<NavEntry<String>>,
                ): Scene<String>? {
                    if (!wide || entries.size < 2) return null
                    val first = entries[0]
                    val second = entries[1]
                    return object : Scene<String> {
                        override val key: Any = "two-pane"
                        override val entries: List<NavEntry<String>> = listOf(first, second)
                        override val previousEntries: List<NavEntry<String>> = emptyList()
                        override val content: @Composable () -> Unit = {
                            Row(Modifier.fillMaxSize()) {
                                Box(Modifier.weight(1f).fillMaxHeight()) { first.Content() }
                                Box(Modifier.weight(1f).fillMaxHeight()) { second.Content() }
                            }
                        }
                    }
                }
            }

        setThemedContent(registerBackInput = false) {
            val strategies = remember { listOf(twoPaneStrategy) }
            val stack = if (wide) listOf("list", "detail") else listOf("detail")
            Box(Modifier.size(300.dp, 240.dp)) {
                OkouNavDisplay(
                    backStack = stack,
                    modifier = Modifier.fillMaxSize(),
                    contentKey = { it },
                    sceneStrategies = strategies,
                    transition = { _, _, _ -> null },
                ) { entry ->
                    if (entry == "detail") {
                        val owner = LocalLifecycleOwner.current
                        val interactive = LocalDestinationInteractive.current
                        if (!interactive) detailSawInactive = true
                        SideEffect { detailOwners += owner }
                        DisposableEffect(Unit) { onDispose { detailDisposals++ } }
                        DisposableEffect(owner) {
                            val observer = LifecycleEventObserver { _, event ->
                                if (event == Lifecycle.Event.ON_PAUSE) detailPauseCount++
                            }
                            owner.lifecycle.addObserver(observer)
                            onDispose { owner.lifecycle.removeObserver(observer) }
                        }
                        Box(Modifier.fillMaxSize().testTag("handoff-detail"))
                    } else {
                        DisposableEffect(Unit) {
                            listMounted = true
                            onDispose { listMounted = false }
                        }
                        Box(Modifier.fillMaxSize().testTag("handoff-list"))
                    }
                }
            }
        }

        compose.onNodeWithTag("handoff-detail").assertIsDisplayed()
        assertFalse(listMounted)
        withManualClock {
            applyOnIdle { wide = true }
            compose.drawFrame()
            compose.advanceAndSettle(100)
            compose.onNodeWithTag("handoff-list").assertIsDisplayed()
            compose.onNodeWithTag("handoff-detail").assertIsDisplayed()
            assertTrue(listMounted)

            applyOnIdle { wide = false }
            compose.drawFrame()
            compose.advanceAndSettle(100)
            compose.onNodeWithTag("handoff-detail").assertIsDisplayed()
            compose.onNodeWithTag("handoff-list", useUnmergedTree = true).assertDoesNotExist()
            assertFalse(listMounted)
        }

        assertEquals(1, detailOwners.distinct().size)
        assertEquals(0, detailPauseCount)
        assertEquals(0, detailDisposals)
        assertFalse(detailSawInactive)
    }

    private fun pageBounds(tag: String) =
        compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun nonPrefixStack(step: Int) =
        when (step) {
            2 -> listOf(1, 2)
            1 -> listOf(0, 1)
            else -> listOf(0)
        }

    private fun unclippedPageBounds(tag: String) = compose.onNodeWithTag(tag).bounds()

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
        completeBack()
        pageNode(0).assertIsDisplayed()
        assertEquals(listOf(0), backStack)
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
}

internal abstract class OkouNavDisplayFixture {
    private val motion = TestMotionDurationScale()
    protected val scale = motion.state
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))
    protected val backInput = DirectNavigationEventInput()
    protected var backStack by mutableStateOf(listOf(0))
    protected var containerWidth by mutableStateOf(300.dp)
    protected var layoutDirection by mutableStateOf(LayoutDirection.Ltr)
    protected var label by mutableStateOf("Initial")
    protected var pauseOnDrag by mutableStateOf(false)
    protected var allowBack by mutableStateOf(true)
    protected var hostTick by mutableIntStateOf(0)
    protected var outerBacks = 0
    protected open val pageModifier: ((Int) -> Modifier)? = null
    protected open val observePage: (@Composable (Int) -> Unit)? = null

    protected fun pageTag(page: Int) = "nav-page-$page"

    protected fun pageNode(page: Int, unmerged: Boolean = false) =
        compose.onNodeWithTag(pageTag(page), useUnmergedTree = unmerged)

    protected fun pageUnclipped(page: Int, unmerged: Boolean = false) =
        pageNode(page, unmerged).bounds()

    protected fun pageLeft(page: Int, unmerged: Boolean = false) =
        pageUnclipped(page, unmerged).left.value

    protected fun capturePixels(tag: String = CONTAINER_TAG) =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()

    protected fun PixelMap.sample(xFraction: Float = 0.5f, yFraction: Float = 0.5f): Color =
        this[(width * xFraction).toInt(), (height * yFraction).toInt()]

    protected fun assertDimmedRed(
        color: Color,
        redRange: ClosedFloatingPointRange<Float> = 0.75f..0.99f,
        maxBlue: Float = 0.05f,
        maxGreen: Float? = null,
    ) =
        assertTrue(
            "Expected dimmed red underlay, saw $color",
            color.red in redRange &&
                color.blue < maxBlue &&
                (maxGreen == null || color.green < maxGreen),
        )

    protected fun assertLeftMatchesBounds(
        page: Int,
        unmerged: Boolean = false,
        expectedLeft: Dp? = null,
    ): Dp {
        val node = pageNode(page, unmerged)
        val unclippedLeft = node.bounds().left
        val boundsLeft =
            with(compose.density) { node.fetchSemanticsNode().boundsInRoot.left.toDp() }
        if (expectedLeft != null) assertEquals(expectedLeft.value, unclippedLeft.value, 0.5f)
        assertEquals(boundsLeft.value, unclippedLeft.value, 0.5f)
        return unclippedLeft
    }

    protected fun <T> withManualClock(block: () -> T): T = compose.withManualClock(block)

    protected fun applyOnIdle(block: () -> Unit) = compose.runOnIdle {
        block()
        Snapshot.sendApplyNotifications()
    }

    protected fun applyStack(vararg pages: Int) = applyOnIdle { backStack = pages.toList() }

    protected fun navigateAndAwait(vararg pages: Int) {
        applyStack(*pages)
        advanceUntilExists(pageTag(pages.last()))
    }

    protected fun advanceUntilExists(tag: String) =
        compose.mainClock.advanceTimeUntil(timeoutMillis = 96) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }

    protected fun pushPopTransition(from: Int, to: Int, stackDirection: Direction?) =
        stackDirection ?: if (to > from) Direction.Push else Direction.Pop

    protected fun setThemedContent(
        registerBackInput: Boolean = true,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) { content() }
        }
        if (registerBackInput)
            compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(backInput) }
    }

    protected fun renderOnPage1() {
        render()
        backStack = listOf(0, 1)
        pageNode(1).assertIsDisplayed()
    }

    protected fun renderStack(vararg pages: Int) {
        backStack = pages.toList()
        render()
        pageNode(pages.last()).assertIsDisplayed()
    }

    protected fun render() = setThemedContent {
        val tick = hostTick
        CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
            BackHandler { outerBacks++ }
            Box(Modifier.size(containerWidth, 240.dp).testTag(CONTAINER_TAG)) {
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
                    observePage?.invoke(page)
                    val color =
                        when (page) {
                            0 -> Color.Red
                            1 -> Color.Blue
                            else -> Color.Green
                        }
                    Box(
                        Modifier.fillMaxSize()
                            .then(pageModifier?.invoke(page) ?: Modifier)
                            .background(color)
                            .testTag(pageTag(page)),
                    ) {
                        Text(if (tick == 0) "Page $page: $label" else "Page $page #$tick")
                    }
                }
            }
        }
    }

    protected fun startBackDrag(progress: Float, edge: Int = NavigationEvent.EDGE_LEFT) {
        backInput.backStarted(NavigationEvent(swipeEdge = edge))
        backInput.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
    }

    protected fun drag(progress: Float, edge: Int = NavigationEvent.EDGE_LEFT) {
        compose.updateAndSettle { startBackDrag(progress, edge) }
    }

    protected fun cancelBack() {
        compose.updateAndSettle { backInput.backCancelled() }
    }

    protected fun completeBack() {
        compose.updateAndSettle { backInput.backCompleted() }
    }

    protected companion object {
        const val CONTAINER_TAG = "nav-container"
    }
}

class OkouNavRouteMetadataTest {
    @Test
    fun okouNavRouteChecksRuntimeTypeAndReturnsNullOnMismatch() {
        fun entryWithRoute(route: Any) =
            NavEntry(
                key = "detail",
                contentKey = "detail",
                metadata = mapOf(OkouNavRouteMetadataKey to route),
            ) {}
        val matching = entryWithRoute("detail")
        val mismatched = entryWithRoute(42)
        val missing = NavEntry(key = "detail", contentKey = "detail") {}

        assertEquals("detail", matching.okouNavRoute())
        assertNull(mismatched.okouNavRoute())
        assertNull(missing.okouNavRoute())
    }
}

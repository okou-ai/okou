package ai.okou.android

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewState
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.VideoViewerPage
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.artifacts.ViewerPagingFocus
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.BankingActionCard
import ai.okou.android.chat.BankingActionModel
import ai.okou.android.chat.BankingApiFixture
import ai.okou.android.chat.BankingCardKey
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationHistoryService
import ai.okou.android.chat.ConversationRoute
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.bankingBlock
import ai.okou.android.chat.bankingRequest
import ai.okou.android.chat.bankingStatusFixture
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.DirectConnectorDetailScreen
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewModelScope
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class OkouLiveTransitionEffectsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    private val input = DirectNavigationEventInput()
    private var showingDetail by mutableStateOf(true)

    @Test
    fun launchedWhenInteractiveRunsOnceAndDoesNotRestartOnInteractivityReversal() {
        var interactive by mutableStateOf(true)
        var key by mutableIntStateOf(1)
        var runs = 0
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                LaunchedWhenInteractive(key) { runs++ }
            }
        }

        compose.runOnIdle { assertEquals(1, runs) }

        compose.runOnIdle { interactive = false }
        compose.waitForIdle()
        compose.runOnIdle { interactive = true }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(1, runs) }

        compose.runOnIdle { key = 2 }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(2, runs) }
    }

    @Test
    fun launchedWhenInteractiveDefersOnUnderlayCancelsOnDragCancelAndRunsOnceOnCommit() {
        var runs = 0
        renderUnderlay { LaunchedWhenInteractive(Unit) { runs++ } }

        drag()
        compose.runOnIdle { assertEquals(0, runs) }

        compose.runOnIdle { input.backCancelled() }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(0, runs) }

        drag()
        compose.runOnIdle { assertEquals(0, runs) }

        compose.runOnIdle { input.backCompleted() }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(1, runs) }
    }

    @Test
    fun launchedWhenInteractiveDefersUnfinishedWorkUntilInteractiveAgain() {
        var interactive by mutableStateOf(true)
        var starts = 0
        var finishes = 0
        val layoutReady = CompletableDeferred<Unit>()
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                LaunchedWhenInteractive(Unit) {
                    starts++
                    layoutReady.await()
                    finishes++
                }
            }
        }

        compose.runOnIdle {
            assertEquals(1, starts)
            interactive = false
        }
        compose.runOnIdle { layoutReady.complete(Unit) }
        compose.runOnIdle {
            assertEquals(0, finishes)
            interactive = true
        }
        compose.runOnIdle {
            assertEquals(2, starts)
            assertEquals(1, finishes)
        }
    }

    @Test
    fun launchedWhileInteractiveCancelsWhenInactiveAndRestartsWhenInteractiveReturns() {
        var interactive by mutableStateOf(true)
        var starts = 0
        var active = false
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                LaunchedWhileInteractive(Unit) {
                    starts++
                    active = true
                    try {
                        awaitCancellation()
                    } catch (cancelled: CancellationException) {
                        active = false
                        throw cancelled
                    }
                }
            }
        }

        compose.runOnIdle {
            assertEquals(1, starts)
            assertTrue(active)
        }

        compose.runOnIdle { interactive = false }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(1, starts)
            assertFalse(active)
        }

        compose.runOnIdle { interactive = true }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(2, starts)
            assertTrue(active)
        }
    }

    @Test
    fun outgoingPageDoesNotHandleReleaseOfAnExistingPress() {
        showingDetail = false
        var clicks = 0
        var mounted = false
        renderUnderlay {
            DisposableEffect(Unit) {
                mounted = true
                onDispose { mounted = false }
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Button(onClick = { clicks++ }, modifier = Modifier.testTag("home-action")) {
                    Text("Home action")
                }
            }
        }

        val homeAction = compose.onNodeWithTag("home-action")
        compose.mainClock.autoAdvance = false
        try {
            homeAction.performTouchInput { down(center) }
            compose.runOnIdle { showingDetail = true }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(48)
            compose.waitForIdle()
            compose.onNodeWithTag("detail").assertExists()
            homeAction.assertDoesNotExist()
            compose.runOnIdle { assertTrue(mounted) }

            compose.onNodeWithTag("viewport").performTouchInput { up() }
            compose.runOnIdle { assertEquals(0, clicks) }
        } finally {
            compose.mainClock.autoAdvance = true
        }

        compose.runOnIdle { showingDetail = false }
        homeAction.performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun returningPageHandlesNewPressWhilePredictiveExitIsStillDrawing() {
        val actions = mutableListOf<String>()
        renderUnderlay(Modifier.clickable { actions += "detail" }) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Button(
                    onClick = { actions += "home" },
                    modifier = Modifier.testTag("home-action"),
                ) {
                    Text("Home action")
                }
            }
        }
        compose.onNodeWithTag("detail").performTouchInput { click() }
        drag()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { input.backCompleted() }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(48)
            compose.waitForIdle()
            compose.onNodeWithTag("detail").assertDoesNotExist()
            compose.onNodeWithTag("detail", useUnmergedTree = true).assertExists()
            val home = compose.onNodeWithTag("home-action")
            home.performTouchInput { click() }
            compose.runOnIdle { assertEquals(listOf("detail", "home"), actions) }

            home.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(320)
            compose.onNodeWithTag("detail", useUnmergedTree = true).assertDoesNotExist()
            home.performTouchInput { up() }
            compose.runOnIdle { assertEquals(listOf("detail", "home", "home"), actions) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun replacingEitherLivePageRetiresItsInProgressBackGesture() {
        var page by mutableIntStateOf(2)
        var parent by mutableIntStateOf(1)
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme {
                OkouNavDisplay(
                    backStack = listOf(parent, page),
                    viewport = IntSize(360, 640),
                    modifier = Modifier.size(360.dp, 640.dp),
                    onBack = { page = parent },
                    transition = { from, to ->
                        WorkspacePageTransition(
                            if (to > from) WorkspacePageDirection.Push
                            else WorkspacePageDirection.Pop,
                        )
                    },
                ) { current ->
                    Box(Modifier.fillMaxSize().testTag("page-$current"))
                }
            }
        }

        drag()
        compose.runOnIdle { page = 3 }
        compose.onNodeWithTag("page-3").assertExists()
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("page-3").assertExists()

        drag()
        compose.runOnIdle { parent = 2 }
        compose.waitForIdle()
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("page-3").assertExists()

        drag()
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("page-2").assertExists()
    }

    @Test
    fun replacingAConversationInTheSamePaneRetiresItsBackGesture() {
        var chat by mutableStateOf("first-chat")
        var showList by mutableStateOf(false)
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme {
                WorkspaceTwoPaneLayout(
                    listWidth = null,
                    showList = showList,
                    showDetail = !showList,
                    composerKey = chat,
                    predictiveBack =
                        if (showList) null
                        else WorkspacePaneBack(WorkspacePane.Start) { showList = true },
                    list = { Box(it.testTag("chat-list")) },
                    detail = { Box(it.testTag(chat)) },
                )
            }
        }

        val settledBounds = compose.onNodeWithTag("first-chat").getUnclippedBoundsInRoot()
        drag()
        compose.runOnIdle { chat = "replacement-chat" }
        compose.onNodeWithTag("replacement-chat").assertExists()
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("replacement-chat").assertExists()

        drag()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { input.backCancelled() }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.runOnIdle { chat = "next-chat" }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(48)
            compose.waitForIdle()
            assertEquals(
                settledBounds,
                compose.onNodeWithTag("next-chat").getUnclippedBoundsInRoot(),
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }

        drag()
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("chat-list").assertExists()
    }

    @Test
    fun coveringAConversationRetiresItsBackGestureWhileItsLayerIsStillMounted() {
        showingDetail = false
        var showingConversation by mutableStateOf(true)
        var workspaceMounted = false
        renderUnderlay {
            DisposableEffect(Unit) {
                workspaceMounted = true
                onDispose { workspaceMounted = false }
            }
            OkouNavDisplay(
                backStack = if (showingConversation) listOf(false, true) else listOf(false),
                viewport = IntSize(360, 640),
                modifier = Modifier.fillMaxSize(),
                onBack =
                    if (showingConversation) {
                        { showingConversation = false }
                    } else null,
                transition = { _, to ->
                    WorkspacePageTransition(
                        if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                    )
                },
            ) { conversation ->
                Box(Modifier.fillMaxSize().testTag(if (conversation) "conversation" else "home"))
            }
        }

        val conversation = compose.onNodeWithTag("conversation")
        val settled = conversation.getUnclippedBoundsInRoot()
        drag()
        assertTrue(conversation.getUnclippedBoundsInRoot().left > settled.left)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { showingDetail = true }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(48)
            compose.waitForIdle()
            compose.onNodeWithTag("detail").assertExists()
            compose.runOnIdle {
                assertTrue(workspaceMounted)
                input.backCompleted()
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }

        drag()
        compose.runOnIdle { input.backCompleted() }
        conversation.assertExists()
        assertEquals(settled, conversation.getUnclippedBoundsInRoot())

        drag()
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("home").assertExists()
    }

    @Test
    fun brieflyCoveringTheFallbackPageRetiresItsBackGesture() {
        var interactive by mutableStateOf(true)
        var detail by mutableStateOf(true)
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                LiveDestinationBackHandler(enabled = detail) { detail = false }
                Box(Modifier.fillMaxSize().testTag(if (detail) "detail" else "home"))
            }
        }

        drag()
        compose.runOnIdle { interactive = false }
        compose.waitForIdle()
        compose.runOnIdle { interactive = true }
        compose.waitForIdle()
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("detail").assertExists()

        drag()
        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("home").assertExists()
    }

    @Test
    fun lifecycleResumeEffectDefersOnStartedUnderlayAndRunsOnCommit() {
        var resumes = 0
        var pauses = 0
        var active = false
        renderUnderlay {
            LifecycleResumeEffect(Unit) {
                resumes++
                active = true
                onPauseOrDispose {
                    pauses++
                    active = false
                }
            }
        }

        drag()
        compose.runOnIdle {
            assertEquals(0, resumes)
            assertEquals(0, pauses)
            assertFalse(active)
        }

        compose.runOnIdle { input.backCancelled() }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(0, resumes)
            assertEquals(0, pauses)
            assertFalse(active)
        }

        drag()
        compose.runOnIdle { input.backCompleted() }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(1, resumes)
            assertEquals(0, pauses)
            assertTrue(active)
        }

        compose.runOnIdle { showingDetail = true }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(1, resumes)
            assertEquals(1, pauses)
            assertFalse(active)
        }
    }

    @Test
    fun startedLifecycleWithDefaultInteractivityDefersPrimitivesAndLatchesCompletionAcrossPause() {
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        var resumedNow = true
        var activated = true
        var oneShotRuns = 0
        var whileStarts = 0
        var whileActive = false
        var backCalls = 0
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            ScopedEntryLifecycleOwner(maxState) {
                resumedNow = rememberDestinationResumed()
                activated = rememberDestinationActivated(Unit)
                LaunchedWhenInteractive(Unit) { oneShotRuns++ }
                LaunchedWhileInteractive(Unit) {
                    whileStarts++
                    whileActive = true
                    try {
                        awaitCancellation()
                    } catch (cancelled: CancellationException) {
                        whileActive = false
                        throw cancelled
                    }
                }
                LiveDestinationBackHandler { backCalls++ }
            }
        }

        compose.runOnIdle {
            assertFalse(resumedNow)
            assertFalse(activated)
            assertEquals(0, oneShotRuns)
            assertEquals(0, whileStarts)
            assertFalse(whileActive)
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backCompleted()
            assertEquals(0, backCalls)
            maxState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(resumedNow)
            assertTrue(activated)
            assertEquals(1, oneShotRuns)
            assertEquals(1, whileStarts)
            assertTrue(whileActive)
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backCompleted()
            assertEquals(1, backCalls)
            maxState = Lifecycle.State.STARTED
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertFalse(resumedNow)
            assertTrue(activated)
            assertEquals(1, oneShotRuns)
            assertEquals(1, whileStarts)
            assertFalse(whileActive)
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backCompleted()
            assertEquals(1, backCalls)
            maxState = Lifecycle.State.RESUMED
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(resumedNow)
            assertTrue(activated)
            assertEquals(1, oneShotRuns)
            assertEquals(2, whileStarts)
            assertTrue(whileActive)
        }
    }

    @Test
    fun scopedEntryLifecycleOwnerExposesInitialStateOnFirstCompositionFrame() {
        val observedResumed = mutableListOf<Lifecycle.State>()
        val observedStarted = mutableListOf<Lifecycle.State>()
        compose.setContent {
            ScopedEntryLifecycleOwner(Lifecycle.State.RESUMED) {
                observedResumed += LocalLifecycleOwner.current.lifecycle.currentStateAsState().value
            }
            ScopedEntryLifecycleOwner(Lifecycle.State.STARTED) {
                observedStarted += LocalLifecycleOwner.current.lifecycle.currentStateAsState().value
            }
        }

        compose.runOnIdle {
            assertTrue(observedResumed.isNotEmpty())
            assertFalse(Lifecycle.State.INITIALIZED in observedResumed)
            assertEquals(Lifecycle.State.RESUMED, observedResumed.first())

            assertTrue(observedStarted.isNotEmpty())
            assertFalse(Lifecycle.State.INITIALIZED in observedStarted)
            assertEquals(Lifecycle.State.STARTED, observedStarted.first())
        }
    }

    @Test
    fun scopedEntryLifecycleOwnerSynchronizesResumedHelpersOnSameFrameAsMaxStateChange() {
        var maxState by mutableStateOf(Lifecycle.State.STARTED)
        var resumedNow = true
        var activated = true
        var oneShotRuns = 0
        var nestedLifecycle: Lifecycle? = null
        val resumedStatesWhileInteractive = mutableListOf<Boolean>()
        val resumedStatesWhilePausedAfterCommit = mutableListOf<Boolean>()
        var committed = false
        compose.setContent {
            val currentMax = maxState
            ScopedEntryLifecycleOwner(currentMax) {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides (currentMax == Lifecycle.State.RESUMED),
                ) {
                    ScopedEntryLifecycleOwner(Lifecycle.State.RESUMED) {
                        nestedLifecycle = LocalLifecycleOwner.current.lifecycle
                        val interactive = LocalDestinationInteractive.current
                        resumedNow = rememberDestinationResumed()
                        activated = rememberDestinationActivated(Unit)
                        if (interactive) {
                            resumedStatesWhileInteractive += resumedNow
                        } else if (committed) {
                            resumedStatesWhilePausedAfterCommit += resumedNow
                        }
                        LaunchedWhenInteractive(Unit) { oneShotRuns++ }
                    }
                }
            }
        }

        compose.runOnIdle {
            assertFalse(resumedNow)
            assertFalse(activated)
            assertEquals(0, oneShotRuns)
            assertEquals(Lifecycle.State.STARTED, nestedLifecycle?.currentState)
        }

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                committed = true
                maxState = Lifecycle.State.RESUMED
            }
            var frames = 0
            while (frames < 5 && nestedLifecycle?.currentState != Lifecycle.State.RESUMED) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                frames++
            }
            assertEquals(Lifecycle.State.RESUMED, nestedLifecycle?.currentState)
            assertTrue(resumedStatesWhileInteractive.isNotEmpty())
            assertTrue(resumedStatesWhileInteractive.all { it })
            assertTrue(resumedNow)
            assertTrue(activated)
            assertEquals(1, oneShotRuns)

            compose.runOnIdle { maxState = Lifecycle.State.STARTED }
            frames = 0
            while (frames < 5 && nestedLifecycle?.currentState != Lifecycle.State.STARTED) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                frames++
            }
            assertEquals(Lifecycle.State.STARTED, nestedLifecycle?.currentState)
            assertTrue(resumedStatesWhilePausedAfterCommit.isNotEmpty())
            assertTrue(resumedStatesWhilePausedAfterCommit.none { it })
            assertFalse(resumedNow)
            assertTrue(activated)
            assertEquals(1, oneShotRuns)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun customLocalLifecycleOwnerOverridesOuterScopedEntryLifecycleState() {
        val startedOverride =
            object : LifecycleOwner {
                override val lifecycle =
                    LifecycleRegistry(this).apply { currentState = Lifecycle.State.STARTED }
            }
        val resumedOverride =
            object : LifecycleOwner {
                override val lifecycle =
                    LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            }
        var insideResumedOuter = true
        var insideStartedOuter = false
        compose.setContent {
            ScopedEntryLifecycleOwner(Lifecycle.State.RESUMED) {
                CompositionLocalProvider(LocalLifecycleOwner provides startedOverride) {
                    insideResumedOuter = rememberDestinationResumed()
                }
            }
            ScopedEntryLifecycleOwner(Lifecycle.State.STARTED) {
                CompositionLocalProvider(LocalLifecycleOwner provides resumedOverride) {
                    insideStartedOuter = rememberDestinationResumed()
                }
            }
        }

        compose.runOnIdle {
            assertFalse(insideResumedOuter)
            assertTrue(insideStartedOuter)
            startedOverride.lifecycle.currentState = Lifecycle.State.RESUMED
            resumedOverride.lifecycle.currentState = Lifecycle.State.STARTED
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(insideResumedOuter)
            assertFalse(insideStartedOuter)
        }
    }

    @Test
    fun conversationRouteVisibleFalsePausesChildLifecycleResumeEffect() {
        val promptId = "10000000-0000-4000-8000-000000000001"
        val failedId = "10000000-0000-4000-8000-000000000002"
        val historyService =
            object : ConversationHistoryService {
                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyArchive(url: String): List<HistoryEvent> =
                    error("No archive")

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    if (cursor.seqId >= 2L) return HistoryPage(emptyList(), cursor, false)
                    return HistoryPage(
                        listOf(
                            HistoryEvent.decode(
                                historyEventWire(
                                    promptId,
                                    1,
                                    threadId,
                                    type = "input.prompt",
                                    payload =
                                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Try again"}]}}""",
                                ),
                            ),
                            HistoryEvent.decode(
                                historyEventWire(
                                    failedId,
                                    2,
                                    threadId,
                                    type = "run.failed",
                                    payload = """{"error":"Failed reply"}""",
                                ),
                            ),
                        ),
                        HistoryCursor(failedId, 2),
                        false,
                    )
                }

                override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState = ReadState(CHAT_DATE)
            }
        val identity =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
        val storage =
            ChatCacheStore(compose.activity.application, temporary.newFolder(), Dispatchers.IO)
        val lease = storage.open(identity) { true }
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        val history =
            ConversationHistoryModel(
                historyService,
                lease,
                scope,
                { true },
                { throw AssertionError(it) },
                {},
                Dispatchers.IO,
            )
        val chat =
            ConfirmedChat(
                id = CHAT_PERSONAL,
                title = "Personal chat",
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val list =
            mutableStateOf(
                ChatListUiState(
                    confirmedAt = 1L,
                    threads = listOf(chat),
                    threadsByRecency = listOf(chat),
                ),
            )
        var routeVisible by mutableStateOf(false)
        var resumedCount = 0
        var active = false
        try {
            compose.runOnUiThread { history.open(chat) }
            compose.setContent {
                MaterialTheme {
                    ConversationRoute(
                        model = history,
                        threadId = CHAT_PERSONAL,
                        listState = list,
                        visible = routeVisible,
                        recovery = {
                            LifecycleResumeEffect(Unit) {
                                resumedCount++
                                active = true
                                onPauseOrDispose { active = false }
                            }
                            Text("Recovery")
                        },
                    )
                }
            }
            compose.waitUntil(5_000) {
                compose.runOnIdle { history.uiState.value.phase == HistoryPhase.Ready }
            }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(0, resumedCount)
                assertFalse(active)
            }

            compose.runOnIdle { routeVisible = true }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(1, resumedCount)
                assertTrue(active)
            }

            compose.runOnIdle { routeVisible = false }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(1, resumedCount)
                assertFalse(active)
            }
        } finally {
            scope.cancel()
            lease.close()
        }
    }

    @Test
    fun bankingActionCardDoesNotConsumeConnectLaunchWhileInactiveAndConsumesOnCommit() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(connected = false)
            val store = ViewModelStore()
            val cards = compose.runOnUiThread {
                ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            bankingActions =
                                BankingActionModel(
                                    api.service,
                                    api.composer.service,
                                    {},
                                    { throw it },
                                    scope,
                                ),
                        )
                    }
                    .also { store.put("cards", it) }
            }
            val model = checkNotNull(cards.bankingActions)
            val cardKey =
                BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
            var interactive by mutableStateOf(false)
            try {
                compose.runOnUiThread { model.activate(cardKey, bankingRequest) }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    model.state.value.status != null
                }
                compose.runOnUiThread { model.startConnect(cardKey) }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    model.state.value.connectLaunch != null
                }

                compose.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(
                            LocalDestinationInteractive provides interactive,
                            LocalConversationActionCards provides cards,
                        ) {
                            BankingActionCard(bankingBlock, "message")
                        }
                    }
                }
                compose.waitForIdle()

                compose.runOnIdle {
                    assertNotNull(model.state.value.connectLaunch)
                    assertNull(shadowOf(compose.activity).nextStartedActivity)
                }

                compose.runOnIdle { interactive = true }
                compose.waitForIdle()

                compose.runOnIdle {
                    assertNull(model.state.value.connectLaunch)
                    assertEquals(
                        "https://connect.finicity.com/fixture",
                        shadowOf(compose.activity).nextStartedActivity?.dataString,
                    )
                }
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun settingsTriggerDoesNotMountSheetWhileInactive() {
        var interactive by mutableStateOf(true)
        var sheetMounted = false
        var mountCount = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                    SettingsTrigger(
                        content = {
                            DisposableEffect(Unit) {
                                mountCount++
                                sheetMounted = true
                                onDispose { sheetMounted = false }
                            }
                            Text("Sheet")
                        },
                    ) { modifier, open ->
                        Button(onClick = open, modifier = modifier.testTag("open-trigger")) {
                            Text("Open")
                        }
                    }
                }
            }
        }

        compose.onNodeWithTag("open-trigger").performClick()
        compose.runOnIdle {
            assertEquals(1, mountCount)
            assertTrue(sheetMounted)
        }

        compose.runOnIdle { interactive = false }
        compose.waitForIdle()
        compose.runOnIdle { assertFalse(sheetMounted) }

        compose.runOnIdle { interactive = true }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(2, mountCount)
            assertTrue(sheetMounted)
        }
    }

    @Test
    fun directConnectorDetailWithOwnVisibilityDoesNotClaimModelWhileInactive() {
        ConnectorApiFixture().use { fixture ->
            val model = compose.runOnUiThread {
                ConnectorModel(fixture.service, { true }) { throw it }.apply { pause() }
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            try {
                renderUnderlay {
                    DirectConnectorDetailScreen(
                        model = model,
                        slug = "github",
                        ownsVisibility = true,
                        close = {},
                    )
                }

                drag()
                compose.runOnIdle {
                    assertFalse(model.isForeground)
                    assertNull(model.uiState.value.slug)
                }

                compose.runOnIdle { input.backCancelled() }
                compose.waitForIdle()
                compose.runOnIdle {
                    assertFalse(model.isForeground)
                    assertNull(model.uiState.value.slug)
                }

                drag()
                compose.runOnIdle { input.backCompleted() }
                compose.waitUntil(5_000) {
                    compose.runOnIdle { model.isForeground && model.uiState.value.slug == "github" }
                }
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    compose.runOnUiThread { model.viewModelScope.cancel() }
                    compose.waitUntil("connector model cancellation to complete", 5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }

    @Test
    fun videoViewerDoesNotStealFocusOnInteractivityReversalAfterPreservedEntry() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            var interactive by mutableStateOf(true)
            var preserve by mutableStateOf(false)
            var mountRead = false
            val preview =
                ArtifactPreviewState(
                    id = "video-1",
                    item = ArtifactItem("video-1", "Clip", ArtifactKind.Video, null),
                    problem = ArtifactProblem.Unavailable,
                )
            compose.setContent {
                MaterialTheme {
                    LiveTransitionContent(
                        updateTransition(true, label = "Video viewer layer"),
                        enterMillis = 0,
                        enterDelayMillis = 0,
                        exitMillis = 0,
                        modifier = Modifier.size(360.dp, 640.dp),
                        liveState = interactive,
                        enabled = false,
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            Button(onClick = {}, modifier = Modifier.testTag("sibling")) {
                                Text("Sibling")
                            }
                            VideoViewerPage(
                                source = ViewerMediaSource.Artifact(preview, model = null),
                                description = "Clip",
                                modifier = Modifier.size(360.dp, 400.dp),
                                active = true,
                                paging = false,
                                autoPlay = false,
                                animationScale = 0f,
                                pagingFocus =
                                    ViewerPagingFocus(
                                        actions =
                                            listOf(CustomAccessibilityAction("Next") { true }),
                                        focusForPaging = true,
                                        preserveEntryFocus = {
                                            // Simulate focus reservation changing between mount and
                                            // effect.
                                            if (!mountRead) {
                                                mountRead = true
                                                false
                                            } else {
                                                preserve
                                            }
                                        },
                                    ),
                            )
                        }
                    }
                }
            }
            compose.runOnIdle { preserve = true }
            compose.waitForIdle()

            val sibling = compose.onNodeWithTag("sibling")
            sibling.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            sibling.assertIsFocused()

            compose.runOnIdle {
                preserve = false
                interactive = false
            }
            compose.waitForIdle()
            compose.runOnIdle { interactive = true }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Clip").assertIsNotFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun renderUnderlay(
        detailModifier: Modifier = Modifier,
        underlay: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme {
                OkouNavDisplay(
                    backStack = if (showingDetail) listOf(false, true) else listOf(false),
                    viewport = IntSize(360, 640),
                    modifier = Modifier.size(360.dp, 640.dp).testTag("viewport"),
                    onBack =
                        if (showingDetail) {
                            { showingDetail = false }
                        } else null,
                    transition = { _, to ->
                        WorkspacePageTransition(
                            if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                        )
                    },
                ) { detail ->
                    if (detail) {
                        Box(detailModifier.fillMaxSize().background(Color.Blue).testTag("detail"))
                    } else {
                        underlay()
                    }
                }
            }
        }
    }

    private fun drag() {
        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backProgressed(
                NavigationEvent(progress = 0.72f, swipeEdge = NavigationEvent.EDGE_LEFT),
            )
        }
        compose.waitForIdle()
    }
}

package ai.okou.android

import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewState
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.VideoViewerPage
import ai.okou.android.artifacts.ViewerMediaSource
import ai.okou.android.artifacts.ViewerPagingFocus
import ai.okou.android.chat.BankingActionModel
import ai.okou.android.chat.BankingApiFixture
import ai.okou.android.chat.BankingCardKey
import ai.okou.android.chat.BankingConversationCard
import ai.okou.android.chat.ChatActionContinuation
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.ConversationRoute
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.LocalConversationActionCards
import ai.okou.android.chat.bankingBlock
import ai.okou.android.chat.bankingRequest
import ai.okou.android.chat.bankingStatusFixture
import android.os.Looper
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.navigationevent.NavigationEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class OkouLiveTransitionEffectsTest : OkouLiveTransitionFixture() {

    @Test
    fun launchedWhenInteractiveRunsOnceAndDoesNotRestartOnInteractivityReversal() {
        var interactive by mutableStateOf(true)
        var key by mutableIntStateOf(1)
        var runs = 0
        setInteractiveContent({ interactive }) { LaunchedWhenInteractive(key) { runs++ } }

        compose.runOnIdle { assertEquals(1, runs) }
        setAndWait { interactive = false }
        setAndWait { interactive = true }
        compose.runOnIdle { assertEquals(1, runs) }
        setAndWait { key = 2 }
        compose.runOnIdle { assertEquals(2, runs) }
    }

    @Test
    fun launchedWhenInteractiveDefersOnUnderlayCancelsOnDragCancelAndRunsOnceOnCommit() {
        var runs = 0
        renderUnderlay { LaunchedWhenInteractive(Unit) { runs++ } }

        drag()
        compose.runOnIdle { assertEquals(0, runs) }
        cancelBack()
        compose.runOnIdle { assertEquals(0, runs) }
        drag()
        compose.runOnIdle { assertEquals(0, runs) }
        commitBack()
        compose.runOnIdle { assertEquals(1, runs) }
    }

    @Test
    fun launchedWhenInteractiveDefersUnfinishedWorkUntilInteractiveAgain() {
        var interactive by mutableStateOf(true)
        var starts = 0
        var finishes = 0
        val layoutReady = CompletableDeferred<Unit>()
        setInteractiveContent({ interactive }) {
            LaunchedWhenInteractive(Unit) {
                starts++
                layoutReady.await()
                finishes++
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
        setInteractiveContent({ interactive }) {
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

        compose.runOnIdle {
            assertEquals(1, starts)
            assertTrue(active)
        }
        setAndWait { interactive = false }
        compose.runOnIdle {
            assertEquals(1, starts)
            assertFalse(active)
        }
        setAndWait { interactive = true }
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
        compose.runWithManualClock {
            homeAction.performTouchInput { down(center) }
            compose.runOnIdle { showingDetail = true }
            advanceFrameAndIdle(48)
            compose.onNodeWithTag("detail").assertExists()
            homeAction.assertDoesNotExist()
            compose.runOnIdle { assertTrue(mounted) }

            compose.onNodeWithTag("viewport").performTouchInput { up() }
            compose.runOnIdle { assertEquals(0, clicks) }
        }

        compose.runOnIdle { showingDetail = false }
        homeAction.performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun returningPageKeepsExitingLayerNonInteractiveAndHandlesPressOnceSettled() {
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
        drag(progress = 0.05f)
        compose.runWithManualClock {
            compose.runOnIdle { input.backCompleted() }
            advanceFrameAndIdle(32)
            compose.onNodeWithTag("detail").assertDoesNotExist()
            compose.onNodeWithTag("detail", useUnmergedTree = true).assertExists()
            val home = compose.onNodeWithTag("home-action")
            // Tapping while the exiting page is still drawing must not trigger exiting controls.
            home.performTouchInput { click() }
            compose.runOnIdle { assertEquals(listOf("detail"), actions) }

            compose.mainClock.advanceTimeBy(320)
            compose.onNodeWithTag("detail", useUnmergedTree = true).assertDoesNotExist()
            home.performTouchInput { click() }
            compose.runOnIdle { assertEquals(listOf("detail", "home"), actions) }
        }
    }

    @Test
    fun replacingEitherLivePageRetiresItsInProgressBackGesture() {
        var page by mutableIntStateOf(2)
        var parent by mutableIntStateOf(1)
        attachBackInput()
        compose.setContent {
            MaterialTheme {
                OkouNavDisplay(
                    backStack = listOf(parent, page),
                    modifier = Modifier.size(360.dp, 640.dp),
                    onBack = { page = parent },
                    transition = { from, to, _ ->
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
        setAndWait { parent = 2 }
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
        attachBackInput()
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
        compose.runWithManualClock {
            compose.runOnIdle { input.backCancelled() }
            advanceFrameAndIdle()
            compose.runOnIdle { chat = "next-chat" }
            advanceFrameAndIdle(320)
            assertEquals(
                settledBounds,
                compose.onNodeWithTag("next-chat").getUnclippedBoundsInRoot(),
            )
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
                modifier = Modifier.fillMaxSize(),
                onBack =
                    if (showingConversation) {
                        { showingConversation = false }
                    } else null,
                transition = { _, to, _ ->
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
        compose.runWithManualClock {
            compose.runOnIdle { showingDetail = true }
            advanceFrameAndIdle(48)
            compose.onNodeWithTag("detail").assertExists()
            compose.runOnIdle {
                assertTrue(workspaceMounted)
                input.backCompleted()
            }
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
        attachBackInput()
        setInteractiveContent({ interactive }) {
            LiveDestinationBackHandler(enabled = detail) { detail = false }
            Box(Modifier.fillMaxSize().testTag(if (detail) "detail" else "home"))
        }

        drag()
        setAndWait { interactive = false }
        setAndWait { interactive = true }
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
        fun assertResumeState(expectedResumes: Int, expectedPauses: Int, expectedActive: Boolean) =
            compose.runOnIdle {
                assertEquals(expectedResumes, resumes)
                assertEquals(expectedPauses, pauses)
                assertEquals(expectedActive, active)
            }

        drag()
        assertResumeState(0, 0, false)
        cancelBack()
        assertResumeState(0, 0, false)
        drag()
        commitBack()
        assertResumeState(1, 0, true)
        setAndWait { showingDetail = true }
        assertResumeState(1, 1, false)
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
        attachBackInput()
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

        fun verifyPhase(
            expectedResumed: Boolean,
            expectedActivated: Boolean,
            expectedOneShot: Int,
            expectedWhileStarts: Int,
            expectedWhileActive: Boolean,
            expectedBackCalls: Int? = null,
            nextState: Lifecycle.State? = null,
        ) {
            compose.runOnIdle {
                assertEquals(expectedResumed, resumedNow)
                assertEquals(expectedActivated, activated)
                assertEquals(expectedOneShot, oneShotRuns)
                assertEquals(expectedWhileStarts, whileStarts)
                assertEquals(expectedWhileActive, whileActive)
                if (expectedBackCalls != null) {
                    input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
                    input.backCompleted()
                    assertEquals(expectedBackCalls, backCalls)
                }
                if (nextState != null) maxState = nextState
            }
            if (nextState != null) compose.waitForIdle()
        }

        verifyPhase(false, false, 0, 0, false, 0, Lifecycle.State.RESUMED)
        verifyPhase(true, true, 1, 1, true, 1, Lifecycle.State.STARTED)
        verifyPhase(false, true, 1, 1, false, 1, Lifecycle.State.RESUMED)
        verifyPhase(true, true, 1, 2, true)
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

        compose.runWithManualClock {
            fun advanceUntilState(expected: Lifecycle.State) {
                var frames = 0
                while (frames < 5 && nestedLifecycle?.currentState != expected) {
                    advanceFrameAndIdle()
                    frames++
                }
                assertEquals(expected, nestedLifecycle?.currentState)
            }
            compose.runOnIdle {
                committed = true
                maxState = Lifecycle.State.RESUMED
            }
            advanceUntilState(Lifecycle.State.RESUMED)
            assertTrue(resumedStatesWhileInteractive.isNotEmpty())
            assertTrue(resumedStatesWhileInteractive.all { it })
            assertTrue(resumedNow)
            assertTrue(activated)
            assertEquals(1, oneShotRuns)

            compose.runOnIdle { maxState = Lifecycle.State.STARTED }
            advanceUntilState(Lifecycle.State.STARTED)
            assertTrue(resumedStatesWhilePausedAfterCommit.isNotEmpty())
            assertTrue(resumedStatesWhilePausedAfterCommit.none { it })
            assertFalse(resumedNow)
            assertTrue(activated)
            assertEquals(1, oneShotRuns)
        }
    }

    @Test
    fun customLocalLifecycleOwnerOverridesOuterScopedEntryLifecycleState() {
        val startedOverride = lifecycleOwner(Lifecycle.State.STARTED)
        val resumedOverride = lifecycleOwner(Lifecycle.State.RESUMED)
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

        setAndWait {
            assertFalse(insideResumedOuter)
            assertTrue(insideStartedOuter)
            startedOverride.lifecycle.currentState = Lifecycle.State.RESUMED
            resumedOverride.lifecycle.currentState = Lifecycle.State.STARTED
        }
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
            historyService(
                events = { threadId ->
                    listOf(
                            historyEventWire(
                                promptId,
                                1,
                                threadId,
                                type = "input.prompt",
                                payload =
                                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Try again"}]}}""",
                            ),
                            historyEventWire(
                                failedId,
                                2,
                                threadId,
                                type = "run.failed",
                                payload = """{"error":"Failed reply"}""",
                            ),
                        )
                        .map(HistoryEvent::decode)
                },
            )
        var routeVisible by mutableStateOf(false)
        var resumedCount = 0
        var active = false
        withConversationHistory(historyService) { history, list ->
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
            setAndWait { routeVisible = true }
            compose.runOnIdle {
                assertEquals(1, resumedCount)
                assertTrue(active)
            }
            setAndWait { routeVisible = false }
            compose.runOnIdle {
                assertEquals(1, resumedCount)
                assertFalse(active)
            }
        }
    }

    @Test
    fun bankingActionCardDoesNotConsumeConnectLaunchWhileInactiveAndConsumesOnCommit() {
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(connected = false)
            withViewModels { store ->
                val cards = compose.runOnUiThread {
                    ConversationActionCards.forTesting { scope ->
                            ConversationActionCardStores(
                                bankingActions =
                                    BankingActionModel(
                                        api.service,
                                        ChatActionContinuation(api.composer.service),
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
                compose.runOnUiThread { model.activate(cardKey) }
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
                            BankingConversationCard(bankingBlock, "message")
                        }
                    }
                }
                compose.waitForIdle()

                compose.runOnIdle {
                    assertNotNull(model.state.value.connectLaunch)
                    assertNull(shadowOf(compose.activity).nextStartedActivity)
                }
                setAndWait { interactive = true }
                compose.runOnIdle {
                    assertNull(model.state.value.connectLaunch)
                    assertEquals(
                        "https://connect.finicity.com/fixture",
                        shadowOf(compose.activity).nextStartedActivity?.dataString,
                    )
                }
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
        setAndWait { interactive = false }
        compose.runOnIdle { assertFalse(sheetMounted) }
        setAndWait { interactive = true }
        compose.runOnIdle {
            assertEquals(2, mountCount)
            assertTrue(sheetMounted)
        }
    }

    @Test
    fun videoViewerDoesNotStealFocusOnInteractivityReversalAfterPreservedEntry() {
        compose.withKeyboardInput {
            var interactive by mutableStateOf(true)
            var preserve by mutableStateOf(false)
            var mountRead = false
            val preview =
                ArtifactPreviewState(
                    id = "video-1",
                    item = ArtifactItem("video-1", "Clip", ArtifactKind.Video, null),
                    problem = ArtifactProblem.Unavailable,
                )
            renderStaticLayer("Video viewer layer", { interactive }) {
                Column(Modifier.fillMaxSize()) {
                    Button(onClick = {}, modifier = Modifier.testTag("sibling")) { Text("Sibling") }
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
                                actions = listOf(CustomAccessibilityAction("Next") { true }),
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
            setAndWait { preserve = true }

            val sibling = compose.onNodeWithTag("sibling")
            sibling.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            sibling.assertIsFocused()

            setAndWait {
                preserve = false
                interactive = false
            }
            setAndWait { interactive = true }
            val _ = compose.onNodeWithContentDescription("Clip").assertIsNotFocused()
        }
    }

    private fun setInteractiveContent(
        interactive: () -> Boolean,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive(),
                content = content,
            )
        }
    }

    private fun lifecycleOwner(state: Lifecycle.State) =
        object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this).apply { currentState = state }
        }
}

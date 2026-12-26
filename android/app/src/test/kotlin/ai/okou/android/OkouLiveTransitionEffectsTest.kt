package ai.okou.android

import ai.okou.android.WorkspacePageDirection as Direction
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.lifecycle.compose.*
import androidx.navigationevent.NavigationEvent
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

internal class OkouLiveTransitionEffectsTest : OkouLiveTransitionFixture() {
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
    fun outgoingPageDoesNotHandleReleaseOfAnExistingPress() {
        showingDetail = false
        var clicks = 0
        var mounted = false
        renderUnderlay {
            DisposableEffect(Unit) {
                mounted = true
                onDispose { mounted = false }
            }
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Button({ clicks++ }, Modifier.testTag("home-action")) { Text("Home action") }
            }
        }
        val homeAction = tag("home-action")
        compose.runWithManualClock {
            homeAction.performTouchInput { down(center) }
            compose.runOnIdle { showingDetail = true }
            advanceFrameAndIdle(48)
            tag("detail").assertExists()
            homeAction.assertDoesNotExist()
            compose.runOnIdle { assertTrue(mounted) }
            tag("viewport").performTouchInput { up() }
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
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                val modifier = Modifier.testTag("home-action")
                Button({ actions += "home" }, modifier) { Text("Home action") }
            }
        }
        tag("detail").performTouchInput { click() }
        drag(progress = 0.05f)
        compose.runWithManualClock {
            compose.runOnIdle { input.backCompleted() }
            advanceFrameAndIdle(32)
            tag("detail").assertDoesNotExist()
            unmergedTag("detail").assertExists()
            val home = tag("home-action")
            // Tapping while the exiting page is still drawing must not trigger exiting controls.
            home.performTouchInput { click() }
            compose.runOnIdle { assertEquals(listOf("detail"), actions) }
            advanceAndExpect(480) { unmergedTag("detail").assertDoesNotExist() }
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
                        if (to > from) Direction.Push else Direction.Pop
                    },
                ) {
                    Box(Modifier.fillMaxSize().testTag("page-$it"))
                }
            }
        }
        drag()
        compose.runOnIdle { page = 3 }
        tag("page-3").assertExists()
        compose.runOnIdle { input.backCompleted() }
        tag("page-3").assertExists()
        drag()
        updateAndSettle { parent = 2 }
        compose.runOnIdle { input.backCompleted() }
        tag("page-3").assertExists()
        dragAndCommit()
        tag("page-2").assertExists()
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
        val settledBounds = tag("first-chat").bounds()
        drag()
        compose.runOnIdle { chat = "replacement-chat" }
        tag("replacement-chat").assertExists()
        compose.runOnIdle { input.backCompleted() }
        tag("replacement-chat").assertExists()
        drag()
        compose.runWithManualClock {
            compose.runOnIdle { input.backCancelled() }
            advanceFrameAndIdle()
            compose.runOnIdle { chat = "next-chat" }
            advanceFrameAndIdle(320)
            assertEquals(settledBounds, tag("next-chat").bounds())
        }
        dragAndCommit()
        tag("chat-list").assertExists()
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
                transition = { _, to, _ -> if (to) Direction.Push else Direction.Pop },
            ) { conversation ->
                Box(Modifier.fillMaxSize().testTag(if (conversation) "conversation" else "home"))
            }
        }
        val conversation = tag("conversation")
        val settled = conversation.bounds()
        drag()
        assertTrue(conversation.bounds().left > settled.left)
        compose.runWithManualClock {
            compose.runOnIdle { showingDetail = true }
            advanceFrameAndIdle(48)
            tag("detail").assertExists()
            compose.runOnIdle {
                assertTrue(workspaceMounted)
                input.backCompleted()
            }
        }
        dragAndCommit()
        conversation.assertExists()
        assertEquals(settled, conversation.bounds())
        dragAndCommit()
        tag("home").assertExists()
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
        updateAndSettle { interactive = false }
        updateAndSettle { interactive = true }
        compose.runOnIdle { input.backCompleted() }
        tag("detail").assertExists()
        dragAndCommit()
        tag("home").assertExists()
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
                        } else if (committed) resumedStatesWhilePausedAfterCommit += resumedNow
                        LaunchedWhenInteractive(Unit) { oneShotRuns++ }
                    }
                }
            }
        }
        compose.runOnIdle {
            assertAllFalse(resumedNow, activated)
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
            assertAllTrue(resumedNow, activated)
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

        updateAndSettle {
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
                            promptEventWire(promptId, 1, "Try again", thread = threadId),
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
        withConversationHistory(historyService) { history ->
            compose.setContent {
                MaterialTheme {
                    ConversationRoute(
                        model = history,
                        threadId = CHAT_PERSONAL,
                        threadState = EmptyConversationThreadState,
                        visible = routeVisible,
                    ) {
                        LifecycleResumeEffect(Unit) {
                            resumedCount++
                            active = true
                            onPauseOrDispose { active = false }
                        }
                        Text("Recovery")
                    }
                }
            }
            waitIdle(5_000) { history.uiState.value.phase == HistoryPhase.Ready }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(0, resumedCount)
                assertFalse(active)
            }
            updateAndSettle { routeVisible = true }
            compose.runOnIdle {
                assertEquals(1, resumedCount)
                assertTrue(active)
            }
            updateAndSettle { routeVisible = false }
            compose.runOnIdle {
                assertEquals(1, resumedCount)
                assertFalse(active)
            }
        }
    }

    @Test
    fun bankingActionCardDoesNotConsumeConnectLaunchWhileInactiveAndConsumesOnCommit(): Unit =
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(connected = false)
            withViewModels { store ->
                val cards = compose.runOnUiThread {
                    ConversationActionCards.forTesting { scope ->
                            val apkFinancialCards =
                                ApkFinancialCards(bankingActions = api.actionModel(scope))
                            ConversationActionCardStores(financialCards = apkFinancialCards)
                        }
                        .also { store.put("cards", it) }
                }
                val model = checkNotNull(cards.apkFinancialCards?.bankingActions)
                val cardKey =
                    BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
                var interactive by mutableStateOf(false)
                compose.runOnUiThread { model.activate(cardKey) }
                waitMainIdle(5_000) { model.state.value.status != null }
                compose.runOnUiThread { model.startConnect(cardKey) }
                waitMainIdle(5_000) { model.state.value.connectLaunch != null }
                compose.setOkouContent {
                    CompositionLocalProvider(
                        LocalDestinationInteractive provides interactive,
                        *conversationActionCardLocals(cards),
                    ) {
                        BankingConversationCard(bankingBlock, "message")
                    }
                }
                compose.waitForIdle()
                compose.runOnIdle {
                    assertNotNull(model.state.value.connectLaunch)
                    assertNull(shadowOf(compose.activity).nextStartedActivity)
                }
                updateAndSettle { interactive = true }
                compose.runOnIdle {
                    assertNull(model.state.value.connectLaunch)
                    val actual = shadowOf(compose.activity).nextStartedActivity?.dataString
                    assertEquals("https://connect.finicity.com/fixture", actual)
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
                        Button(open, modifier.testTag("open-trigger")) { Text("Open") }
                    }
                }
            }
        }
        tag("open-trigger").performClick()
        compose.runOnIdle {
            assertEquals(1, mountCount)
            assertTrue(sheetMounted)
        }
        updateAndSettle { interactive = false }
        compose.runOnIdle { assertFalse(sheetMounted) }
        updateAndSettle { interactive = true }
        compose.runOnIdle {
            assertEquals(2, mountCount)
            assertTrue(sheetMounted)
        }
    }

    @Test
    fun videoViewerDoesNotStealFocusOnInteractivityReversalAfterPreservedEntry() =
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
                    Button({}, Modifier.testTag("sibling")) { Text("Sibling") }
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
            updateAndSettle { preserve = true }
            tag("sibling").focus().assertIsFocused()

            updateAndSettle {
                preserve = false
                interactive = false
            }
            updateAndSettle { interactive = true }
            val _ = desc("Clip").assertIsNotFocused()
        }

    @Test
    fun twoPaneBreakpointCrossingKeepsDetailLiveSurfaceUninterruptedAndRespectsGenuineExits() {
        var listWidth by mutableStateOf<Int?>(null)
        var showList by mutableStateOf(false)
        var hostInteractive by mutableStateOf(true)
        val detailOwners = mutableListOf<LifecycleOwner>()
        var pauseEvents = 0
        var playerMounts = 0
        var playerReleases = 0
        var sawInactiveDuringCrossing = false
        var sawInteractiveWhileCovered = false
        var crossingActive = true
        var expectCovered = false

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDestinationInteractive provides hostInteractive) {
                    Box(Modifier.size(300.dp, 240.dp)) {
                        WorkspaceTwoPaneLayout(
                            listWidth = listWidth,
                            showList = showList,
                            showDetail = !showList || listWidth != null,
                            list = { Box(it.testTag("two-pane-list")) },
                            detail = { modifier ->
                                val owner = LocalLifecycleOwner.current
                                val interactive = LocalDestinationInteractive.current
                                if (crossingActive && !interactive) sawInactiveDuringCrossing = true
                                if (expectCovered && interactive) sawInteractiveWhileCovered = true
                                SideEffect { detailOwners += owner }
                                LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { pauseEvents++ }
                                DisposableEffect(owner.lifecycle) {
                                    playerMounts++
                                    onDispose { playerReleases++ }
                                }
                                Box(modifier.testTag("two-pane-detail"))
                            },
                        )
                    }
                }
            }
        }

        tag("two-pane-detail").assertIsDisplayed()
        assertEquals(1, playerMounts)
        assertEquals(0, playerReleases)
        assertEquals(0, pauseEvents)

        // Compact Detail -> Wide TwoPane -> Compact Detail keeps owner, player, and interactivity.
        updateAndSettle {
            listWidth = 120
            showList = true
        }
        tag("two-pane-list").assertIsDisplayed()
        tag("two-pane-detail").assertIsDisplayed()

        updateAndSettle {
            listWidth = null
            showList = false
        }
        tag("two-pane-detail").assertIsDisplayed()

        assertEquals(1, detailOwners.distinct().size)
        assertEquals(1, playerMounts)
        assertEquals(0, playerReleases)
        assertEquals(0, pauseEvents)
        assertFalse(sawInactiveDuringCrossing)

        // Covering the outer host still suppresses interactivity across a resize underneath it.
        crossingActive = false
        updateAndSettle {
            expectCovered = true
            hostInteractive = false
        }
        updateAndSettle {
            listWidth = 120
            showList = true
        }
        updateAndSettle {
            listWidth = null
            showList = false
        }
        assertFalse(sawInteractiveWhileCovered)

        // Genuine compact navigation away from Detail still pauses and disposes the live surface.
        expectCovered = false
        updateAndSettle { hostInteractive = true }
        updateAndSettle { showList = true }
        tag("two-pane-list").assertIsDisplayed()
        assertEquals(1, playerReleases)
        assertTrue(pauseEvents >= 1)
    }

    private fun dragAndCommit() {
        drag()
        compose.runOnIdle { input.backCompleted() }
    }

    private fun setInteractiveContent(interactive: () -> Boolean, content: @Composable () -> Unit) =
        compose.setContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive(),
                content = content,
            )
        }

    private fun lifecycleOwner(state: Lifecycle.State) =
        object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this).apply { currentState = state }
        }
}

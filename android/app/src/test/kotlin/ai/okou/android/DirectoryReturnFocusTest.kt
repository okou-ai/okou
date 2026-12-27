package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadingMark
import ai.okou.android.designsystem.components.statusandfeedback.OkouRunningSpinner
import ai.okou.android.state.DirectoryOpeningRow as OpeningRow
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.navigationevent.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w840dp-h820dp")
internal class DirectoryReturnFocusTest : ActivityComposeFixture() {

    @Test
    @KeyboardInput
    fun waitsForTheRowAndRestoresItOnlyOnceAcrossLayoutChanges() {
        var loaded by mutableStateOf(false)
        var width by mutableStateOf(320.dp)
        val returnFocus = pendingReturn()
        compose.setContent {
            Directory(loaded, returnFocus, hasRow = loaded, modifier = Modifier.width(width))
        }

        val fallback = tag("fallback")
        fallback.assertIsNotFocused()
        compose.runOnIdle {
            assertNotNull(returnFocus.pending)
            width = 720.dp
            loaded = true
        }
        tag("row").assertIsFocused()

        fallback.focus(assertSuccess = false).assertIsFocused()
        compose.runOnIdle { width = 540.dp }
        fallback.assertIsFocused()
    }

    @Test
    @KeyboardInput
    fun usesTheFallbackWhenTheRowDisappearsBeforeLayout() {
        var ready by mutableStateOf(false)
        val returnFocus = pendingReturn()
        compose.setContent { Directory(ready, returnFocus, hasRow = !ready) }
        tag("row").assertExists()

        compose.runOnIdle { ready = true }

        tag("row").assertDoesNotExist()
        tag("fallback").assertIsFocused()
    }

    @Test
    @KeyboardInput
    fun usesTheFallbackWhenTheRowIsDisabled() {
        var ready by mutableStateOf(false)
        val returnFocus = pendingReturn()
        compose.setContent { Directory(ready, returnFocus, rowEnabled = false) }

        compose.runOnIdle { ready = true }

        tag("row").assertIsNotEnabled()
        tag("fallback").assertIsFocused()
    }

    @Test
    @KeyboardInput
    fun delayedReturnRevealsTheRowAndUsesTheModeAtPlacementOnlyOnce() {
        var ready by mutableStateOf(false)
        var mode by mutableStateOf(InputMode.Touch)
        val returns = DirectoryReturnFocus()
        compose.setContent {
            FocusReturnTestContent(mode) {
                val position = rememberLazyListState()
                val row = remember { FocusRequester() }
                val fallback = remember { FocusRequester() }
                Column(
                    Modifier.restoreDirectoryFocus(
                        returns,
                        ready,
                        position,
                        row,
                        fallback,
                        rowEnabled = ready,
                        revealRow = DirectoryReturnFocus.RowPosition("row-12", 12),
                    ),
                ) {
                    Button(
                        onClick = {},
                        modifier = Modifier.focusRequester(fallback).testTag("fallback"),
                    ) {
                        Text("Fallback")
                    }
                    LazyColumn(state = position, modifier = Modifier.height(150.dp)) {
                        if (ready)
                            items(20, key = { "row-$it" }) { index ->
                                val modifier =
                                    if (index == 12) Modifier.focusRequester(row) else Modifier
                                Button(
                                    onClick = {},
                                    modifier = modifier.focusProperties { canFocus = true },
                                ) {
                                    Text("Row $index")
                                }
                            }
                    }
                }
            }
        }

        val anchor = text("Anchor")
        for ((openMode, readyMode) in focusReturnModes) {
            anchor.focus(assertSuccess = false).assertIsFocused()
            updateAndSettle {
                ready = false
                mode = openMode
            }
            updateAndSettle { returns.returningFrom("row-12") }
            updateAndSettle { mode = readyMode }
            compose.runOnIdle {
                assertNotNull(returns.pending)
                ready = true
            }
            val row = text("Row 12").assertIsDisplayed()
            tag("fallback").assertIsNotFocused()
            compose.runOnIdle { assertNull(returns.pending) }
            if (readyMode == InputMode.Keyboard) row.assertIsFocused()
            else {
                row.assertIsNotFocused()
                updateAndSettle { mode = InputMode.Keyboard }
                row.assertIsNotFocused()
                anchor.assertIsFocused()
            }
        }
    }

    @Test
    @KeyboardInput
    fun keepsKeyboardFocusMovedWhileTheDirectoryIsLoading() {
        var loaded by mutableStateOf(false)
        val returnFocus = pendingReturn()
        compose.setContent { Directory(loaded, returnFocus, hasRow = loaded) }

        compose.onRoot().press(Key.Tab)
        tag("fallback").assertIsFocused().press(Key.Tab)
        val other = tag("other").assertIsFocused()

        compose.runOnIdle { loaded = true }

        tag("row").assertExists()
        other.assertIsFocused()
    }

    @Test
    fun draggingDuringRefreshKeepsTheNewReadingPositionWhenTheOpeningRowMoves() {
        val returns = DirectoryReturnFocus()
        returns.returningFrom("row-8", rowOffset = 0)
        val position = LazyListState()
        var rows by mutableStateOf(List(60) { "row-$it" })
        var refreshing by mutableStateOf(true)
        compose.setContent { RefreshingDirectory(returns, position, rows, refreshing) }

        text("row-8").assertIsDisplayed().assertIsNotFocused()
        compose.runOnIdle { assertEquals("row-8", returns.pending?.refreshRow?.key) }
        tag("directory").performTouchInput { swipeUp() }
        fun firstVisible() =
            rows[position.firstVisibleItemIndex] to position.firstVisibleItemScrollOffset
        val afterDrag = compose.runOnIdle {
            assertTrue(position.firstVisibleItemIndex > 8)
            firstVisible()
        }
        compose.runOnIdle {
            rows = listOf("new") + rows
            refreshing = false
        }
        compose.runOnIdle {
            assertEquals(afterDrag, firstVisible())
            assertNull(returns.pending)
        }
    }

    @Test
    @KeyboardInput
    fun keyboardNavigationAfterATouchReturnCancelsThePendingScrollOnRefresh() {
        val returns = DirectoryReturnFocus()
        val position = LazyListState()
        var rows by mutableStateOf(List(30) { "row-$it" })
        var refreshing by mutableStateOf(true)
        var mode by mutableStateOf(InputMode.Touch)
        compose.setContent {
            FocusReturnTestContent(mode) {
                RefreshingDirectory(returns, position, rows, refreshing)
            }
        }
        text("Anchor").focus(assertSuccess = false).assertIsFocused()
        updateAndSettle { returns.returningFrom("row-1") }
        text("row-1").assertIsDisplayed().assertIsNotFocused()
        updateAndSettle { mode = InputMode.Keyboard }
        compose.runOnIdle { assertEquals("row-1", returns.pending?.refreshRow?.key) }
        text("row-2").focus().assertIsFocused()
        compose.runOnIdle {
            assertNull(returns.pending)
            rows = rows - "row-1" + "row-1"
            refreshing = false
        }
        text("row-2").assertDisplayedAndFocused()
    }

    @Test
    fun touchModeMissingRowLeavesBothTheNearestAlternativeAndFallbackUnfocused() {
        val returnFocus = DirectoryReturnFocus()
        var rows by mutableStateOf(listOf("row-0", "row-1", "row-2"))
        compose.setOkouContent {
            val position = rememberLazyListState()
            val row = remember { FocusRequester() }
            val fallback = remember { FocusRequester() }
            val request = returnFocus.pending
            val revealRow =
                request?.rowKey?.let { key ->
                    val index = rows.indexOf(key)
                    if (index < 0) null else DirectoryReturnFocus.RowPosition(key, index)
                }
            val canChooseAlternative = request != null && revealRow == null && rows.isNotEmpty()
            Column(
                Modifier.restoreDirectoryFocus(
                    returnFocus,
                    ready = true,
                    position = position,
                    row = row,
                    fallback = fallback,
                    rowEnabled = revealRow != null,
                    requestMissingRowAlternative = {
                        canChooseAlternative &&
                            returnFocus.requestNearestVisibleRow(position, it.previousIndex)
                    },
                    revealRow = revealRow,
                ),
            ) {
                Button(
                    onClick = {},
                    modifier =
                        Modifier.focusRequester(fallback)
                            .focusProperties { canFocus = true }
                            .testTag("fallback"),
                ) {
                    Text("Fallback")
                }
                LazyColumn(state = position) {
                    items(rows, key = { it }) { key ->
                        Button(
                            onClick = {},
                            modifier =
                                Modifier.then(
                                        if (canChooseAlternative) {
                                            with(returnFocus) {
                                                PreserveReturnRowPosition.alternativeRow(key)
                                            }
                                        } else Modifier,
                                    )
                                    .focusProperties { canFocus = true }
                                    .testTag(key),
                        ) {
                            Text(key)
                        }
                    }
                }
            }
        }

        compose.runOnIdle {
            returnFocus.returningFrom(
                "missing",
                previousIndex = 2,
            )
        }
        for (key in rows) tag(key).assertIsNotFocused()
        tag("fallback").assertIsNotFocused()
        compose.runOnIdle { assertNull(returnFocus.pending) }

        updateAndSettle {
            rows = emptyList()
            returnFocus.returningFrom(
                "missing",
                previousIndex = 0,
            )
        }
        tag("fallback").assertIsNotFocused()
        compose.runOnIdle { assertNull(returnFocus.pending) }
    }

    @Test
    @KeyboardInput
    fun focusingTheFindQueryWhileHistoryLoadsCancelsThePendingResult() {
        val visit = awaitingFindVisit("Launch marker", HISTORY_LAST_EVENT)
        compose.setOkouContent { ConversationFind(visit, onClose = {}) }
        compose.runOnIdle { assertNotNull(visit.returnFocus.pending) }
        tag("conversation_find_query").focus().assertIsFocused()
        compose.runOnIdle { assertNull(visit.returnFocus.pending) }
    }

    @Test
    @KeyboardInput
    fun conversationFindMissingHitRowFocusesNearestSurvivingRowOrQueryFallback() {
        val (rows, transcript) =
            singleEventTranscript(
                testHistoryEvent(
                    id = "11111111-1111-4111-8111-111111111111",
                    seq = 1L,
                    payload = """{"content":"Launch marker 02"}""",
                ),
            )
        val missingHitId = "00000000-0000-4000-8000-000000000099"
        var visit by
            mutableStateOf(awaitingFindVisit("Launch marker", missingHitId, OpeningRow(1, 0)))
        var showingFind by mutableStateOf(true)
        var focusManagerRef: androidx.compose.ui.focus.FocusManager? = null
        compose.setOkouContent {
            val focusManager = LocalFocusManager.current
            SideEffect { focusManagerRef = focusManager }
            if (showingFind) ConversationFind(visit = visit, onClose = {})
        }

        compose.runOnIdle { visit.hydrateSnapshot(transcript, rows, false, null) }
        awaitAnyMatch(hasText("Launch marker 02", substring = true), 5_000).assertIsFocused()

        updateAndSettle {
            focusManagerRef?.clearFocus()
            showingFind = false
        }
        compose.runOnIdle {
            visit =
                awaitingFindVisit("Unmatched keyword", missingHitId, OpeningRow(1, 0)).apply {
                    hydrateSnapshot(transcript, rows, false, null)
                }
            showingFind = true
        }
        waitIdle(5_000) { visit.results?.isEmpty() == true }
        tag("conversation_find_query").assertIsFocused()
    }

    @Test
    fun hubKeywordChangeCancelsDirectoryReturnFocusClearsOpeningRowsAndResetsScroll() {
        var keyword by mutableStateOf("alpha")
        val workflowFocus = pendingReturn()
        val connectorFocus = pendingReturn()
        val computersFocus = pendingReturn()
        var workflowOpening: OpeningRow? = OpeningRow(3, 12)
        var connectorOpening: OpeningRow? = OpeningRow(4, 24)
        var computersOpening: OpeningRow? = OpeningRow(5, 36)
        lateinit var workflowPos: LazyListState
        lateinit var connectorPos: LazyListState
        lateinit var computersPos: LazyListState

        compose.setContent {
            workflowPos = rememberLazyListState(initialFirstVisibleItemIndex = 3)
            connectorPos = rememberLazyListState(initialFirstVisibleItemIndex = 4)
            computersPos = rememberLazyListState(initialFirstVisibleItemIndex = 5)
            ResetHubDirectoriesOnKeywordChange(
                keyword = keyword,
                workflowReturnFocus = workflowFocus,
                clearWorkflowOpeningRow = { workflowOpening = null },
                workflowPosition = workflowPos,
                connectorReturnFocus = connectorFocus,
                clearConnectorOpeningRow = { connectorOpening = null },
                connectorPosition = connectorPos,
                computersReturnFocus = computersFocus,
                clearComputersOpeningRow = { computersOpening = null },
                computersPosition = computersPos,
            )
        }

        // Initial composition with unchanged keyword keeps pending return state intact.
        compose.runOnIdle {
            assertEquals("row", workflowFocus.pending?.rowKey)
            assertEquals("row", connectorFocus.pending?.rowKey)
            assertEquals("row", computersFocus.pending?.rowKey)
            assertEquals(OpeningRow(3, 12), workflowOpening)
            assertEquals(OpeningRow(4, 24), connectorOpening)
            assertEquals(OpeningRow(5, 36), computersOpening)
        }

        // Changing the search keyword cancels all three return focuses, clears opening rows,
        // and resets scroll positions to index 0.
        updateAndSettle { keyword = "beta" }
        compose.runOnIdle {
            assertAllNull(workflowFocus.pending, connectorFocus.pending, computersFocus.pending)
            assertAllNull(workflowOpening, connectorOpening, computersOpening)
            assertEquals(0, workflowPos.firstVisibleItemIndex)
            assertEquals(0, connectorPos.firstVisibleItemIndex)
            assertEquals(0, computersPos.firstVisibleItemIndex)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h800dp")
    fun wideDetailExpandHostCoversListPaneAndRestoresSplitOnRelease() {
        var expandHost: WideDetailExpandHost? = null
        val listFocus = FocusRequester()
        var listHasFocus = false
        var listClicks = 0
        var detailClicks = 0

        compose.setOkouContent {
            WorkspaceTwoPaneLayout(
                listWidth = 320,
                showList = true,
                showDetail = true,
                list = { modifier ->
                    Box(
                        modifier
                            .testTag("list_pane")
                            .focusRequester(listFocus)
                            .onFocusChanged { listHasFocus = it.hasFocus }
                            .focusable()
                            .clickable { listClicks++ },
                    ) {
                        Text("List content")
                    }
                },
            ) { modifier ->
                expandHost = LocalWideDetailExpandHost.current
                Box(modifier.testTag("detail_pane").clickable { detailClicks++ }) {
                    Text("Detail content")
                }
            }
        }

        val host = checkNotNull(expandHost)
        val initialList = tag("list_pane").bounds()
        val initialDetail = tag("detail_pane").bounds()
        assertEquals(319.dp, initialList.right - initialList.left)
        assertEquals(320.dp, initialDetail.left)
        assertDisplayed("List content")

        compose.runOnIdle { assertTrue(listFocus.requestFocus()) }
        compose.runOnIdle { assertTrue(listHasFocus) }

        val token = compose.runOnIdle { host.acquire() }
        compose.expectAfterIdle { assertTrue(host.expanded) }
        assertFalse(listHasFocus)
        assertEquals(0.dp, tag("detail_pane").bounds().left)
        assertMissing("List content")

        tag("detail_pane").performTouchInput { click(Offset(40f, 40f)) }
        compose.runOnIdle {
            assertEquals(0, listClicks)
            assertEquals(1, detailClicks)
        }

        updateAndSettle { host.release(token) }
        assertFalse(host.expanded)
        assertEquals(320.dp, tag("detail_pane").bounds().left)
        assertDisplayed("List content")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideDetailExpandHostCapsListLifecycleInteractivityAndAnimations() {
        val platformScale = mutableFloatStateOf(1f)
        val sourceFlow = MutableStateFlow("initial")
        var expandHost: WideDetailExpandHost? = null
        var listLifecycle: Lifecycle.State? = null
        var listInteractive: Boolean? = null
        var listResumed: Boolean? = null
        var listAnimationActive: Boolean? = null
        var detailLifecycle: Lifecycle.State? = null
        var detailInteractive: Boolean? = null
        var collectedFlow = ""
        var observedCounter = -1
        var incrementCounter: (() -> Unit)? = null
        var listTick by mutableIntStateOf(0)
        var listDraws = 0
        var token: Any? = null

        compose.runWithManualClock {
            compose.setOkouContent {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    WorkspaceTwoPaneLayout(
                        listWidth = 320,
                        showList = true,
                        showDetail = true,
                        list = { modifier ->
                            val owner = LocalLifecycleOwner.current
                            val state by owner.lifecycle.currentStateAsState()
                            val flowValue by sourceFlow.collectAsStateWithLifecycle()
                            var counter by remember { mutableIntStateOf(0) }
                            listLifecycle = state
                            listInteractive = LocalDestinationInteractive.current
                            listResumed = rememberDestinationResumed()
                            listAnimationActive = rememberAnimationActive()
                            collectedFlow = flowValue
                            observedCounter = counter
                            incrementCounter = { counter++ }
                            Column(
                                modifier
                                    .drawBehind { if (listTick >= 0) listDraws++ }
                                    .testTag("list_pane"),
                            ) {
                                OkouRunningSpinner(Modifier.testTag("list_spinner"))
                                OkouLoadingMark(Modifier.testTag("list_loading_mark"))
                                Text("List $counter:$flowValue")
                            }
                        },
                        detail = { modifier ->
                            expandHost = LocalWideDetailExpandHost.current
                            val owner = LocalLifecycleOwner.current
                            val state by owner.lifecycle.currentStateAsState()
                            detailLifecycle = state
                            detailInteractive = LocalDestinationInteractive.current
                            Box(modifier.testTag("detail_pane")) { Text("Detail") }
                        },
                    )
                }
            }

            repeat(2) { nextFrameAndSettle() }
            compose.onRoot().captureToImage()
            assertEquals(Lifecycle.State.RESUMED, listLifecycle)
            assertEquals(true, listInteractive)
            assertEquals(true, listResumed)
            assertEquals(true, listAnimationActive)
            assertEquals(Lifecycle.State.RESUMED, detailLifecycle)
            assertEquals(true, detailInteractive)
            assertEquals("initial", collectedFlow)
            assertTrue("Expected initial list draw", listDraws > 0)

            compose.runOnIdle { Snapshot.withMutableSnapshot { incrementCounter?.invoke() } }
            nextFrameAndSettle()
            assertEquals(1, observedCounter)

            val host = checkNotNull(expandHost)
            compose.runOnIdle { Snapshot.withMutableSnapshot { token = host.acquire() } }
            assertTrue(host.expanded)
            repeat(3) { nextFrameAndSettle() }
            assertEquals(Lifecycle.State.CREATED, listLifecycle)
            assertEquals(false, listInteractive)
            assertEquals(false, listResumed)
            assertEquals(false, listAnimationActive)
            assertEquals(Lifecycle.State.RESUMED, detailLifecycle)
            assertEquals(true, detailInteractive)

            val drawsWhileCovered = listDraws
            compose.runOnIdle {
                Snapshot.withMutableSnapshot {
                    sourceFlow.value = "while-covered"
                    listTick++
                }
            }
            repeat(2) { nextFrameAndSettle() }
            compose.onRoot().captureToImage()
            assertEquals("initial", collectedFlow)
            assertEquals(drawsWhileCovered, listDraws)
        }

        // Settling idle under autoAdvance proves covered list animations stopped completely.
        compose.waitForIdle()

        compose.runWithManualClock {
            val drawsBeforeRestore = listDraws
            val host = checkNotNull(expandHost)
            compose.runOnIdle {
                Snapshot.withMutableSnapshot { host.release(checkNotNull(token)) }
            }
            assertFalse(host.expanded)
            repeat(3) { nextFrameAndSettle() }
            compose.onRoot().captureToImage()
            assertEquals(Lifecycle.State.RESUMED, listLifecycle)
            assertEquals(true, listInteractive)
            assertEquals(true, listResumed)
            assertEquals(true, listAnimationActive)
            assertEquals(1, observedCounter)
            assertEquals("while-covered", collectedFlow)
            val reason = "Expected list draw to resume after collapse"
            assertTrue(reason, listDraws > drawsBeforeRestore)

            compose.runOnIdle { Snapshot.withMutableSnapshot { platformScale.floatValue = 0f } }
            nextFrameAndSettle()
        }
        compose.waitForIdle()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h800dp")
    fun compactToWideResizePreservesListAndDetailStateAcrossSingleAndTwoPaneScenes() {
        var listWidth by mutableStateOf<Int?>(null)
        var showList by mutableStateOf(true)
        var showDetail by mutableStateOf(false)

        compose.setOkouContent {
            WorkspaceTwoPaneLayout(
                listWidth = listWidth,
                showList = showList,
                showDetail = showDetail,
                list = { modifier ->
                    var count by remember { mutableIntStateOf(0) }
                    Box(modifier.testTag("list_counter").clickable { count++ }) {
                        Text("List $count")
                    }
                },
            ) { modifier ->
                var count by remember { mutableIntStateOf(0) }
                Box(modifier.testTag("detail_counter").clickable { count++ }) {
                    Text("Detail $count")
                }
            }
        }

        assertDisplayed("List 0")
        tag("list_counter").clickAndExpect { assertDisplayed("List 1") }

        compose.runOnIdle {
            listWidth = 320
            showList = true
            showDetail = true
        }
        assertDisplayed("List 1", "Detail 0")
        tag("detail_counter").clickAndExpect { assertDisplayed("Detail 1") }

        compose.runOnIdle {
            listWidth = null
            showList = false
            showDetail = true
        }
        assertDisplayed("Detail 1")

        compose.runOnIdle {
            listWidth = 320
            showList = true
            showDetail = true
        }
        assertDisplayed("Detail 1")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideExpandedCodePredictiveBackRevealsLiveTwoPaneUnderlayAndPopsToSplit() {
        val back = DirectNavigationEventInput()
        var expanded by mutableStateOf(true)
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(back) }

        compose.setOkouContent {
            WorkspaceTwoPaneLayout(
                listWidth = 320,
                showList = !expanded,
                showDetail = true,
                showingFullCode = expanded,
                predictiveBack =
                    if (expanded) {
                        WorkspacePaneBack(WorkspacePane.Start) { expanded = false }
                    } else null,
                expandedCodeContent = { Box(it.background(Color.Blue).testTag("expanded_code")) },
                list = { modifier -> Box(modifier.background(Color.Red).testTag("list_pane")) },
                detail = { Box(it.background(Color.Green).testTag("detail_pane")) },
            )
        }

        tag("expanded_code").assertIsDisplayed()
        updateAndSettle {
            back.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0f))
            val event = NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.60f)
            back.backProgressed(event)
        }

        val frame = compose.onRoot().pixels()
        val revealed = frame[(frame.width * 0.02f).toInt(), frame.height / 2]
        val message =
            "Expected live two-pane list underlay (red) to appear during drag, saw $revealed"
        assertTrue(message, revealed.red > 0.75f && revealed.blue < 0.1f)

        updateAndSettle { back.backCompleted() }
        tag("expanded_code").assertDoesNotExist()
        assertDisplayed(tag("list_pane"), tag("detail_pane"))
        assertEquals(319.dp, tag("list_pane").bounds().run { right - left })
        assertEquals(320.dp, tag("detail_pane").bounds().left)
    }

    private fun singleEventTranscript(event: HistoryEvent) =
        listOf(event) to projectEvents(event, threadId = event.threadId)

    private fun awaitingFindVisit(
        query: String,
        focusedResult: String,
        openingRow: OpeningRow? = null,
    ) =
        ConversationFindVisit(
                transcript = null,
                rows = emptyList(),
                artifactCards = false,
                restoreActionsFocus = false,
                threadId = CHAT_PERSONAL,
                initialQuery = query,
                initialFocusedResult = focusedResult,
                initialOpeningRow = openingRow,
                initialFocusOnEntry = false,
                awaitingSnapshot = true,
            )
            .apply { returnToResults() }
}

private fun pendingReturn() = DirectoryReturnFocus().apply { returningFrom("row") }

@Composable
private fun RefreshingDirectory(
    returns: DirectoryReturnFocus,
    position: LazyListState,
    rows: List<String>,
    refreshing: Boolean,
) {
    val row = remember { FocusRequester() }
    val fallback = remember { FocusRequester() }
    val target = returns.pending?.rowKey
    Column(
        Modifier.restoreDirectoryFocus(
            returns,
            ready = true,
            position = position,
            row = row,
            fallback = fallback,
            rowEnabled = true,
            revealRow = target?.let { DirectoryReturnFocus.RowPosition(it, rows.indexOf(it)) },
            refreshInProgress = refreshing,
        ),
    ) {
        LazyColumn(Modifier.height(200.dp).testTag("directory"), state = position) {
            items(rows, key = { it }) { key ->
                val focus = if (key == target) Modifier.focusRequester(row) else Modifier
                Button(onClick = {}, modifier = focus) { Text(key) }
            }
        }
    }
}

@Composable
private fun Directory(
    ready: Boolean,
    returnFocus: DirectoryReturnFocus,
    modifier: Modifier = Modifier,
    hasRow: Boolean = true,
    rowEnabled: Boolean = true,
) {
    val position = rememberLazyListState()
    val row = remember { FocusRequester() }
    val fallback = remember { FocusRequester() }
    OkouTheme(false) {
        Column(
            modifier.restoreDirectoryFocus(returnFocus, ready, position, row, fallback, rowEnabled),
        ) {
            Button(onClick = {}, modifier = Modifier.focusRequester(fallback).testTag("fallback")) {
                Text("Fallback")
            }
            Button(onClick = {}, modifier = Modifier.testTag("other")) { Text("Other action") }
            LazyColumn(state = position) {
                if (hasRow)
                    item(key = "row") {
                        Button(
                            onClick = {},
                            modifier = Modifier.focusRequester(row).testTag("row"),
                            enabled = rowEnabled,
                        ) {
                            Text("Row")
                        }
                    }
            }
        }
    }
}

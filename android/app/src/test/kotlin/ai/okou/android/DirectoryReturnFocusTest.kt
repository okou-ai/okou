package ai.okou.android

import ai.okou.android.chat.ConversationFind
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.HistoryCheckpoint
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.projectHistory
import ai.okou.android.state.DirectoryOpeningRow
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w840dp-h820dp", application = TestOkouApplication::class)
class DirectoryReturnFocusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun waitsForTheRowAndRestoresItOnlyOnceAcrossLayoutChanges() = compose.withKeyboardInput {
        var loaded by mutableStateOf(false)
        var width by mutableStateOf(320.dp)
        val returnFocus = pendingReturn()
        compose.setContent {
            Directory(loaded, returnFocus, hasRow = loaded, modifier = Modifier.width(width))
        }

        val fallback = compose.onNodeWithTag("fallback")
        fallback.assertIsNotFocused()
        compose.runOnIdle {
            assertNotNull(returnFocus.pending)
            width = 720.dp
            loaded = true
        }
        compose.onNodeWithTag("row").assertIsFocused()

        fallback.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        compose.runOnIdle { width = 540.dp }
        fallback.assertIsFocused()
    }

    @Test
    fun usesTheFallbackWhenTheRowDisappearsBeforeLayout() = compose.withKeyboardInput {
        var ready by mutableStateOf(false)
        val returnFocus = pendingReturn()
        compose.setContent { Directory(ready, returnFocus, hasRow = !ready) }
        compose.onNodeWithTag("row").assertExists()

        compose.runOnIdle { ready = true }

        compose.onNodeWithTag("row").assertDoesNotExist()
        compose.onNodeWithTag("fallback").assertIsFocused()
    }

    @Test
    fun usesTheFallbackWhenTheRowIsDisabled() = compose.withKeyboardInput {
        var ready by mutableStateOf(false)
        val returnFocus = pendingReturn()
        compose.setContent { Directory(ready, returnFocus, rowEnabled = false) }

        compose.runOnIdle { ready = true }

        compose.onNodeWithTag("row").assertIsNotEnabled()
        compose.onNodeWithTag("fallback").assertIsFocused()
    }

    @Test
    fun touchCancelsReturnFocusWhileTheDirectoryIsLoading() = compose.withKeyboardInput {
        var loaded by mutableStateOf(false)
        val returnFocus = pendingReturn()
        var mode by mutableStateOf(InputMode.Keyboard)
        val inputMode = testInputModeManager({ mode })
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides inputMode) {
                Directory(loaded, returnFocus, hasRow = loaded)
            }
        }

        compose.runOnIdle { mode = InputMode.Touch }
        compose.waitForIdle()
        compose.runOnIdle {
            mode = InputMode.Keyboard
            loaded = true
        }

        val row = compose.onNodeWithTag("row").assertIsNotFocused()
        compose.onNodeWithTag("fallback").assertIsNotFocused()

        compose.runOnIdle { returnFocus.returningFrom("row", InputMode.Keyboard) }
        row.assertIsFocused()
    }

    @Test
    fun keepsKeyboardFocusMovedWhileTheDirectoryIsLoading() = compose.withKeyboardInput {
        var loaded by mutableStateOf(false)
        val returnFocus = pendingReturn()
        compose.setContent {
            Directory(loaded, returnFocus, hasRow = loaded)
        }

        compose.onRoot().performKeyInput { pressKey(Key.Tab) }
        compose.onNodeWithTag("fallback").assertIsFocused().performKeyInput { pressKey(Key.Tab) }
        val other = compose.onNodeWithTag("other").assertIsFocused()

        compose.runOnIdle { loaded = true }

        compose.onNodeWithTag("row").assertExists()
        other.assertIsFocused()
    }

    @Test
    fun draggingDuringRefreshKeepsTheNewReadingPositionWhenTheOpeningRowMoves() {
        val returns = DirectoryReturnFocus()
        returns.returningFrom("row-8", InputMode.Touch, keyboardOnly = false, rowOffset = 0)
        val position = LazyListState()
        var rows by mutableStateOf(List(60) { "row-$it" })
        var refreshing by mutableStateOf(true)
        compose.setContent {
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
                    revealRow =
                        target?.let { DirectoryReturnFocus.RowPosition(it, rows.indexOf(it)) },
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

        compose.onNodeWithText("row-8").assertIsDisplayed().assertIsNotFocused()
        compose.runOnIdle { assertEquals("row-8", returns.pending?.refreshRow?.key) }
        compose.onNodeWithTag("directory").performTouchInput { swipeUp() }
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
    fun touchModeMissingRowLeavesBothTheNearestAlternativeAndFallbackUnfocused() {
        val returnFocus = DirectoryReturnFocus()
        var rows by mutableStateOf(listOf("row-0", "row-1", "row-2"))
        compose.setContent {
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
            OkouTheme(false) {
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
        }

        compose.runOnIdle {
            returnFocus.returningFrom(
                "missing",
                InputMode.Touch,
                keyboardOnly = false,
                previousIndex = 2,
            )
        }
        for (key in rows) compose.onNodeWithTag(key).assertIsNotFocused()
        compose.onNodeWithTag("fallback").assertIsNotFocused()
        compose.runOnIdle { assertNull(returnFocus.pending) }

        compose.runOnIdle {
            rows = emptyList()
            returnFocus.returningFrom(
                "missing",
                InputMode.Touch,
                keyboardOnly = false,
                previousIndex = 0,
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag("fallback").assertIsNotFocused()
        compose.runOnIdle { assertNull(returnFocus.pending) }
    }

    @Test
    fun focusingTheFindQueryWhileHistoryLoadsCancelsThePendingResult() = compose.withKeyboardInput {
        val visit = awaitingFindVisit("Launch marker", HISTORY_LAST_EVENT)
        compose.setContent { OkouTheme(false) { ConversationFind(visit, onClose = {}) } }
        compose.runOnIdle { assertNotNull(visit.returnFocus.pending) }
        compose
            .onNodeWithTag("conversation_find_query")
            .performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            .assertIsFocused()
        compose.runOnIdle { assertNull(visit.returnFocus.pending) }
    }

    @Test
    fun conversationFindMissingHitRowFocusesNearestSurvivingRowOrQueryFallback() =
        compose.withKeyboardInput {
            val (rows, transcript) =
                singleEventTranscript(
                    HistoryEvent.decode(
                        historyEventWire(
                            id = "11111111-1111-4111-8111-111111111111",
                            seq = 1L,
                            type = "output.message",
                            payload = """{"content":"Launch marker 02"}""",
                        ),
                    ),
                )
            val missingHitId = "00000000-0000-4000-8000-000000000099"
            var visit by
                mutableStateOf(
                    awaitingFindVisit("Launch marker", missingHitId, DirectoryOpeningRow(1, 0)),
                )
            var showingFind by mutableStateOf(true)
            var focusManagerRef: androidx.compose.ui.focus.FocusManager? = null
            compose.setContent {
                val focusManager = LocalFocusManager.current
                SideEffect { focusManagerRef = focusManager }
                OkouTheme(false) {
                    if (showingFind) ConversationFind(visit = visit, onClose = {})
                }
            }

            compose.runOnIdle { visit.hydrateSnapshot(transcript, rows, false, null) }
            compose.waitUntil(5_000) {
                compose
                    .onAllNodesWithText("Launch marker 02", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText("Launch marker 02", substring = true).assertIsFocused()

            compose.runOnIdle {
                focusManagerRef?.clearFocus()
                showingFind = false
            }
            compose.waitForIdle()
            compose.runOnIdle {
                visit =
                    awaitingFindVisit("Unmatched keyword", missingHitId, DirectoryOpeningRow(1, 0))
                        .apply { hydrateSnapshot(transcript, rows, false, null) }
                showingFind = true
            }
            compose.waitUntil(5_000) { compose.runOnIdle { visit.results?.isEmpty() == true } }
            compose.onNodeWithTag("conversation_find_query").assertIsFocused()
        }

    @Test
    fun hubKeywordChangeCancelsDirectoryReturnFocusClearsOpeningRowsAndResetsScroll() {
        var keyword by mutableStateOf("alpha")
        val workflowFocus = pendingReturn()
        val connectorFocus = pendingReturn()
        val computersFocus = pendingReturn()
        var workflowOpening: DirectoryOpeningRow? = DirectoryOpeningRow(3, 12)
        var connectorOpening: DirectoryOpeningRow? = DirectoryOpeningRow(4, 24)
        var computersOpening: DirectoryOpeningRow? = DirectoryOpeningRow(5, 36)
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
            assertEquals(DirectoryOpeningRow(3, 12), workflowOpening)
            assertEquals(DirectoryOpeningRow(4, 24), connectorOpening)
            assertEquals(DirectoryOpeningRow(5, 36), computersOpening)
        }

        // Changing the search keyword cancels all three return focuses, clears opening rows,
        // and resets scroll positions to index 0.
        compose.runOnIdle { keyword = "beta" }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(null, workflowFocus.pending)
            assertEquals(null, connectorFocus.pending)
            assertEquals(null, computersFocus.pending)
            assertEquals(null, workflowOpening)
            assertEquals(null, connectorOpening)
            assertEquals(null, computersOpening)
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

        compose.setContent {
            OkouTheme(false) {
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
                    detail = { modifier ->
                        expandHost = LocalWideDetailExpandHost.current
                        Box(modifier.testTag("detail_pane").clickable { detailClicks++ }) {
                            Text("Detail content")
                        }
                    },
                )
            }
        }

        val host = checkNotNull(expandHost)
        val initialList = compose.onNodeWithTag("list_pane").getUnclippedBoundsInRoot()
        val initialDetail = compose.onNodeWithTag("detail_pane").getUnclippedBoundsInRoot()
        assertEquals(319.dp, initialList.right - initialList.left)
        assertEquals(320.dp, initialDetail.left)
        compose.onNodeWithText("List content").assertIsDisplayed()

        compose.runOnIdle { assertTrue(listFocus.requestFocus()) }
        compose.runOnIdle { assertTrue(listHasFocus) }

        val token = compose.runOnIdle { host.acquire() }
        compose.waitForIdle()
        assertTrue(host.expanded)
        assertFalse(listHasFocus)
        assertEquals(0.dp, compose.onNodeWithTag("detail_pane").getUnclippedBoundsInRoot().left)
        compose.onNodeWithText("List content").assertDoesNotExist()

        compose.onNodeWithTag("detail_pane").performTouchInput { click(Offset(40f, 40f)) }
        compose.runOnIdle {
            assertEquals(0, listClicks)
            assertEquals(1, detailClicks)
        }

        compose.runOnIdle { host.release(token) }
        compose.waitForIdle()
        assertFalse(host.expanded)
        assertEquals(320.dp, compose.onNodeWithTag("detail_pane").getUnclippedBoundsInRoot().left)
        compose.onNodeWithText("List content").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h800dp")
    fun compactToWideResizePreservesListAndDetailStateAcrossSingleAndTwoPaneScenes() {
        var listWidth by mutableStateOf<Int?>(null)
        var showList by mutableStateOf(true)
        var showDetail by mutableStateOf(false)

        compose.setContent {
            OkouTheme(false) {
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
                    detail = { modifier ->
                        var count by remember { mutableIntStateOf(0) }
                        Box(modifier.testTag("detail_counter").clickable { count++ }) {
                            Text("Detail $count")
                        }
                    },
                )
            }
        }

        compose.onNodeWithText("List 0").assertIsDisplayed()
        compose.onNodeWithTag("list_counter").performClick()
        compose.onNodeWithText("List 1").assertIsDisplayed()

        compose.runOnIdle {
            listWidth = 320
            showList = true
            showDetail = true
        }
        compose.onNodeWithText("List 1").assertIsDisplayed()
        compose.onNodeWithText("Detail 0").assertIsDisplayed()
        compose.onNodeWithTag("detail_counter").performClick()
        compose.onNodeWithText("Detail 1").assertIsDisplayed()

        compose.runOnIdle {
            listWidth = null
            showList = false
            showDetail = true
        }
        compose.onNodeWithText("Detail 1").assertIsDisplayed()

        compose.runOnIdle {
            listWidth = 320
            showList = true
            showDetail = true
        }
        compose.onNodeWithText("Detail 1").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideExpandedCodePredictiveBackRevealsLiveTwoPaneUnderlayAndPopsToSplit() {
        val back = DirectNavigationEventInput()
        var expanded by mutableStateOf(true)
        compose.runOnUiThread { compose.activity.navigationEventDispatcher.addInput(back) }

        compose.setContent {
            OkouTheme(false) {
                WorkspaceTwoPaneLayout(
                    listWidth = 320,
                    showList = !expanded,
                    showDetail = true,
                    showingFullCode = expanded,
                    predictiveBack =
                        if (expanded) {
                            WorkspacePaneBack(WorkspacePane.Start) { expanded = false }
                        } else null,
                    expandedCodeContent = { modifier ->
                        Box(modifier.background(Color.Blue).testTag("expanded_code"))
                    },
                    list = { modifier -> Box(modifier.background(Color.Red).testTag("list_pane")) },
                    detail = { modifier ->
                        Box(modifier.background(Color.Green).testTag("detail_pane"))
                    },
                )
            }
        }

        compose.onNodeWithTag("expanded_code").assertIsDisplayed()
        compose.runOnIdle {
            back.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0f))
            back.backProgressed(
                NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.60f),
            )
        }
        compose.waitForIdle()

        val frame = compose.onRoot().captureToImage().toPixelMap()
        val revealed = frame[(frame.width * 0.02f).toInt(), frame.height / 2]
        assertTrue(
            "Expected live two-pane list underlay (red) to appear during drag, saw $revealed",
            revealed.red > 0.75f && revealed.blue < 0.1f,
        )

        compose.runOnIdle { back.backCompleted() }
        compose.waitForIdle()
        compose.onNodeWithTag("expanded_code").assertDoesNotExist()
        compose.onNodeWithTag("list_pane").assertIsDisplayed()
        compose.onNodeWithTag("detail_pane").assertIsDisplayed()
        assertEquals(
            319.dp,
            compose.onNodeWithTag("list_pane").getUnclippedBoundsInRoot().run { right - left },
        )
        assertEquals(320.dp, compose.onNodeWithTag("detail_pane").getUnclippedBoundsInRoot().left)
    }

    private fun singleEventTranscript(event: HistoryEvent) =
        listOf(event) to
            projectHistory(
                HistoryCheckpoint(
                    event.threadId,
                    listOf(event),
                    HistoryCursor(event.id, event.seqId),
                ),
            )

    private fun awaitingFindVisit(
        query: String,
        focusedResult: String,
        openingRow: DirectoryOpeningRow? = null,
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
            .apply { returnToResults(InputMode.Keyboard) }
}

private fun pendingReturn() =
    DirectoryReturnFocus().apply { returningFrom("row", InputMode.Keyboard) }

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
            modifier.restoreDirectoryFocus(
                returnFocus,
                ready,
                position,
                row,
                fallback,
                rowEnabled,
            ),
        ) {
            Button(onClick = {}, modifier = Modifier.focusRequester(fallback).testTag("fallback")) {
                Text("Fallback")
            }
            Button(onClick = {}, modifier = Modifier.testTag("other")) { Text("Other action") }
            LazyColumn(state = position) {
                if (hasRow) {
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
}

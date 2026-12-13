package ai.okou.android

import ai.okou.android.chat.ConversationFind
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.HistoryCheckpoint
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.projectHistory
import ai.okou.android.state.ConversationFindHost
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.rememberConversationFindHost
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w840dp-h820dp", application = TestOkouApplication::class)
class DirectoryReturnFocusTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun waitsForTheRowAndRestoresItOnlyOnceAcrossLayoutChanges() = withKeyboard {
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
    fun usesTheFallbackWhenTheRowDisappearsBeforeLayout() = withKeyboard {
        var ready by mutableStateOf(false)
        val returnFocus = pendingReturn()
        compose.setContent { Directory(ready, returnFocus, hasRow = !ready) }
        compose.onNodeWithTag("row").assertExists()

        compose.runOnIdle { ready = true }

        compose.onNodeWithTag("row").assertDoesNotExist()
        compose.onNodeWithTag("fallback").assertIsFocused()
    }

    @Test
    fun usesTheFallbackWhenTheRowIsDisabled() = withKeyboard {
        var ready by mutableStateOf(false)
        val returnFocus = pendingReturn()
        compose.setContent { Directory(ready, returnFocus, rowEnabled = false) }

        compose.runOnIdle { ready = true }

        compose.onNodeWithTag("row").assertIsNotEnabled()
        compose.onNodeWithTag("fallback").assertIsFocused()
    }

    @Test
    fun touchCancelsReturnFocusWhileTheDirectoryIsLoading() = withKeyboard {
        var loaded by mutableStateOf(false)
        val returnFocus = pendingReturn()
        var mode by mutableStateOf(InputMode.Keyboard)
        val inputMode =
            object : InputModeManager {
                override val inputMode: InputMode
                    get() = mode

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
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
    fun keepsKeyboardFocusMovedWhileTheDirectoryIsLoading() = withKeyboard {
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
    fun anOldCallbackCannotClearANewReturnToTheSameRow() {
        val returnFocus = pendingReturn()
        val first = checkNotNull(returnFocus.pending)
        returnFocus.returningFrom("row", InputMode.Keyboard)
        val latest = checkNotNull(returnFocus.pending)

        returnFocus.finish(first)

        assertSame(latest, returnFocus.pending)
    }

    @Test
    fun touchModeMissingRowFocusesNearestAlternativeOrFinishesWithoutFocusingFallback() {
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
        compose.onNodeWithTag("row-2").assertIsFocused()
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
    fun conversationFindHostRestoresMetadataWithoutReplayingConsumedFocus() {
        val restoration = StateRestorationTester(compose)
        val event = HistoryEvent.decode(historyEventWire(id = HISTORY_LAST_EVENT, seq = 1))
        val rows = listOf(event)
        val transcript =
            projectHistory(
                HistoryCheckpoint(event.threadId, rows, HistoryCursor(event.id, event.seqId)),
            )
        var observed: ConversationFindVisit? = null
        var hostRef: ConversationFindHost? = null
        restoration.setContent {
            val host = rememberConversationFindHost()
            SideEffect {
                hostRef = host
                observed = host.visit
            }
            OkouTheme(false) {
                Button(
                    onClick = {
                        val visit =
                            ConversationFindVisit(
                                transcript = transcript,
                                rows = rows,
                                artifactCards = true,
                                restoreActionsFocus = true,
                                threadId = CHAT_PERSONAL,
                                initialQuery = "release note",
                                initialSelection = TextRange(0, 7),
                                initialFirstVisibleItemIndex = 3,
                                initialFirstVisibleItemScrollOffset = 24,
                                initialFocusedResult = HISTORY_LAST_EVENT,
                                initialFocusOnEntry = false,
                            )
                        visit.returnToResults(InputMode.Keyboard)
                        host.visit = visit
                    },
                ) {
                    Text("Save Find")
                }
            }
        }
        compose.onNodeWithText("Save Find").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            val restored = checkNotNull(observed)
            assertEquals(CHAT_PERSONAL, restored.threadId)
            assertEquals("release note", restored.input.text.toString())
            assertEquals(TextRange(0, 7), restored.input.selection)
            assertEquals(3, restored.position.firstVisibleItemIndex)
            assertEquals(24, restored.position.firstVisibleItemScrollOffset)
            assertEquals(HISTORY_LAST_EVENT, restored.focusedResult)
            assertTrue(restored.restoreActionsFocus)
            assertFalse(restored.focusOnEntry)
            assertTrue(restored.needsSnapshot)
            assertEquals(HISTORY_LAST_EVENT, restored.returnFocus.pending?.rowKey)
            assertEquals(InputMode.Keyboard, restored.returnFocus.pending?.inputMode)
            assertNull(restored.target)

            checkNotNull(hostRef).visit =
                ConversationFindVisit(
                    transcript = transcript,
                    rows = rows,
                    artifactCards = false,
                    restoreActionsFocus = false,
                    threadId = CHAT_PERSONAL,
                    initialQuery = "release note",
                    initialTarget =
                        ConversationFindTarget(
                            id = HISTORY_LAST_EVENT,
                            markdownBlockPath = "0",
                            markdownImage = "x".repeat(600),
                            initiallyPositioned = true,
                        ),
                    initialFocusOnEntry = false,
                )
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            val restoredTarget = checkNotNull(checkNotNull(observed).target)
            assertEquals(HISTORY_LAST_EVENT, restoredTarget.id)
            assertEquals("0", restoredTarget.markdownBlockPath)
            assertNull(restoredTarget.markdownImage)
            assertTrue(restoredTarget.positioned)
            assertFalse(restoredTarget.highlighted)
        }
    }

    @Test
    fun focusingTheFindQueryWhileHistoryLoadsCancelsThePendingResult() = withKeyboard {
        val visit =
            ConversationFindVisit(
                    transcript = null,
                    rows = emptyList(),
                    artifactCards = false,
                    restoreActionsFocus = false,
                    threadId = CHAT_PERSONAL,
                    initialQuery = "Launch marker",
                    initialFocusedResult = HISTORY_LAST_EVENT,
                    initialFocusOnEntry = false,
                    awaitingSnapshot = true,
                )
                .apply { returnToResults(InputMode.Keyboard) }
        compose.setContent { OkouTheme(false) { ConversationFind(visit, onClose = {}) } }
        compose.runOnIdle { assertNotNull(visit.returnFocus.pending) }
        compose
            .onNodeWithTag("conversation_find_query")
            .performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            .assertIsFocused()
        compose.runOnIdle { assertNull(visit.returnFocus.pending) }
    }

    @Test
    fun conversationFindMissingHitRowFocusesNearestSurvivingRowOrQueryFallback() = withKeyboard {
        val surviving =
            HistoryEvent.decode(
                historyEventWire(
                    id = "11111111-1111-4111-8111-111111111111",
                    seq = 1L,
                    type = "output.message",
                    payload = """{"content":"Launch marker 02"}""",
                ),
            )
        val rows = listOf(surviving)
        val transcript =
            projectHistory(
                HistoryCheckpoint(
                    surviving.threadId,
                    rows,
                    HistoryCursor(surviving.id, surviving.seqId),
                ),
            )
        var visit by
            mutableStateOf(
                ConversationFindVisit(
                        transcript = null,
                        rows = emptyList(),
                        artifactCards = false,
                        restoreActionsFocus = false,
                        threadId = CHAT_PERSONAL,
                        initialQuery = "Launch marker",
                        initialFocusedResult = "00000000-0000-4000-8000-000000000099",
                        initialOpeningRow = DirectoryOpeningRow(1, 0),
                        initialFocusOnEntry = false,
                        awaitingSnapshot = true,
                    )
                    .apply { returnToResults(InputMode.Keyboard) },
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
                ConversationFindVisit(
                        transcript = null,
                        rows = emptyList(),
                        artifactCards = false,
                        restoreActionsFocus = false,
                        threadId = CHAT_PERSONAL,
                        initialQuery = "Unmatched keyword",
                        initialFocusedResult = "00000000-0000-4000-8000-000000000099",
                        initialOpeningRow = DirectoryOpeningRow(1, 0),
                        initialFocusOnEntry = false,
                        awaitingSnapshot = true,
                    )
                    .apply {
                        returnToResults(InputMode.Keyboard)
                        hydrateSnapshot(transcript, rows, false, null)
                    }
            showingFind = true
        }
        compose.waitUntil(5_000) { compose.runOnIdle { visit.results?.isEmpty() == true } }
        compose.onNodeWithTag("conversation_find_query").assertIsFocused()
    }

    private fun withKeyboard(test: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            test()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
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

package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConversationCopyFeedback
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceChatFeedback
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import android.os.Build
import android.os.TransactionTooLargeException
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationFeedbackOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    private val owners = ViewModelStore()
    private val fixture = ChatListApiFixture()
    private var cache: ChatCacheStore? = null
    private var ownerJob: Job? = null
    private var controlsJob: Job? = null

    @Test
    @Config(sdk = [32, 35], qualifiers = "en-rUS-w400dp-h800dp")
    fun copyReplyWithoutACodeReaderUsesTheConversationSnackbar() {
        val thread = CHAT_PERSONAL
        val reply = "A plain reply with nothing to open."
        fixture.setHistoryEvents(
            thread,
            listOf(
                historyEventWire(
                    eventId(1),
                    1,
                    thread = thread,
                    payload = """{"content":"$reply"}""",
                ),
                historyEventWire(
                    eventId(2),
                    2,
                    thread = thread,
                    type = "run.completed",
                    payload = "null",
                ),
            ),
        )
        val model = createListModel()
        val clipboard = ConversationTestClipboard()
        val copyFeedback = ConversationCopyFeedback().apply { showFor(thread) }
        val feedback = SnackbarHostState()
        val listState = mutableStateOf(ChatListUiState())
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    WorkspaceChatFeedback(
                        chats = model,
                        listState = listState,
                        listSnackbar = remember { SnackbarHostState() },
                        conversationSnackbar = feedback,
                        showChatList = false,
                        listNavigationError = null,
                        dismissListNavigationError = {},
                        onFocusedListUndo = {},
                        onFocusedConversationUndo = {},
                        visibleConversationId = thread,
                        firstSendFeedbackTarget = null,
                        firstSendFailure = null,
                        dismissFirstSendFailure = {},
                        connectorOptions = null,
                        connectorFeedbackInSheet = false,
                        navigationError = null,
                        dismissNavigationError = {},
                        runControls = null,
                        copyFeedback = copyFeedback.notices,
                        dismissCopyFeedback = copyFeedback::dismiss,
                        visibleWorkflowId = null,
                        confirmingProjectDelete = null,
                        dismissProjectDelete = {},
                        confirmProjectDelete = {},
                        renameEditor = null,
                        dismissRename = {},
                    )
                    ConversationRoute(
                        model.history,
                        thread,
                        list,
                        feedback = feedback,
                        onCopyFeedback = { copyFeedback.report(thread, it) },
                    )
                }
            }
        }
        awaitOpen(model, thread)
        val copy = compose.onNodeWithContentDescription("Copy reply")
        compose.waitUntilExactlyOneExists(hasContentDescription("Copy reply"), 5_000)
        copy.performClick()
        compose.waitUntil(5_000) { compose.runOnIdle { clipboard.attempts == 1 } }
        val confirmation = compose.onNodeWithText("Reply copied")
        if (Build.VERSION.SDK_INT == 32) {
            confirmation.assertIsDisplayed()
            compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        } else {
            confirmation.assertDoesNotExist()
        }
        assertEquals(reply, runBlocking { clipboard.getClipEntry()?.clipData?.getItemAt(0)?.text })

        compose.runOnIdle {
            listState.value =
                ChatListUiState(
                    conversationUndo = ChatRowUndo(thread, ChatRowAction.MarkRead, sequence = 1L),
                )
            clipboard.rejection = RuntimeException(TransactionTooLargeException())
        }
        val undo = compose.onNodeWithText("Undo")
        undo.assertIsDisplayed()
        copy.performClick()
        val failure = compose.onNodeWithText("Couldn’t copy reply.")
        compose.waitUntilExactlyOneExists(hasText("Couldn’t copy reply."), 5_000)
        failure.assertIsDisplayed()
        undo.assertDoesNotExist()
        compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        compose.waitUntilExactlyOneExists(hasText("Undo"), 5_000)

        compose.runOnIdle {
            listState.value = ChatListUiState()
            clipboard.rejection = CancellationException("Copy cancelled")
        }
        copy.performClick()
        compose.waitUntil(5_000) { compose.runOnIdle { clipboard.attempts == 3 } }
        failure.assertDoesNotExist()
        confirmation.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun copyingCodeSupersedesPendingReplyAndTableCopies() {
        val thread = CHAT_PERSONAL
        fixture.setHistoryEvents(
            thread,
            listOf(
                historyEventWire(
                    eventId(1),
                    1,
                    thread = thread,
                    payload = """{"content":"| Task |\n| --- |\n| Review |\n\n    ship"}""",
                ),
                historyEventWire(
                    eventId(2),
                    2,
                    thread = thread,
                    type = "run.completed",
                    payload = "null",
                ),
            ),
        )
        val model = createListModel()
        val release = CompletableDeferred<Unit>()
        val clipboard =
            object : Clipboard {
                var started = 0
                var finished = 0
                var entry: ClipEntry? = null

                override suspend fun getClipEntry() = entry

                override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                    try {
                        if (++started <= 2) release.await()
                        entry = clipEntry
                    } finally {
                        finished++
                    }
                }
            }
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    ConversationRoute(
                        model.history,
                        thread,
                        list,
                        codeReading = remember { ConversationCodeReading(mutableStateOf(null)) },
                    )
                }
            }
        }
        awaitOpen(model, thread)
        try {
            compose.waitUntilExactlyOneExists(hasContentDescription("Copy table"), 5_000)
            listOf("Copy reply", "Copy table", "Copy code").forEachIndexed { index, label ->
                compose.onNodeWithContentDescription(label).performClick()
                compose.waitUntil(5_000) { compose.runOnIdle { clipboard.started == index + 1 } }
            }
        } finally {
            release.complete(Unit)
        }
        compose.waitUntil(5_000) { compose.runOnIdle { clipboard.finished == 3 } }
        assertEquals("ship", compose.runOnIdle { clipboard.entry?.clipData?.getItemAt(0)?.text })
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun snackbarShowAndDismissLeaveEndTranscriptStationaryWithoutReadingFade() {
        val feedback = SnackbarHostState()
        val events = buildList {
            for (sequence in 1..12) {
                add(
                    historyEventWire(
                        id = eventId(sequence),
                        seq = sequence.toLong(),
                        thread = CHAT_IN_PROJECT,
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt number $sequence"}]}}""",
                        run = runId(sequence),
                    ),
                )
            }
            add(
                historyEventWire(
                    id = eventId(13),
                    seq = 13L,
                    thread = CHAT_IN_PROJECT,
                    type = "output.message",
                    payload = """{"content":"Completed final reply"}""",
                    run = runId(12),
                ),
            )
            add(
                historyEventWire(
                    id = eventId(14),
                    seq = 14L,
                    thread = CHAT_IN_PROJECT,
                    type = "run.completed",
                    payload = "null",
                    run = runId(12),
                ),
            )
        }
        fixture.setHistoryEvents(CHAT_IN_PROJECT, events)
        val model = openConversation(CHAT_IN_PROJECT, feedback = feedback)
        val reply = compose.onNodeWithTag("message_${eventId(13)}").assertIsDisplayed()
        val finishMark = compose.onNodeWithTag("conversation_finish_mark").assertIsDisplayed()
        val replyBefore = reply.getUnclippedBoundsInRoot()
        val finishBefore = finishMark.getUnclippedBoundsInRoot()
        compose.onNodeWithTag("conversation_reading_fade").assertDoesNotExist()

        val message =
            "Could not complete the operation right now because the workspace service was unavailable."
        compose.runOnIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar(message, duration = SnackbarDuration.Indefinite)
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_feedback"), 5_000)
        val snackbarMessage = compose.onNodeWithText(message).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        snackbarMessage.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        assertTrue("Expected wrapped Snackbar message", layouts.single().lineCount > 1)
        assertEquals(replyBefore, reply.getUnclippedBoundsInRoot())
        assertEquals(finishBefore, finishMark.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("conversation_reading_fade").assertDoesNotExist()

        compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        compose.waitUntilDoesNotExist(hasTestTag("conversation_feedback"), 5_000)
        assertEquals(replyBefore, reply.getUnclippedBoundsInRoot())
        assertEquals(finishBefore, finishMark.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("conversation_reading_fade").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun readingJumpOffsets8dpAboveSnackbarAndFadeAppearsOnlyWhenScrollableBelow() {
        val feedback = SnackbarHostState()
        val workflowOverlay = ComposerWorkflowOverlay()
        val events =
            (1..12).map { sequence ->
                historyEventWire(
                    id = eventId(sequence),
                    seq = sequence.toLong(),
                    thread = CHAT_IN_PROJECT,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt number $sequence"}]}}""",
                    run = runId(sequence),
                )
            }
        fixture.setHistoryEvents(CHAT_IN_PROJECT, events)
        val model = openConversation(CHAT_IN_PROJECT, feedback, workflowOverlay)
        compose.onNodeWithText("Prompt number 12").assertIsDisplayed()
        compose.onNodeWithTag("conversation_reading_fade").assertDoesNotExist()
        compose.onNodeWithTag("conversation_jump").assertDoesNotExist()

        val conversation = compose.onNodeWithTag("conversation")
        conversation.performScrollToIndex(7)
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_jump"), 5_000)
        val anchor = compose.onNodeWithTag("message_${eventId(6)}").assertIsDisplayed()
        val anchorBounds = anchor.getUnclippedBoundsInRoot()
        val viewportBottom = conversation.getUnclippedBoundsInRoot().bottom

        val fadeBefore =
            compose
                .onNodeWithTag("conversation_reading_fade")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(24f, (fadeBefore.bottom - fadeBefore.top).value, 1f)
        assertEquals(viewportBottom.value, fadeBefore.bottom.value, 1f)
        val jumpWithoutSnackbar =
            compose
                .onNodeWithTag("conversation_jump")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(4f, (viewportBottom - jumpWithoutSnackbar.bottom).value, 1f)

        val composer = Any()
        compose.runOnIdle { workflowOverlay.register(composer, Rect.Zero) {} }
        compose.onNodeWithTag("conversation_jump").assertDoesNotExist()
        assertEquals(anchorBounds, anchor.getUnclippedBoundsInRoot())
        compose.runOnIdle { workflowOverlay.unregister(composer) }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_jump"), 5_000)

        compose.runOnIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar(
                    "Could not archive chat",
                    duration = SnackbarDuration.Indefinite,
                )
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_feedback"), 5_000)
        assertEquals(anchorBounds, anchor.getUnclippedBoundsInRoot())
        val feedbackBounds =
            compose
                .onNodeWithTag("conversation_feedback")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val jumpWithSnackbar =
            compose
                .onNodeWithTag("conversation_jump")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(8f, (feedbackBounds.top - jumpWithSnackbar.bottom).value, 1f)
        val fadeWithSnackbar =
            compose
                .onNodeWithTag("conversation_reading_fade")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(24f, (fadeWithSnackbar.bottom - fadeWithSnackbar.top).value, 1f)
        assertEquals(viewportBottom.value, fadeWithSnackbar.bottom.value, 1f)

        compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        compose.waitUntilDoesNotExist(hasTestTag("conversation_feedback"), 5_000)
        assertEquals(anchorBounds, anchor.getUnclippedBoundsInRoot())
        val jumpAfterDismiss =
            compose
                .onNodeWithTag("conversation_jump")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(4f, (viewportBottom - jumpAfterDismiss.bottom).value, 1f)
        compose.onNodeWithTag("conversation_reading_fade").assertIsDisplayed()

        compose.runOnIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar(
                    "Could not archive chat",
                    duration = SnackbarDuration.Indefinite,
                )
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_feedback"), 5_000)
        compose.onNodeWithTag("conversation_jump").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("conversation_jump"), 5_000)
        compose.onNodeWithTag("conversation_feedback").assertIsDisplayed()
        compose.onNodeWithTag("conversation_reading_fade").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun snackbarOverlaysInlineStopWithoutMovingTheActivityRow() {
        val feedback = SnackbarHostState()
        val events = buildList {
            for (sequence in 1..10) {
                add(
                    historyEventWire(
                        id = eventId(sequence),
                        seq = sequence.toLong(),
                        thread = CHAT_PERSONAL,
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt number $sequence"}]}}""",
                        run = runId(sequence),
                    ),
                )
            }
            add(
                historyEventWire(
                    id = eventId(11),
                    seq = 11L,
                    thread = CHAT_PERSONAL,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Run active task"}]}}""",
                    run = HISTORY_RUN,
                ),
            )
        }
        fixture.setHistoryEvents(CHAT_PERSONAL, events)
        val model = createListModel()
        val controlsModel = compose.runOnUiThread {
            ViewModelProvider(
                    owners,
                    viewModelFactory {
                        initializer {
                            RunControlsModel(
                                fixture.service,
                                RunControlOwners(),
                                fixture.identity,
                                model.history,
                                { true },
                                {},
                            )
                        }
                    },
                )[RunControlsModel::class.java]
                .also { controlsJob = it.viewModelScope.coroutineContext[Job] }
        }
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            val historyState by model.history.uiState.collectAsStateWithLifecycle()
            val output by model.history.output.state.collectAsStateWithLifecycle()
            val presentation =
                conversationContent(
                    historyState.transcript,
                    output,
                    CHAT_PERSONAL,
                    emptyList(),
                    emptySet(),
                )
            val runControls =
                ConversationRunControls(
                    controlsModel,
                    CHAT_PERSONAL,
                    RunControlsState(),
                    historyState,
                    HISTORY_RUN,
                    emptyList(),
                    presentation,
                    output = output,
                )
            OkouTheme {
                ConversationRoute(
                    model.history,
                    CHAT_PERSONAL,
                    list,
                    controls = runControls,
                    feedback = feedback,
                )
            }
        }
        awaitOpen(model, CHAT_PERSONAL)
        val workingLabel = compose.activity.getString(R.string.conversation_processing)
        val stopLabel = compose.activity.getString(R.string.controls_stop)
        val inlineStop =
            hasContentDescription(stopLabel) and hasAnyAncestor(hasTestTag("conversation"))

        compose.waitUntilExactlyOneExists(hasText(workingLabel), 10_000)
        val activityNode = compose.onNodeWithText(workingLabel).assertIsDisplayed()
        val lastPrompt = compose.onNodeWithTag("message_${eventId(11)}").assertIsDisplayed()
        val activityBefore = activityNode.getUnclippedBoundsInRoot()
        val promptBefore = lastPrompt.getUnclippedBoundsInRoot()
        val stop = compose.onNode(inlineStop).assertIsDisplayed().assertHasClickAction()
        val stopBefore = stop.getUnclippedBoundsInRoot()
        compose.onNodeWithTag("conversation_reading_fade").assertDoesNotExist()

        compose.runOnIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar(
                    "Could not stop the task",
                    duration = SnackbarDuration.Indefinite,
                )
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_feedback"), 5_000)
        val feedbackBounds =
            compose.onNodeWithTag("conversation_feedback").getUnclippedBoundsInRoot()
        assertTrue(feedbackBounds.top < stopBefore.bottom && feedbackBounds.bottom > stopBefore.top)
        assertEquals(activityBefore, activityNode.getUnclippedBoundsInRoot())
        assertEquals(promptBefore, lastPrompt.getUnclippedBoundsInRoot())
        assertEquals(stopBefore, stop.assertHasClickAction().getUnclippedBoundsInRoot())
        compose.onNodeWithTag("conversation_reading_fade").assertDoesNotExist()

        compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        compose.waitUntilDoesNotExist(hasTestTag("conversation_feedback"), 5_000)
        assertEquals(activityBefore, activityNode.getUnclippedBoundsInRoot())
        assertEquals(promptBefore, lastPrompt.getUnclippedBoundsInRoot())
        stop.assertIsDisplayed().assertHasClickAction()
    }

    private fun openConversation(
        threadId: String,
        feedback: SnackbarHostState,
        workflowOverlay: ComposerWorkflowOverlay? = null,
    ): ChatListModel {
        fixture.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
        val model = createListModel()
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme {
                ConversationRoute(
                    model.history,
                    threadId,
                    list,
                    feedback = feedback,
                    workflowOverlay = workflowOverlay,
                )
            }
        }
        awaitOpen(model, threadId)
        return model
    }

    private fun awaitOpen(model: ChatListModel, threadId: String) {
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == threadId })
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
        }
    }

    private fun createListModel(): ChatListModel = compose.runOnUiThread {
        val storage = ChatCacheStore(compose.activity.application, temporary.newFolder())
        cache = storage
        ViewModelProvider(
                owners,
                viewModelFactory {
                    initializer {
                        ChatListModel(fixture.service, storage, fixture.identity, { true }, {})
                    }
                },
            )[ChatListModel::class.java]
            .also {
                ownerJob = it.viewModelScope.coroutineContext[Job]
                it.refresh()
            }
    }

    private fun eventId(sequence: Int) =
        "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"

    private fun runId(sequence: Int) =
        "bbbbbbbb-bbbb-4bbb-8bbb-${sequence.toString().padStart(12, '0')}"

    @After
    fun close() {
        try {
            compose.runOnIdle { owners.clear() }
            compose.waitUntil(10_000) {
                compose.runOnIdle {
                    ownerJob?.isCompleted != false && controlsJob?.isCompleted != false
                }
            }
        } finally {
            try {
                runBlocking { cache?.close() }
            } finally {
                fixture.close()
            }
        }
    }
}

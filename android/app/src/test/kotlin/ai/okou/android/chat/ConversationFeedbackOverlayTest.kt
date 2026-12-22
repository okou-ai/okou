package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ConversationCopyFeedback
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.WorkspaceChatFeedback
import ai.okou.android.historyEventWire
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.ModelEffort
import ai.okou.android.textLayoutResult
import android.os.Build
import android.os.TransactionTooLargeException
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationFeedbackOverlayTest : ConversationRouteTestFixture() {
    private val releaseSave = CountDownLatch(1)
    private val saves = AtomicInteger()
    private val options =
        DefaultModelOptions(
            listOf(
                DefaultModelChoice(
                    "next-model",
                    "Gemini 4 Carbon",
                    true,
                    emptyList(),
                    null,
                    null,
                ),
            ),
        )

    @Test
    fun streamingCopyKeepsVisibleProseAndNeverReplacesTheClipboardWithAHiddenCard() {
        val clipboard = ConversationTestClipboard()
        val partial = PlanOptionsFence.substringBeforeLast("```")
        val body = mutableStateOf("Choose\n\n$partial")
        val failure = AtomicInteger()
        compose.setContent {
            val message =
                HistoryMessage(
                    "reply",
                    HISTORY_RUN,
                    HistoryRole.Assistant,
                    listOf(HistoryBlock(HistoryBlockKind.Text, body.value)),
                    streaming = true,
                )
            OkouTheme {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    ConversationReplyActions(
                        ResolvedTurnActions(copyReply = listOf(message)),
                        optionsText = { OptionsText(CHAT_PERSONAL) },
                        onCopyFeedback = { if (it.isError) failure.set(it.message) },
                    )
                }
            }
        }
        val copy = compose.onNodeWithContentDescription("Copy reply")
        copy.performClick()
        compose.waitUntil(5_000) { compose.runOnIdle { clipboard.attempts == 1 } }
        fun clip() = runBlocking { clipboard.getClipEntry()?.clipData?.getItemAt(0)?.text }
        assertEquals("Choose", clip())

        compose.runOnIdle { body.value = partial }
        copy.performClick()
        compose.waitUntil(5_000) { failure.get() != 0 }
        assertEquals(R.string.conversation_reply_copy_failed, failure.get())
        assertEquals(1, clipboard.attempts)
        assertEquals("Choose", clip())
    }

    @Test
    @Config(sdk = [32, 35], qualifiers = "en-rUS-w400dp-h800dp")
    fun copyReplyWithoutACodeReaderUsesTheConversationSnackbar() {
        if (Build.VERSION.SDK_INT == 32) {
            val app = compose.activity.application
            shadowOf(app)
                .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
        val thread = CHAT_PERSONAL
        val reply = "A plain reply with nothing to open."
        fixture.setHistoryEvents(thread, completedReplyEvents(thread, reply))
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
                        firstSendFailure = null,
                        dismissFirstSendFailure = {},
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
            completedReplyEvents(thread, """| Task |\n| --- |\n| Review |\n\n    ship"""),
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
        val events =
            promptEvents(1..12, CHAT_IN_PROJECT) +
                completedReplyEvents(CHAT_IN_PROJECT, "Completed final reply", 13, runId(12))
        fixture.setHistoryEvents(CHAT_IN_PROJECT, events)
        val model = openConversation(CHAT_IN_PROJECT, feedback = feedback)
        val reply = compose.onNodeWithTag("message_${eventId(13)}").assertIsDisplayed()
        val finishMark = compose.onNodeWithTag("conversation_finish_mark").assertIsDisplayed()
        val replyBefore = reply.getUnclippedBoundsInRoot()
        val finishBefore = finishMark.getUnclippedBoundsInRoot()
        assertNoReadingFade()

        val message =
            "Could not complete the operation right now because the workspace service was unavailable."
        showFeedback(model, feedback, message)
        val snackbarMessage = compose.onNodeWithText(message).assertIsDisplayed()
        assertTrue(
            "Expected wrapped Snackbar message",
            snackbarMessage.textLayoutResult().lineCount > 1,
        )
        assertEquals(replyBefore, reply.getUnclippedBoundsInRoot())
        assertEquals(finishBefore, finishMark.getUnclippedBoundsInRoot())
        assertNoReadingFade()

        dismissFeedback(feedback)
        assertEquals(replyBefore, reply.getUnclippedBoundsInRoot())
        assertEquals(finishBefore, finishMark.getUnclippedBoundsInRoot())
        assertNoReadingFade()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun readingJumpOffsets8dpAboveSnackbarAndFadeAppearsOnlyWhenScrollableBelow() {
        val feedback = SnackbarHostState()
        val workflowOverlay = ComposerWorkflowOverlay()
        fixture.setHistoryEvents(CHAT_IN_PROJECT, promptEvents(1..12, CHAT_IN_PROJECT))
        val model = openConversation(CHAT_IN_PROJECT, feedback, workflowOverlay)
        compose.onNodeWithText("Prompt number 12").assertIsDisplayed()
        assertNoReadingFade()
        compose.onNodeWithTag("conversation_jump").assertDoesNotExist()

        val conversation = compose.onNodeWithTag("conversation")
        conversation.performScrollToIndex(7)
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_jump"), 5_000)
        val anchor = compose.onNodeWithTag("message_${eventId(6)}").assertIsDisplayed()
        val anchorBounds = anchor.getUnclippedBoundsInRoot()
        val viewportBottom = conversation.getUnclippedBoundsInRoot().bottom

        fun assertFadeAtBottom() {
            val fade = tagBounds("conversation_reading_fade")
            assertEquals(24f, (fade.bottom - fade.top).value, 1f)
            assertEquals(viewportBottom.value, fade.bottom.value, 1f)
        }
        assertFadeAtBottom()
        assertEquals(4f, (viewportBottom - tagBounds("conversation_jump").bottom).value, 1f)

        val composer = Any()
        compose.runOnIdle { workflowOverlay.register(composer, Rect.Zero) {} }
        compose.onNodeWithTag("conversation_jump").assertDoesNotExist()
        assertEquals(anchorBounds, anchor.getUnclippedBoundsInRoot())
        compose.runOnIdle { workflowOverlay.unregister(composer) }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_jump"), 5_000)

        showFeedback(model, feedback, "Could not archive chat")
        assertEquals(anchorBounds, anchor.getUnclippedBoundsInRoot())
        assertEquals(
            8f,
            (tagBounds("conversation_feedback").top - tagBounds("conversation_jump").bottom).value,
            1f,
        )
        assertFadeAtBottom()

        dismissFeedback(feedback)
        assertEquals(anchorBounds, anchor.getUnclippedBoundsInRoot())
        assertEquals(4f, (viewportBottom - tagBounds("conversation_jump").bottom).value, 1f)
        compose.onNodeWithTag("conversation_reading_fade").assertIsDisplayed()

        showFeedback(model, feedback, "Could not archive chat")
        compose.onNodeWithTag("conversation_jump").performClick()
        compose.waitUntilDoesNotExist(hasTestTag("conversation_jump"), 5_000)
        compose.onNodeWithTag("conversation_feedback").assertIsDisplayed()
        assertNoReadingFade()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun snackbarOverlaysInlineStopWithoutMovingTheActivityRow() {
        val feedback = SnackbarHostState()
        val events =
            promptEvents(1..10, CHAT_PERSONAL) +
                promptEvent(11, CHAT_PERSONAL, "Run active task", HISTORY_RUN)
        fixture.setHistoryEvents(CHAT_PERSONAL, events)
        val model = createListModel()
        val controlsModel = createRunControlsModel(model.history)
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
        assertNoReadingFade()

        showFeedback(model, feedback, "Could not stop the task")
        val feedbackBounds =
            compose.onNodeWithTag("conversation_feedback").getUnclippedBoundsInRoot()
        assertTrue(feedbackBounds.top < stopBefore.bottom && feedbackBounds.bottom > stopBefore.top)
        assertEquals(activityBefore, activityNode.getUnclippedBoundsInRoot())
        assertEquals(promptBefore, lastPrompt.getUnclippedBoundsInRoot())
        assertEquals(stopBefore, stop.assertHasClickAction().getUnclippedBoundsInRoot())
        assertNoReadingFade()

        dismissFeedback(feedback)
        assertEquals(activityBefore, activityNode.getUnclippedBoundsInRoot())
        assertEquals(promptBefore, lastPrompt.getUnclippedBoundsInRoot())
        stop.assertIsDisplayed().assertHasClickAction()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun confirmedNoticeSitsAboveTheTriggerSourceWithoutExposingModelJson() {
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                input(1, "one", "auto"),
                noticeEvent(2, "one", "output.message", """{"content":"First reply"}"""),
                noticeEvent(3, "one", "run.completed"),
                input(4, "two", "next-model", workflow = true),
            ),
        )
        val _ = openNoticeRoute()
        val notice = compose.onNodeWithTag("conversation_model_change").assertIsDisplayed()
        compose.onNodeWithText("Model changed to Gemini 4 Carbon").assertIsDisplayed()
        val source = compose.onNodeWithTag("trigger_source_${scrollEventId(4)}")
        val bubble = compose.onNodeWithTag("message_body_${scrollEventId(4)}")
        val previous = compose.onNodeWithTag("message_${scrollEventId(2)}")
        val actions = compose.onNodeWithTag("conversation_reply_actions").assertIsDisplayed()
        val actionBounds = actions.getUnclippedBoundsInRoot()
        assertEquals(4.dp, actionBounds.top - previous.getUnclippedBoundsInRoot().bottom)
        assertEquals(20.dp, notice.getUnclippedBoundsInRoot().top - actionBounds.bottom)
        assertEquals(
            12.dp,
            source.getUnclippedBoundsInRoot().top - notice.getUnclippedBoundsInRoot().bottom,
        )
        assertEquals(
            8.dp,
            bubble.getUnclippedBoundsInRoot().top - source.getUnclippedBoundsInRoot().bottom,
        )
        compose.onNodeWithText("Input 4").assertIsDisplayed()
        compose.onNodeWithText("next-model", substring = false).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun nextRunNoticeUsesHeldOptimisticSaveAndRollsBackWithTheExistingFailureReceipt() {
        holdModelSave()
        fixture.setHistoryEvents(CHAT_PERSONAL, listOf(input(1, "one", "auto")))
        val model = openNoticeRoute()
        compose.onNodeWithTag("conversation_next_model").assertDoesNotExist()
        compose.onNodeWithText("Choose model").performClick()
        compose.waitUntilExactlyOneExists(hasText("Next run will use Gemini 4 Carbon"), 5_000)
        compose.onNodeWithTag("conversation_next_model").assertIsDisplayed()
        compose.waitUntil("model save entered HTTP fixture", 5_000) { saves.get() == 1 }
        releaseSave.countDown()
        compose.waitUntil("model write rolled back", 5_000) {
            compose.runOnIdle {
                model.uiState.value.conversationModelEdits[CHAT_PERSONAL]?.failures?.isNotEmpty() ==
                    true
            }
        }
        compose.onNodeWithTag("conversation_next_model").assertDoesNotExist()
        assertEquals(
            "Input 1",
            model.history.uiState.value.transcript?.messages?.first()?.blocks?.first()?.text,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun switchBackAndReasoningOnlyEditsKeepTheActiveRunNoticeTruthful() {
        holdModelSave()
        fixture.setHistoryEvents(CHAT_PERSONAL, listOf(input(1, "one", "auto")))
        val model = openNoticeRoute()
        compose.onNodeWithText("Choose model").performClick()
        compose.waitUntilExactlyOneExists(hasText("Next run will use Gemini 4 Carbon"), 5_000)
        compose.onNodeWithText("Use Auto").performClick()
        compose.onNodeWithTag("conversation_next_model").assertDoesNotExist()
        // Only the effective effort changes; the model remains captured as Auto.
        compose.runOnIdle {
            model.saveConversationModel(
                CHAT_PERSONAL,
                "auto",
                ModelEffort.HIGH,
                null,
                selectingModel = true,
            )
        }
        compose.onNodeWithTag("conversation_next_model").assertDoesNotExist()
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(input(1, "one", "auto"), noticeEvent(2, "one", "run.completed")),
        )
        compose.runOnIdle { model.history.refresh() }
        compose.waitUntilExactlyOneExists(hasTestTag(ConversationCompletionKey), 5_000)
        compose.onNodeWithTag("conversation_next_model").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun activeNoticeChangesKeepAnOlderMessageAtItsReadingOffset() {
        holdModelSave()
        val rows = buildList {
            for (run in 1..20) {
                val seq = (run - 1) * 3L + 1
                add(input(seq, "run-$run", "auto"))
                add(
                    noticeEvent(
                        seq + 1,
                        "run-$run",
                        "output.message",
                        """{"content":"Reply $run"}""",
                    ),
                )
                if (run < 20) add(noticeEvent(seq + 2, "run-$run", "run.completed"))
            }
        }
        fixture.setHistoryEvents(CHAT_PERSONAL, rows)
        val _ = openNoticeRoute()
        val history = compose.onNodeWithTag("conversation")
        // At the end, the new notice follows into view.
        compose.onNodeWithText("Choose model").performClick()
        compose.waitUntilExactlyOneExists(hasText("Next run will use Gemini 4 Carbon"), 5_000)
        compose.onNodeWithTag("conversation_next_model").assertIsDisplayed()
        compose.onNodeWithText("Use Auto").performClick()
        // Just above the end, the activity is the anchor and its size can change.
        history.performScrollToIndex(1)
        val latestReply = compose.onNodeWithTag("message_${scrollEventId(59)}")
        val atEdge = latestReply.getUnclippedBoundsInRoot()
        compose.onNodeWithText("Choose model").performClick()
        compose.waitForIdle()
        assertEquals(atEdge, latestReply.getUnclippedBoundsInRoot())
        compose.onNodeWithText("Use Auto").performClick()
        assertEquals(atEdge, latestReply.getUnclippedBoundsInRoot())
        history.performScrollToNode(hasTestTag("message_${scrollEventId(35)}"))
        val anchor = compose.onNodeWithTag("message_${scrollEventId(35)}")
        val before = anchor.getUnclippedBoundsInRoot()
        compose.onNodeWithText("Choose model").performClick()
        compose.waitUntil("model save entered HTTP fixture", 5_000) { saves.get() == 1 }
        compose.waitForIdle()
        assertEquals(before, anchor.getUnclippedBoundsInRoot())
        compose.onNodeWithText("Use Auto").performClick()
        assertEquals(before, anchor.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp")
    fun longModelLabelWrapsWithinTheNarrowTranscriptAtDoubleFontScale() {
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(input(1, "one", "auto"), input(2, "two", "next-model")),
        )
        val _ = openNoticeRoute(fontScale = 2f)
        val layout =
            compose
                .onNodeWithText("Model changed to Gemini 4 Carbon", useUnmergedTree = true)
                .textLayoutResult()
        assertTrue(layout.lineCount > 1)
        assertFalse(layout.hasVisualOverflow)
        val row = compose.onNodeWithTag("conversation_model_change").getUnclippedBoundsInRoot()
        val viewport = compose.onNodeWithTag("conversation").getUnclippedBoundsInRoot()
        assertTrue(row.left >= viewport.left && row.right <= viewport.right)
    }

    private fun holdModelSave() {
        fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath?.endsWith("/model-selection") == true) {
                saves.incrementAndGet()
                check(releaseSave.await(10, TimeUnit.SECONDS)) { "Model save was not released" }
                httpStatusResponse(403)
            } else null
        }
    }

    private fun openNoticeRoute(fontScale: Float = 1f): ChatListModel =
        openRoute(waitForIdle = true) { model, list ->
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                OkouTheme {
                    Column(Modifier.fillMaxSize()) {
                        Button({
                            model.saveConversationModel(
                                CHAT_PERSONAL,
                                "next-model",
                                null,
                                false,
                                selectingModel = true,
                            )
                        }) {
                            Text("Choose model")
                        }
                        Button({
                            model.saveConversationModel(
                                CHAT_PERSONAL,
                                null,
                                null,
                                false,
                                selectingModel = true,
                            )
                        }) {
                            Text("Use Auto")
                        }
                        ConversationRoute(
                            model.history,
                            CHAT_PERSONAL,
                            list,
                            Modifier.weight(1f),
                            modelOptions = options,
                        )
                    }
                }
            }
        }

    private fun noticeEvent(seq: Long, run: String, type: String, payload: String = "null") =
        historyEventWire(scrollEventId(seq), seq, type = type, payload = payload, run = run)

    private fun input(seq: Long, run: String, model: String, workflow: Boolean = false): String {
        val trigger =
            if (workflow)
                ",{\"type\":\"automation\",\"workflowId\":\"$WORKFLOW_RELEASE\",\"workflowName\":\"Release checklist\"}"
            else ""
        return noticeEvent(
            seq,
            run,
            if (workflow) "input.automation" else "input.prompt",
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Input $seq"},{"type":"model","selectedModel":${JsonPrimitive(model)}}$trigger]}}""",
        )
    }

    private fun promptEvent(
        sequence: Int,
        thread: String,
        text: String = "Prompt number $sequence",
        run: String = runId(sequence),
    ) =
        historyEventWire(
            id = eventId(sequence),
            seq = sequence.toLong(),
            thread = thread,
            type = "input.prompt",
            payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
            run = run,
        )

    private fun promptEvents(range: IntRange, thread: String) = range.map {
        promptEvent(it, thread)
    }

    private fun completedReplyEvents(
        thread: String,
        content: String,
        startSeq: Int = 1,
        run: String = HISTORY_RUN,
    ) =
        listOf(
            historyEventWire(
                eventId(startSeq),
                startSeq.toLong(),
                thread = thread,
                payload = """{"content":"$content"}""",
                run = run,
            ),
            historyEventWire(
                eventId(startSeq + 1),
                (startSeq + 1).toLong(),
                thread = thread,
                type = "run.completed",
                payload = "null",
                run = run,
            ),
        )

    private fun showFeedback(model: ChatListModel, feedback: SnackbarHostState, message: String) {
        compose.runOnIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar(message, duration = SnackbarDuration.Indefinite)
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_feedback"), 5_000)
    }

    private fun dismissFeedback(feedback: SnackbarHostState) {
        compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        compose.waitUntilDoesNotExist(hasTestTag("conversation_feedback"), 5_000)
    }

    private fun tagBounds(tag: String) =
        compose.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()

    private fun assertNoReadingFade() {
        compose.onNodeWithTag("conversation_reading_fade").assertDoesNotExist()
    }

    private fun openConversation(
        threadId: String,
        feedback: SnackbarHostState,
        workflowOverlay: ComposerWorkflowOverlay? = null,
    ): ChatListModel {
        fixture.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
        return openRoute(threadId = threadId) { model, list ->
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
    }

    private fun eventId(sequence: Int) = scrollEventId(sequence)

    private fun runId(sequence: Int) =
        "bbbbbbbb-bbbb-4bbb-8bbb-${sequence.toString().padStart(12, '0')}"

    override fun beforeClose() = releaseSave.countDown()
}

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
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.assertMissing
import ai.okou.android.bounds
import ai.okou.android.desc
import ai.okou.android.historyEventWire
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.node
import ai.okou.android.prepareTestApplicationPermissions
import ai.okou.android.setOkouContent
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.textLayoutResult
import ai.okou.android.waitDesc
import ai.okou.android.waitExists
import ai.okou.android.waitGone
import ai.okou.android.waitIdle
import ai.okou.android.waitTag
import android.os.Build
import android.os.TransactionTooLargeException
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
                DefaultModelChoice("next-model", "Gemini 4 Carbon", true, emptyList(), null, null),
            ),
        )

    @Test
    fun streamingCopyKeepsVisibleProseAndNeverReplacesTheClipboardWithAHiddenCard() {
        val clipboard = ConversationTestClipboard()
        val partial = PlanOptionsFence.substringBeforeLast("```")
        val body = mutableStateOf("Choose\n\n$partial")
        val failure = AtomicInteger()
        compose.setOkouContent {
            val message =
                HistoryMessage(
                    "reply",
                    HISTORY_RUN,
                    HistoryRole.Assistant,
                    listOf(HistoryBlock(HistoryBlockKind.Text, body.value)),
                    streaming = true,
                )
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                ConversationReplyActions(
                    ResolvedTurnActions(copyReply = listOf(message)),
                    optionsText = { OptionsText(CHAT_PERSONAL) },
                    onCopyFeedback = { if (it.isError) failure.set(it.message) },
                )
            }
        }
        val copy = desc("Copy reply")
        copy.performClick()
        waitIdle { clipboard.attempts == 1 }
        assertEquals("Choose", clipboard.clipText())

        compose.runOnIdle { body.value = partial }
        copy.performClick()
        compose.waitUntil(5_000) { failure.get() != 0 }
        assertEquals(R.string.conversation_reply_copy_failed, failure.get())
        assertEquals(1, clipboard.attempts)
        assertEquals("Choose", clipboard.clipText())
    }

    @Test
    @Config(sdk = [32, 35], qualifiers = "en-rUS-w400dp-h800dp")
    fun copyReplyWithoutACodeReaderUsesTheConversationSnackbar() {
        prepareTestApplicationPermissions(compose.activity.application)
        val thread = CHAT_PERSONAL
        val reply = "A plain reply with nothing to open."
        fixture.setHistoryEvents(thread, completedReplyEvents(thread, reply))
        val clipboard = ConversationTestClipboard()
        val copyFeedback = ConversationCopyFeedback().apply { showFor(thread) }
        val feedback = SnackbarHostState()
        val listState = mutableStateOf(ChatListUiState())
        openOkouRoute(thread) { model, list ->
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
                    openRenameId = null,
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
        val copy = desc("Copy reply")
        waitDesc("Copy reply")
        copy.performClick()
        waitIdle { clipboard.attempts == 1 }
        val confirmation = text("Reply copied")
        if (Build.VERSION.SDK_INT == 32) {
            confirmation.assertIsDisplayed()
            compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        } else {
            assertMissing(confirmation)
        }
        assertEquals(reply, clipboard.clipText())

        compose.runOnIdle {
            listState.value =
                ChatListUiState(
                    conversationUndo = ChatRowUndo(thread, ChatRowAction.MarkRead, sequence = 1L),
                )
            clipboard.rejection = RuntimeException(TransactionTooLargeException())
        }
        val undo = text("Undo")
        undo.assertIsDisplayed()
        copy.performClick()
        val failure = text("Couldn’t copy reply.")
        waitText("Couldn’t copy reply.")
        failure.assertIsDisplayed()
        assertMissing(undo)
        compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        waitText("Undo")

        compose.runOnIdle {
            listState.value = ChatListUiState()
            clipboard.rejection = CancellationException("Copy cancelled")
        }
        copy.performClick()
        waitIdle { clipboard.attempts == 3 }
        assertMissing(failure, confirmation)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun copyingCodeSupersedesPendingReplyAndTableCopies() {
        val thread = CHAT_PERSONAL
        fixture.setHistoryEvents(
            thread,
            completedReplyEvents(thread, """| Task |\n| --- |\n| Review |\n\n    ship"""),
        )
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
        openOkouRoute(thread) { model, list ->
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                ConversationRoute(
                    model.history,
                    thread,
                    list,
                    codeReading = remember { ConversationCodeReading(mutableStateOf(null)) },
                )
            }
        }
        try {
            waitDesc("Copy table")
            listOf("Copy reply", "Copy table", "Copy code").forEachIndexed { index, label ->
                desc(label).performClick()
                waitIdle { clipboard.started == index + 1 }
            }
        } finally {
            release.complete(Unit)
        }
        waitIdle { clipboard.finished == 3 }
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
        val reply = tag("message_${scrollEventId(13)}").assertIsDisplayed()
        val finishMark = tag("conversation_finish_mark").assertIsDisplayed()
        val replyBefore = reply.bounds()
        val finishBefore = finishMark.bounds()
        assertNoReadingFade()

        fun assertStationary() {
            assertEquals(replyBefore, reply.bounds())
            assertEquals(finishBefore, finishMark.bounds())
            assertNoReadingFade()
        }

        val message =
            "Could not complete the operation right now because the workspace service was unavailable."
        showFeedback(model, feedback, message)
        assertTrue(
            "Expected wrapped Snackbar message",
            text(message).assertIsDisplayed().textLayoutResult().lineCount > 1,
        )
        assertStationary()

        dismissFeedback(feedback)
        assertStationary()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun readingJumpOffsets8dpAboveSnackbarAndFadeAppearsOnlyWhenScrollableBelow() {
        val feedback = SnackbarHostState()
        val workflowOverlay = ComposerWorkflowOverlay()
        fixture.setHistoryEvents(CHAT_IN_PROJECT, promptEvents(1..12, CHAT_IN_PROJECT))
        val model = openConversation(CHAT_IN_PROJECT, feedback, workflowOverlay)
        text("Prompt number 12").assertIsDisplayed()
        assertNoReadingFade()
        assertMissing(tag("conversation_jump"))

        val conversation = tag("conversation")
        conversation.performScrollToIndex(7)
        waitTag("conversation_jump")
        val anchor = tag("message_${scrollEventId(6)}").assertIsDisplayed()
        val anchorBounds = anchor.bounds()
        val viewportBottom = conversation.bounds().bottom

        fun assertFadeAtBottom() {
            val fade = tagBounds("conversation_reading_fade")
            assertEquals(24f, (fade.bottom - fade.top).value, 1f)
            assertEquals(viewportBottom.value, fade.bottom.value, 1f)
        }
        assertFadeAtBottom()
        assertEquals(4f, (viewportBottom - tagBounds("conversation_jump").bottom).value, 1f)

        val composer = Any()
        compose.runOnIdle { workflowOverlay.register(composer, Rect.Zero) {} }
        assertMissing(tag("conversation_jump"))
        assertEquals(anchorBounds, anchor.bounds())
        compose.runOnIdle { workflowOverlay.unregister(composer) }
        waitTag("conversation_jump")

        showFeedback(model, feedback, "Could not archive chat")
        assertEquals(anchorBounds, anchor.bounds())
        assertEquals(
            8f,
            (tagBounds("conversation_feedback").top - tagBounds("conversation_jump").bottom).value,
            1f,
        )
        assertFadeAtBottom()

        dismissFeedback(feedback)
        assertEquals(anchorBounds, anchor.bounds())
        assertEquals(4f, (viewportBottom - tagBounds("conversation_jump").bottom).value, 1f)
        tag("conversation_reading_fade").assertIsDisplayed()

        showFeedback(model, feedback, "Could not archive chat")
        tag("conversation_jump").performClick()
        waitGone(hasTestTag("conversation_jump"))
        tag("conversation_feedback").assertIsDisplayed()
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
        compose.setOkouContent {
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
            ConversationRoute(
                model.history,
                CHAT_PERSONAL,
                list,
                controls = runControls,
                feedback = feedback,
            )
        }
        awaitOpen(model, CHAT_PERSONAL)
        val workingLabel = compose.activity.getString(R.string.conversation_processing)
        val stopLabel = compose.activity.getString(R.string.controls_stop)
        val inlineStop =
            hasContentDescription(stopLabel) and hasAnyAncestor(hasTestTag("conversation"))

        waitText(workingLabel)
        val activityNode = text(workingLabel).assertIsDisplayed()
        val lastPrompt = tag("message_${scrollEventId(11)}").assertIsDisplayed()
        val activityBefore = activityNode.bounds()
        val promptBefore = lastPrompt.bounds()
        val stop = node(inlineStop).assertIsDisplayed().assertHasClickAction()
        val stopBefore = stop.bounds()
        assertNoReadingFade()

        fun assertStationary() {
            assertEquals(activityBefore, activityNode.bounds())
            assertEquals(promptBefore, lastPrompt.bounds())
        }

        showFeedback(model, feedback, "Could not stop the task")
        val feedbackBounds = tag("conversation_feedback").bounds()
        assertTrue(feedbackBounds.top < stopBefore.bottom && feedbackBounds.bottom > stopBefore.top)
        assertStationary()
        assertEquals(stopBefore, stop.assertHasClickAction().bounds())
        assertNoReadingFade()

        dismissFeedback(feedback)
        assertStationary()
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
        openNoticeRoute()
        val notice = tag("conversation_model_change").assertIsDisplayed()
        text("Model changed to Gemini 4 Carbon").assertIsDisplayed()
        val source = tag("trigger_source_${scrollEventId(4)}")
        val bubble = tag("message_body_${scrollEventId(4)}")
        val previous = tag("message_${scrollEventId(2)}")
        val actions = tag("conversation_reply_actions").assertIsDisplayed()
        val actionBounds = actions.bounds()
        val noticeBounds = notice.bounds()
        val sourceBounds = source.bounds()
        assertEquals(4.dp, actionBounds.top - previous.bounds().bottom)
        assertEquals(20.dp, noticeBounds.top - actionBounds.bottom)
        assertEquals(12.dp, sourceBounds.top - noticeBounds.bottom)
        assertEquals(8.dp, bubble.bounds().top - sourceBounds.bottom)
        text("Input 4").assertIsDisplayed()
        assertMissing(text("next-model", substring = false))
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun nextRunNoticeUsesHeldOptimisticSaveAndRollsBackWithTheExistingFailureReceipt() {
        holdModelSave()
        fixture.setHistoryEvents(CHAT_PERSONAL, listOf(input(1, "one", "auto")))
        val model = openNoticeRoute()
        assertMissing(tag("conversation_next_model"))
        chooseNextModel()
        tag("conversation_next_model").assertIsDisplayed()
        compose.waitUntil("model save entered HTTP fixture", 5_000) { saves.get() == 1 }
        releaseSave.countDown()
        waitIdle("model write rolled back") {
            model.uiState.value.conversationModelEdits[CHAT_PERSONAL]?.failures?.isNotEmpty() ==
                true
        }
        assertMissing(tag("conversation_next_model"))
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
        chooseNextModel()
        text("Use Auto").performClick()
        assertMissing(tag("conversation_next_model"))
        // Only the effective effort changes; the model remains captured as Auto.
        compose.runOnIdle {
            model.saveConversationModel(
                CHAT_PERSONAL,
                "auto",
                SetThreadModelRequestReasoningEffort.HIGH,
                null,
                selectingModel = true,
            )
        }
        assertMissing(tag("conversation_next_model"))
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(input(1, "one", "auto"), noticeEvent(2, "one", "run.completed")),
        )
        compose.runOnIdle { model.history.refresh() }
        waitTag(ConversationCompletionKey)
        assertMissing(tag("conversation_next_model"))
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
        openNoticeRoute()
        val history = tag("conversation")
        // At the end, the new notice follows into view.
        chooseNextModel()
        tag("conversation_next_model").assertIsDisplayed()
        text("Use Auto").performClick()

        fun assertStationaryOnToggle(anchor: SemanticsNodeInteraction, awaitSave: Boolean = false) {
            val before = anchor.bounds()
            text("Choose model").performClick()
            if (awaitSave) {
                compose.waitUntil("model save entered HTTP fixture", 5_000) { saves.get() == 1 }
            }
            compose.waitForIdle()
            assertEquals(before, anchor.bounds())
            text("Use Auto").performClick()
            assertEquals(before, anchor.bounds())
        }

        // Just above the end, the activity is the anchor and its size can change.
        history.performScrollToIndex(1)
        assertStationaryOnToggle(tag("message_${scrollEventId(59)}"))
        history.performScrollToNode(hasTestTag("message_${scrollEventId(35)}"))
        assertStationaryOnToggle(tag("message_${scrollEventId(35)}"), awaitSave = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp")
    fun longModelLabelWrapsWithinTheNarrowTranscriptAtDoubleFontScale() {
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(input(1, "one", "auto"), input(2, "two", "next-model")),
        )
        openNoticeRoute(fontScale = 2f)
        val layout =
            text("Model changed to Gemini 4 Carbon", useUnmergedTree = true).textLayoutResult()
        assertTrue(layout.lineCount > 1)
        assertFalse(layout.hasVisualOverflow)
        val row = tag("conversation_model_change").bounds()
        val viewport = tag("conversation").bounds()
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

    private fun openOkouRoute(
        threadId: String = CHAT_PERSONAL,
        waitForIdle: Boolean = false,
        content: @Composable (ChatListModel, State<ChatListUiState>) -> Unit,
    ) = openRoute(threadId, waitForIdle) { model, list -> OkouTheme { content(model, list) } }

    private fun openNoticeRoute(fontScale: Float = 1f) =
        openOkouRoute(waitForIdle = true) { model, list ->
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                Column(Modifier.fillMaxSize()) {
                    @Composable
                    fun modelButton(label: String, modelId: String?) =
                        Button({
                            model.saveConversationModel(
                                CHAT_PERSONAL,
                                modelId,
                                null,
                                false,
                                selectingModel = true,
                            )
                        }) {
                            Text(label)
                        }
                    modelButton("Choose model", "next-model")
                    modelButton("Use Auto", null)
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

    private fun chooseNextModel() {
        text("Choose model").performClick()
        waitText("Next run will use Gemini 4 Carbon")
    }

    private fun noticeEvent(
        seq: Long,
        run: String,
        type: String,
        payload: String = "null",
        thread: String = CHAT_PERSONAL,
    ) =
        historyEventWire(
            scrollEventId(seq),
            seq,
            thread = thread,
            type = type,
            payload = payload,
            run = run,
        )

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
        noticeEvent(
            sequence.toLong(),
            run,
            "input.prompt",
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
            thread,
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
            noticeEvent(
                startSeq.toLong(),
                run,
                "output.message",
                """{"content":"$content"}""",
                thread,
            ),
            noticeEvent((startSeq + 1).toLong(), run, "run.completed", thread = thread),
        )

    private fun showFeedback(model: ChatListModel, feedback: SnackbarHostState, message: String) {
        compose.runOnIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar(message, duration = SnackbarDuration.Indefinite)
            }
        }
        waitTag("conversation_feedback")
    }

    private fun dismissFeedback(feedback: SnackbarHostState) {
        compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        waitGone(hasTestTag("conversation_feedback"))
    }

    private fun tagBounds(name: String) = tag(name).assertIsDisplayed().bounds()

    private fun assertNoReadingFade() = assertMissing(tag("conversation_reading_fade"))

    private fun openConversation(
        threadId: String,
        feedback: SnackbarHostState,
        workflowOverlay: ComposerWorkflowOverlay? = null,
    ): ChatListModel {
        fixture.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
        return openOkouRoute(threadId) { model, list ->
            ConversationRoute(
                model.history,
                threadId,
                list,
                feedback = feedback,
                workflowOverlay = workflowOverlay,
            )
        }
    }

    private fun Clipboard.clipText() = runBlocking { getClipEntry()?.clipData?.getItemAt(0)?.text }

    private fun waitText(label: String) = waitExists(hasText(label))

    private fun runId(sequence: Int) =
        "bbbbbbbb-bbbb-4bbb-8bbb-${sequence.toString().padStart(12, '0')}"

    override fun beforeClose() = releaseSave.countDown()
}

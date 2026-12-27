package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.WorkspaceChatModels
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.httpStatusResponse
import ai.okou.android.settings.*
import android.os.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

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
        val clipboard = RecordingClipboard()
        val partial = PlanOptionsFence.substringBeforeLast("```")
        val body = mutableStateOf("Choose\n\n$partial")
        val failure = AtomicInteger()
        compose.setOkouContent {
            val message = testReply(body.value, runId = HISTORY_RUN, streaming = true)
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                ConversationReplyActions(
                    ResolvedTurnActions(copyReply = listOf(message)),
                    optionsText = { OptionsText(CHAT_PERSONAL) },
                    onCopyFeedback = { if (it.isError) failure.set(it.message) },
                )
            }
        }
        val copy = desc("Copy reply")
        copy.clickAndExpect { waitIdle { clipboard.attempts == 1 } }
        assertEquals("Choose", clipboard.clipText())
        compose.runOnIdle { body.value = partial }
        copy.clickAndExpect { compose.waitUntil(5_000) { failure.get() != 0 } }
        assertEquals(ConversationR.string.conversation_reply_copy_failed, failure.get())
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
        val appFeedback = Build.VERSION.SDK_INT == 32
        if (appFeedback) fixture.installArchiveCommands(thread)
        val clipboard = RecordingClipboard()
        val copyFeedback = ConversationCopyFeedback().apply { showFor(thread) }
        val feedback = SnackbarHostState()
        lateinit var chats: ChatListModel
        openOkouRoute(thread) { model, list ->
            chats = model.list
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                WorkspaceChatFeedback(
                    chats = model.list,
                    history = model.history,
                    listState = list,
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
                    rememberWorkspaceConversationThreadState(list, thread),
                    feedback = feedback,
                    onCopyFeedback = { copyFeedback.report(thread, it) },
                )
            }
        }
        val copy = desc("Copy reply")
        waitDesc("Copy reply")
        copy.clickAndExpect { waitIdle { clipboard.attempts == 1 } }
        assertEquals(reply, clipboard.clipText())
        val confirmation = text("Reply copied")
        if (!appFeedback) {
            assertMissing(confirmation)
            return
        }
        confirmation.assertIsDisplayed()
        compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        compose.runOnIdle {
            chats.performRowAction(thread, ChatRowAction.Archive, fromConversation = true)
            clipboard.rejection = RuntimeException(TransactionTooLargeException())
        }
        val undo = text("Undo")
        waitText("Undo")
        undo.assertIsDisplayed()
        copy.performClick()
        val failure = text("Couldn’t copy reply.")
        waitText("Couldn’t copy reply.")
        failure.assertIsDisplayed()
        assertMissing(undo)
        compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        waitText("Undo")
        compose.runOnIdle {
            feedback.currentSnackbarData?.dismiss()
            clipboard.rejection = CancellationException("Copy cancelled")
        }
        copy.clickAndExpect { waitIdle { clipboard.attempts == 3 } }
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
                    rememberWorkspaceConversationThreadState(list, thread),
                    codeReading = remember { ConversationCodeReading(mutableStateOf(null)) },
                )
            }
        }
        completeOnExit(release) {
            waitExists(hasTableCopy)
            listOf("Copy reply", "Copy table", "Copy code").forEachIndexed { index, label ->
                if (label == "Copy table") {
                    val table = node(hasTableCopy)
                    compose.runOnIdle { table.copyTable() }
                } else {
                    desc(label).performClick()
                }
                waitIdle { clipboard.started == index + 1 }
            }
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
        val diagnostic = "Expected wrapped Snackbar message"
        assertTrue(diagnostic, text(message).assertIsDisplayed().textLayoutResult().lineCount > 1)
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
        assertDisplayed("Prompt number 12")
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
        assertEquals(8f, (viewportBottom - tagBounds("conversation_jump").bottom).value, 1f)
        val composer = Any()
        compose.runOnIdle { workflowOverlay.register(composer, Rect.Zero) {} }
        assertMissing(tag("conversation_jump"))
        assertEquals(anchorBounds, anchor.bounds())
        compose.runOnIdle { workflowOverlay.unregister(composer) }
        waitTag("conversation_jump")
        showFeedback(model, feedback, "Could not archive chat")
        assertEquals(anchorBounds, anchor.bounds())
        val actual =
            (tagBounds("conversation_feedback").top - tagBounds("conversation_jump").bottom).value
        assertEquals(8f, actual, 1f)
        assertFadeAtBottom()
        dismissFeedback(feedback)
        assertEquals(anchorBounds, anchor.bounds())
        assertEquals(8f, (viewportBottom - tagBounds("conversation_jump").bottom).value, 1f)
        tag("conversation_reading_fade").assertIsDisplayed()
        showFeedback(model, feedback, "Could not archive chat")
        tag("conversation_jump").clickAndExpect { waitGone(hasTestTag("conversation_jump")) }
        tag("conversation_feedback").assertIsDisplayed()
        assertNoReadingFade()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun snackbarOverlaysTheActivityRowWithoutMovingIt() {
        val feedback = SnackbarHostState()
        val events =
            promptEvents(1..10, CHAT_PERSONAL) +
                promptEvent(11, CHAT_PERSONAL, "Run active task", HISTORY_RUN)
        fixture.setHistoryEvents(CHAT_PERSONAL, events)
        val model = createChatModels()
        val controlsModel = createRunControlsModel(model.history)
        compose.setContent {
            val list = model.list.uiState.collectAsStateWithLifecycle()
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
                    rememberWorkspaceConversationThreadState(list, CHAT_PERSONAL),
                    controls = runControls,
                    feedback = feedback,
                )
            }
        }
        awaitOpen(model, CHAT_PERSONAL)
        val workingLabel = compose.activity.getString(ConversationR.string.conversation_processing)
        waitText(workingLabel)
        val activityNode = text(workingLabel).assertIsDisplayed()
        val lastPrompt = tag("message_${scrollEventId(11)}").assertIsDisplayed()
        val activityBefore = activityNode.bounds()
        val promptBefore = lastPrompt.bounds()
        assertNoReadingFade()
        showFeedback(model, feedback, "Could not stop the task")
        val feedbackBounds = tag("conversation_feedback").bounds()
        val overlap =
            feedbackBounds.top < activityBefore.bottom && feedbackBounds.bottom > activityBefore.top
        assertTrue(overlap)
        assertEquals(activityBefore, activityNode.bounds())
        assertEquals(promptBefore, lastPrompt.bounds())
        assertNoReadingFade()
        dismissFeedback(feedback)
        assertEquals(activityBefore, activityNode.bounds())
        assertEquals(promptBefore, lastPrompt.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun confirmedNoticeSitsAboveTheTriggerSourceWithoutExposingModelJson() {
        fixture.setChatHistory(
            input(1, "one", "auto"),
            noticeEvent(2, "one", "output.message", """{"content":"First reply"}"""),
            noticeEvent(3, "one", "run.completed"),
            input(4, "two", "next-model", workflow = true),
        )
        openNoticeRoute()
        val notice = tag("conversation_model_change").assertIsDisplayed()
        assertDisplayed("Model: Gemini 4 Carbon")
        val source = tag("trigger_source_${scrollEventId(4)}")
        val bubble = tag("message_body_${scrollEventId(4)}")
        val previous = tag("message_${scrollEventId(2)}")
        val actionBounds = tag("conversation_reply_actions").displayedBounds()
        val noticeBounds = notice.bounds()
        val sourceBounds = source.bounds()
        assertEquals(8.dp, actionBounds.top - previous.bounds().bottom)
        assertEquals(24.dp, noticeBounds.top - actionBounds.bottom)
        assertEquals(8.dp, sourceBounds.top - noticeBounds.bottom)
        assertEquals(8.dp, bubble.bounds().top - sourceBounds.bottom)
        assertDisplayed("Input 4")
        assertMissing(text("next-model", substring = false))
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun changingTheModelOfARunningChatLeavesTheTranscriptAloneWhetherOrNotItSaves() {
        holdModelSave()
        fixture.setChatHistory(input(1, "one", "auto"))
        val model = openNoticeRoute()
        val prompt = text("Input 1").bounds()
        text("Choose model").performClick()
        compose.waitUntil("model save entered HTTP fixture", 5_000) { saves.get() == 1 }
        partialText("Gemini 4 Carbon").assertDoesNotExist()
        assertEquals(prompt, text("Input 1").bounds())
        releaseSave.countDown()
        waitIdle("model write rolled back") {
            model.list.uiState.value.conversationModelEdits(CHAT_PERSONAL)?.hasFailures == true
        }
        partialText("Gemini 4 Carbon").assertDoesNotExist()
        assertEquals(prompt, text("Input 1").bounds())
        val actual =
            model.history.uiState.value.transcript?.messages?.first()?.blocks?.first()?.text
        assertEquals("Input 1", actual)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp")
    fun longModelLabelStaysOnOneLineInTheNarrowTranscriptAtDoubleFontScale() {
        fixture.setChatHistory(input(1, "one", "auto"), input(2, "two", "next-model"))
        openNoticeRoute(fontScale = 2f)
        assertEquals(1, unmergedText("Model: Gemini 4 Carbon").textLayoutResult().lineCount)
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
        content: @Composable (WorkspaceChatModels, State<ChatListUiState>) -> Unit,
    ) = openRoute(threadId, waitForIdle) { model, list -> OkouTheme { content(model, list) } }

    private fun openNoticeRoute(fontScale: Float = 1f) =
        openOkouRoute(waitForIdle = true) { model, list ->
            val densityOverride =
                LocalDensity provides Density(LocalDensity.current.density, fontScale)
            CompositionLocalProvider(densityOverride) {
                Column(Modifier.fillMaxSize()) {
                    Button({
                        model.list.saveConversationModel(
                            CHAT_PERSONAL,
                            "next-model",
                            null,
                            false,
                            selectingModel = true,
                        )
                    }) {
                        Text("Choose model")
                    }
                    ConversationRoute(
                        model.history,
                        CHAT_PERSONAL,
                        rememberWorkspaceConversationThreadState(list, CHAT_PERSONAL),
                        Modifier.weight(1f),
                        modelLabels = options.toModelLabelMap(),
                    )
                }
            }
        }

    private fun noticeEvent(
        seq: Long,
        run: String,
        type: String,
        payload: String = "null",
        thread: String = CHAT_PERSONAL,
    ) = historyEventWire(scrollEventId(seq), seq, thread, type, payload = payload, run = run)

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

    private fun showFeedback(
        model: WorkspaceChatModels,
        feedback: SnackbarHostState,
        message: String,
    ) {
        compose.runOnIdle {
            model.list.viewModelScope.launch {
                feedback.showSnackbar(message, duration = SnackbarDuration.Indefinite)
            }
        }
        waitTag("conversation_feedback")
    }

    private fun dismissFeedback(feedback: SnackbarHostState) {
        compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
        waitGone(hasTestTag("conversation_feedback"))
    }

    private fun tagBounds(name: String) = tag(name).displayedBounds()

    private fun assertNoReadingFade() = assertMissing(tag("conversation_reading_fade"))

    private fun openConversation(
        threadId: String,
        feedback: SnackbarHostState,
        workflowOverlay: ComposerWorkflowOverlay? = null,
    ): WorkspaceChatModels {
        fixture.indicators = { emptyIndicatorsResponse() }
        return openOkouRoute(threadId) { model, list ->
            ConversationRoute(
                model.history,
                threadId,
                rememberWorkspaceConversationThreadState(list, threadId),
                feedback = feedback,
                workflowOpen = workflowOverlay?.open == true,
            )
        }
    }

    private fun Clipboard.clipText() = runBlocking { getClipEntry()?.clipData?.getItemAt(0)?.text }

    private fun waitText(label: String) = waitExists(hasText(label))

    private fun runId(sequence: Int) =
        "bbbbbbbb-bbbb-4bbb-8bbb-${sequence.toString().padStart(12, '0')}"

    override fun beforeClose() = releaseSave.countDown()
}

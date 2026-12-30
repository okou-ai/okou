package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.WorkspaceChatModels
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.httpStatusResponse
import ai.okou.android.runWithManualClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

internal class ConversationRouteTest : ConversationRouteTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun completingATurnWithANewFinalMessageKeepsTheReadingOffset() {
        fun body(label: String) = replyPayload((1..40).joinToString("\n\n") { "$label $it" })
        val rows =
            listOf(
                seqEvent(1, type = "input.prompt", payload = textPromptPayload("Prompt")),
                seqEvent(2, payload = body("Draft")),
                seqEvent(3, payload = body("Final")),
                seqEvent(4, type = "run.completed", payload = "null"),
            )
        val received = AtomicInteger(2)
        fixture.historyRows = { request ->
            val current = rows.take(received.get())
            rowsJson(current.drop(sinceSeq(request).toInt()).joinToString(","), current.size)
        }
        val model = createChatModels()
        val touch = testInputModeManager({ InputMode.Touch })
        val anchor = ConversationAnchor(scrollEventId(2), 16f + 480f)
        val returning = ConversationLinkPosition(source = ConversationLinkSource("draft", anchor))
        setRouteContent(model) { list ->
            CompositionLocalProvider(LocalInputModeManager provides touch) {
                ConversationRoute(
                    model.history,
                    CHAT_PERSONAL,
                    rememberWorkspaceConversationThreadState(list, CHAT_PERSONAL),
                    linkPosition = returning,
                )
            }
        }
        openThread(model, CHAT_PERSONAL, waitReady = true)
        waitExists(hasText("Draft 24"))
        val top = text("Draft 24").assertIsDisplayed().getUnclippedBoundsInRoot().top
        text("Draft 1").assertDoesNotExist()

        // The first result moves into the folded work, but its ID still keys the turn.
        received.set(rows.size)
        onIdle { model.history.refresh() }
        waitExists(hasText("Final 40"))
        assertEquals(top, text("Final 24").assertIsDisplayed().getUnclippedBoundsInRoot().top)
        text("Final 1").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun returningToAnOlderPromptAfterTheLongReplyIsAlreadyVisible() {
        val reply = (1..36).joinToString("\n\n") { "Paragraph $it" }
        val rows =
            listOf(
                seqEvent(1, type = "input.prompt", payload = textPromptPayload("Original prompt")),
                seqEvent(2, payload = replyPayload(reply)),
                seqEvent(3, type = "run.completed", payload = "null"),
            )
        fixture.historyRows = { req ->
            rowsJson(rows.drop(sinceSeq(req).toInt()).joinToString(","), rows.size)
        }
        val model = createChatModels()
        val touch = testInputModeManager({ InputMode.Touch })
        var returning by mutableStateOf<ConversationLinkPosition?>(null)
        setRouteContent(model) { list ->
            CompositionLocalProvider(LocalInputModeManager provides touch) {
                ConversationRoute(
                    model.history,
                    CHAT_PERSONAL,
                    rememberWorkspaceConversationThreadState(list, CHAT_PERSONAL),
                    linkPosition = returning,
                )
            }
        }
        openThread(model, CHAT_PERSONAL, waitReady = true)
        waitExists(hasText("Paragraph 36"))
        text("Paragraph 1").assertDoesNotExist()

        // The saved prompt was 120 dp above the bottom, relative to the 16 dp reference.
        val anchor = ConversationAnchor(scrollEventId(1), 16f - 120f)
        onIdle {
            returning = ConversationLinkPosition(source = ConversationLinkSource("prompt", anchor))
        }
        waitExists(hasText("Original prompt"))
        assertDisplayed("Original prompt", "Paragraph 1")
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun canonicalHistoryShowsAuthoredJsonAndReferenceTitlesWithoutInternalPayloads() {
        val authored = """{"color":"blue"}"""
        val referenceTitle = "Launch decision"
        val file = "checklist.pdf"
        val mcpPrompt = "Please check the release date."
        val clientName = "Fixture MCP client"
        val reply = """{"status":"ready"}"""
        fun row(seq: Int, type: String = "output.message", payload: String) =
            seq to seqEvent(seq, type = type, payload = payload)
        val rows =
            listOf(
                row(
                    17,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[""" +
                        """{"type":"text","text":${JsonPrimitive(authored)}},""" +
                        """{"type":"model","selectedModel":"fixture-internal-model"},""" +
                        """{"type":"additional_info","text":"internal context only"},""" +
                        """{"type":"source","kind":"slack"},""" +
                        """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":${JsonPrimitive(referenceTitle)}},""" +
                        """{"type":"file","fileId":"internal-file-id","filenameSnapshot":${JsonPrimitive(file)},"contentType":"application/pdf"},""" +
                        """{"type":"future","opaqueKey":8}]}}""",
                ),
                row(
                    19,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[""" +
                        """{"type":"text","text":${JsonPrimitive(mcpPrompt)}},""" +
                        """{"type":"source","kind":"mcp","clientId":"fixture-client-id","clientName":${JsonPrimitive(clientName)}}]}}""",
                ),
                row(23, payload = replyPayload(reply)),
                row(31, "usage.recorded", """{"usage":{"inputTokens":9}}"""),
                row(37, "run.completed", "null"),
            )
        fixture.historyRows = { req ->
            val after = sinceSeq(req)
            rowsJson(rows.filter { it.first > after }.joinToString(",") { it.second }, 37)
        }
        val model = openRoute(CHAT_PERSONAL)
        assertTrue(
            scrollEventId(31) in model.history.uiState.value.transcript?.persistedIds.orEmpty(),
        )
        val shown =
            listOf(
                reply,
                "${authored}Chat $referenceTitle",
                file,
                mcpPrompt,
                str(ConversationR.string.history_unsupported),
            )
        shown.forEach { text(it).assertIsDisplayed() }
        node(hasText(clientName) or hasText(str(ConversationR.string.history_reference)))
            .assertDoesNotExist()
        val hidden =
            listOf(
                "fixture-internal-model",
                "internal context only",
                "internal-file-id",
                "opaqueKey",
                "inputTokens",
            )
        hidden.forEach { partialText(it).assertDoesNotExist() }
        tag(messageTag(31)).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp-notnight")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstReplyPreservesAnOlderAnchorAndDefersReadUntilJumpingToLatest() {
        val received = AtomicInteger(12)
        val feedback = SnackbarHostState()
        val model = openScrollHistory(received, feedback = feedback)
        val readCount = fixture.readRequests.get()
        val conversation = tag("conversation")
        conversation.performScrollToIndex(7)
        val jump = tag("conversation_jump")
        val anchor = tag(messageTag(6)).assertIsDisplayed()
        val bounds = anchor.bounds()
        onIdle {
            model.list.viewModelScope.launch {
                val duration = SnackbarDuration.Indefinite
                feedback.showSnackbar("Could not stop the task", duration = duration)
            }
        }
        assertDisplayed("Could not stop the task")
        assertEquals(bounds, anchor.bounds())
        receiveFirstReply(model, received)
        // The jump control is the flat floating surface shared with the chat's floating controls.
        val okou = okouColors(dark = false)
        fun assertJumpSurface() {
            val pixels = jump.assertIsDisplayed().pixels()
            assertEquals(okou.floatingControl, pixels[pixels.width / 2, pixels.height / 6])
            // No outline: the fill runs to the circle's edge.
            assertEquals(okou.floatingControl, pixels[pixels.width / 2, 2])
        }
        assertJumpSurface()
        assertEquals(bounds, anchor.bounds())
        assertEquals(readCount, fixture.readRequests.get())
        val fade = tag("conversation_reading_fade").displayedBounds()
        assertEquals(24f, (fade.bottom - fade.top).value, 1f)
        val actual = (tag("conversation_feedback").bounds().top - jump.bounds().bottom).value
        assertEquals(8f, actual, 1f)
        jump.clickAndExpect { assertDisplayed("The first reply") }
        conversation.assertIsNotFocused()
        tag("conversation_reading_fade").assertDoesNotExist()
        awaitReadAcknowledgment(model, readCount + 1)
        jump.assertDoesNotExist()
        conversation.performScrollToIndex(7)
        jump.assertContentDescriptionEquals(str(ConversationR.string.conversation_jump_latest))
        assertJumpSurface()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun losingConversationAccessClearsAnActivelyDraggedTimeline() {
        val model = openScrollHistory()
        val conversation = tag("conversation")
        val working = text(str(ConversationR.string.conversation_processing))
        conversation.performScrollToIndex(1)
        withActiveDrag(conversation) {
            working.assertIsDisplayed()
            fixture.historyDetail = { httpStatusResponse(403) }
            onIdle { model.history.invalidateDetail(CHAT_IN_PROJECT) }
            waitHistoryPhase(model, HistoryPhase.Missing, 5_000)
            assertDisplayedWithout(text(str(UiR.string.history_missing)), working)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun confirmedAccessLossRemainsVisibleUntilAnAuthorizedHistoryRead() {
        val model = openScrollHistory()
        val originalRows = fixture.historyRows
        val missing = hasText(str(UiR.string.history_missing))
        val lastMessage = hasText("Prompt number 12")
        fixture.historyRows = { httpStatusResponse(403) }
        onIdle { model.history.invalidate(CHAT_IN_PROJECT) }
        waitExists(missing, 5_000)
        fixture.historyRows = originalRows
        withGatedHistoryRows(
            trigger = { model.history.invalidate(CHAT_IN_PROJECT) },
            awaitDescription = "the history recheck has reached the server",
        ) {
            assertDisplayedWithout(node(missing), node(lastMessage))
        }
        waitExists(lastMessage, 5_000)
        node(missing).assertDoesNotExist()
    }

    private fun str(resId: Int): String = compose.activity.getString(resId)

    private fun hasDesc(resId: Int) = hasContentDescription(str(resId))

    private fun messageTag(seq: Int) = "message_${scrollEventId(seq)}"

    private fun seqEvent(
        seq: Int,
        thread: String = CHAT_PERSONAL,
        type: String = "output.message",
        payload: String = "{\"content\":\"**Native history** reply\"}",
        run: String? = HISTORY_RUN,
    ) = historyEventWire(scrollEventId(seq), seq.toLong(), thread, type, payload, run)

    private fun replyPayload(content: String) = """{"content":${JsonPrimitive(content)}}"""

    private fun textPromptPayload(content: String) =
        """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(content)}}]}}"""

    private fun sinceSeq(request: RecordedRequest) =
        request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0L

    private fun rowsJson(rows: String, lastSeqId: Int) =
        historyRowsResponse(rows, scrollEventId(lastSeqId), lastSeqId.toLong())

    private fun setRouteContent(
        model: WorkspaceChatModels,
        content: @Composable (State<ChatListUiState>) -> Unit,
    ) = compose.setOkouContent { content(model.list.uiState.collectAsStateWithLifecycle()) }

    private fun openRoute(
        threadId: String,
        wallMillis: () -> Long = System::currentTimeMillis,
        timeoutMs: Long = 10_000,
    ): WorkspaceChatModels =
        createChatModels(wallMillis).also { model ->
            setRouteContent(model) {
                ConversationRoute(
                    model.history,
                    threadId,
                    rememberWorkspaceConversationThreadState(it, threadId),
                )
            }
            openThread(model, threadId, waitReady = true, timeoutMs = timeoutMs)
        }

    private fun openThread(
        model: WorkspaceChatModels,
        threadId: String,
        waitReady: Boolean = false,
        timeoutMs: Long = 10_000,
    ) {
        waitIdle(timeoutMs) { model.list.uiState.value.listPhase == ChatReadPhase.Ready }
        onIdle { model.history.open(model.list.uiState.value.threads.single { it.id == threadId }) }
        if (waitReady) {
            waitIdle(timeoutMs) { model.history.uiState.value.phase != HistoryPhase.Loading }
            assertEquals(HistoryPhase.Ready, model.history.uiState.value.phase)
        }
    }

    private fun waitHistoryPhase(
        model: WorkspaceChatModels,
        phase: HistoryPhase,
        timeoutMs: Long = 10_000,
    ) = waitIdle(timeoutMs) { model.history.uiState.value.phase == phase }

    private fun <T> withActiveDrag(conversation: SemanticsNodeInteraction, block: () -> T): T {
        conversation.performTouchInput {
            down(center)
            moveBy(Offset(x = 0f, y = 22.dp.toPx()))
        }
        return try {
            block()
        } finally {
            conversation.performTouchInput { cancel() }
        }
    }

    private fun withGatedHistoryRows(
        trigger: () -> Unit,
        awaitDescription: String = "history refresh reached server",
        interceptBeforeResponse: Boolean = false,
        block: () -> Unit,
    ) {
        val requestGate = LatchGate()
        if (interceptBeforeResponse) {
            fixture.beforeHistoryResponse = { request ->
                if (request.requestUrl?.pathSegments?.lastOrNull() == "event-rows")
                    requestGate.hold()
            }
        } else {
            val previous = fixture.historyRows
            fixture.historyRows = { request ->
                requestGate.started.signalAndAwait { requestGate.release.await() }
                previous(request)
            }
        }
        releaseLatches(requestGate.release) {
            onIdle(trigger)
            waitIdle(awaitDescription, 5_000) { requestGate.started.count == 0L }
            block()
        }
    }

    private fun openScrollHistory(
        received: AtomicInteger = AtomicInteger(12),
        showConversation: State<Boolean>? = null,
        wallMillis: () -> Long = System::currentTimeMillis,
        indicators: () -> MockResponse = { emptyIndicatorsResponse() },
        feedback: SnackbarHostState? = null,
    ): WorkspaceChatModels {
        fixture.indicators = indicators
        fixture.historyRows = { request ->
            val last = received.get()
            val rows =
                ((sinceSeq(request).toInt() + 1)..last).joinToString(",") { seq ->
                    seqEvent(
                        seq,
                        CHAT_IN_PROJECT,
                        if (seq == 1 || seq > 12) "run.completed" else "input.prompt",
                        when (seq) {
                            1 -> "null"
                            13 -> replyPayload("The first reply")
                            14 -> replyPayload("The next reply")
                            else -> textPromptPayload("Prompt number $seq")
                        },
                        "bbbbbbbb-bbbb-4bbb-8bbb-${seq.toString().padStart(12, '0')}",
                    )
                }
            rowsJson(rows, last)
        }
        val model = createChatModels(wallMillis)
        setRouteContent(model) { list ->
            if (showConversation?.value != false)
                ConversationRoute(
                    model.history,
                    CHAT_IN_PROJECT,
                    rememberWorkspaceConversationThreadState(list, CHAT_IN_PROJECT),
                    feedback = feedback,
                )
        }
        openThread(model, CHAT_IN_PROJECT, waitReady = true)
        assertDisplayed("Prompt number 12")
        awaitReadAcknowledgment(model, 1)
        return model
    }

    private fun awaitReadAcknowledgment(model: WorkspaceChatModels, expectedRequests: Int) {
        var requests = 0
        var readState: HistoryReadState? = null
        try {
            waitIdle("mark-read request $expectedRequests is acknowledged", 10_000) {
                // Advancing the Compose clock alone does not drain Robolectric's main looper.
                requests = fixture.readRequests.get()
                readState = model.history.readSessionFor(CHAT_IN_PROJECT)?.readState?.value
                requests >= expectedRequests && readState == HistoryReadState.Confirmed
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError(
                "Expected $expectedRequests mark-read requests and a confirmed receipt, " +
                    "observed $requests requests and receipt state $readState.",
                error,
            )
        }
        assertEquals(expectedRequests, requests)
    }

    private fun receiveFirstReply(model: WorkspaceChatModels, received: AtomicInteger) {
        received.incrementAndGet()
        onIdle { model.history.invalidateLive(CHAT_IN_PROJECT) }
        waitExists(
            hasTestTag("conversation_jump") and
                hasDesc(ConversationR.string.conversation_new_reply),
        )
    }

    @Test
    fun anEffectCannotAcknowledgeContentThatArrivedAfterItsComposition() {
        var sequence = 37L
        val markedSequences = mutableListOf<Long>()
        val advanceAfterComposition = AtomicBoolean()
        val service =
            directHistoryService(
                onMarkRead = { _, through ->
                    markedSequences += checkNotNull(through).substringAfterLast('-').toLong()
                    ReadState(CHAT_DATE)
                },
            ) { threadId, cursor ->
                if (cursor.seqId >= sequence) HistoryPage(emptyList(), cursor, false)
                else {
                    val id = scrollEventId(sequence.toInt())
                    val rows = listOf(testHistoryEvent(id, sequence, threadId, "run.completed"))
                    HistoryPage(rows, HistoryCursor(id, sequence), false)
                }
            }
        val thread = testConfirmedChat(CHAT_PERSONAL, "History thread")
        // Real, immediate IO failure lets the fixture deliver results during composition apply.
        withDirectHistoryModel(service, Dispatchers.Unconfined, Dispatchers.Unconfined) { model ->
            compose.runOnUiThread { model.open(thread) }
            compose.setContent {
                val confirmation = model.uiState.collectAsStateWithLifecycle().value.confirmation
                DisposableEffect(confirmation) {
                    if (advanceAfterComposition.getAndSet(false)) {
                        sequence = 73
                        model.refresh()
                    }
                    onDispose {}
                }
                OkouTheme {
                    ConversationRoute(model, CHAT_PERSONAL, EmptyConversationThreadState)
                }
            }
            compose.waitForIdle()
            onIdle { assertEquals(listOf(37L), markedSequences) }
            compose.runWithManualClock {
                onIdle {
                    sequence = 53
                    advanceAfterComposition.set(true)
                    model.refresh()
                }
                advanceFrame()
                onIdle { assertEquals(listOf(37L), markedSequences) }
                advanceFrame()
                onIdle { assertEquals(listOf(37L, 73L), markedSequences) }
            }
        }
    }

    private fun withDirectHistoryModel(
        service: ConversationHistoryService,
        ioDispatcher: CoroutineDispatcher,
        scopeDispatcher: CoroutineDispatcher,
        runUsageService: ConversationRunUsageService? = null,
        block: (ConversationHistoryModel) -> Unit,
    ) {
        val storage =
            ChatCacheStore(compose.activity.application, temporary.newFile(), ioDispatcher).also {
                cache = it
            }
        val lease = storage.open(fixture.identity) { true }
        val scope = CoroutineScope(Job() + scopeDispatcher)
        val model =
            ConversationHistoryModel(
                service,
                lease,
                scope,
                { true },
                {},
                {},
                ioDispatcher,
                runUsageService = runUsageService,
            )
        try {
            block(model)
        } finally {
            compose.runOnUiThread {
                model.close()
                scope.cancel()
                lease.close()
            }
        }
    }
}

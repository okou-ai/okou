package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.api.httpError
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.remotedevices.*
import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.hasText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal class ChatRecompositionTest : ContentComposeFixture() {

    private val chat = testConfirmedChat(title = "Created chat")

    @Test
    fun onlyActiveDraftChangesReachEditorDuringUploadsAndOtherChatEdits() {
        val active = ComposerTarget(threadId = CHAT_PERSONAL)
        val other = ComposerTarget(threadId = CHAT_IN_PROJECT)
        val file = DraftChatAttachment("file", "draft.txt", "text/plain", staged = true)
        val draft = EditableComposerDraft(text = "Local draft", attachments = listOf(file))
        val journal = ComposerJournal(format = 3, drafts = mapOf(active.key to draft))
        val composer = mutableStateOf(ComposerState(journal = journal))
        var compositions = 0
        compose.setContent {
            val slice =
                rememberComposerTargetSlice(composer, active, chooseDestination = false).value
            Text(slice.openingText.orEmpty())
            SideEffect { compositions++ }
        }
        assertDisplayed("Local draft")
        val before = compose.runOnIdle { compositions }
        onIdle {
            composer.value =
                ComposerState(journal = journal, attachmentProgress = mapOf(file.key to 70))
        }
        compose.runOnIdle {
            assertEquals(before, compositions)
            composer.value =
                ComposerState(
                    journal =
                        journal.copy(
                            drafts =
                                journal.drafts + (other.key to EditableComposerDraft("Elsewhere")),
                        ),
                    attachmentProgress = composer.value.attachmentProgress,
                )
        }
        compose.runOnIdle {
            assertEquals(before, compositions)
            composer.value =
                ComposerState(
                    journal =
                        journal.copy(
                            drafts = mapOf(active.key to draft.copy(text = "Edited here")),
                        ),
                    attachmentProgress = composer.value.attachmentProgress,
                )
        }
        assertDisplayed("Edited here")
    }

    @Test
    fun indicatorChangesDoNotRescanAnUnchangedChatList() {
        val rows = List(18_000) { chat.copy(id = "chat-$it", title = "Chat ${it + 1}") }
        val selected = mutableStateOf(rows.last().id)
        var reads = 0
        val threads =
            object : AbstractList<ConfirmedChat>() {
                override val size = rows.size

                override fun get(index: Int): ConfirmedChat {
                    reads++
                    return rows[index]
                }
            }
        val list = mutableStateOf(ChatListUiState(threads, listPhase = ChatReadPhase.Ready))
        compose.setContent {
            val navigation = rememberWorkspaceChatNavigation(list, selected.value).value
            val listed = rememberListedChat(list, selected.value).value
            val threadState = rememberWorkspaceConversationThreadState(list, selected.value)
            Column {
                Text(navigation.thread?.title.orEmpty())
                Text("${listed?.title} is ${if (threadState.unread) "unread" else "read"}")
            }
        }
        assertDisplayed("Chat 18000 is read")
        compose.runOnIdle {
            reads = 0
            list.value =
                list.value.withUpdates(
                    indicators =
                        Indicators(
                            mapOf(selected.value to IndicatorValue.UNREAD),
                            mapOf(selected.value to CHAT_DATE),
                        ),
                )
        }
        assertDisplayed("Chat 18000 is unread")
        compose.runOnIdle {
            assertEquals(0, reads)
            selected.value = rows.first().id
        }
        assertDisplayed("Chat 1", "Chat 1 is read")
        compose.runOnIdle {
            list.value =
                list.value.withUpdates(threads = listOf(rows.first().copy(title = "Renamed")))
        }
        assertDisplayed("Renamed", "Renamed is read")
    }

    private fun withStaticHistory(
        events: List<HistoryEvent>,
        runUsageService: ConversationRunUsageService? = null,
        block: (ConversationHistoryModel) -> Unit,
    ) {
        val ownerJob = SupervisorJob()
        val scope = CoroutineScope(ownerJob + Dispatchers.Main.immediate)
        val model =
            ConversationHistoryModel(
                service = staticHistoryService(events),
                cache = InMemoryConversationHistoryCache(),
                parentScope = scope,
                authorized = { true },
                onFailure = {},
                onRead = {},
                dispatcher = Dispatchers.Main.immediate,
                runUsageService = runUsageService,
            )
        try {
            block(model)
        } finally {
            compose.runOnUiThread {
                model.close()
                ownerJob.cancel()
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun scrollingPastARetryingReplyFadesInTheNewTotalWithoutMovingActions() {
        val runs = (1..8).map { "55555555-5555-4555-8555-${it.toString().padStart(12, '0')}" }
        val events = buildList {
            var seq = 1L
            for ((index, run) in runs.withIndex()) {
                add(promptEvent(seq++, run, "Prompt $index"))
                add(replyEvent(seq++, run, "Reply $index"))
                add(completedEvent(seq++, run))
            }
        }
        val backingOff = CompletableDeferred<Unit>()
        val requested = CompletableDeferred<Unit>()
        val settle = CompletableDeferred<Unit>()
        val service = ConversationRunUsageService { _, ids ->
            if (runs.last() in ids) {
                backingOff.complete(Unit)
                throw httpError(503, retryAfter = 60)
            }
            if (runs.first() in ids) {
                requested.complete(Unit)
                settle.await()
                mapOf(
                    runs.first() to SettledRunUsage(CanonicalInteger1, 42L, CHAT_DATE, emptyList()),
                )
            } else emptyMap()
        }

        withStaticHistory(events, service) { model ->
            compose.runOnUiThread { model.open(chat) }
            compose.setOkouContent {
                ConversationRoute(
                    model = model,
                    threadId = CHAT_PERSONAL,
                    threadState = EmptyConversationThreadState,
                    modifier = Modifier.size(width = 360.dp, height = 400.dp),
                    onShareReply = { true },
                )
            }
            waitIdle { backingOff.isCompleted }
            // The reverse list ends with the oldest prompt and its reply.
            tag("conversation").performScrollToIndex(runs.size * 2)
            waitIdle { requested.isCompleted }
            text("Reply 0").assertIsDisplayed()
            desc("Credit usage").assertDoesNotExist()
            fun siblings() =
                compose
                    .onAllNodes(
                        hasContentDescription("Copy reply") or hasContentDescription("Share reply"),
                    )
                    .fetchSemanticsNodes()
                    .map { it.boundsInRoot }

            val pending = siblings()
            assertTrue(pending.isNotEmpty())
            compose.runWithManualClock {
                compose.runOnUiThread { settle.complete(Unit) }
                advanceAndSettle(OkouMotion.pressMillis / 2L)
                val credits = desc("Credit usage")
                val entering = credits.pixels().buffer
                advanceAndSettle(OkouMotion.pressMillis.toLong())
                credits.assertIsDisplayed().assertTextEquals("42")
                assertFalse(entering.contentEquals(credits.pixels().buffer))
                assertEquals(pending, siblings())
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun streamingConversationRouteKeepsSettledRowsUsageActionsAndPlacementStable() {
        val runLive = "55555555-5555-4555-8555-000000000099"
        val runLatestSettled = "55555555-5555-4555-8555-000000000006"
        val events = buildList {
            var seq = 1L
            for (turn in 1..6) {
                val runId = "55555555-5555-4555-8555-${turn.toString().padStart(12, '0')}"
                add(promptEvent(seq++, runId, "Prompt $turn"))
                add(replyEvent(seq++, runId, "Settled reply $turn\n\nDetail paragraph $turn"))
                add(completedEvent(seq++, runId))
            }
            add(promptEvent(seq, runLive, "Live prompt"))
        }
        val runUsageService = ConversationRunUsageService { _, runIds ->
            runIds.associateWith { runId ->
                val credits = if (runId == runLatestSettled) 12L else 7L
                SettledRunUsage(CanonicalInteger1, credits, CHAT_DATE, emptyList())
            }
        }
        withStaticHistory(events, runUsageService) { model ->
            val find = CountingMarkdownFind()
            val animationScale = mutableFloatStateOf(1f)
            val codeReading = ConversationCodeReading(mutableStateOf(null))
            lateinit var interaction: ConversationInteraction
            compose.runWithManualClock {
                fun awaitFrame(ready: () -> Boolean) =
                    compose.waitUntil(5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        compose.mainClock.advanceTimeByFrame()
                        ready()
                    }

                compose.runOnUiThread { model.open(chat) }
                compose.setOkouContent {
                    val routeInteraction = rememberConversationInteraction(CHAT_PERSONAL, 0, null)
                    SideEffect { interaction = routeInteraction }
                    CompositionLocalProvider(
                        LocalMarkdownFind provides find,
                        LocalPlatformAnimationScale provides animationScale,
                    ) {
                        Box(Modifier.size(width = 360.dp, height = 560.dp)) {
                            ConversationRoute(
                                model = model,
                                threadId = CHAT_PERSONAL,
                                threadState = EmptyConversationThreadState,
                                codeReading = codeReading,
                                onLink = { _, _ -> },
                                onShareReply = { true },
                                onForkReply = { _, _ -> true },
                                interaction = routeInteraction,
                            )
                        }
                    }
                }
                awaitFrame {
                    hasAny(hasText("Settled reply 6")) &&
                        hasAny(hasText("Live prompt")) &&
                        hasAny(hasText("12")) &&
                        compose.runOnUiThread {
                            model.uiState.value.phase == HistoryPhase.Ready &&
                                model.readSessionFor(CHAT_PERSONAL) != null &&
                                model.output.target.value?.runId == runLive
                        }
                }
                repeat(3) { compose.mainClock.advanceTimeByFrame() }

                fun awaitPublished(expectedText: String?, requiredDelta: String) {
                    awaitFrame {
                        if (expectedText != null) hasAny(hasText(expectedText, substring = true))
                        else
                            compose.runOnUiThread {
                                model.output.state.value.messages
                                    .singleOrNull()
                                    ?.blocks
                                    ?.singleOrNull()
                                    ?.text
                                    ?.contains(requiredDelta) == true
                            }
                    }
                }

                fun emitChunk(index: Long, delta: String, expectedText: String? = delta) {
                    model.sendChunk(index, delta)
                    shadowOf(Looper.getMainLooper())
                        .idleFor(OkouMotion.streamFlushMillis.toLong(), TimeUnit.MILLISECONDS)
                    awaitPublished(expectedText, delta)
                }

                // First visible chunk enters with lift motion.
                emitChunk(0, "Opening live reply", "Opening live reply")
                val enteringTop =
                    compose.onNode(hasText("Opening live reply", substring = true)).bounds().top
                compose.mainClock.advanceTimeBy(224L)
                compose.mainClock.advanceTimeByFrame()
                val settledTop =
                    compose.onNode(hasText("Opening live reply", substring = true)).bounds().top
                assertTrue(
                    "Expected entrance lift from $enteringTop to $settledTop",
                    enteringTop > settledTop,
                )

                val processingLabel =
                    ApplicationProvider.getApplicationContext<Context>()
                        .getString(ConversationR.string.conversation_processing)
                val settledCountBefore = compose.runOnUiThread {
                    find.counts.getValue("Settled reply 6")
                }
                val footerBoundsBefore = text(processingLabel).bounds()

                // Text-only appends update the live reply without recomposing settled rows or
                // shifting the pinned bottom status row.
                emitChunk(1, "\n\nAppended paragraph 1", "Appended paragraph 1")
                emitChunk(2, "\n\nAppended paragraph 2", "Appended paragraph 2")

                // Multiple chunks arriving inside one flush window coalesce until the window ends.
                val flushMillis = OkouMotion.streamFlushMillis.toLong()
                val stepMillis = flushMillis / 3
                model.sendChunk(3, "\n\nCoalesced ")
                shadowOf(Looper.getMainLooper()).idleFor(stepMillis, TimeUnit.MILLISECONDS)
                model.sendChunk(4, "window ")
                shadowOf(Looper.getMainLooper()).idleFor(stepMillis, TimeUnit.MILLISECONDS)
                model.sendChunk(5, "reply")
                shadowOf(Looper.getMainLooper()).idle()
                compose.mainClock.advanceTimeByFrame()
                assertFalse(hasAny(hasText("Coalesced", substring = true)))
                shadowOf(Looper.getMainLooper())
                    .idleFor(flushMillis - stepMillis * 2, TimeUnit.MILLISECONDS)
                awaitPublished("Coalesced window reply", "\n\nCoalesced window reply")
                assertEquals(
                    settledCountBefore,
                    compose.runOnUiThread { find.counts["Settled reply 6"] },
                )
                assertEquals(footerBoundsBefore, text(processingLabel).bounds())

                // Completed run keeps its single interactive usage action after streaming updates.
                val usageButton = hasContentDescription("Credit usage") and hasText("12")
                assertEquals(1, nodeCount(usageButton))
                node(usageButton).performClick()
                awaitFrame {
                    hasAny(hasText("Credit usage"))
                }
                compose.runOnUiThread { interaction.usageRunId = null }
                awaitFrame {
                    !hasAny(hasText("Credit usage"))
                }
                assertEquals(
                    settledCountBefore,
                    compose.runOnUiThread { find.counts["Settled reply 6"] },
                )

                // Scrolled-up reading position stays anchored while new text streams in below.
                tag("conversation").performScrollToIndex(6)
                awaitFrame {
                    hasAny(hasTestTag("message_${eventId(11)}"))
                }
                val anchorBoundsBefore = tag("message_${eventId(11)}").bounds()
                model.sendChunk(6, "\n\nAppended ")
                shadowOf(Looper.getMainLooper()).idleFor(stepMillis, TimeUnit.MILLISECONDS)
                model.sendChunk(7, "while scrolled")
                shadowOf(Looper.getMainLooper())
                    .idleFor(flushMillis - stepMillis, TimeUnit.MILLISECONDS)
                awaitPublished(expectedText = null, requiredDelta = "\n\nAppended while scrolled")
                repeat(2) { compose.mainClock.advanceTimeByFrame() }
                assertEquals(anchorBoundsBefore, tag("message_${eventId(11)}").bounds())

                compose.runOnUiThread { animationScale.floatValue = 0f }
                shadowOf(Looper.getMainLooper()).idle()
                compose.mainClock.advanceTimeByFrame()
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun streamingReplyFollowsTheEndButKeepsTheParagraphWhereTheReaderStopped() {
        withStaticHistory(listOf(promptEvent(1, HISTORY_RUN, "Live prompt"))) { model ->
            compose.runOnUiThread { model.open(chat) }
            compose.setOkouContent {
                ConversationRoute(
                    model = model,
                    threadId = CHAT_PERSONAL,
                    threadState = EmptyConversationThreadState,
                    modifier = Modifier.size(width = 360.dp, height = 400.dp),
                )
            }
            waitIdle { model.output.target.value?.runId == HISTORY_RUN }

            var index = 0L
            fun append(last: Int, delta: String = "\n\nParagraph $last") {
                model.sendChunk(index++, delta)
                shadowOf(Looper.getMainLooper())
                    .idleFor(OkouMotion.streamFlushMillis.toLong(), TimeUnit.MILLISECONDS)
                waitExists(hasText("Paragraph $last"))
            }

            append(24, (1..24).joinToString("\n\n") { "Paragraph $it" })
            val end = text("Paragraph 24").displayedBounds().top
            append(25)
            assertEquals(end, text("Paragraph 25").displayedBounds().top)

            // Place the paragraph one line inside the list. The reply can change
            // height as the list scrolls past the initially measured blocks.
            val list = tag("conversation")
            val target = text("Paragraph 12")
            val line = target.fetchSemanticsNode()
            val top = list.fetchSemanticsNode().positionInRoot.y
            val distance = top + line.size.height - line.positionInRoot.y
            list.performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(it(0f, distance))
            }
            target.assertIsDisplayed()
            text("Paragraph 25").assertIsNotDisplayed()
            val paragraph = text("Paragraph 16")
            val readingTop = paragraph.displayedBounds().top
            for (next in 26..27) {
                append(next)
                assertEquals(readingTop, paragraph.displayedBounds().top)
            }

            list.performTouchInput {
                down(center)
                moveBy(Offset(0f, 32.dp.toPx()))
            }
            try {
                assertTrue(paragraph.displayedBounds().top > readingTop)
                append(28)
                val duringDrag = paragraph.displayedBounds().top
                list.performTouchInput { moveBy(Offset(0f, 32.dp.toPx())) }
                assertTrue(paragraph.displayedBounds().top > duringDrag)
            } finally {
                list.performTouchInput { cancel() }
            }
        }
    }

    private fun ConversationHistoryModel.sendChunk(index: Long, delta: String) {
        compose.runOnUiThread {
            val target = checkNotNull(output.target.value)
            output.receive(
                target,
                RunOutputSignal.Delta(
                    SessionOutputDelta(
                        target.threadId,
                        target.runId,
                        eventId(99),
                        "stream-$index",
                        CHAT_DATE,
                        index,
                        delta,
                    ),
                ),
            )
        }
    }

    private fun eventId(sequence: Long) =
        "bbbbbbbb-bbbb-4bbb-8bbb-${sequence.toString().padStart(12, '0')}"

    private fun promptEvent(seq: Long, runId: String, text: String) =
        testHistoryEvent(
            eventId(seq),
            seq,
            type = "input.prompt",
            payload = promptPartsPayload("""{"type":"text","text":"$text"}"""),
            run = runId,
        )

    private fun replyEvent(seq: Long, runId: String, text: String) =
        testHistoryEvent(
            eventId(seq),
            seq,
            payload = """{"content":${Json.encodeToString(text)}}""",
            run = runId,
        )

    private fun completedEvent(seq: Long, runId: String) =
        testHistoryEvent(
            eventId(seq),
            seq,
            type = "run.completed",
            payload = "{}",
            run = runId,
        )
}

private class CountingMarkdownFind : MarkdownFind {
    val counts = mutableMapOf<String, Int>()

    @Composable
    override fun decorate(path: String, text: AnnotatedString): MarkdownFindDecoration? {
        val key = text.text
        SideEffect { counts[key] = (counts[key] ?: 0) + 1 }
        return null
    }
}

private class InMemoryConversationHistoryCache : ConversationHistoryCache {
    private var requestOrder = 0L

    override suspend fun loadReadingAnchor(threadId: String): ConversationAnchor? = null

    override suspend fun saveReadingAnchor(threadId: String, anchor: ConversationAnchor?) = true

    override fun pendingWarmWrite(threadId: String): Deferred<Set<String>>? = null

    override fun trackPendingHistory(history: CachedHistory, baseline: CachedHistory?) =
        PendingHistory(history, HistoryCacheRevision(history.checkpoint.threadId, 0L))

    override suspend fun restoreHistory(
        threadId: String,
        retained: CachedHistory?,
        pending: PendingHistory?,
    ) = retained

    override suspend fun loadHistory(threadId: String, minimum: HistoryCursor?): CachedHistory? =
        null

    override suspend fun saveHistory(
        checkpoint: HistoryCheckpoint,
        confirmedAt: Long,
        baseline: CachedHistory?,
    ) = CachedHistory(checkpoint, confirmedAt, HistoryCacheRevision(checkpoint.threadId, 0L))

    override fun beginHistoryRead(threadId: String) =
        HistoryReadRequest(++requestOrder, detailOnly = false)

    override fun beginDetailRead(threadId: String) =
        HistoryReadRequest(++requestOrder, detailOnly = true, detailThreadId = threadId)

    override fun isDetailAccessSuperseded(request: HistoryReadRequest) = false

    override fun acceptsHistoryRead(threadId: String, request: HistoryReadRequest) = true

    override fun confirmAccess(threadId: String, request: HistoryReadRequest) = Unit

    override suspend fun deleteHistory(
        threadId: String,
        expected: HistoryReadRequest?,
        precedingPositionWrite: Job?,
        onAccepted: () -> Unit,
    ) = onAccepted()
}

private fun staticHistoryService(events: List<HistoryEvent>) = directHistoryService { _, cursor ->
    val rows = events.filter { it.seqId > cursor.seqId }
    val next = rows.lastOrNull()?.let { HistoryCursor(it.id, it.seqId) } ?: cursor
    HistoryPage(rows, next, false)
}

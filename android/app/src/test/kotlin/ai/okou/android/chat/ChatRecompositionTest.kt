package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.remotedevices.*
import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.hasText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal class ChatRecompositionTest : ContentComposeFixture() {

    private val chat = testConfirmedChat(title = "Created chat")

    @Test
    fun streamingTextReusesDayLabelsUntilTheDisplayedMessagesOrCalendarChange() {
        fun dates(zone: String) =
            LocalActivityDates.forContext(
                ApplicationProvider.getApplicationContext(),
                nowMillis = Instant.parse("2026-12-22T00:10:00Z").toEpochMilli(),
                zone = TimeZone.getTimeZone(zone),
                todayLabel = "Today",
                yesterdayLabel = "Yesterday",
            )
        val calendar = mutableStateOf(dates("UTC"))
        val prompt =
            HistoryMessage(
                "prompt",
                HISTORY_RUN,
                HistoryRole.User,
                textBlocks("Question"),
                occurredAtMillis = Instant.parse("2026-12-21T23:59:00Z").toEpochMilli(),
            )
        val history = HistoryTranscript(listOf(prompt), HistoryExecution.Running, 0, HISTORY_RUN)
        fun output(text: String) =
            RunOutputState(
                CHAT_PERSONAL,
                listOf(testReply(text, runId = HISTORY_RUN, streaming = true)),
            )
        val live = mutableStateOf(output(" "))
        val held = mutableStateOf<List<ConversationTimelineRow>?>(null)
        lateinit var shown: List<ConversationMessage>
        lateinit var labels: Map<String, String>
        compose.setContent {
            val messages = rememberConversationContent(history, live.value, CHAT_PERSONAL).messages
            val incoming = messages.asReversed()
            val days =
                rememberConversationDayLabels(
                    messages,
                    incoming,
                    held.value ?: incoming,
                    calendar.value,
                )
            SideEffect {
                shown = messages
                labels = days
            }
        }
        val yesterday = mapOf("prompt" to "Yesterday")
        val beforeReply = compose.runOnIdle {
            assertEquals(yesterday, labels)
            live.value = output("First")
            shown.asReversed()
        }
        val first = compose.runOnIdle {
            assertEquals(yesterday + ("reply" to "Today"), labels)
            live.value = output("First words")
            labels
        }
        compose.runOnIdle {
            assertEquals("First words", shown.last().message.blocks.single().text)
            assertSame(first, labels)
            held.value = beforeReply
        }
        compose.runOnIdle {
            assertEquals(yesterday, labels)
            held.value = null
        }
        compose.runOnIdle {
            assertEquals(first, labels)
            calendar.value = dates("Asia/Tokyo")
        }
        compose.runOnIdle { assertTrue(labels.isEmpty()) }
    }

    @Test
    fun streamingAcrossASteerKeepsSettledRowsAndRefreshesEarlierRepliesAndActions() {
        val prompt =
            HistoryMessage(
                "input",
                HISTORY_RUN,
                HistoryRole.User,
                textBlocks("Question"),
                modelChange =
                    HistoryModelChange(HistoryModelChangeKind.Model, HistoryModelSelection("auto")),
            )
        val first = testReply("Answer", "first", HISTORY_RUN)
        val steer =
            prompt.copy(
                id = "steer",
                blocks = textBlocks("Continue"),
                inputOriginId = "local",
                modelChange = null,
            )
        val queued =
            HistoryMessage("queued", null, HistoryRole.User, textBlocks("Later"), queued = true)
        val history =
            HistoryTranscript(
                listOf(prompt, first, steer, queued),
                HistoryExecution.Running,
                workSteps = 1,
                activeRunId = HISTORY_RUN,
                pendingInputIds = setOf(queued.id),
            )
        val earlier = first.copy(id = "step", streaming = true)
        val latest = first.copy(id = "latest", blocks = textBlocks(" "), streaming = true)
        val output = mutableStateOf(RunOutputState(CHAT_PERSONAL, listOf(earlier, latest)))
        val hidden = mutableStateOf(emptySet<String>())
        lateinit var shown: ConversationContent
        compose.setContent {
            val content =
                rememberConversationContent(
                    history,
                    output.value,
                    CHAT_PERSONAL,
                    hiddenQueueInputs = hidden.value,
                )
            SideEffect { shown = content }
        }
        fun snapshot() = compose.runOnIdle {
            assertEquals(
                conversationContent(
                    history,
                    output.value,
                    CHAT_PERSONAL,
                    emptyList(),
                    hidden.value,
                ),
                shown,
            )
            shown
        }
        assertEquals(earlier.id, snapshot().messages.last().message.id)
        val visible = latest.copy(blocks = textBlocks(" Started"))
        compose.runOnIdle { output.value = output.value.copy(messages = listOf(earlier, visible)) }
        val before = snapshot()
        val updated = visible.copy(blocks = textBlocks(" Started writing"))
        compose.runOnIdle {
            output.value =
                output.value.copy(
                    messages =
                        listOf(earlier.copy(blocks = textBlocks("Answer expanded")), updated),
                )
        }
        val after = snapshot()
        assertSame(before.messages.first(), after.messages.first())
        assertSame(before.messages[1], after.messages[1])
        assertEquals(visible, before.messages.last().message)
        assertEquals(earlier.id, after.messages.last().key)
        assertEquals(updated, after.messages.last().turnActions?.reply?.message)
        assertEquals(queued, after.queue.single().message)
        compose.runOnIdle { hidden.value = setOf(queued.id) }
        assertTrue(snapshot().queue.isEmpty())
    }

    @Test
    fun retainedTextUpdatesTheReplyAndFeedbackActionsWithoutLosingTheSavedCard() {
        val prompt = HistoryMessage("input", HISTORY_RUN, HistoryRole.User, textBlocks("Question"))
        val card = projectEvents(recapEvent(1)).messages.single()
        val live = testReply("Draft", runId = HISTORY_RUN, streaming = true)
        val output = mutableStateOf(RunOutputState(CHAT_PERSONAL, listOf(live)))
        val historyTranscript =
            HistoryTranscript(listOf(prompt, card), HistoryExecution.Running, 0, HISTORY_RUN)
        val history = mutableStateOf(historyTranscript)
        lateinit var shown: ConversationContent
        compose.setContent {
            val content = rememberConversationContent(history.value, output.value, CHAT_PERSONAL)
            SideEffect { shown = content }
        }
        for (status in listOf("run.failed", "run.cancelled")) {
            val role = if (status == "run.failed") HistoryRole.System else HistoryRole.Assistant
            val feedback = HistoryMessage(status, HISTORY_RUN, role, emptyList(), status = status)
            compose.runOnIdle {
                history.value =
                    HistoryTranscript(
                        listOf(prompt, card, feedback),
                        if (status == "run.failed") HistoryExecution.Failed
                        else HistoryExecution.Cancelled,
                        workSteps = 0,
                        terminatedRunIds = setOf(HISTORY_RUN),
                    )
            }
            val updated = live.copy(blocks = textBlocks("Retained $status"))
            compose.runOnIdle { output.value = output.value.copy(messages = listOf(updated)) }
            compose.runOnIdle {
                assertEquals(
                    conversationContent(
                        history.value,
                        output.value,
                        CHAT_PERSONAL,
                        emptyList(),
                        emptySet(),
                    ),
                    shown,
                )
                val expected = listOf(card, updated)
                assertEquals(expected, shown.messages[1].results)
                assertEquals(expected, shown.messages.last().turnActions?.reply?.results)
            }
        }
        val saved =
            live.copy(streaming = false, blocks = textBlocks("Saved reply"), sourceSeqId = 2)
        compose.runOnIdle {
            history.value =
                history.value.copy(
                    messages = listOf(prompt, card, saved, history.value.messages.last()),
                    persistedIds = setOf(saved.id),
                )
        }
        onIdle { assertEquals(saved, shown.messages.last().turnActions?.reply?.forkMessage) }
    }

    @Test
    fun onlyActiveChatIndicatorChangesReachConversation() {
        val list = mutableStateOf(ChatListUiState())
        var compositions = 0
        compose.setContent {
            val threadState = rememberWorkspaceConversationThreadState(list, CHAT_PERSONAL)
            Text(if (threadState.unread) "Unread" else "Read")
            SideEffect { compositions++ }
        }
        assertDisplayed("Read")
        val before = compose.runOnIdle { compositions }
        compose.runOnIdle {
            list.value =
                list.value.withUpdates(
                    indicators =
                        Indicators(
                            mapOf(CHAT_IN_PROJECT to IndicatorValue.UNREAD),
                            mapOf(CHAT_IN_PROJECT to CHAT_DATE),
                        ),
                )
        }
        compose.runOnIdle {
            assertEquals(before, compositions)
            list.value =
                list.value.withUpdates(
                    indicators =
                        Indicators(
                            mapOf(CHAT_PERSONAL to IndicatorValue.UNREAD),
                            mapOf(CHAT_PERSONAL to CHAT_DATE),
                        ),
                )
        }
        assertDisplayed("Unread")
        compose.runOnIdle { assertEquals(before + 1, compositions) }
    }

    @Test
    fun draftMarkersFollowConfirmedChangesAndStayStableWhileTyping() {
        val marked = testConfirmedChat(id = CHAT_IN_PROJECT).copy(hasDraft = true)
        val threads = listOf(chat, marked)
        val listReadOrder = mutableLongStateOf(ChatDraftOrder.current())
        val composer = mutableStateOf(ComposerState())
        lateinit var markers: Set<String>
        compose.setContent {
            val ids = rememberChatDraftIds(threads, composer, listReadOrder.longValue).value
            SideEffect { markers = ids }
        }
        fun after(change: () -> Unit): Set<String> {
            compose.runOnUiThread(change)
            return compose.runOnIdle { markers }
        }

        val added = "thread:${chat.id}"
        val cleared = "thread:${marked.id}"
        val confirmed = setOf(marked.id)
        val both = setOf(chat.id, marked.id)
        val journal =
            ComposerJournal(
                format = 3,
                drafts =
                    mapOf(
                        added to EditableComposerDraft("Saved elsewhere"),
                        cleared to EditableComposerDraft(),
                    ),
            )
        val saving = ComposerState(journal, synchronization = mapOf(cleared to ComposerSync.Saving))
        assertEquals(confirmed, compose.runOnIdle { markers })
        assertEquals(confirmed, after { composer.value = saving })
        val clear = SavedDraftMarker(hasContent = false)
        val saved =
            ComposerState(
                journal,
                synchronization = mapOf(added to ComposerSync.Saved, cleared to ComposerSync.Saved),
                draftFlags = ThreadDraftFlags(saved = mapOf(marked.id to clear)),
            )
        assertTrue(after { composer.value = saved }.isEmpty())
        val addition = SavedDraftMarker(hasContent = true)
        val actual = after {
            listReadOrder.longValue = clear.order
            val threadDraftFlags =
                ThreadDraftFlags(
                    saved = mapOf(marked.id to clear, chat.id to addition),
                )
            composer.value =
                ComposerState(
                    journal,
                    synchronization = saved.synchronization,
                    draftFlags = threadDraftFlags,
                )
        }
        assertEquals(both, actual)
        assertEquals(confirmed, after { listReadOrder.longValue = addition.order })
        assertEquals(confirmed, after { composer.value = ComposerState() })

        fun edit(text: String) = after {
            val draft = EditableComposerDraft(text, dirty = true)
            composer.value = ComposerState(journal = journal.copy(drafts = mapOf(added to draft)))
        }
        val before = edit("First")
        assertEquals(both, before)
        assertSame(before, edit("First edit"))
        assertEquals(confirmed, edit(""))
    }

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
        compose.runOnIdle { assertEquals(before + 1, compositions) }
    }

    @Test
    fun forkEditorObservesItsOwnModelAndIgnoresNewChatModelChanges() {
        val target = ComposerTarget(fork = ReplyFork(CHAT_PERSONAL, HISTORY_RUN, CHAT_EVENT))
        val journal =
            ComposerJournal(
                format = 3,
                drafts = mapOf(target.key to EditableComposerDraft()),
                newChatModel = DraftModelSelection("ordinary"),
            )
        val composer = mutableStateOf(ComposerState(journal = journal))
        var compositions = 0
        compose.setContent {
            Text(rememberDraftModelSelection(composer, target).value?.model ?: "Default")
            SideEffect { compositions++ }
        }
        assertDisplayed("Default")
        val before = compose.runOnIdle { compositions }
        compose.runOnIdle {
            composer.value =
                ComposerState(journal = journal.copy(newChatModel = DraftModelSelection("other")))
        }
        compose.runOnIdle {
            assertEquals(before, compositions)
            val current = checkNotNull(composer.value.journal)
            val selection = ComposerEntry(forkModel = DraftModelSelection("branch"))
            composer.value =
                ComposerState(journal = current.copy(entries = mapOf(target.key to selection)))
        }
        assertDisplayed("branch")
    }

    @Test
    fun replyBadgeCommitsEachReadingEdgeTransitionInOneComposition() {
        val committed = ConversationBookkeeping(emptyList())
        val newest = mutableStateOf<String?>(null)
        val edge = mutableStateOf(false)
        var compositions = 0
        compose.setContent {
            val reply = newest.value
            val badge = committed.replyBadge(edge.value, trackIncoming = true, reply)
            Text("${badge.hasSeenLatest} ${badge.newReply}")
            SideEffect {
                committed.commitReply(reply, badge)
                compositions++
            }
        }
        assertDisplayed("false false")
        val before = compose.runOnIdle { compositions }
        compose.runOnIdle { newest.value = "reply" }
        assertDisplayed("false true")
        compose.runOnIdle {
            assertEquals(before + 1, compositions)
            edge.value = true
        }
        assertDisplayed("true false")
        compose.runOnIdle { assertEquals(before + 2, compositions) }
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

    @Test
    fun listOnlyUpdatesReachTheirConsumerWithoutInvalidatingNavigation() {
        val thread = chat.id
        val list = mutableStateOf(ChatListUiState(listPhase = ChatReadPhase.Loading))
        var navigationRenders = 0
        compose.setContent {
            val navigation = rememberWorkspaceChatNavigation(list, thread).value
            Column {
                Text(
                    when {
                        navigation.thread != null -> navigation.thread.title.orEmpty()
                        navigation.awaitingCreatedChat -> "Awaiting creation"
                        navigation.missingFromReadyList -> "Missing"
                        else -> "Loading"
                    },
                )
                ListFeedback(list, thread)
            }
            SideEffect { navigationRenders++ }
        }
        assertDisplayed("Loading")
        val baseline = compose.runOnIdle { navigationRenders }
        compose.runOnIdle {
            list.value =
                list.value.withUpdates(
                    indicators =
                        Indicators(
                            mapOf(thread to IndicatorValue.UNREAD),
                            mapOf(thread to "2026-11-22T00:00:00Z"),
                        ),
                    pendingRowActions = mapOf(thread to ChatRowAction.MarkRead),
                    markingAllRead = true,
                )
        }
        assertDisplayed("true 1 true")
        compose.runOnIdle {
            assertEquals(baseline, navigationRenders)
            list.value =
                list.value.withUpdates(
                    listPhase = ChatReadPhase.Ready,
                    acceptedNewChats = listOf(ProvisionalChat(thread, null)),
                )
        }
        assertDisplayed("Awaiting creation")
        compose.runOnIdle {
            list.value =
                list.value.withUpdates(threads = listOf(chat), acceptedNewChats = emptyList())
        }
        assertDisplayed("Created chat")
        onIdle {
            list.value = list.value.withUpdates(threads = listOf(chat.copy(title = "New name")))
        }
        assertDisplayed("New name")
        onIdle { list.value = list.value.withUpdates(threads = listOf(chat.copy(hidden = true))) }
        assertDisplayed("Missing")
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
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun historicalUsageBatchSkipsSiblingRowsAndUpdatesOnlyAffectedActionBar() {
        val runEmpty = "11111111-1111-4111-8111-000000000000"
        val runOne = "11111111-1111-4111-8111-000000000001"
        val runTwo = "11111111-1111-4111-8111-000000000002"
        val events =
            listOf(
                promptEvent(1, runEmpty, "Bare prompt"),
                completedEvent(2, runEmpty),
                promptEvent(3, runOne, "First prompt"),
                replyEvent(4, runOne, "First settled answer"),
                completedEvent(5, runOne),
                promptEvent(6, runTwo, "Second prompt"),
                replyEvent(7, runTwo, "Second settled answer"),
                completedEvent(8, runTwo),
            )
        val usageRequested = CompletableDeferred<List<String>>()
        val usageResponse = CompletableDeferred<Map<String, SettledRunUsage>>()
        val runUsageService = ConversationRunUsageService { _, runIds ->
            usageRequested.complete(runIds)
            usageResponse.await()
        }
        val find = CountingMarkdownFind()
        val codeReading = ConversationCodeReading(mutableStateOf(null))
        lateinit var interaction: ConversationInteraction
        withStaticHistory(events, runUsageService) { model ->
            compose.runOnUiThread { model.open(chat) }
            compose.setOkouContent {
                val routeInteraction = rememberConversationInteraction(CHAT_PERSONAL, 0, null)
                SideEffect { interaction = routeInteraction }
                CompositionLocalProvider(
                    LocalMarkdownFind provides find,
                    LocalPlatformAnimationScale provides remember { mutableFloatStateOf(0f) },
                ) {
                    ConversationRoute(
                        model,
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
            waitMainIdle(5_000) {
                hasAny(hasText("Bare prompt")) &&
                    hasAny(hasText("First settled answer")) &&
                    hasAny(hasText("Second settled answer")) &&
                    usageRequested.isCompleted &&
                    nodeCount(hasTestTag("conversation_reply_actions")) == 3
            }
            fun bareGap() =
                tag("message_${eventId(3)}").bounds().top -
                    tag("message_${eventId(1)}").bounds().bottom
            assertTrue(bareGap() > OkouSpace.xxl)
            val firstBefore = onIdle { find.counts.getValue("First settled answer") }
            val secondBefore = onIdle { find.counts.getValue("Second settled answer") }
            fun assertUnchanged() {
                assertEquals(firstBefore, find.counts["First settled answer"])
                assertEquals(secondBefore, find.counts["Second settled answer"])
            }
            val usage = SettledRunUsage(CanonicalInteger1, 12, CHAT_DATE, emptyList())
            onIdle { usageResponse.complete(mapOf(runOne to usage)) }
            waitMainIdle(5_000) {
                hasAny(hasText("12")) && nodeCount(hasTestTag("conversation_reply_actions")) == 2
            }
            assertDisplayed("12")
            assertEquals(OkouSpace.sm.value, bareGap().value, 1f)
            onIdle {
                assertUnchanged()
                interaction.usageRunId = runOne
            }
            waitMainIdle(5_000) { hasAny(hasText("Credit usage")) }
            onIdle { assertUnchanged() }
            val bareUsage = ResolvedTurnActions(usageRunId = runTwo)
            assertFalse(bareUsage.hasNonUsageActions)
            assertTrue(bareUsage.isVisible)
            assertFalse(bareUsage.withUsage(RunUsageResult(0L, null)).isVisible)
        }
    }

    @Test
    fun scrollEdgeFlipsAndRouteRecompositionsSkipSiblingMarkdownBodies() {
        val events = buildList {
            var seq = 1L
            for (turn in 1..8) {
                val runId = "22222222-2222-4222-8222-${turn.toString().padStart(12, '0')}"
                add(promptEvent(seq++, runId, "Prompt $turn"))
                val event =
                    replyEvent(
                        seq++,
                        runId,
                        "Settled reply $turn\n\nParagraph A $turn\n\nParagraph B $turn",
                    )
                add(event)
                add(completedEvent(seq++, runId))
            }
        }
        val find = CountingMarkdownFind()
        val workflowOpen = mutableStateOf(false)
        val animationScale = mutableFloatStateOf(1f)
        val codeReading = ConversationCodeReading(mutableStateOf(null))
        val replySeven = "Settled reply 7"
        withStaticHistory(events) { model ->
            compose.runWithManualClock {
                compose.runOnUiThread { model.open(chat) }
                compose.setOkouContent {
                    CompositionLocalProvider(
                        LocalMarkdownFind provides find,
                        LocalPlatformAnimationScale provides animationScale,
                    ) {
                        Box(Modifier.size(width = 360.dp, height = 520.dp)) {
                            ConversationRoute(
                                model,
                                threadId = CHAT_PERSONAL,
                                threadState = EmptyConversationThreadState,
                                workflowOpen = workflowOpen.value,
                                codeReading = codeReading,
                                onLink = { _, _ -> },
                                onShareReply = { true },
                                onForkReply = { _, _ -> true },
                            )
                        }
                    }
                }
                waitMainIdle(5_000) {
                    advanceFrame()
                    hasAny(hasText(replySeven)) &&
                        compose.runOnUiThread {
                            model.uiState.value.phase == HistoryPhase.Ready &&
                                model.readSessionFor(CHAT_PERSONAL) != null
                        }
                }
                repeat(3) { advanceFrame() }
                val before = compose.runOnUiThread { find.counts.getValue(replySeven) }
                compose.runOnUiThread { workflowOpen.value = true }
                shadowOf(Looper.getMainLooper()).idle()
                repeat(2) { advanceFrame() }
                compose.runOnUiThread { workflowOpen.value = false }
                shadowOf(Looper.getMainLooper()).idle()
                repeat(2) { advanceFrame() }
                assertEquals(before, compose.runOnUiThread { find.counts[replySeven] })

                fun awaitJump(visible: Boolean) =
                    waitMainIdle(5_000) {
                        advanceFrame()
                        hasAny(hasTestTag("conversation_jump")) == visible
                    }
                tag("conversation").performScrollToIndex(3)
                awaitJump(visible = true)
                assertTrue(hasAny(hasText(replySeven)))
                assertEquals(before, compose.runOnUiThread { find.counts[replySeven] })

                compose.runOnUiThread { workflowOpen.value = true }
                awaitJump(visible = false)
                compose.runOnUiThread { workflowOpen.value = false }
                awaitJump(visible = true)
                assertEquals(before, compose.runOnUiThread { find.counts[replySeven] })

                val rowA = ConversationMessage(testReply("A", "a", HISTORY_RUN))
                val rowB = ConversationMessage(testReply("B", "b", HISTORY_RUN))
                val arrivalA = ConversationRowArrival(ConversationEntrance.Row, "a")
                val arrivals = ConversationArrivals(mapOf(rowA.key to arrivalA))
                val animation = ConversationArrivalAnimation(arrivals, null)
                val active = ConversationMotion(listOf(animation), null)
                assertSame(active, active.forRow(rowA))
                assertSame(ConversationMotion.Immediate, active.forRow(rowB))
                compose.runOnUiThread { animationScale.floatValue = 0f }
                shadowOf(Looper.getMainLooper()).idle()
                advanceFrame()
            }
        }
    }

    @Test
    fun collapsedWorkDisclosureStaysUnmountedUntilExpandedAndAnimatesCleanly() {
        val earlier = listOf(testReply("Step one", "earlier-1", HISTORY_RUN))
        val latest = testReply("Final answer", "latest", HISTORY_RUN)
        val entry =
            ConversationMessage(
                listOf(latest),
                work = earlier,
                summary = ReplySummary(ReplyPhase.Completed, null, 12_000L),
            )
        val find = CountingMarkdownFind()
        val scale = mutableFloatStateOf(1f)
        val findHighlight = mutableStateOf<ConversationFindHighlight?>(null)
        var resizeCalls = 0
        compose.runWithManualClock {
            compose.setOkouContent {
                CompositionLocalProvider(
                    LocalMarkdownFind provides find,
                    LocalPlatformAnimationScale provides scale,
                ) {
                    ConversationMessageRow(
                        entry,
                        findHighlight = findHighlight.value,
                        beforeEarlierRepliesResize = { resizeCalls++ },
                    )
                }
            }
            repeat(2) { compose.mainClock.advanceTimeByFrame() }
            tag("message_earlier-1").assertDoesNotExist()
            assertEquals(0, find.counts["Step one"] ?: 0)
            assertEquals(0, resizeCalls)

            tag("conversation_reply_summary").performClick()
            compose.mainClock.advanceTimeByFrame()
            tag("message_earlier-1").assertExists()
            val afterExpandStart = resizeCalls
            assertTrue(afterExpandStart >= 1)
            repeat(4) { compose.mainClock.advanceTimeByFrame() }
            val diagnostic = "Expected animated expand frames to keep invoking beforeResize"
            assertTrue(diagnostic, resizeCalls > afterExpandStart)
            compose.mainClock.advanceTimeBy(1_000L)
            compose.mainClock.advanceTimeByFrame()
            val settledExpand = resizeCalls
            repeat(2) { compose.mainClock.advanceTimeByFrame() }
            assertEquals(settledExpand, resizeCalls)

            tag("conversation_reply_summary").performClick()
            repeat(4) { compose.mainClock.advanceTimeByFrame() }
            assertTrue(resizeCalls > settledExpand)
            compose.mainClock.advanceTimeBy(1_000L)
            compose.mainClock.advanceTimeByFrame()
            tag("message_earlier-1").assertDoesNotExist()
            val settledCollapse = resizeCalls
            repeat(3) { compose.mainClock.advanceTimeByFrame() }
            assertEquals(settledCollapse, resizeCalls)

            // Re-expanding after unmount plays the spring animation again from collapsed state.
            tag("conversation_reply_summary").performClick()
            compose.mainClock.advanceTimeByFrame()
            val afterReexpandStart = resizeCalls
            repeat(4) { compose.mainClock.advanceTimeByFrame() }
            assertTrue(resizeCalls > afterReexpandStart)
            compose.mainClock.advanceTimeBy(1_000L)
            compose.mainClock.advanceTimeByFrame()

            // Collapse and verify reduced motion expands immediately without a frame loop.
            tag("conversation_reply_summary").performClick()
            compose.mainClock.advanceTimeBy(1_000L)
            nextFrameAndSettle()
            tag("message_earlier-1").assertDoesNotExist()
            updateAndSettle { scale.floatValue = 0f }
            compose.mainClock.advanceTimeByFrame()
            val beforeReducedExpand = resizeCalls
            tag("conversation_reply_summary").performClick()
            repeat(3) { nextFrameAndSettle() }
            tag("message_earlier-1").assertExists()
            assertEquals(beforeReducedExpand + 1, resizeCalls)

            tag("conversation_reply_summary").performClick()
            repeat(3) { nextFrameAndSettle() }
            tag("message_earlier-1").assertDoesNotExist()

            // Find opens collapsed earlier work immediately without starting the disclosure spring.
            val beforeFindExpand = resizeCalls
            compose.runOnIdle {
                scale.floatValue = 1f
                val conversationFindTarget = ConversationFindTarget("earlier-1", null)
                findHighlight.value = ConversationFindHighlight(conversationFindTarget, reveal = {})
            }
            repeat(4) {
                compose.waitForIdle()
                compose.mainClock.advanceTimeByFrame()
            }
            compose.expectAfterIdle { tag("message_earlier-1").assertExists() }
            assertEquals(beforeFindExpand, resizeCalls)
        }
    }

    @Test
    fun userMessageLinksSkipEmptyCandidatesAndStayReactiveToDirectoryLoads() {
        val historyMessage =
            HistoryMessage("plain-user", HISTORY_RUN, HistoryRole.User, textBlocks("Just text"))
        val plainEntry = ConversationMessage(historyMessage)
        val deviceJson =
            """{"version":1,"parts":[{"type":"remote_device",""" +
                """"deviceId":"$CHAT_PROJECT","nameSnapshot":"Mac Studio"}]}"""
        val deviceParts = Json.parseToJsonElement(deviceJson)
        val deviceEntry =
            ConversationMessage(
                HistoryMessage(
                    "device-user",
                    HISTORY_RUN,
                    HistoryRole.User,
                    projectUserMessageBlocks(deviceParts),
                ),
            )
        val showDevice = mutableStateOf(false)
        val directory =
            mutableStateOf(
                RemoteDeviceDirectoryUiState(
                    directoryFailure = RemoteDeviceReadFailure.Unavailable,
                ),
            )
        var referenceChecks = 0
        compose.setOkouContent {
            val host = remember { ConversationLinkHost(CHAT_PERSONAL, null, null) }
            val links =
                host.rememberActions(
                    onLink = { _, _ -> },
                    readingAnchor = { null },
                    restoreKey = null,
                    restored = {},
                    canOpenTrigger = { true },
                )
            val context = remember { ConversationActionContext(CHAT_PERSONAL) }
            val checkReference: (HistoryInlineReference) -> Boolean = {
                referenceChecks++
                it !is HistoryInlineReference.Computer ||
                    directory.value.allowsComputerLink(it.deviceId)
            }
            val canOpenReference by rememberUpdatedState(checkReference)
            val userActions =
                remember(context, links) {
                    UserMessageActions(context, links, artifacts = null) { canOpenReference(it) }
                }
            val entry = if (showDevice.value) deviceEntry else plainEntry
            ConversationMessageRow(entry = entry, userActions = userActions)
        }
        assertDisplayed("Just text")
        compose.runOnIdle {
            assertEquals(0, referenceChecks)
            showDevice.value = true
        }
        val paragraph = unmergedText("Computer Mac Studio")
        val unavailable = paragraph.fetchSemanticsNode().config[SemanticsProperties.Text].first()
        assertTrue(unavailable.getLinkAnnotations(0, unavailable.length).isEmpty())
        compose.runOnIdle { directory.value = RemoteDeviceDirectoryUiState() }
        val available = paragraph.fetchSemanticsNode().config[SemanticsProperties.Text].first()
        assertEquals(1, available.getLinkAnnotations(0, available.length).size)
    }

    @Test
    fun usageAnchorsFollowTheVisibleRowsAsAStreamingReplySettles() {
        val prior = "33333333-3333-4333-8333-000000000001"
        val partial = testReply("Partial", "partial", prior, streaming = true)
        val events =
            listOf(
                promptEvent(1, prior, "First prompt"),
                testHistoryEvent(eventId(2), 2, type = "run.failed", payload = "{}", run = prior),
                promptEvent(3, HISTORY_RUN, "Live prompt"),
            )
        val history = mutableStateOf(projectEvents(events))
        fun output(text: String) =
            RunOutputState(
                CHAT_PERSONAL,
                listOf(partial, testReply(text, "live", HISTORY_RUN, streaming = true)),
            )
        val live = mutableStateOf(output("First"))
        val held = mutableStateOf<List<ConversationTimelineRow>?>(null)
        val sharing = mutableStateOf(false)
        lateinit var shown: List<ConversationTimelineRow>
        lateinit var anchors: Map<Any, String>
        compose.setContent {
            val transcript = history.value
            val content = rememberConversationContent(transcript, live.value, CHAT_PERSONAL)
            val running = transcript.activeRunId != null
            val incoming =
                rememberConversationTimeline(
                    content = content.messages,
                    activity = if (running) ConversationR.string.conversation_processing else null,
                    activeMessage = content.messages.structuralMessages().last().takeIf { running },
                    replying = running,
                    completion = content.completion.takeUnless { running },
                    summarizeRun = transcript.activeRunId,
                )
            val visible = held.value ?: incoming
            val usage = rememberRunUsageAnchors(visible, transcript.terminatedRunIds, sharing.value)
            SideEffect {
                shown = visible
                anchors = usage
            }
        }

        val before = compose.runOnIdle {
            assertEquals(mapOf(eventId(2) to prior), anchors)
            live.value = output("First words")
            anchors
        }
        compose.runOnIdle {
            assertSame(before, anchors)
            val reply = shown[1] as ConversationMessage
            assertEquals("First words", reply.message.blocks.single().text)
            held.value = shown
            history.value =
                projectEvents(
                    events + replyEvent(4, HISTORY_RUN, "Saved") + completedEvent(5, HISTORY_RUN),
                )
            live.value = RunOutputState(CHAT_PERSONAL, listOf(partial))
        }
        compose.runOnIdle {
            assertEquals(HISTORY_RUN, anchors["live"])
            assertFalse(eventId(4) in anchors)
            held.value = null
        }
        val settled = mapOf(eventId(2) to prior, eventId(4) to HISTORY_RUN)
        compose.runOnIdle {
            // The new completion must not shift the retained reply over the next prompt.
            val messages = listOf(eventId(4), eventId(3), eventId(2), partial.id, eventId(1))
            assertEquals(listOf(ConversationCompletionKey) + messages, shown.map { it.key })
            assertEquals(settled, anchors)
            sharing.value = true
        }
        compose.runOnIdle {
            assertTrue(anchors.isEmpty())
            sharing.value = false
        }
        compose.runOnIdle { assertEquals(settled, anchors) }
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
        val liveEventId = eventId(99)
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

                fun sendChunk(index: Long, delta: String) {
                    compose.runOnUiThread {
                        model.output.receive(
                            checkNotNull(model.output.target.value),
                            RunOutputSignal.Delta(
                                SessionOutputDelta(
                                    CHAT_PERSONAL,
                                    runLive,
                                    liveEventId,
                                    "stream-$index",
                                    CHAT_DATE,
                                    index,
                                    delta,
                                ),
                            ),
                        )
                    }
                }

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
                    sendChunk(index, delta)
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
                sendChunk(3, "\n\nCoalesced ")
                shadowOf(Looper.getMainLooper()).idleFor(stepMillis, TimeUnit.MILLISECONDS)
                sendChunk(4, "window ")
                shadowOf(Looper.getMainLooper()).idleFor(stepMillis, TimeUnit.MILLISECONDS)
                sendChunk(5, "reply")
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
                sendChunk(6, "\n\nAppended ")
                shadowOf(Looper.getMainLooper()).idleFor(stepMillis, TimeUnit.MILLISECONDS)
                sendChunk(7, "while scrolled")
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

@Composable
private fun ListFeedback(list: State<ChatListUiState>, thread: String) {
    val state = list.value
    Text("${state.isUnread(thread)} ${state.pendingRowActions.size} ${state.markingAllRead}")
}

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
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
                blocks("Question"),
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
                blocks("Question"),
                modelChange =
                    HistoryModelChange(HistoryModelChangeKind.Model, HistoryModelSelection("auto")),
            )
        val first = testReply("Answer", "first", HISTORY_RUN)
        val steer =
            prompt.copy(
                id = "steer",
                blocks = blocks("Continue"),
                inputOriginId = "local",
                modelChange = null,
            )
        val queued =
            HistoryMessage("queued", null, HistoryRole.User, blocks("Later"), queued = true)
        val history =
            HistoryTranscript(
                listOf(prompt, first, steer, queued),
                HistoryExecution.Running,
                workSteps = 1,
                activeRunId = HISTORY_RUN,
                pendingInputIds = setOf(queued.id),
            )
        val earlier = first.copy(id = "step", streaming = true)
        val latest = first.copy(id = "latest", blocks = blocks(" "), streaming = true)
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
        val visible = latest.copy(blocks = blocks(" Started"))
        compose.runOnIdle { output.value = output.value.copy(messages = listOf(earlier, visible)) }
        val before = snapshot()
        val updated = visible.copy(blocks = blocks(" Started writing"))
        compose.runOnIdle {
            output.value =
                output.value.copy(
                    messages = listOf(earlier.copy(blocks = blocks("Answer expanded")), updated),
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
        val prompt = HistoryMessage("input", HISTORY_RUN, HistoryRole.User, blocks("Question"))
        val card = projectEvents(recapEvent(1)).messages.single()
        val live = testReply("Draft", runId = HISTORY_RUN, streaming = true)
        val output = mutableStateOf(RunOutputState(CHAT_PERSONAL, listOf(live)))
        val history =
            mutableStateOf(
                HistoryTranscript(listOf(prompt, card), HistoryExecution.Running, 0, HISTORY_RUN),
            )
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
            val updated = live.copy(blocks = blocks("Retained $status"))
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
        val saved = live.copy(streaming = false, blocks = blocks("Saved reply"), sourceSeqId = 2)
        compose.runOnIdle {
            history.value =
                history.value.copy(
                    messages = listOf(prompt, card, saved, history.value.messages.last()),
                    persistedIds = setOf(saved.id),
                )
        }
        onIdle {
            assertEquals(saved, shown.messages.last().turnActions?.reply?.forkMessage)
        }
    }

    @Test
    fun onlyActiveChatIndicatorChangesReachConversation() {
        val list = mutableStateOf(ChatListUiState())
        var compositions = 0
        compose.setContent {
            val row = rememberConversationRow(list, CHAT_PERSONAL).value
            Text(if (row.unread) "Unread" else "Read")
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
            saving.copy(
                synchronization = mapOf(added to ComposerSync.Saved, cleared to ComposerSync.Saved),
                draftFlags = ThreadDraftFlags(saved = mapOf(marked.id to clear)),
            )
        assertTrue(after { composer.value = saved }.isEmpty())
        val addition = SavedDraftMarker(hasContent = true)
        assertEquals(
            both,
            after {
                listReadOrder.longValue = clear.order
                composer.value =
                    saved.copy(
                        draftFlags =
                            ThreadDraftFlags(
                                saved = mapOf(marked.id to clear, chat.id to addition),
                            ),
                    )
            },
        )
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
        val journal = ComposerJournal(format = 3, drafts = mapOf(active.draftKey(null) to draft))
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
            composer.value = composer.value.copy(attachmentProgress = mapOf(file.key to 70))
        }
        compose.runOnIdle {
            assertEquals(before, compositions)
            composer.value =
                composer.value.copy(
                    journal =
                        journal.copy(
                            drafts =
                                journal.drafts +
                                    (other.draftKey(journal) to EditableComposerDraft("Elsewhere")),
                        ),
                )
        }
        compose.runOnIdle {
            assertEquals(before, compositions)
            composer.value =
                composer.value.copy(
                    journal =
                        journal.copy(
                            drafts =
                                mapOf(active.draftKey(journal) to draft.copy(text = "Edited here")),
                        ),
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
            val selection = rememberDraftModelSelection(composer, target).value
            Text(selection?.model ?: "Default")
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
        val list =
            mutableStateOf(ChatListUiState(threads = threads, listPhase = ChatReadPhase.Ready))
        compose.setContent {
            val navigation = rememberWorkspaceChatNavigation(list, selected.value).value
            val row = rememberConversationRow(list, selected.value).value
            Column {
                Text(navigation.thread?.title.orEmpty())
                Text("${row.chat?.title} is ${if (row.unread) "unread" else "read"}")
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
        onIdle {
            list.value = list.value.withUpdates(threads = listOf(chat.copy(hidden = true)))
        }
        assertDisplayed("Missing")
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
        val ownerJob = SupervisorJob()
        val scope = CoroutineScope(ownerJob + Dispatchers.Main.immediate)
        val runUsageService = ConversationRunUsageService { _, runIds ->
            usageRequested.complete(runIds)
            usageResponse.await()
        }
        val model =
            ConversationHistoryModel(
                service = StaticConversationHistoryService(events),
                cache = InMemoryConversationHistoryCache(),
                parentScope = scope,
                authorized = { true },
                onFailure = {},
                onRead = {},
                dispatcher = Dispatchers.Main.immediate,
                runUsageService = runUsageService,
            )
        val find = CountingMarkdownFind()
        val codeReading = ConversationCodeReading(mutableStateOf(null))
        lateinit var interaction: ConversationInteraction
        try {
            compose.runOnUiThread { model.open(chat) }
            compose.setOkouContent {
                val list = remember { mutableStateOf(ChatListUiState()) }
                val routeInteraction = rememberConversationInteraction(CHAT_PERSONAL, 0, null)
                SideEffect { interaction = routeInteraction }
                CompositionLocalProvider(
                    LocalMarkdownFind provides find,
                    LocalPlatformAnimationScale provides remember { mutableFloatStateOf(0f) },
                ) {
                    ConversationRoute(
                        model = model,
                        threadId = CHAT_PERSONAL,
                        listState = list,
                        codeReading = codeReading,
                        onLink = { _, _ -> },
                        onShareReply = { true },
                        onForkReply = { _, _ -> true },
                        interaction = routeInteraction,
                    )
                }
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                hasAny(hasText("Bare prompt")) &&
                    hasAny(hasText("First settled answer")) &&
                    hasAny(hasText("Second settled answer")) &&
                    usageRequested.isCompleted &&
                    nodeCount(hasTestTag("conversation_reply_actions")) == 3
            }
            val bareGapBefore =
                tag("message_${eventId(3)}").bounds().top -
                    tag("message_${eventId(1)}").bounds().bottom
            assertTrue(bareGapBefore > OkouSpace.xxl)
            val firstBefore = compose.runOnIdle { find.counts.getValue("First settled answer") }
            val secondBefore = compose.runOnIdle { find.counts.getValue("Second settled answer") }
            val usage = SettledRunUsage(CanonicalInteger1, 12, CHAT_DATE, emptyList())
            compose.runOnIdle { usageResponse.complete(mapOf(runOne to usage)) }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                hasAny(hasText("12")) && nodeCount(hasTestTag("conversation_reply_actions")) == 2
            }
            assertDisplayed("12")
            val bareGapAfter =
                tag("message_${eventId(3)}").bounds().top -
                    tag("message_${eventId(1)}").bounds().bottom
            assertEquals(OkouSpace.sm.value, bareGapAfter.value, 1f)
            compose.runOnIdle {
                assertEquals(firstBefore, find.counts["First settled answer"])
                assertEquals(secondBefore, find.counts["Second settled answer"])
                interaction.usageRunId = runOne
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                hasAny(hasText("Credit usage"))
            }
            compose.runOnIdle {
                assertEquals(firstBefore, find.counts["First settled answer"])
                assertEquals(secondBefore, find.counts["Second settled answer"])
            }
            val bareUsage = ResolvedTurnActions(usageRunId = runTwo)
            assertFalse(bareUsage.hasNonUsageActions)
            assertTrue(bareUsage.isVisible)
            assertFalse(bareUsage.withUsage(RunUsageResult(0L, null)).isVisible)
        } finally {
            compose.runOnUiThread {
                model.close()
                ownerJob.cancel()
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun scrollEdgeFlipsAndRouteRecompositionsSkipSiblingMarkdownBodies() {
        val events = buildList {
            var seq = 1L
            for (turn in 1..8) {
                val runId = "22222222-2222-4222-8222-${turn.toString().padStart(12, '0')}"
                add(promptEvent(seq++, runId, "Prompt $turn"))
                add(
                    replyEvent(
                        seq++,
                        runId,
                        "Settled reply $turn\n\nParagraph A $turn\n\nParagraph B $turn",
                    ),
                )
                add(completedEvent(seq++, runId))
            }
        }
        val ownerJob = SupervisorJob()
        val scope = CoroutineScope(ownerJob + Dispatchers.Main.immediate)
        val model =
            ConversationHistoryModel(
                service = StaticConversationHistoryService(events),
                cache = InMemoryConversationHistoryCache(),
                parentScope = scope,
                authorized = { true },
                onFailure = {},
                onRead = {},
                dispatcher = Dispatchers.Main.immediate,
            )
        val find = CountingMarkdownFind()
        val workflowOpen = mutableStateOf(false)
        val animationScale = mutableFloatStateOf(1f)
        val codeReading = ConversationCodeReading(mutableStateOf(null))
        val replySeven = "Settled reply 7"
        try {
            compose.runWithManualClock {
                compose.runOnUiThread { model.open(chat) }
                compose.setOkouContent {
                    val list = remember { mutableStateOf(ChatListUiState()) }
                    CompositionLocalProvider(
                        LocalMarkdownFind provides find,
                        LocalPlatformAnimationScale provides animationScale,
                    ) {
                        Box(Modifier.size(width = 360.dp, height = 520.dp)) {
                            ConversationRoute(
                                model = model,
                                threadId = CHAT_PERSONAL,
                                listState = list,
                                workflowOpen = workflowOpen.value,
                                codeReading = codeReading,
                                onLink = { _, _ -> },
                                onShareReply = { true },
                                onForkReply = { _, _ -> true },
                            )
                        }
                    }
                }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.mainClock.advanceTimeByFrame()
                    hasAny(hasText(replySeven)) &&
                        compose.runOnUiThread {
                            model.uiState.value.phase == HistoryPhase.Ready &&
                                model.readSessionFor(CHAT_PERSONAL) != null
                        }
                }
                repeat(3) { compose.mainClock.advanceTimeByFrame() }
                val before = compose.runOnUiThread { find.counts.getValue(replySeven) }
                compose.runOnUiThread { workflowOpen.value = true }
                shadowOf(Looper.getMainLooper()).idle()
                repeat(2) { compose.mainClock.advanceTimeByFrame() }
                compose.runOnUiThread { workflowOpen.value = false }
                shadowOf(Looper.getMainLooper()).idle()
                repeat(2) { compose.mainClock.advanceTimeByFrame() }
                assertEquals(before, compose.runOnUiThread { find.counts[replySeven] })

                tag("conversation").performScrollToIndex(3)
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.mainClock.advanceTimeByFrame()
                    hasAny(hasTestTag("conversation_jump"))
                }
                assertTrue(hasAny(hasText(replySeven)))
                assertEquals(before, compose.runOnUiThread { find.counts[replySeven] })

                compose.runOnUiThread { workflowOpen.value = true }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.mainClock.advanceTimeByFrame()
                    !hasAny(hasTestTag("conversation_jump"))
                }
                compose.runOnUiThread { workflowOpen.value = false }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.mainClock.advanceTimeByFrame()
                    hasAny(hasTestTag("conversation_jump"))
                }
                assertEquals(before, compose.runOnUiThread { find.counts[replySeven] })

                val messageA = HistoryMessage("a", HISTORY_RUN, HistoryRole.Assistant, blocks("A"))
                val rowA = ConversationMessage(messageA)
                val messageB = HistoryMessage("b", HISTORY_RUN, HistoryRole.Assistant, blocks("B"))
                val rowB = ConversationMessage(messageB)
                val arrivalA = ConversationRowArrival(ConversationEntrance.Row, "a")
                val arrivals = ConversationArrivals(mapOf(rowA.key to arrivalA))
                val active =
                    ConversationMotion(
                        listOf(
                            ConversationArrivalAnimation(arrivals, null),
                        ),
                        null,
                    )
                assertSame(active, active.forRow(rowA))
                assertSame(ConversationMotion.Immediate, active.forRow(rowB))
                compose.runOnUiThread { animationScale.floatValue = 0f }
                shadowOf(Looper.getMainLooper()).idle()
                compose.mainClock.advanceTimeByFrame()
            }
        } finally {
            compose.runOnUiThread {
                model.close()
                ownerJob.cancel()
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun collapsedWorkDisclosureStaysUnmountedUntilExpandedAndAnimatesCleanly() {
        val earlier =
            listOf(
                HistoryMessage("earlier-1", HISTORY_RUN, HistoryRole.Assistant, blocks("Step one")),
            )
        val latest =
            HistoryMessage("latest", HISTORY_RUN, HistoryRole.Assistant, blocks("Final answer"))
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
                        entry = entry,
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
            repeat(3) {
                nextFrameAndSettle()
            }
            tag("message_earlier-1").assertExists()
            assertEquals(beforeReducedExpand + 1, resizeCalls)

            tag("conversation_reply_summary").performClick()
            repeat(3) {
                nextFrameAndSettle()
            }
            tag("message_earlier-1").assertDoesNotExist()

            // Find opens collapsed earlier work immediately without starting the disclosure spring.
            val beforeFindExpand = resizeCalls
            compose.runOnIdle {
                scale.floatValue = 1f
                findHighlight.value =
                    ConversationFindHighlight(
                        ConversationFindTarget("earlier-1", null),
                        reveal = {},
                    )
            }
            repeat(4) {
                compose.waitForIdle()
                compose.mainClock.advanceTimeByFrame()
            }
            compose.waitForIdle()
            tag("message_earlier-1").assertExists()
            assertEquals(beforeFindExpand, resizeCalls)
        }
    }

    @Test
    fun userMessageLinksSkipEmptyCandidatesAndStayReactiveToDirectoryLoads() {
        val plainEntry =
            ConversationMessage(
                HistoryMessage("plain-user", HISTORY_RUN, HistoryRole.User, blocks("Just text")),
            )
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
                    UserMessageActions(
                        context = context,
                        links = links,
                        artifacts = null,
                        canOpenReference = { canOpenReference(it) },
                    )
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
    fun streamingTextReusesTimelineOrderAndUsageAnchorsAcrossStateTransitions() {
        val run1 = "33333333-3333-4333-8333-000000000001"
        val run2 = "33333333-3333-4333-8333-000000000002"
        val run3 = "33333333-3333-4333-8333-000000000003"
        val baseEvents =
            listOf(
                promptEvent(1, run1, "Prompt 1"),
                replyEvent(2, run1, "Reply 1"),
                completedEvent(3, run1),
                promptEvent(4, run2, "Prompt 2"),
                replyEvent(5, run2, "Reply 2"),
                completedEvent(6, run2),
                promptEvent(7, run3, "Prompt 3"),
                replyEvent(8, run3, "Reply 3"),
                completedEvent(9, run3),
                promptEvent(10, HISTORY_RUN, "Live prompt"),
            )
        val initialTranscript = projectEvents(baseEvents)
        val firstBlock = testReply(" ", id = "live-1", runId = HISTORY_RUN, streaming = true)
        val activeThread = mutableStateOf(CHAT_PERSONAL)
        val history = mutableStateOf<HistoryTranscript?>(initialTranscript)
        val live = mutableStateOf(RunOutputState(CHAT_PERSONAL, listOf(firstBlock)))
        val heldTimeline = mutableStateOf<List<ConversationTimelineRow>?>(null)
        val sharedTimeline = mutableStateOf<List<ConversationTimelineRow>?>(null)
        val shareSelectionActive = mutableStateOf(false)
        val hiddenTimeline = mutableStateOf(false)
        val remoteAccessVerified = mutableStateOf(true)

        lateinit var shownContent: ConversationContent
        lateinit var shownIncoming: List<ConversationTimelineRow>
        lateinit var shownVisible: List<ConversationTimelineRow>
        lateinit var shownAnchors: Map<Any, String>

        compose.setContent {
            val threadId = activeThread.value
            val transcript = history.value
            val output = live.value
            val presentation = rememberConversationContent(transcript, output, threadId)
            val messages = presentation.messages
            val structuralMessages = messages.structuralMessages()
            val activeRun = transcript?.activeRunId
            val execution =
                when {
                    transcript?.execution == HistoryExecution.Running && activeRun != null ->
                        HistoryExecution.Running
                    presentation.waitingToStart -> HistoryExecution.Queued
                    else -> null
                }
            val activeMessage =
                remember(structuralMessages, activeRun, execution) {
                    if (execution == null) null
                    else
                        structuralMessages.lastOrNull {
                            it.message.isUnclaimedPrompt() ||
                                (execution == HistoryExecution.Running &&
                                    it.message.runId == activeRun &&
                                    (it.message.isOutputReply() ||
                                        it.message.role == HistoryRole.User))
                        }
                }
            val replying = activeMessage?.message?.isOutputReply() == true
            val activity =
                when (execution) {
                    HistoryExecution.Running -> R.string.conversation_processing
                    HistoryExecution.Queued -> R.string.conversation_run_queued
                    else -> null
                }
            val summarizeRun = activeRun.takeIf { execution == HistoryExecution.Running }
            val completion = presentation.completion?.takeIf { activity == null }
            val incoming =
                rememberConversationTimeline(
                    content = messages,
                    activity = activity,
                    activeMessage = activeMessage,
                    replying = replying,
                    completion = completion,
                    summarizeRun = summarizeRun,
                )
            val visible =
                when {
                    hiddenTimeline.value -> emptyList()
                    sharedTimeline.value != null -> checkNotNull(sharedTimeline.value)
                    heldTimeline.value != null -> checkNotNull(heldTimeline.value)
                    else -> incoming
                }
            val terminatedRuns =
                transcript?.terminatedRunIds?.takeIf { remoteAccessVerified.value }.orEmpty()
            val anchors =
                rememberRunUsageAnchors(
                    visibleTimeline = visible,
                    terminatedRuns = terminatedRuns,
                    shareSelectionActive = shareSelectionActive.value,
                )
            SideEffect {
                shownContent = presentation
                shownIncoming = incoming
                shownVisible = visible
                shownAnchors = anchors
            }
        }

        fun assertMatchesFull(): Pair<List<ConversationTimelineRow>, Map<Any, String>> =
            compose.runOnIdle {
                val transcript = history.value
                val output = live.value
                val threadId = activeThread.value
                val fullContent =
                    conversationContent(transcript, output, threadId, emptyList(), emptySet())
                val activeRun = transcript?.activeRunId
                val execution =
                    when {
                        transcript?.execution == HistoryExecution.Running && activeRun != null ->
                            HistoryExecution.Running
                        fullContent.waitingToStart -> HistoryExecution.Queued
                        else -> null
                    }
                val fullActive =
                    if (execution == null) null
                    else
                        fullContent.messages.lastOrNull {
                            it.message.isUnclaimedPrompt() ||
                                (execution == HistoryExecution.Running &&
                                    it.message.runId == activeRun &&
                                    (it.message.isOutputReply() ||
                                        it.message.role == HistoryRole.User))
                        }
                val activity =
                    when (execution) {
                        HistoryExecution.Running -> R.string.conversation_processing
                        HistoryExecution.Queued -> R.string.conversation_run_queued
                        else -> null
                    }
                val fullIncoming =
                    conversationTimeline(
                        content = fullContent.messages,
                        activity = activity,
                        activeMessage = fullActive,
                        replying = fullActive?.message?.isOutputReply() == true,
                        completion = fullContent.completion?.takeIf { activity == null },
                        summarizeRun = activeRun.takeIf { execution == HistoryExecution.Running },
                    )
                assertEquals(fullContent, shownContent)
                assertEquals(fullIncoming, shownIncoming)
                assertEquals(shownIncoming, fullIncoming)
                assertEquals(fullIncoming.hashCode(), shownIncoming.hashCode())
                val fullVisible =
                    when {
                        hiddenTimeline.value -> emptyList()
                        sharedTimeline.value != null -> checkNotNull(sharedTimeline.value)
                        heldTimeline.value != null -> checkNotNull(heldTimeline.value)
                        else -> fullIncoming
                    }
                assertEquals(fullVisible, shownVisible)
                val terminated =
                    transcript?.terminatedRunIds?.takeIf { remoteAccessVerified.value }.orEmpty()
                val fullAnchors =
                    if (terminated.isEmpty() || shareSelectionActive.value) emptyMap()
                    else runUsageAnchors(fullVisible, terminated)
                assertEquals(fullAnchors, shownAnchors)
                shownIncoming to shownAnchors
            }

        // Blank chunk keeps activity header and only settled run anchors.
        val (blankTimeline, _) = assertMatchesFull()
        assertTrue((blankTimeline.first() as ConversationActivityRow).showHeader)

        // First visible chunk changes grouping and updates activity header.
        val visibleFirst = firstBlock.copy(blocks = blocks("First"))
        compose.runOnIdle { live.value = RunOutputState(CHAT_PERSONAL, listOf(visibleFirst)) }
        val (firstTimeline, firstAnchors) = assertMatchesFull()
        assertFalse((firstTimeline.first() as ConversationActivityRow).showHeader)
        assertEquals(
            mapOf(eventId(8) to run3, eventId(5) to run2, eventId(2) to run1),
            firstAnchors,
        )

        // Text-only updates reuse settled rows, activity row, and anchor map while keeping older
        // snapshots immutable.
        val grownFirst = firstBlock.copy(blocks = blocks("First words growing"))
        compose.runOnIdle { live.value = RunOutputState(CHAT_PERSONAL, listOf(grownFirst)) }
        val (grownTimeline, grownAnchors) = assertMatchesFull()
        assertSame(firstAnchors, grownAnchors)
        assertSame(firstTimeline[0], grownTimeline[0])
        for (index in 2 until firstTimeline.size) {
            assertSame("Row $index should be reused", firstTimeline[index], grownTimeline[index])
        }
        assertEquals(
            "First",
            (firstTimeline[1] as ConversationMessage).message.blocks.single().text,
        )
        assertEquals(
            "First words growing",
            (grownTimeline[1] as ConversationMessage).message.blocks.single().text,
        )

        // New block changes grouping; subsequent dual-block text updates reuse prefix and anchors.
        val secondBlock = testReply("Step 2", id = "live-2", runId = HISTORY_RUN, streaming = true)
        compose.runOnIdle {
            live.value = RunOutputState(CHAT_PERSONAL, listOf(grownFirst, secondBlock))
        }
        val (twoBlockTimeline, twoBlockAnchors) = assertMatchesFull()
        val grownFirst2 = grownFirst.copy(blocks = blocks("First expanded"))
        val grownSecond = secondBlock.copy(blocks = blocks("Step 2 expanded"))
        compose.runOnIdle {
            live.value = RunOutputState(CHAT_PERSONAL, listOf(grownFirst2, grownSecond))
        }
        val (twoBlockAfter, twoBlockAfterAnchors) = assertMatchesFull()
        assertSame(twoBlockAnchors, twoBlockAfterAnchors)
        assertSame(twoBlockTimeline[0], twoBlockAfter[0])
        for (index in 2 until twoBlockTimeline.size) {
            assertSame(twoBlockTimeline[index], twoBlockAfter[index])
        }
        assertEquals(
            "First words growing",
            (twoBlockTimeline[1] as ConversationMessage).work.single().blocks.single().text,
        )
        assertEquals(
            "First expanded",
            (twoBlockAfter[1] as ConversationMessage).work.single().blocks.single().text,
        )

        // Steer splits the turn; streaming text updates on the steered turn reuse settled rows.
        val steerEvents = baseEvents + promptEvent(11, HISTORY_RUN, "Steer prompt")
        val steeredBlock =
            testReply("Steered", id = "live-3", runId = HISTORY_RUN, streaming = true)
        compose.runOnIdle {
            history.value = projectEvents(steerEvents)
            live.value = RunOutputState(CHAT_PERSONAL, listOf(steeredBlock))
        }
        val (steeredTimeline, steeredAnchors) = assertMatchesFull()
        val steeredUpdated = steeredBlock.copy(blocks = blocks("Steered answer"))
        compose.runOnIdle { live.value = RunOutputState(CHAT_PERSONAL, listOf(steeredUpdated)) }
        val (steeredAfter, steeredAfterAnchors) = assertMatchesFull()
        assertSame(steeredAnchors, steeredAfterAnchors)
        assertSame(steeredTimeline[0], steeredAfter[0])
        for (index in 2 until steeredTimeline.size) {
            assertSame(steeredTimeline[index], steeredAfter[index])
        }

        // Termination with retained streaming text (failed and cancelled) anchors the status row
        // and reuses usage anchors while refreshing retained text on both reply and action rows.
        for (status in listOf("run.failed", "run.cancelled")) {
            val terminal =
                testHistoryEvent(eventId(12), 12, type = status, payload = "{}", run = HISTORY_RUN)
            compose.runOnIdle { history.value = projectEvents(steerEvents + terminal) }
            val (termTimeline, termAnchors) = assertMatchesFull()
            assertEquals(HISTORY_RUN, termAnchors[eventId(12)])
            val previousText = (termTimeline[1] as ConversationMessage).message.blocks.single().text
            val retained = steeredUpdated.copy(blocks = blocks("Retained after $status"))
            compose.runOnIdle { live.value = RunOutputState(CHAT_PERSONAL, listOf(retained)) }
            val (termAfter, termAfterAnchors) = assertMatchesFull()
            assertSame(termAnchors, termAfterAnchors)
            assertEquals(
                previousText,
                (termTimeline[0] as ConversationMessage)
                    .turnActions
                    ?.reply
                    ?.message
                    ?.blocks
                    ?.single()
                    ?.text,
            )
            assertEquals(
                previousText,
                (termTimeline[1] as ConversationMessage).message.blocks.single().text,
            )
            assertEquals(
                "Retained after $status",
                (termAfter[0] as ConversationMessage)
                    .turnActions
                    ?.reply
                    ?.message
                    ?.blocks
                    ?.single()
                    ?.text,
            )
            assertEquals(
                "Retained after $status",
                (termAfter[1] as ConversationMessage).message.blocks.single().text,
            )
            for (index in 2 until termTimeline.size) {
                assertSame(termTimeline[index], termAfter[index])
            }
        }

        // A later completed run shifts completionIndex ahead of retained earlier streaming rows.
        val run4 = "33333333-3333-4333-8333-000000000004"
        val failedThenCompleted =
            steerEvents +
                testHistoryEvent(
                    eventId(12),
                    12,
                    type = "run.failed",
                    payload = "{}",
                    run = HISTORY_RUN,
                ) +
                promptEvent(13, run4, "Follow-up prompt") +
                replyEvent(14, run4, "Follow-up reply") +
                completedEvent(15, run4)
        val retainedEarlier = steeredUpdated.copy(blocks = blocks("Retained before follow-up"))
        compose.runOnIdle {
            history.value = projectEvents(failedThenCompleted)
            live.value = RunOutputState(CHAT_PERSONAL, listOf(retainedEarlier))
        }
        val (withCompletion, withCompletionAnchors) = assertMatchesFull()
        assertTrue(withCompletion.first() is ConversationCompletion)
        val retainedEarlierUpdated =
            retainedEarlier.copy(blocks = blocks("Retained before follow-up v2"))
        compose.runOnIdle {
            live.value = RunOutputState(CHAT_PERSONAL, listOf(retainedEarlierUpdated))
        }
        val (withCompletionAfter, withCompletionAfterAnchors) = assertMatchesFull()
        assertSame(withCompletionAnchors, withCompletionAfterAnchors)
        assertSame(withCompletion[0], withCompletionAfter[0])
        assertSame(withCompletion[1], withCompletionAfter[1])
        assertSame(withCompletion[2], withCompletionAfter[2])

        // Held timeline uses its own captured rows when incoming structure changes, then catches
        // up; holding a same-structure timeline also reuses anchors.
        val completedRunEvents =
            steerEvents +
                replyEvent(12, HISTORY_RUN, "Final saved") +
                completedEvent(13, HISTORY_RUN)
        compose.runOnIdle {
            heldTimeline.value = withCompletion
            live.value =
                RunOutputState(
                    CHAT_PERSONAL,
                    listOf(retainedEarlier.copy(blocks = blocks("Retained while held"))),
                )
        }
        assertSame(withCompletionAfterAnchors, assertMatchesFull().second)
        compose.runOnIdle {
            heldTimeline.value = blankTimeline
            history.value = projectEvents(completedRunEvents)
            live.value = RunOutputState(CHAT_PERSONAL)
        }
        val (_, heldBlankAnchors) = assertMatchesFull()
        assertFalse(HISTORY_RUN in heldBlankAnchors.values)
        assertEquals(firstAnchors, heldBlankAnchors)
        compose.runOnIdle { heldTimeline.value = firstTimeline }
        val (_, heldStreamingAnchors) = assertMatchesFull()
        assertEquals(HISTORY_RUN, heldStreamingAnchors["live-1"])
        assertFalse(eventId(12) in heldStreamingAnchors)
        compose.runOnIdle { heldTimeline.value = null }
        val (releasedTimeline, releasedAnchors) = assertMatchesFull()
        assertEquals(HISTORY_RUN, releasedAnchors[eventId(12)])

        // Shared, hidden, and revoked-access transitions clear and restore anchors accurately.
        compose.runOnIdle {
            shareSelectionActive.value = true
            sharedTimeline.value = releasedTimeline.filterIsInstance<ConversationMessage>()
        }
        assertTrue(assertMatchesFull().second.isEmpty())
        compose.runOnIdle {
            shareSelectionActive.value = false
            sharedTimeline.value = null
        }
        assertEquals(releasedAnchors, assertMatchesFull().second)

        compose.runOnIdle { hiddenTimeline.value = true }
        assertTrue(assertMatchesFull().second.isEmpty())
        compose.runOnIdle { hiddenTimeline.value = false }
        assertEquals(releasedAnchors, assertMatchesFull().second)

        compose.runOnIdle { remoteAccessVerified.value = false }
        assertTrue(assertMatchesFull().second.isEmpty())
        compose.runOnIdle { remoteAccessVerified.value = true }
        assertEquals(releasedAnchors, assertMatchesFull().second)

        // Textless steered completion anchors the final steer; promptless completion anchors the
        // completion row itself.
        val textlessSteer =
            listOf(
                promptEvent(1, HISTORY_RUN, "Initial"),
                replyEvent(2, HISTORY_RUN, "Reply"),
                promptEvent(3, HISTORY_RUN, "Steer"),
                completedEvent(4, HISTORY_RUN),
            )
        compose.runOnIdle { history.value = projectEvents(textlessSteer) }
        assertEquals(mapOf(eventId(3) to HISTORY_RUN), assertMatchesFull().second)

        compose.runOnIdle {
            history.value = projectEvents(listOf(completedEvent(1, HISTORY_RUN)))
        }
        assertEquals(mapOf(ConversationCompletionKey to HISTORY_RUN), assertMatchesFull().second)

        // Thread switch rebuilds timeline and usage anchors for the new thread.
        val otherRun = "44444444-4444-4444-8444-000000000001"
        val otherEvents =
            listOf(
                promptEvent(1, otherRun, "Other prompt", thread = CHAT_IN_PROJECT),
                replyEvent(2, otherRun, "Other reply", thread = CHAT_IN_PROJECT),
                completedEvent(3, otherRun, thread = CHAT_IN_PROJECT),
            )
        compose.runOnIdle {
            activeThread.value = CHAT_IN_PROJECT
            history.value = projectEvents(otherEvents, threadId = CHAT_IN_PROJECT)
            live.value = RunOutputState(CHAT_IN_PROJECT)
        }
        assertEquals(mapOf(eventId(2) to otherRun), assertMatchesFull().second)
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
        val ownerJob = SupervisorJob()
        val scope = CoroutineScope(ownerJob + Dispatchers.Main.immediate)
        val runUsageService = ConversationRunUsageService { _, runIds ->
            runIds.associateWith { runId ->
                val credits = if (runId == runLatestSettled) 12L else 7L
                SettledRunUsage(CanonicalInteger1, credits, CHAT_DATE, emptyList())
            }
        }
        val model =
            ConversationHistoryModel(
                service = StaticConversationHistoryService(events),
                cache = InMemoryConversationHistoryCache(),
                parentScope = scope,
                authorized = { true },
                onFailure = {},
                onRead = {},
                dispatcher = Dispatchers.Main.immediate,
                runUsageService = runUsageService,
            )
        val find = CountingMarkdownFind()
        val animationScale = mutableFloatStateOf(1f)
        val codeReading = ConversationCodeReading(mutableStateOf(null))
        lateinit var interaction: ConversationInteraction
        try {
            compose.runWithManualClock {
                compose.runOnUiThread { model.open(chat) }
                compose.setOkouContent {
                    val list = remember { mutableStateOf(ChatListUiState()) }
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
                                listState = list,
                                codeReading = codeReading,
                                onLink = { _, _ -> },
                                onShareReply = { true },
                                onForkReply = { _, _ -> true },
                                interaction = routeInteraction,
                            )
                        }
                    }
                }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.mainClock.advanceTimeByFrame()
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

                fun emitChunk(index: Long, delta: String, expectedText: String? = delta) {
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
                    shadowOf(Looper.getMainLooper())
                        .idleFor(OkouMotion.streamFlushMillis.toLong(), TimeUnit.MILLISECONDS)
                    compose.waitUntil(5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        compose.mainClock.advanceTimeByFrame()
                        if (expectedText != null) hasAny(hasText(expectedText, substring = true))
                        else
                            compose.runOnUiThread {
                                model.output.state.value.messages
                                    .singleOrNull()
                                    ?.blocks
                                    ?.singleOrNull()
                                    ?.text
                                    ?.contains(delta) == true
                            }
                    }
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
                        .getString(R.string.conversation_processing)
                val settledCountBefore = compose.runOnUiThread {
                    find.counts.getValue("Settled reply 6")
                }
                val footerBoundsBefore = text(processingLabel).bounds()

                // Text-only appends update the live reply without recomposing settled rows or
                // shifting the pinned bottom status row.
                emitChunk(1, "\n\nAppended paragraph 1", "Appended paragraph 1")
                emitChunk(2, "\n\nAppended paragraph 2", "Appended paragraph 2")
                assertEquals(
                    settledCountBefore,
                    compose.runOnUiThread { find.counts["Settled reply 6"] },
                )
                assertEquals(footerBoundsBefore, text(processingLabel).bounds())

                // Completed run keeps its single interactive usage action after streaming updates.
                val usageButton = hasContentDescription("Credit usage") and hasText("12")
                assertEquals(1, nodeCount(usageButton))
                node(usageButton).performClick()
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.mainClock.advanceTimeByFrame()
                    hasAny(hasText("Credit usage"))
                }
                compose.runOnUiThread { interaction.usageRunId = null }
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.mainClock.advanceTimeByFrame()
                    !hasAny(hasText("Credit usage"))
                }
                assertEquals(
                    settledCountBefore,
                    compose.runOnUiThread { find.counts["Settled reply 6"] },
                )

                // Scrolled-up reading position stays anchored while new text streams in below.
                tag("conversation").performScrollToIndex(6)
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    compose.mainClock.advanceTimeByFrame()
                    hasAny(hasTestTag("message_${eventId(11)}"))
                }
                val anchorBoundsBefore = tag("message_${eventId(11)}").bounds()
                emitChunk(3, "\n\nAppended while scrolled", expectedText = null)
                repeat(2) { compose.mainClock.advanceTimeByFrame() }
                assertEquals(anchorBoundsBefore, tag("message_${eventId(11)}").bounds())

                compose.runOnUiThread { animationScale.floatValue = 0f }
                shadowOf(Looper.getMainLooper()).idle()
                compose.mainClock.advanceTimeByFrame()
            }
        } finally {
            compose.runOnUiThread {
                model.close()
                ownerJob.cancel()
            }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun blocks(value: String) = listOf(HistoryBlock(HistoryBlockKind.Text, value))

    private fun eventId(sequence: Long) =
        "bbbbbbbb-bbbb-4bbb-8bbb-${sequence.toString().padStart(12, '0')}"

    private fun promptEvent(
        seq: Long,
        runId: String,
        text: String,
        thread: String = CHAT_PERSONAL,
    ) =
        testHistoryEvent(
            eventId(seq),
            seq,
            thread = thread,
            type = "input.prompt",
            payload = promptPartsPayload("""{"type":"text","text":"$text"}"""),
            run = runId,
        )

    private fun replyEvent(
        seq: Long,
        runId: String,
        text: String,
        thread: String = CHAT_PERSONAL,
    ) =
        testHistoryEvent(
            eventId(seq),
            seq,
            thread = thread,
            type = "output.message",
            payload = """{"content":${Json.encodeToString(text)}}""",
            run = runId,
        )

    private fun completedEvent(seq: Long, runId: String, thread: String = CHAT_PERSONAL) =
        testHistoryEvent(
            eventId(seq),
            seq,
            thread = thread,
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

private class StaticConversationHistoryService(private val events: List<HistoryEvent>) :
    ConversationHistoryService {
    override suspend fun historySnapshot(threadId: String): HistorySnapshot =
        throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

    override suspend fun historyArchive(url: String): List<HistoryEvent> = error("No archive")

    override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
        val rows = events.filter { it.seqId > cursor.seqId }
        val next = rows.lastOrNull()?.let { HistoryCursor(it.id, it.seqId) } ?: cursor
        return HistoryPage(rows, next, false)
    }

    override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

    override suspend fun markRead(threadId: String, throughEventId: String?) = ReadState(CHAT_DATE)
}

@Composable
private fun ListFeedback(list: State<ChatListUiState>, thread: String) {
    val state = list.value
    Text("${state.isUnread(thread)} ${state.pendingRowActions.size} ${state.markingAllRead}")
}

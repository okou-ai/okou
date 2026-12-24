package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import java.util.TimeZone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(sdk = [35])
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
                listOf(
                    HistoryMessage(
                        "reply",
                        HISTORY_RUN,
                        HistoryRole.Assistant,
                        blocks(text),
                        streaming = true,
                    ),
                ),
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
        val first = HistoryMessage("first", HISTORY_RUN, HistoryRole.Assistant, blocks("Answer"))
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
        val live =
            HistoryMessage(
                "reply",
                HISTORY_RUN,
                HistoryRole.Assistant,
                blocks("Draft"),
                streaming = true,
            )
        val output = mutableStateOf(RunOutputState(CHAT_PERSONAL, listOf(live)))
        val history =
            mutableStateOf(
                HistoryTranscript(
                    listOf(prompt, card),
                    HistoryExecution.Running,
                    workSteps = 0,
                    activeRunId = HISTORY_RUN,
                ),
            )
        lateinit var shown: ConversationContent
        compose.setContent {
            val content = rememberConversationContent(history.value, output.value, CHAT_PERSONAL)
            SideEffect { shown = content }
        }
        for (status in listOf("run.failed", "run.cancelled")) {
            val feedback =
                HistoryMessage(
                    status,
                    HISTORY_RUN,
                    if (status == "run.failed") HistoryRole.System else HistoryRole.Assistant,
                    emptyList(),
                    status = status,
                )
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
                list.value.copy(
                    indicators =
                        Indicators(
                            mapOf(CHAT_IN_PROJECT to IndicatorsThreadsValue.UNREAD),
                            emptyMap(),
                        ),
                    readIntents =
                        mapOf(CHAT_IN_PROJECT to ChatReadIntent(ChatRowAction.MarkUnread, null)),
                )
        }
        compose.runOnIdle {
            assertEquals(before, compositions)
            list.value =
                list.value.copy(
                    readIntents =
                        mapOf(CHAT_PERSONAL to ChatReadIntent(ChatRowAction.MarkUnread, null)),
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
        val saving =
            ComposerState(
                journal = journal,
                synchronization = mapOf(cleared to ComposerSync.Saving),
            )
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
                list.value.copy(
                    indicators =
                        Indicators(
                            mapOf(selected.value to IndicatorsThreadsValue.UNREAD),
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
            list.value = list.value.copy(threads = listOf(rows.first().copy(title = "Renamed")))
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
                list.value.copy(
                    indicators =
                        Indicators(
                            mapOf(thread to IndicatorsThreadsValue.UNREAD),
                            mapOf(thread to "2026-11-22T00:00:00Z"),
                        ),
                    pendingRowActions = mapOf(thread to ChatRowAction.MarkRead),
                    readIntents =
                        mapOf(
                            thread to
                                ChatReadIntent(ChatRowAction.MarkRead, "2026-11-22T00:00:00Z"),
                        ),
                    markAllReadFailures = listOf(ChatMarkAllReadFailure()),
                )
        }
        assertDisplayed("false 1 1")
        compose.runOnIdle {
            assertEquals(baseline, navigationRenders)
            list.value =
                list.value.copy(
                    listPhase = ChatReadPhase.Ready,
                    acceptedNewChats = listOf(ProvisionalChat(thread, null)),
                )
        }
        assertDisplayed("Awaiting creation")
        compose.runOnIdle {
            list.value = list.value.copy(threads = listOf(chat), acceptedNewChats = emptyList())
        }
        assertDisplayed("Created chat")
        onIdle {
            list.value = list.value.copy(threads = listOf(chat.copy(title = "New name")))
        }
        assertDisplayed("New name")
        onIdle {
            list.value = list.value.copy(threads = listOf(chat.copy(hidden = true)))
        }
        assertDisplayed("Missing")
    }

    @Test
    fun inboxKeepsGroupsWhileUnreadFilterFollowsEffectiveMembership() {
        val timestamp = "2026-11-13T00:00:00Z"
        val thread = testConfirmedChat(id = "chat", sortAt = timestamp, pinnedAt = timestamp)
        val state = mutableStateOf(ChatListUiState(threads = listOf(thread)))
        lateinit var renderedGroups: List<ChatListGroup>
        compose.setContent {
            val current = state.value
            val groups =
                rememberChatListGroups(
                    current.threads,
                    current.projects,
                    current.filter,
                    current.unreadChatIds(),
                    emptySet(),
                )
            SideEffect { renderedGroups = groups }
        }

        val inbox = compose.runOnIdle { renderedGroups }
        val unread =
            Indicators(
                mapOf(thread.id to IndicatorsThreadsValue.UNREAD),
                mapOf(thread.id to timestamp),
            )
        val running = Indicators(mapOf(thread.id to IndicatorsThreadsValue.ACTIVE), emptyMap())
        val markRead = mapOf(thread.id to ChatReadIntent(ChatRowAction.MarkRead, timestamp))

        compose.runOnIdle { state.value = state.value.copy(indicators = unread) }
        compose.runOnIdle {
            assertSame(inbox, renderedGroups)
            state.value = state.value.copy(indicators = running, readIntents = markRead)
        }
        compose.runOnIdle {
            assertSame(inbox, renderedGroups)
            state.value = state.value.copy(filter = ChatListFilter.Unread, readIntents = emptyMap())
        }
        compose.runOnIdle { assertTrue(renderedGroups.single().threads.isEmpty()) }
        compose.runOnIdle { state.value = state.value.copy(indicators = unread) }
        compose.runOnIdle {
            assertEquals(listOf(thread), renderedGroups.single().threads)
            state.value = state.value.copy(readIntents = markRead)
        }
        val optimisticGroups = compose.runOnIdle {
            assertTrue(renderedGroups.single().threads.isEmpty())
            renderedGroups
        }
        compose.runOnIdle {
            state.value =
                state.value.copy(
                    indicators = Indicators(emptyMap(), emptyMap()),
                    readIntents = emptyMap(),
                )
        }
        compose.runOnIdle { assertSame(optimisticGroups, renderedGroups) }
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

                val rowA =
                    ConversationMessage(
                        HistoryMessage("a", HISTORY_RUN, HistoryRole.Assistant, blocks("A")),
                    )
                val rowB =
                    ConversationMessage(
                        HistoryMessage("b", HISTORY_RUN, HistoryRole.Assistant, blocks("B")),
                    )
                val arrivalA = ConversationRowArrival(ConversationEntrance.Row, "a")
                val active =
                    ConversationMotion(
                        listOf(
                            ConversationArrivalAnimation(
                                ConversationArrivals(mapOf(rowA.key to arrivalA)),
                                null,
                            ),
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
            assertTrue(
                "Expected animated expand frames to keep invoking beforeResize",
                resizeCalls > afterExpandStart,
            )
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
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            tag("message_earlier-1").assertDoesNotExist()
            compose.runOnIdle { scale.floatValue = 0f }
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            val beforeReducedExpand = resizeCalls
            tag("conversation_reply_summary").performClick()
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            tag("message_earlier-1").assertExists()
            assertEquals(beforeReducedExpand + 1, resizeCalls)

            tag("conversation_reply_summary").performClick()
            repeat(3) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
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
            ConversationMessageRow(
                entry = if (showDevice.value) deviceEntry else plainEntry,
                userActions = userActions,
            )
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

    private fun blocks(value: String) = listOf(HistoryBlock(HistoryBlockKind.Text, value))

    private fun eventId(sequence: Long) =
        "bbbbbbbb-bbbb-4bbb-8bbb-${sequence.toString().padStart(12, '0')}"

    private fun promptEvent(seq: Long, runId: String, text: String) =
        testHistoryEvent(
            id = eventId(seq),
            seq = seq,
            thread = CHAT_PERSONAL,
            type = "input.prompt",
            payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
            run = runId,
        )

    private fun replyEvent(seq: Long, runId: String, text: String) =
        testHistoryEvent(
            id = eventId(seq),
            seq = seq,
            thread = CHAT_PERSONAL,
            type = "output.message",
            payload = """{"content":${Json.encodeToString(text)}}""",
            run = runId,
        )

    private fun completedEvent(seq: Long, runId: String) =
        testHistoryEvent(
            id = eventId(seq),
            seq = seq,
            thread = CHAT_PERSONAL,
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
    Text(
        "${state.isUnread(thread)} ${state.pendingRowActions.size} ${state.markAllReadFailures.size}",
    )
}

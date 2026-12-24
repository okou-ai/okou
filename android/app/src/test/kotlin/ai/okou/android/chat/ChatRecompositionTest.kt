package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ContentComposeFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.LocalActivityDates
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.rememberChatDraftIds
import ai.okou.android.rememberWorkspaceChatNavigation
import ai.okou.android.testConfirmedChat
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ApplicationProvider
import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35])
internal class ChatRecompositionTest : ContentComposeFixture() {

    private val chat = testConfirmedChat(id = CHAT_PERSONAL, title = "Created chat")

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
        compose.runOnIdle {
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
        val listReadOrder = mutableLongStateOf(SavedDraftMarker.currentOrder())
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
        compose.runOnIdle {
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
        compose.runOnIdle {
            list.value = list.value.copy(threads = listOf(chat.copy(title = "New name")))
        }
        assertDisplayed("New name")
        compose.runOnIdle {
            list.value = list.value.copy(threads = listOf(chat.copy(hidden = true)))
        }
        assertDisplayed("Missing")
    }

    @Test
    fun inboxKeepsGroupsWhileUnreadFilterFollowsEffectiveMembership() {
        val timestamp = "2026-11-13T00:00:00Z"
        val thread =
            testConfirmedChat(id = "chat", title = "Chat", sortAt = timestamp, pinnedAt = timestamp)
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

    private fun blocks(value: String) = listOf(HistoryBlock(HistoryBlockKind.Text, value))
}

@Composable
private fun ListFeedback(list: State<ChatListUiState>, thread: String) {
    val state = list.value
    Text(
        "${state.isUnread(thread)} ${state.pendingRowActions.size} ${state.markAllReadFailures.size}",
    )
}

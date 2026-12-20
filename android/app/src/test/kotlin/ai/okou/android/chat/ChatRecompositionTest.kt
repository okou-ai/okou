package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatRecompositionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun streamingAcrossASteerKeepsSettledRowsAndRefreshesEarlierRepliesAndActions() {
        val prompt =
            HistoryMessage(
                "input",
                HISTORY_RUN,
                HistoryRole.User,
                text("Question"),
                modelChange =
                    HistoryModelChange(HistoryModelChangeKind.Model, HistoryModelSelection("auto")),
            )
        val first = HistoryMessage("first", HISTORY_RUN, HistoryRole.Assistant, text("Answer"))
        val steer =
            prompt.copy(
                id = "steer",
                blocks = text("Continue"),
                inputOriginId = "local",
                modelChange = null,
            )
        val queued = HistoryMessage("queued", null, HistoryRole.User, text("Later"), queued = true)
        val history =
            HistoryTranscript(
                listOf(prompt, first, steer, queued),
                HistoryExecution.Running,
                workSteps = 1,
                activeRunId = HISTORY_RUN,
                pendingInputIds = setOf(queued.id),
            )
        val earlier = first.copy(id = "step", streaming = true)
        val latest = first.copy(id = "latest", blocks = text(" "), streaming = true)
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
        val visible = latest.copy(blocks = text(" Started"))
        compose.runOnIdle { output.value = output.value.copy(messages = listOf(earlier, visible)) }
        val before = snapshot()
        val updated = visible.copy(blocks = text(" Started writing"))
        compose.runOnIdle {
            output.value =
                output.value.copy(
                    messages = listOf(earlier.copy(blocks = text("Answer expanded")), updated),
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
        val prompt = HistoryMessage("input", HISTORY_RUN, HistoryRole.User, text("Question"))
        val card = recapHistory(recapEvent(1)).messages.single()
        val live =
            HistoryMessage(
                "reply",
                HISTORY_RUN,
                HistoryRole.Assistant,
                text("Draft"),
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
            val updated = live.copy(blocks = text("Retained $status"))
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
        val saved = live.copy(streaming = false, blocks = text("Saved reply"), sourceSeqId = 2)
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

    private fun text(value: String) = listOf(HistoryBlock(HistoryBlockKind.Text, value))

    @Test
    fun onlyActiveChatIndicatorChangesReachConversation() {
        val list = mutableStateOf(ChatListUiState())
        var compositions = 0
        compose.setContent {
            val row = rememberConversationRow(list, CHAT_PERSONAL).value
            Text(if (row.unread) "Unread" else "Read")
            SideEffect { compositions++ }
        }
        compose.onNodeWithText("Read").assertIsDisplayed()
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
        compose.onNodeWithText("Unread").assertIsDisplayed()
        compose.runOnIdle { assertEquals(before + 1, compositions) }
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
        compose.onNodeWithText("Local draft").assertIsDisplayed()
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
        compose.onNodeWithText("Edited here").assertIsDisplayed()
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
        compose.onNodeWithText("Default").assertIsDisplayed()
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
        compose.onNodeWithText("branch").assertIsDisplayed()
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
        compose.onNodeWithText("false false").assertIsDisplayed()
        val before = compose.runOnIdle { compositions }
        compose.runOnIdle { newest.value = "reply" }
        compose.onNodeWithText("false true").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(before + 1, compositions)
            edge.value = true
        }
        compose.onNodeWithText("true false").assertIsDisplayed()
        compose.runOnIdle { assertEquals(before + 2, compositions) }
    }
}

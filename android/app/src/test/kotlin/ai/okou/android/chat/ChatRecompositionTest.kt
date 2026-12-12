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
                rememberComposerTargetSlice(
                        composer,
                        active,
                        chooseDestination = false,
                        showNewChatModel = false,
                    )
                    .value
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
            val slice =
                rememberComposerTargetSlice(
                        composer,
                        target,
                        chooseDestination = false,
                        showNewChatModel = true,
                    )
                    .value
            Text(slice.newChatModel?.model ?: "Default")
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

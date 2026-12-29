package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.settings.*
import ai.okou.android.share.IncomingShare
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.*
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w1000dp-h800dp", application = ChatListDraftApplication::class)
internal class ChatListDraftRootTest : ChatListRootTestFixture() {
    @Test
    fun openedChatsDraftReadUpdatesTheMarkerBeforeTheListCatchesUp() {
        val webDraft = "Draft saved on Web"
        val events = chatApp.fixture.rowEventTail()
        val app = startList()
        // This chat is working, so its row announces the draft while the spinner keeps the mark.
        val hasDraft = hasRowState("Has draft")
        chatRow().assert(!hasDraft)
        app.fixture.setThreadDraft(CHAT_PERSONAL, webDraft)
        chatRow().performClick().assertIsSelected()
        waitExists(hasTestTag("message_input") and hasSetTextAction() and hasText(webDraft))
        chatRow().assert(hasDraft)

        // A remote deletion can reach the list before the open editor refreshes.
        app.fixture.setThreadDraft(CHAT_PERSONAL, "")
        events += 24L to ChatReplayFixture.event(24, "sort_touched", extra = ",\"hasDraft\":false")
        refreshWorkspaceChats()
        waitList { state -> state.threads.any { it.id == CHAT_PERSONAL && it.hasDraft == false } }
        chatRow().assertIsSelected().assert(!hasDraft)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun incomingSystemShareClosesReplyShareAndOpensTheNewChatDraft() = withShareConversation {
        openReplyShare()
        val sharedText = "Shared to a new chat"
        compose.runOnIdle { chatApp.incomingShares.submit(IncomingShare(text = sharedText)) }
        waitAnyText(sharedText)
        tag("message_input").assertTextContains(sharedText)
        tag("conversation_share_panel").assertDoesNotExist()
        assertNull(readySession().sharing.visit.value)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun missingEmailAppShowsFeedbackInTheOriginatingConversation() {
        val app = chatApp
        app.fixture.historyReply = "Contact [Email support](mailto:support@example.org)."
        startPersonalChat()
        val reply = "Contact Email support."
        waitText(reply)
        withCheckedActivities(app) {
            text(reply).performFirstLinkClick()
            val feedback = conversationFeedback(str(UiR.string.mail_app_unavailable))
            awaitMatch(feedback).assertIsDisplayed()
        }
    }

    private fun withShareConversation(
        precedingPrompts: List<String>? = null,
        block: () -> Unit,
    ) {
        if (precedingPrompts == null) ConversationShareApiFixture(chatApp.fixture)
        else ConversationShareApiFixture(chatApp.fixture, precedingPrompts = precedingPrompts)
        chatApp.responseGate.signalAndAwait { waitAnyText("Personal chat") }
        openPersonalChat()
        waitAnyText(SHARE_ANSWER)
        waitAnyText("Keep this draft")
        block()
    }

    private fun openReplyShare() {
        desc("Share reply").clickAndExpect { waitAnyText("Who can view") }
    }
}

private fun hasRowState(state: String) =
    SemanticsMatcher("Row state $state") {
        it.config.getOrNull(SemanticsProperties.StateDescription)?.split(", ")?.contains(state) ==
            true
    }

package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.settings.*
import ai.okou.android.share.IncomingShare
import android.os.Looper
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

private fun SemanticsNodeInteraction.stateDescription() =
    fetchSemanticsNode().config[SemanticsProperties.StateDescription]

@Config(qualifiers = "en-rUS-w1000dp-h800dp", application = ChatListDraftApplication::class)
internal class ChatListDraftRootTest : ChatListRootTestFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideSingleLineComposerMatchesTheFloatingActionHeightAndBottom() {
        startList()
        val newChat = node(hasText("New Message") and hasClickAction())
        val composer = unmergedTag("chat_input_card")
        val editor = hasTestTag("message_input") and hasSetTextAction()
        fun assertAligned(singleLine: Boolean = true) {
            waitExists(editor)
            val action = newChat.displayedBounds()
            val card = composer.displayedBounds()
            // The bar's New Message capsule and the single-line composer share the 48 dp target.
            assertEquals(48.dp, action.bottom - action.top)
            if (singleLine) assertEquals(action.top, card.top)
            assertEquals(action.bottom, card.bottom)
        }
        assertAligned()
        chatRow().performClick().assertIsSelected()
        assertAligned()
        // Typing opens the composer upward by design; it stays on the bar's bottom edge.
        node(editor).performTextInput("Draft")
        assertAligned(singleLine = false)
    }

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

    // Row geometry needs real font metrics.
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun draftMarkerAppearsBesideTheTitleAndKeepsTheActivityState() {
        val app = chatApp
        app.fixture.setThreadDraft(CHAT_PERSONAL, "Existing draft")
        app.fixture.setInitialEvents(
            listOf(
                chatEventWire(),
                chatEventWire(
                    "77777777-7777-4777-8777-777777777777",
                    23,
                    kind = "sort_touched",
                    extra = ",\"hasDraft\":true",
                ),
            ),
        )
        val inRow = inTag("chat_$CHAT_PERSONAL")
        val row = chatRow()
        val title = unmergedNode(hasText("Personal chat") and inRow)
        val glyph = unmergedNode(hasTestTag("chat_draft_icon") and inRow)
        startList()
        val rowBounds = row.bounds()
        row.performClick().assertIsSelected()
        // The iOS sidebar row: 48 dp tall, the title past the 12 dp inset, the 22 dp status
        // column and its 10 dp gap. The trailing column draws one mark: this working chat keeps
        // its spinner over the draft's pencil, and the row announces both.
        assertEquals(48.dp, rowBounds.bottom - rowBounds.top)
        assertEquals(44.dp, title.bounds().left - rowBounds.left)
        glyph.assertDoesNotExist()
        assertEquals(rowBounds, row.bounds())
        assertEquals("Active, Has draft", row.stateDescription())
        val editor = messageInput()
        waitExists(hasTestTag("message_input") and hasSetTextAction())
        editor.performTextInput("A local draft")
        editor.performTextReplacement("")
        assertEquals(44.dp, title.bounds().left - rowBounds.left)
        assertEquals("Active", row.stateDescription())
        editor.performTextInput("A local draft")
        row.assert(hasRowState("Has draft"))
        glyph.assertDoesNotExist()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun notificationForOpenChatExitsShareSelectionAndRevealsTheRun() {
        val olderPrompt = "The notification target"
        val precedingPrompts = listOf(olderPrompt) + List(16) { "Later prompt ${it + 1}" }
        withShareConversation(precedingPrompts = precedingPrompts) {
            val chatActions = desc("Chat actions").requestFocusAndAssert()
            openShareSelection()
            desc("Close").assertIsFocused()
            text(olderPrompt).assertDoesNotExist()
            tapNotification(CHAT_PERSONAL)
            awaitRunAnchor()
            assertDisplayedWithout(text(olderPrompt), text("0 selected"))
            assertDisplayed("Keep this draft")
            chatActions.assertIsNotFocused()
            assertNull(readySession().sharing.visit.value)
        }
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun notificationForOpenChatClosesReplyShareWithoutReturningFocus() = withShareConversation {
        val shareReply = desc("Share reply").requestFocusAndAssert()
        openReplyShare()
        text("Anyone with the link").assertIsFocused()
        tapNotification(CHAT_PERSONAL)
        awaitRunAnchor()
        tag("conversation_share_panel").assertDoesNotExist()
        assertDisplayed("Keep this draft")
        shareReply.assertIsNotFocused()
        assertNull(readySession().sharing.visit.value)
        openReplyShare()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun openingReplyShareDuringNotificationLookupKeepsTheCurrentChat() = withShareConversation {
        val destination = "aac21e05-9fce-4846-b127-bdcc18000001"
        withGate { lookup ->
            val events = chatApp.fixture.rowEventTail { lookup.hold() }
            events +=
                24L to
                    chatEventWire(
                        "aac21e05-9fce-4846-b127-bdcc18000002",
                        24,
                        destination,
                        title = "Notification destination",
                    )
            tapNotification(destination)
            waitStarted(lookup, 5_000)
            assertEquals(destination, chatApp.notificationTaps.pending.value?.threadId)
            openReplyShare()
            lookup.release.countDown()
            waitFor(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                readySession().chats.uiState.value.threads.any { it.id == destination }
            }
            assertDisplayed(tag("conversation_share_panel"), text("Personal chat"))
            assertEquals(CHAT_PERSONAL, readySession().sharing.visit.value?.threadId)
            assertNull(chatApp.notificationTaps.pending.value)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun notificationForAnotherChatExitsShareSelection() = withShareConversation {
        openShareSelection()
        tapNotification(CHAT_IN_PROJECT)
        awaitRunAnchor()
        assertDisplayedWithout("Project chat", "0 selected")
        assertNull(readySession().sharing.visit.value)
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

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun missingBrowserLeavesTheWalletCardInPlaceAndShowsConversationFeedback() {
        val app = chatApp
        app.fixture.historyReply =
            "https://hooks.stripe.com/3d_secure_2/hosted/example?signature=a_"
        startPersonalChat()
        val label = str(R.string.handoff_wallet_open_link)
        waitText(label)
        val card = tag("conversation_handoff")
        val cardHeight = card.bounds().height
        card.performClick()
        val button = hasText(label) and hasClickAction() and hasAnyAncestor(isDialog())
        waitExists(button)
        val feedback = conversationFeedback(str(UiR.string.browser_unavailable))
        val android = shadowOf(app)
        android.checkActivities(true)
        try {
            node(button).clickAndExpect { awaitMatch(feedback).assertIsDisplayed() }
            assertEquals(cardHeight, card.bounds().height)
        } finally {
            android.checkActivities(false)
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

    private fun openShareSelection() {
        openChatAction("Share chat")
        waitAnyText("0 selected")
    }

    private fun openReplyShare() {
        desc("Share reply").clickAndExpect { waitAnyText("Who can view") }
    }

    private fun tapNotification(threadId: String): Unit = onIdle {
        chatApp.submitTestNotification(threadId, "share-routing-notification")
    }

    private fun awaitRunAnchor() {
        awaitTagNode("conversation_find_hit", 5_000).assertIsDisplayed()
    }
}

private fun hasRowState(state: String) =
    SemanticsMatcher("Row state $state") {
        it.config.getOrNull(SemanticsProperties.StateDescription)?.split(", ")?.contains(state) ==
            true
    }

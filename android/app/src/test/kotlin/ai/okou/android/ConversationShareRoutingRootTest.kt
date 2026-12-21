package ai.okou.android

import ai.okou.android.push.NotificationDestination
import ai.okou.android.share.IncomingShare
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ChatListDraftApplication::class,
)
internal class ConversationShareRoutingRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun notificationForOpenChatExitsShareSelectionAndRevealsTheRun() {
        val olderPrompt = "The notification target"
        withConversation(
            precedingPrompts = listOf(olderPrompt) + List(16) { "Later prompt ${it + 1}" },
            keyboard = true,
        ) {
            val chatActions = compose.onNodeWithContentDescription("Chat actions")
            chatActions.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            openShareSelection()
            compose.onNodeWithContentDescription("Close").assertIsFocused()
            compose.onNodeWithText(olderPrompt).assertDoesNotExist()

            tapNotification(CHAT_PERSONAL)

            awaitRunAnchor()
            compose.onNodeWithText(olderPrompt).assertIsDisplayed()
            compose.onNodeWithText("Selected: 0").assertDoesNotExist()
            compose.onNodeWithText("Keep this draft").assertIsDisplayed()
            chatActions.assertIsNotFocused()
            assertNull(ready.chats.shareVisit.value)
        }
    }

    @Test
    fun notificationForOpenChatClosesReplyShareWithoutReturningFocus() =
        withConversation(keyboard = true) {
            val shareReply = compose.onNodeWithContentDescription("Share reply")
            shareReply.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            openReplyShare()
            compose.onNodeWithText("Only me").assertIsFocused()

            tapNotification(CHAT_PERSONAL)

            awaitRunAnchor()
            compose.onNodeWithTag("conversation_share_panel").assertDoesNotExist()
            compose.onNodeWithText("Keep this draft").assertIsDisplayed()
            shareReply.assertIsNotFocused()
            assertNull(ready.chats.shareVisit.value)
            openReplyShare()
        }

    @Test
    fun openingReplyShareDuringNotificationLookupKeepsTheCurrentChat() = withConversation {
        val destination = "aac21e05-9fce-4846-b127-bdcc18000001"
        val started = CountDownLatch(1)
        val resolve = CountDownLatch(1)
        val events =
            app.fixture.rowEventTail {
                started.countDown()
                resolve.await()
            }
        events +=
            24L to
                chatEventWire(
                    id = "aac21e05-9fce-4846-b127-bdcc18000002",
                    seq = 24,
                    thread = destination,
                    title = "Notification destination",
                )
        releaseLatches(resolve) {
            tapNotification(destination)
            compose.waitUntil(5_000) { started.count == 0L }
            assertEquals(destination, app.notificationTaps.pending.value?.threadId)

            openReplyShare()
            resolve.countDown()
            waitUntilMainIdle(5_000) {
                ready.chats.uiState.value.threads.any { it.id == destination }
            }

            compose.onNodeWithTag("conversation_share_panel").assertIsDisplayed()
            compose.onNodeWithText("Personal chat").assertIsDisplayed()
            assertEquals(CHAT_PERSONAL, ready.chats.shareVisit.value?.threadId)
            assertNull(app.notificationTaps.pending.value)
        }
    }

    @Test
    fun notificationForAnotherChatExitsShareSelection() = withConversation {
        openShareSelection()

        tapNotification(CHAT_IN_PROJECT)

        awaitRunAnchor()
        compose.onNodeWithText("Project chat").assertIsDisplayed()
        compose.onNodeWithText("Selected: 0").assertDoesNotExist()
        assertNull(ready.chats.shareVisit.value)
    }

    @Test
    fun incomingSystemShareClosesReplyShareAndOpensTheNewChatDraft() = withConversation {
        openReplyShare()

        val sharedText = "Shared to a new chat"
        compose.runOnIdle { app.incomingShares.submit(IncomingShare(text = sharedText)) }

        awaitText(sharedText)
        compose.onNodeWithTag("message_input").assertTextContains(sharedText)
        compose.onNodeWithTag("conversation_share_panel").assertDoesNotExist()
        assertNull(ready.chats.shareVisit.value)
    }

    private fun withConversation(
        precedingPrompts: List<String>? = null,
        keyboard: Boolean = false,
        block: () -> Unit,
    ) {
        if (precedingPrompts == null) ConversationShareApiFixture(app.fixture)
        else ConversationShareApiFixture(app.fixture, precedingPrompts = precedingPrompts)
        val openAndRun = {
            app.responseGate.countDown()
            awaitText("Personal chat")
            compose.onNodeWithText("Personal chat").performClick()
            awaitText(SHARE_ANSWER)
            awaitText("Keep this draft")
            block()
        }
        if (keyboard) compose.withKeyboardInput(recreate = true, block = openAndRun)
        else openAndRun()
    }

    private fun openShareSelection() {
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Share conversation").performClick()
        awaitText("Selected: 0")
    }

    private fun openReplyShare() {
        compose.onNodeWithContentDescription("Share reply").performClick()
        awaitText("Who can view")
    }

    private fun tapNotification(threadId: String) {
        compose.runOnIdle {
            app.notificationTaps.submit(
                NotificationDestination(
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = threadId,
                    runId = HISTORY_RUN,
                    notificationId = "share-routing-notification",
                ),
            )
        }
    }

    private fun awaitRunAnchor() {
        val anchor = hasTestTag("conversation_find_hit")
        compose.waitUntilExactlyOneExists(anchor, 5_000)
        compose.onNode(anchor).assertIsDisplayed()
    }
}

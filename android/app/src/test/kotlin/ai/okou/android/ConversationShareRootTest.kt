package ai.okou.android

import ai.okou.android.api.generated.CreateConversationShareRequestAudience
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequestAudience
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
internal class ConversationShareRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun shareReplyUsesTheSamePreviewAndReturnsToTheOriginalChat() {
        val sharing = ConversationShareApiFixture(app.fixture)
        openConversation()
        val reply = compose.onNodeWithText(SHARE_ANSWER)
        val bounds = reply.getUnclippedBoundsInRoot()
        compose.onNodeWithContentDescription("Share reply").performClick()
        awaitText("Only you can open this link.")
        compose.onNodeWithText("Select all").assertDoesNotExist()
        compose.onNodeWithText("Create link").performClick()
        awaitText("Link created")
        val created = sharing.creates.single()
        assertEquals(listOf(SHARE_QUESTION_ID, SHARE_ANSWER_ID), created.eventIds)
        assertEquals(CreateConversationShareRequestAudience.PRIVATE, created.audience)
        compose.onNodeWithText("Done").performClick()
        awaitText("Keep this draft")
        assertEquals(bounds, reply.getUnclippedBoundsInRoot())

        startShareSelection()
        compose.onNodeWithContentDescription("Share reply").assertDoesNotExist()
        compose.onNodeWithContentDescription("Copy reply").assertDoesNotExist()
    }

    @Test
    fun createsAReviewedLinkEditsAccessAndReturnsToTheDraft() {
        val sharing = ConversationShareApiFixture(app.fixture)
        openShareSelection()
        val title = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Share conversation").performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(title))
        }
        assertEquals(OkouTypography.titleLarge.fontSize, title.single().layoutInput.style.fontSize)
        compose.onNodeWithTag("conversation_share_preview").assertIsNotEnabled()
        compose.onNodeWithTag("conversation_share_choice_$SHARE_QUESTION_ID").performClick()
        awaitText("Selected: 1")
        compose.onNodeWithText("Select all").performClick()
        awaitText("Selected: 2")
        compose.onNodeWithTag("conversation_share_preview").performClick()
        awaitText("Only you can open this link.")
        compose.onNodeWithText("Create link").performClick()
        awaitText("Link created")
        compose.onNodeWithText("Current access · Only me").assertIsDisplayed()
        val created = sharing.creates.single()
        assertEquals(listOf(SHARE_QUESTION_ID, SHARE_ANSWER_ID), created.eventIds)
        assertEquals(CreateConversationShareRequestAudience.PRIVATE, created.audience)
        assertTrue(sharing.visibilityReads.isEmpty())

        compose.onNodeWithText("Manage access").performScrollTo().performClick()
        awaitText("Who can view")
        compose.onNodeWithText("Workspace members").performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()
        awaitText("Current access · Workspace members")
        assertEquals(
            UpdateConversationShareVisibilityRequestAudience.ORGANIZATION,
            sharing.edits.single().audience,
        )
        compose.onNodeWithText("Done").performClick()
        awaitText("Keep this draft")
        compose.onNodeWithContentDescription("Chat actions").assertIsDisplayed()
        assertEquals(1, sharing.creates.size)
    }

    @Test
    fun createLinkChecksTheOriginalIdWhenTheReceiptWasLost() {
        val sharing = ConversationShareApiFixture(app.fixture)
        sharing.createStatus = 503
        sharing.linkAvailable = false
        openShareSelection()
        compose.onNodeWithText("Select all").performClick()
        compose.onNodeWithTag("conversation_share_preview").performClick()
        compose.onNodeWithText("Create link").performClick()
        awaitText("Couldn’t confirm link creation. Use Create link to check the original request.")
        compose.onNodeWithText("Try again").assertDoesNotExist()

        sharing.linkAvailable = true
        compose.onNodeWithText("Create link").performClick()
        awaitText("Link created")
        assertEquals(listOf(sharing.creates.single().id), sharing.visibilityReads.toList())
    }

    @Test
    fun aDeletedLinkClearsLinkActionsAndKeepsTheChatDraftAvailable() {
        val sharing = ConversationShareApiFixture(app.fixture)
        openShareSelection()
        compose.onNodeWithText("Select all").performClick()
        compose.onNodeWithTag("conversation_share_preview").performClick()
        compose.onNodeWithText("Create link").performClick()
        awaitText("Link created")
        compose.onNodeWithText("Manage access").performScrollTo().performClick()
        sharing.linkAvailable = false
        compose.onNodeWithText("Workspace members").performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()

        awaitText("Link access is unavailable.")
        compose.onNodeWithText("Copy link").assertDoesNotExist()
        compose.onNodeWithText("Done").performClick()
        awaitText("Keep this draft")
        compose.onNodeWithContentDescription("Chat actions").assertIsDisplayed()
        assertTrue(sharing.edits.isEmpty())
    }

    private fun openShareSelection() {
        openConversation()
        startShareSelection()
    }

    private fun openConversation() {
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText(SHARE_ANSWER, partial = true)
        awaitText("Keep this draft")
    }

    private fun startShareSelection() {
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Share conversation").performClick()
        awaitText("Selected: 0")
    }
}

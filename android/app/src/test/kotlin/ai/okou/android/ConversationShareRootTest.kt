package ai.okou.android

import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import ai.okou.android.feature.conversation.R as ConversationR
import android.content.ClipData
import androidx.compose.ui.test.*
import java.util.concurrent.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h780dp", application = ChatListDraftApplication::class)
internal class ConversationShareRootTest : ConversationShareRootTestFixture() {
    @Test
    fun backFromShareSelectionClosesTheSelectionOnRelease() {
        startSelection()
        val selection = text("0 selected").assertIsDisplayed()
        val bounds = selection.bounds()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, selection.bounds())
        back.commit()
        assertMissingThenDisplayed(selection, tag("conversation"))
    }

    @Test
    fun copyingAConversationLinkLeavesConfirmationToTheSystem() {
        val sharing = openReplyLink()
        val url = conversationShareUrl(checkNotNull(sharing.creates.single().id)).toString()
        val clipboard = testClipboard()
        onIdle { clipboard.setPrimaryClip(ClipData.newPlainText(null, "previous")) }
        panelAction("Copy link").performScrollTo().performClick()
        text("Couldn’t copy link.").assertDoesNotExist()
        assertEquals(url, clipboardText(clipboard))
        text("Link copied").assertDoesNotExist()
    }

    @Test
    fun sharingShowsScopeAndVisibleContentWithUnsupportedNotes() {
        val sharing = ConversationShareApiFixture(app.fixture)
        val path = "Reports/artifacts/ab12cd34ef.pdf"
        val part =
            """{"type":"workspace_file","workspaceId":"$CHAT_PERSONAL","entryKind":"file","path":"$path"}"""
        val skill =
            """{"type":"workspace_skill","workspaceId":"$CHAT_PERSONAL","scope":"workspace","path":"internal/SKILL.md","name":"review"}"""
        val feedback =
            """{"type":"feedback","quote":"Next steps","note":[{"type":"text","text":"Use "},$skill,{"type":"future","data":"hidden"}]}"""
        val payload = """{"userMessage":{"version":1,"parts":[$part,$feedback]}}"""
        app.fixture.setChatHistory(
            promptPayloadWire(SHARE_QUESTION_ID, 1, payload),
            replyEventWire(SHARE_ANSWER_ID, 2, SHARE_ANSWER),
            completedEventWire(HISTORY_LAST_EVENT, 3),
        )
        openConversation()
        assertShown("File @$path", "Use Skill /review")
        desc("Share reply").clickAndExpect { awaitText("Who can view") }
        text("Anyone with the link").assertIsSelected()
        assertPreviewMessages(
            app.getString(ConversationR.string.conversation_share_snapshot_hint),
            "File @$path",
            "Use Skill /review",
        )
        listOf("internal/SKILL.md", "hidden").forEach {
            partialText(it).assertDoesNotExist()
        }
        panelBack().performClick()
        startShareSelection()
        text("Select all").performClick()
        tag("conversation_share_choice_$SHARE_QUESTION_ID").performClick()
        assertTrue(sharing.creates.isEmpty())
    }
}

@Config(qualifiers = "en-rUS-w412dp-h780dp", application = ChatListDraftApplication::class)
internal class ConversationShareLinkTest : ConversationShareRootTestFixture() {
    @Test
    fun createsALinkFromTheSelectionEditsAccessAndReturnsToTheDraft() {
        val sharing = startSelection()
        val create = tag("conversation_share_create").assertIsNotEnabled()
        text("Only selected messages are included").assertIsDisplayed()
        tag("conversation_share_choice_$SHARE_QUESTION_ID").performClick().assertIsOn()
        awaitText("1 selected")
        // The audience stands beside the button that makes the link.
        val audience = tag("conversation_share_audience").assertTextEquals("Anyone with the link")
        clickThrough(audience, text("Only me"))
        audience.assertTextEquals("Only me")
        clickBeforeNextFrame(text("Select all"), create)
        awaitText("2 selected")
        assertTrue(sharing.creates.isEmpty())
        create.assertIsEnabled().clickAndExpect { awaitText("Link created") }
        val created = sharing.creates.single()
        val url = conversationShareUrl(checkNotNull(created.id)).toString()
        assertShown(url)
        linkAccess("Only me").assertIsDisplayed()
        assertMissing("Share link")
        assertEquals(listOf(SHARE_QUESTION_ID, SHARE_ANSWER_ID), created.eventIds)
        assertEquals(CreateConversationShareRequestAudience.PRIVATE, created.audience)
        assertTrue(sharing.visibilityReads.isEmpty())
        openAccess()
        assertScopeDescriptions()
        assertDisplayed("Current access · Only me")
        scrollClick("People in this workspace")
        val finishSave = CountDownLatch(1)
        interceptSharedThreadPut { req, respond ->
            check(finishSave.await(15, TimeUnit.SECONDS))
            respond(req)
        }
        releaseLatches(finishSave) {
            val action = panelAction("Save")
            val bounds = action.bounds()
            action.clickAndExpect { awaitText("Saving…") }
            assertEquals(bounds, panelAction("Saving…").assertIsNotEnabled().bounds())
            assertDisplayed("Current access · Only me")
        }
        awaitText("Link created")
        linkAccess("People in this workspace · Workspace A").assertIsDisplayed()
        assertShown(url, "Share link")
        val actualAudience = sharing.edits.single().audience
        assertEquals(UpdateConversationShareVisibilityRequestAudience.ORGANIZATION, actualAudience)
        closeToDraft()
        desc("Chat actions").assertIsDisplayed()
        assertEquals(1, sharing.creates.size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h460dp", fontScale = 2f)
    fun largeTextPreviewKeepsTheMessagesScrollableAndCreateLinkReachable() {
        ConversationShareApiFixture(app.fixture)
        openReplyPreview()
        unmergedText("Anyone with this link can open it.").assertIsDisplayed()
        assertPreviewMessages(SHARE_ANSWER)
        panelAction("Create link").assertDisplayedAndClick()
        awaitText("Link created")
        tag("conversation_share_review_content").assertDoesNotExist()
        panelAction("Done").assertIsDisplayed()
    }

    @Test
    fun createLinkChecksTheOriginalIdWhenTheReceiptWasLost() {
        val sharing =
            ConversationShareApiFixture(app.fixture).apply {
                createStatus = 503
                linkAvailable = false
            }
        openShareSelection(selectAll = true)
        tag("conversation_share_create").performClick()
        awaitText("Couldn’t confirm link creation. Use Create link to check the original request.")
        // The original request keeps its messages, so the selection can no longer change.
        tag("conversation_share_choice_$SHARE_QUESTION_ID").performClick().assertIsOn()
        sharing.linkAvailable = true
        createAndAwaitLink()
        assertEquals(listOf(sharing.creates.single().id), sharing.visibilityReads.toList())
    }

    @Test
    fun lostAccessReceiptWithholdsLinkActionsUntilSaveConfirmsTheSameLink() {
        val sharing = ConversationShareApiFixture(app.fixture)
        interceptSharedThreadPut { req, respond ->
            val _ = respond(req)
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        openReplyLink(sharing, "Only me")
        openAccess()
        scrollClick("Anyone with the link")
        panelAction("Save").clickAndExpect { awaitText("Couldn’t confirm access.") }
        text("Anyone with the link").assertIsSelected()
        assertMissing("Current access · Only me")
        panelBack().clickAndExpect { awaitText("Link created") }
        assertDisplayedWithout("Last confirmed access · Only me", "Copy link", "Share link")
        openAccess()
        text("Anyone with the link").assertIsSelected()
        panelAction("Save").clickAndExpect { awaitText("Link created") }
        linkAccess("Anyone with the link").assertIsDisplayed()
        assertShown("Copy link", "Share link")
        assertEachCount(1, sharing.edits.size, sharing.creates.size)
    }

    @Test
    fun rejectedRetryRestoresCopyForTheOriginalPrivateLink() {
        val sharing = openReplyLink(audience = "Only me")
        val id = checkNotNull(sharing.creates.single().id)
        val responses = ConcurrentLinkedQueue(listOf(500, 400))
        interceptSharedThreadPut { _, _ -> httpStatusResponse(responses.remove()) }
        openAccess()
        scrollClick("Anyone with the link")
        panelAction("Save").clickAndExpect { awaitText("Last confirmed access · Only me") }
        panelAction("Save").clickAndExpect { awaitText("Current access · Only me") }
        text("Anyone with the link").assertIsSelected()
        panelAction("Save").assertIsEnabled()
        panelBack().clickAndExpect { awaitText("Link created") }
        linkAccess("Only me").assertIsDisplayed()
        assertShown(conversationShareUrl(id).toString(), "Copy link")
        assertMissing("Share link")
        assertEquals(listOf(id, id), sharing.visibilityReads.toList())
    }

    @Test
    fun aDeletedLinkClearsLinkActionsAndKeepsTheChatDraftAvailable() {
        val sharing = startSelection(selectAll = true)
        tag("conversation_share_create").clickAndExpect { awaitText("Link created") }
        openAccess()
        sharing.linkAvailable = false
        scrollClick("People in this workspace")
        text("Save").clickAndExpect { awaitText("Link access is unavailable.") }
        assertMissing("Copy link")
        closeToDraft()
        desc("Chat actions").assertIsDisplayed()
        assertTrue(sharing.edits.isEmpty())
    }
}

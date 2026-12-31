package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.feature.settings.R as SettingsR
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PrimaryPredictiveBackRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun recreatedSettingsDetailPopsToLicensesThenSettingsAndWorkspace() {
        startOnList()
        compose.openChatListSettings()
        compose.settingsRow("Open source licenses").performClick()
        val searchLabel = str(SettingsR.string.settings_licenses_search)
        val search = desc(searchLabel)
        waitMainNode(hasContentDescription(searchLabel) and isEnabled())
        search.performTextReplacement("com.google.accompanist:accompanist-drawablepainter")
        text("Accompanist Drawable Painter library").performClick()
        assertDisplayed("License text")

        recreate()
        awaitText("License text")
        val back = PredictiveBackGesture(compose)
        back.dragCommit()
        search.assertTextContains("com.google.accompanist:accompanist-drawablepainter")
        back.dragCommit()
        val licenses = text("Open source licenses").assertIsDisplayed()
        val top = licenses.bounds().top
        back.dragCommit()
        tag("chat_list").assertIsDisplayed()
        compose.openChatListSettings()
        assertEquals(top, licenses.assertIsDisplayed().bounds().top)
    }

    @Test
    fun revokedSourceThreadFailsClosedWithoutPreviewingHiddenUnderlay() {
        val readbackGate = LatchGate()
        val events = app.fixture.rowEventTail { readbackGate.hold(10) }
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (
                request.method == "DELETE" &&
                    request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL"
            ) {
                events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "deleted"))
                MockResponse().setResponseCode(204)
            } else respond(request)
        }
        openLinkedPeerChat()
        val conversation = tag("conversation")
        releaseLatches(readbackGate.release) {
            onIdle { assertTrue(ready.chats.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete)) }
            // The row is hidden optimistically. Commit Back during the confirmation read.
            waitMainIdle("Delete readback started", 10_000) { readbackGate.started.count == 0L }

            val bounds = conversation.displayedBounds()
            val source = text("Project update", substring = true, useUnmergedTree = true)
            val back = PredictiveBackGesture(compose)
            back.start()
            assertEquals(bounds, conversation.bounds())
            source.assertDoesNotExist()
            back.commit()
            source.assertDoesNotExist()
        }

        // The missing-source fallback can return to the list once the readback completes.
        val list = tag("chat_list")
        waitMainIdle("Chat list displayed after Back", 10_000) { list.isDisplayed() }
        list.assertIsDisplayed()
        assertMissing(conversation, tag("chat_$CHAT_PERSONAL"))
    }

    @Test
    fun recreatedLinkedChatStillPreviewsSourceConversationAndCommits() {
        openLinkedPeerChat()

        recreate()
        awaitText("Peer transcript")
        val conversation = tag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.previewReadOnlyUnderlay(conversation, "Project update")
        back.commit()
        awaitText("Project update", partial = true)
    }

    private fun PredictiveBackGesture.drag() = start(progress = 0.62f)

    private fun PredictiveBackGesture.dragCommit() {
        drag()
        commit()
    }

    private fun setPeerHistory(content: String) =
        app.fixture.setChatHistory(
            replyEventWire(text = content, thread = CHAT_IN_PROJECT),
            thread = CHAT_IN_PROJECT,
        )

    private fun openLinkedPeerChat(
        linkLabel: String = "Project update",
        peerContent: String = "Peer transcript",
        expectedPeerText: String = peerContent,
        expectedPartial: Boolean = false,
    ) {
        app.fixture.historyReply = "[$linkLabel](/chats/$CHAT_IN_PROJECT)"
        setPeerHistory(peerContent)
        app.responseGate.countDown()
        awaitAnyMatch(hasText("Personal chat")).performClick()
        awaitText(linkLabel, partial = true)
        partialText(linkLabel).performFirstLinkClick()
        awaitText(expectedPeerText, partial = expectedPartial)
    }

    private fun PredictiveBackGesture.previewReadOnlyUnderlay(
        conversation: SemanticsNodeInteraction,
        label: String,
    ): SemanticsNodeInteraction {
        val underlay = text(label, substring = true, useUnmergedTree = true)
        assertSlides(conversation)
        underlay.assertExists()
        partialText(label).assertDoesNotExist()
        return underlay
    }
}

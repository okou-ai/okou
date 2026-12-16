package ai.okou.android

import ai.okou.android.chat.ChatRowAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class CrossThreadPredictiveBackRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun resourcesDocumentToLinkedChatPreviewsReadOnlyResourcesAndCommits() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        installSourceAndPeerThreads(fixture.sourceTitle)
        val respond = app.fixture.commandResponse
        val sourceReads = CopyOnWriteArrayList<String>()
        app.fixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            if (path == "/artifact-bytes/summary") {
                sourceReads.add(path)
                MockResponse().setBody("[Peer chat](/chats/$CHAT_IN_PROJECT)")
            } else {
                if (path != null && path.startsWith("/api/artifacts")) {
                    sourceReads.add(path)
                }
                respond(request)
            }
        }
        app.fixture.beforeHistoryResponse = { request ->
            val path = checkNotNull(request.requestUrl).encodedPath
            if (path.startsWith("/api/chat-threads/$CHAT_PERSONAL")) sourceReads.add(path)
        }
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                historyEventWire(
                    thread = CHAT_IN_PROJECT,
                    payload = """{"content":"Peer transcript"}""",
                ),
            ),
        )
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitText("Peer chat", partial = true)

        compose.onNodeWithText("Peer chat", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")
        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val before = sourceReads.toList()
        assertTrue(before.isNotEmpty())

        val back = PredictiveBackGesture(compose)
        val underlay = compose.onNodeWithText("Peer chat", substring = true, useUnmergedTree = true)
        back.assertShrinks(conversation)
        underlay.assertExists()
        compose.onNodeWithText("Peer chat", substring = true).assertDoesNotExist()
        back.cancel()
        underlay.assertDoesNotExist()
        assertEquals(before, sourceReads.toList())
        compose.onNodeWithText("Peer transcript").assertIsDisplayed()

        back.assertShrinks(conversation)
        underlay.assertExists()
        back.commit()
        awaitText("Peer chat", partial = true)
        conversation.assertDoesNotExist()
    }

    @Test
    fun inlineArtifactToLinkedChatPreviewsReadOnlyInlineArtifactAndCommits() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        installSourceAndPeerThreads(fixture.sourceTitle)
        fixture.installInlineHistory()
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                MockResponse().setBody("[Peer chat](/chats/$CHAT_IN_PROJECT)")
            } else respond(request)
        }
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                historyEventWire(
                    thread = CHAT_IN_PROJECT,
                    payload = """{"content":"Peer transcript"}""",
                ),
            ),
        )
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        compose.onNodeWithText(fixture.sourceTitle).performClick()
        awaitText(fixture.summary.title)
        compose.onNode(hasText(fixture.summary.title) and hasClickAction()).performClick()
        awaitText("Peer chat", partial = true)

        compose.onNodeWithText("Peer chat", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")
        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        val underlay = compose.onNodeWithText("Peer chat", substring = true, useUnmergedTree = true)
        back.assertShrinks(conversation)
        underlay.assertExists()
        compose.onNodeWithText("Peer chat", substring = true).assertDoesNotExist()
        back.cancel()
        underlay.assertDoesNotExist()
        compose.onNodeWithText("Peer transcript").assertIsDisplayed()

        back.assertShrinks(conversation)
        underlay.assertExists()
        back.commit()
        awaitText("Peer chat", partial = true)
        compose.onNodeWithTag("artifact_preview_surface").assertIsDisplayed()
    }

    @Test
    fun cyclicLinkedChatsDeduplicateBackStackAndPreviewPreviousThread() {
        app.fixture.historyReply = "[Peer chat](/chats/$CHAT_IN_PROJECT)"
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                historyEventWire(
                    thread = CHAT_IN_PROJECT,
                    payload = """{"content":"[Back to personal](/chats/$CHAT_PERSONAL)"}""",
                ),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Peer chat", partial = true)

        compose.onNodeWithText("Peer chat", substring = true).performFirstLinkClick()
        awaitText("Back to personal", partial = true)
        compose.onNodeWithText("Back to personal", substring = true).performFirstLinkClick()
        awaitText("Peer chat", partial = true)

        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        val peerUnderlay =
            compose.onNodeWithText("Back to personal", substring = true, useUnmergedTree = true)
        back.assertShrinks(conversation)
        peerUnderlay.assertExists()
        compose.onNodeWithText("Back to personal", substring = true).assertDoesNotExist()
        back.commit()
        awaitText("Back to personal", partial = true)

        val personalUnderlay =
            compose.onNodeWithText("Peer chat", substring = true, useUnmergedTree = true)
        back.assertShrinks(conversation)
        personalUnderlay.assertExists()
        compose.onNodeWithText("Peer chat", substring = true).assertDoesNotExist()
        back.commit()
        awaitText("Peer chat", partial = true)
    }

    @Test
    fun revokedSourceThreadFailsClosedWithoutPreviewingHiddenUnderlay() {
        val readbackStarted = CountDownLatch(1)
        val releaseReadback = CountDownLatch(1)
        val events =
            app.fixture.rowEventTail {
                readbackStarted.countDown()
                check(releaseReadback.await(10, TimeUnit.SECONDS))
            }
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
        app.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                historyEventWire(
                    thread = CHAT_IN_PROJECT,
                    payload = """{"content":"Peer transcript"}""",
                ),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Project update", partial = true)

        compose.onNodeWithText("Project update", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")
        val conversation = compose.onNodeWithTag("conversation")
        val list = compose.onNodeWithTag("chat_list")
        val source =
            compose.onNodeWithText("Project update", substring = true, useUnmergedTree = true)
        fun reportDestination(stage: String) {
            fun bounds(tag: String) =
                compose.onAllNodesWithTag(tag).fetchSemanticsNodes().map { it.boundsInRoot }
            val missing = compose.onNodeWithText(app.getString(R.string.history_missing))
            println(
                "Revoked source $stage phase=${ready.chats.uiState.value.listPhase} " +
                    "conversation=${bounds("conversation")} displayed=${conversation.isDisplayed()} " +
                    "missing=${missing.isDisplayed()} " +
                    "list=${bounds("chat_list")} displayed=${list.isDisplayed()}",
            )
        }
        try {
            compose.runOnIdle {
                assertTrue(ready.chats.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete))
            }
            // The row is hidden optimistically. Commit Back during the confirmation read.
            waitUntilMainIdle("Delete readback started", 10_000) { readbackStarted.count == 0L }

            val bounds = conversation.assertIsDisplayed().getUnclippedBoundsInRoot()
            val back = PredictiveBackGesture(compose)
            back.start()
            assertEquals(bounds, conversation.getUnclippedBoundsInRoot())
            source.assertDoesNotExist()
            back.commit()
            source.assertDoesNotExist()
            reportDestination("after Back")
        } finally {
            releaseReadback.countDown()
        }
        waitUntilMainIdle("Chat list displayed after Back", 10_000) { list.isDisplayed() }
        list.assertIsDisplayed()
        conversation.assertDoesNotExist()
        source.assertDoesNotExist()
        reportDestination("after readback")
    }

    @Test
    fun sameChatAnchorInsideLinkedChainConsumesAnchorBeforeExposingOlderThread() {
        app.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                historyEventWire(
                    thread = CHAT_IN_PROJECT,
                    payload =
                        """{"content":"[Jump inside peer](/chats/$CHAT_IN_PROJECT#run-$HISTORY_RUN)"}""",
                ),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Project update", partial = true)

        compose.onNodeWithText("Project update", substring = true).performFirstLinkClick()
        awaitText("Jump inside peer", partial = true)
        compose.onNodeWithText("Jump inside peer", substring = true).performFirstLinkClick()

        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val bounds = conversation.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        val olderThread =
            compose.onNodeWithText("Project update", substring = true, useUnmergedTree = true)
        back.start()
        assertEquals(bounds, conversation.getUnclippedBoundsInRoot())
        olderThread.assertDoesNotExist()
        back.commit()
        awaitText("Jump inside peer", partial = true)

        back.assertShrinks(conversation)
        olderThread.assertExists()
        back.commit()
        awaitText("Project update", partial = true)
    }

    @Test
    fun recreatedLinkedChatStillPreviewsSourceConversationAndCommits() {
        app.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                historyEventWire(
                    thread = CHAT_IN_PROJECT,
                    payload = """{"content":"Peer transcript"}""",
                ),
            ),
        )
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText("Project update", partial = true)

        compose.onNodeWithText("Project update", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")

        compose.activityRule.scenario.recreate()
        awaitText("Peer transcript")
        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        val source =
            compose.onNodeWithText("Project update", substring = true, useUnmergedTree = true)
        back.assertShrinks(conversation)
        source.assertExists()
        compose.onNodeWithText("Project update", substring = true).assertDoesNotExist()
        back.commit()
        awaitText("Project update", partial = true)
    }

    private fun installSourceAndPeerThreads(sourceTitle: String) {
        val fallback = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                jsonResponse(
                    """{"events":[${chatEventWire(title = sourceTitle)},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, extra = ",\"projectId\":\"$CHAT_PROJECT\"", title = "Project chat")}],"hasMore":false}""",
                )
            } else fallback(request)
        }
    }
}

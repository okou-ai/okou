package ai.okou.android

import android.graphics.Insets
import android.view.WindowInsets
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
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
internal class SecondaryPredictiveBackRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun resourcePreviewPopsThroughItsListBeforeReturningToConversation() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        val previewBack = compose.onNodeWithContentDescription("Back to chat resources")
        previewBack.assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(previewBack)
        compose.onNodeWithTag("chat_resources_list").assertDoesNotExist()
        back.commit()
        val resources = compose.onNodeWithTag("chat_artifact_resources").assertIsDisplayed()
        awaitText(fixture.summary.title)
        back.assertShrinks(resources)
        compose.onNodeWithTag("conversation").assertDoesNotExist()
        back.commit()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
    }

    @Test
    fun inlineArtifactReturnsToItsConversation() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        fixture.installInlineHistory()
        openChat(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        compose.onNode(hasText(fixture.summary.title) and hasClickAction()).performClick()

        val preview = compose.onNodeWithTag("artifact_preview_surface")
        waitUntilMainIdle(10_000) {
            compose.onAllNodesWithTag("artifact_preview_surface").fetchSemanticsNodes().isNotEmpty()
        }
        val back = PredictiveBackGesture(compose)
        val bounds = preview.getUnclippedBoundsInRoot()
        back.assertShrinks(preview)
        back.cancel()
        assertEquals(bounds, preview.getUnclippedBoundsInRoot())
        back.assertShrinks(preview)
        back.commit()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        compose.onNodeWithText(fixture.summary.title).assertIsDisplayed()
    }

    @Test
    fun phoneFullCodeReturnsToTheConversation() {
        val code = openFullCode()
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(code)
        back.commit()
        awaitText("View full code")
        code.assertDoesNotExist()
    }

    @Test
    fun imeInsetsPauseTheFullCodePreviewButAllowDeliveredBack() {
        val code = openFullCode()
        compose.runOnIdle {
            val ime = WindowInsets.Type.ime()
            compose.activity.window.decorView.dispatchApplyWindowInsets(
                WindowInsets.Builder()
                    .setVisible(ime, true)
                    .setInsets(ime, Insets.of(0, 0, 0, 240))
                    .build(),
            )
        }
        val bounds = code.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, code.getUnclippedBoundsInRoot())
        back.commit()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideFullCodeMovesOnlyTheDetailPane() {
        val code = openFullCode()
        val list = compose.onNodeWithTag("chat_list")
        val startBounds = list.getUnclippedBoundsInRoot()
        val detailBounds = code.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(code, NavigationEvent.EDGE_RIGHT)
        assertTrue(code.getUnclippedBoundsInRoot().left >= detailBounds.left)
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())
        back.cancel()
        assertEquals(detailBounds, code.getUnclippedBoundsInRoot())
        back.assertShrinks(code)
        back.commit()
        awaitText("View full code")
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())

        compose.onNodeWithText("View full code").performClick()
        compose.onNodeWithContentDescription("Expand code viewer").performClick()
        list.assertDoesNotExist()
        back.assertShrinks(code)
        back.commit()
        awaitText("View full code")
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun linkedChatRevealsItsSourceWithoutMovingTheWideList() {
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
        openChat()
        awaitText("Project update", partial = true)
        val list = compose.onNodeWithTag("chat_list")
        val startBounds = list.getUnclippedBoundsInRoot()
        compose.onNodeWithText("Project update", substring = true).performFirstLinkClick()
        awaitText("Peer transcript")
        val conversation = compose.onNodeWithTag("conversation")
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(conversation)
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())
        back.commit()
        awaitText("Project update", partial = true)
        assertEquals(startBounds, list.getUnclippedBoundsInRoot())
    }

    @Test
    fun sameChatAnchorConsumesBackBeforeThePhonePageMoves() {
        app.fixture.historyReply = "[Jump to reply](/chats/$CHAT_PERSONAL#run-$HISTORY_RUN)"
        openChat()
        awaitText("Jump to reply", partial = true)
        compose.onNodeWithText("Jump to reply", substring = true).performFirstLinkClick()
        val chat = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val bounds = chat.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, chat.getUnclippedBoundsInRoot())
        back.commit()
        chat.assertIsDisplayed()
        back.assertShrinks(chat)
        back.commit()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
    }

    @Test
    fun artifactSourceChatReturnsToItsHubPreview() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        openArtifactsHub()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        awaitSource()
        compose.onNodeWithTag("artifact_source_conversation").performClick()
        val chat = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(chat)
        back.commit()
        awaitSource()
        chat.assertDoesNotExist()
    }

    private fun openChat(title: String = "Personal chat") {
        app.responseGate.countDown()
        awaitText(title)
        compose.onNodeWithText(title).performClick()
    }

    private fun openFullCode(): SemanticsNodeInteraction {
        val lines = (1..16).joinToString("\n") { "val item$it = $it" }
        app.fixture.historyReply = "```kt\n$lines\n```"
        openChat()
        awaitText("View full code")
        compose.onNodeWithText("View full code").performClick()
        return compose.onNodeWithTag("conversation_full_code").assertIsDisplayed()
    }
}

internal class PredictiveBackGesture(private val compose: AndroidComposeTestRule<*, MainActivity>) {
    private val input = DirectNavigationEventInput()

    init {
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
    }

    fun start(edge: Int = NavigationEvent.EDGE_LEFT) {
        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = edge))
            input.backProgressed(NavigationEvent(swipeEdge = edge, progress = 0.8f))
        }
    }

    fun assertShrinks(page: SemanticsNodeInteraction, edge: Int = NavigationEvent.EDGE_LEFT) {
        val initial = page.fetchSemanticsNode().boundsInRoot
        start(edge)
        val dragged = page.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected the current page to shrink from $initial, saw $dragged",
            dragged.width < initial.width,
        )
    }

    fun cancel() = compose.runOnIdle { input.backCancelled() }

    fun commit() = compose.runOnIdle { input.backCompleted() }
}

package ai.okou.android

import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w1000dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SecondaryPageMotionTest : ArtifactCatalogRootTestFixture() {
    private val motion = TestMotionDurationScale()

    override val composeEffectContext = motion

    @Test
    fun wideArtifactSourceChatKeepsBackControlWhileExiting() {
        openHubSummary()
        openSource()
        val backToPreview = desc("Back to artifact preview").assertIsDisplayed()

        duringExit(trigger = { backToPreview.performClick() }) {
            desc("Back to artifact preview", useUnmergedTree = true).assertExists()
        }
        awaitSource()
        tag("conversation").assertDoesNotExist()
    }

    @Test
    fun settingsCoversTheLastVisiblePanesWhenSearchOpensInTheSameFrame() {
        openHubSummary()
        openSource()
        desc("Back to artifact preview").assertIsDisplayed()

        // Search clears the artifact source before Settings covers the workspace.
        duringExit(
            trigger = { clickBeforeNextFrame(tag("workspace_search_entry"), desc("Settings")) },
        ) {
            unmergedTag("chat_list").assertExists()
            desc("Back to artifact preview", useUnmergedTree = true).assertExists()
            unmergedTag("chat_search").assertDoesNotExist()
        }

        text("Settings").assertIsDisplayed()
        clickBack()
        tag("chat_search_query").assertIsDisplayed()
        tag("conversation").assertIsDisplayed()
        desc("Back to artifact preview").assertDoesNotExist()
    }

    @Test
    fun shareOnEnteringWideChatDoesNotMirrorIntoExitingChat() {
        app.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        val peerReply = replyEventWire(text = "Peer transcript", thread = CHAT_IN_PROJECT)
        app.fixture.setChatHistory(peerReply, thread = CHAT_IN_PROJECT)
        openPersonalChat("Project update", partial = true)
        partialText("Project update").performFirstLinkClick()
        awaitText("Peer transcript")

        duringExit(trigger = { desc("Back").performClick() }) {
            onIdle { assertTrue(ready.sharing.open(CHAT_PERSONAL)) }
            nextFrameAndSettle()
            val actual = nodeCount(hasTestTag("conversation_share_create"), useUnmergedTree = true)
            assertEquals(1, actual)
        }
        tag("conversation_share_create").assertIsDisplayed()
    }

    private fun openPersonalChat(expectedText: String, partial: Boolean = false) {
        app.responseGate.countDown()
        awaitAnyMatch(hasText("Personal chat")).performClick()
        awaitText(expectedText, partial = partial)
    }

    private fun openHubSummary(
        filter: String? = null,
        configure: () -> Unit = {},
    ): ArtifactApiFixture {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        configure()
        app.responseGate.signalAndAwait { awaitText(fixture.sourceTitle) }
        openArtifactsHub()
        awaitText(fixture.summary.title)
        if (filter != null) {
            selectArtifactFilter(filter)
            awaitText(fixture.summary.title)
        }
        text(fixture.summary.title).performClick()
        return fixture
    }

    private fun duringExit(trigger: () -> Unit, atMidExit: () -> Unit) =
        compose.runWithManualClock {
            trigger()
            advance(80)
            atMidExit()
            advance(480)
        }
}

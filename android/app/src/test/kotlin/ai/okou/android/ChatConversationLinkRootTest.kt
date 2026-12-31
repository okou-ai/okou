package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.settings.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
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

internal class ChatConversationLinkRootTest : ChatListRootTestFixture() {
    @Test
    @KeyboardInput
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun userChatReferenceReturnsToTheDraftAndLinkAfterBack() {
        val app = chatApp
        app.fixture.setChatHistory(
            promptPayloadWire(
                CHAT_EVENT,
                1,
                promptPartsPayload(
                    """{"type":"text","text":"See "},{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Planning"}""",
                ),
            ),
        )
        startPersonalChat()
        val link = awaitInlineLink("Chat Planning")
        val editor = messageInput()
        editor.performTextInput("Keep my draft")
        val paragraph = text("See Chat Planning")
        val before = paragraph.bounds()
        link.focusAndPress(Key.Enter)
        waitExists(hasText("Project chat") and !inTag("chat_list"))
        clickBackAndExpect { waitAnyText("Keep my draft") }
        editor.assertTextContains("Keep my draft")
        assertEquals(before, paragraph.bounds())
        link.assertIsFocused()
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w320dp-h800dp",
        application = AssistantRecoveryFirstReadApplication::class,
    )
    fun recoveryDetailsUseDelayedAccessibleFeedbackWithMotionDisabled() {
        val app = compose.activity.application as AssistantRecoveryFirstReadApplication
        startList()
        val recovery = compose.runOnIdle {
            motion.scaleFactor = 0f
            val workspace = sessionReady()
            // Let the app load history before measuring the card's presentation.
            val chat = workspace.chats.uiState.value.threads.single { it.id == CHAT_PERSONAL }
            workspace.history.open(chat)
            workspace.recovery
        }
        val skeleton = tag("assistant_recovery_skeleton")
        val loadingLabel = "Loading recovery options…"
        val action = hasText("Continue") and hasClickAction()
        try {
            waitIdle("Recovery details are pending") {
                recovery.uiState.value.phase == ChatReadPhase.Loading
            }
            withManualClock {
                openPersonalChat()
                waitFor {
                    advanceFrame()
                    hasAny(hasText("Time limit reached"))
                }
                advanceAndExpect(208) { assertMissing(text(loadingLabel), skeleton, node(action)) }
                advance(80)
                skeleton.assertContentDescriptionEquals(loadingLabel).assertIsDisplayed()
                text(loadingLabel).assertDoesNotExist()
            }
        } finally {
            app.models.complete(
                UserModelCatalog(DefaultModelPreference(null, null, emptyMap()), emptyList()),
            )
        }
        assertDisplayedWithout(awaitMatch(action), skeleton)
    }
}

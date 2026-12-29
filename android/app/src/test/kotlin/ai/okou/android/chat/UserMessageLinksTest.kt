package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.remotedevices.*
import androidx.compose.runtime.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class UserMessageLinksTest : ActivityComposeFixture() {
    private val opened = mutableListOf<ConversationLink>()
    private val allowed = mutableStateOf(true)
    private val directory = mutableStateOf(RemoteDeviceDirectoryUiState())
    private var sharing = false
    private val actions =
        UserMessageActions(
            ConversationActionContext(CHAT_PERSONAL),
            testLinkActions { link, _ -> opened += link },
            artifacts = null,
            externalActions = WorkspaceExternalActions(),
            canInvoke = { !sharing },
        ) {
            allowed.value &&
                (it !is HistoryInlineReference.Computer ||
                    directory.value.allowsComputerLink(it.deviceId))
        }

    @Test
    fun tappingTheSecondChatRespectsReplacementAndRevocationWithoutChangingTheSentence() {
        val id = mutableStateOf(CHAT_IN_PROJECT)
        compose.setOkouContent {
            val message =
                message(
                    """{"type":"text","text":"Weekly "},
                    {"type":"chat_thread","threadId":"$CHAT_PERSONAL","titleSnapshot":"Weekly"},
                    {"type":"text","text":" / "},
                    {"type":"chat_thread","threadId":"${id.value}","titleSnapshot":"Weekly"},
                    {"type":"text","text":"!"}""",
                )
            CompositionLocalProvider(
                LocalInputModeManager provides testInputModeManager({ InputMode.Touch }),
            ) {
                ConversationMessageRow(message, userActions = actions)
            }
        }
        val paragraph = unmergedText("Weekly Chat Weekly / Chat Weekly!")
        fun tap(offset: (String) -> Int) {
            val layout = paragraph.textLayoutResult()
            val point = layout.getBoundingBox(offset(layout.layoutInput.text.text)).center
            paragraph.performTouchInput { click(point) }
        }
        tap { it.indexOf("Weekly") }
        tap { it.indexOf('/') }
        tap { it.lastIndex }
        assertTrue(opened.isEmpty())
        tap { it.lastIndexOf("Weekly") }
        assertEquals(ConversationLink.Chat(CHAT_IN_PROJECT, null), opened.single())
        compose.runOnIdle { id.value = CHAT_EVENT }
        tap { it.lastIndexOf("Chat") }
        assertEquals(ConversationLink.Chat(CHAT_EVENT, null), opened.last())
        val spoken = paragraph.fetchSemanticsNode().config[SemanticsProperties.Text].first()
        val oldAction = spoken.getLinkAnnotations(0, spoken.length).last().item
        compose.runOnIdle {
            allowed.value = false
            checkNotNull(oldAction.linkInteractionListener).onClick(oldAction)
        }
        tap { it.lastIndexOf("Weekly") }
        val unavailable = paragraph.fetchSemanticsNode().config[SemanticsProperties.Text].first()
        assertTrue(unavailable.getLinkAnnotations(0, unavailable.length).isEmpty())
        assertEquals(2, opened.size)
    }

    private fun message(parts: String): ConversationMessage {
        val document = Json.parseToJsonElement("""{"version":1,"parts":[$parts]}""")
        val blocks = projectUserMessageBlocks(document)
        val historyMessage = HistoryMessage(CHAT_EVENT, HISTORY_RUN, HistoryRole.User, blocks)
        return ConversationMessage(historyMessage)
    }
}

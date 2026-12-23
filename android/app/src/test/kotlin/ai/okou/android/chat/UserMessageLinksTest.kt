package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.TestOkouApplication
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import ai.okou.android.setOkouContent
import ai.okou.android.testInputModeManager
import ai.okou.android.textLayoutResult
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.LinkAnnotation
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w360dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class UserMessageLinksTest : ActivityComposeFixture() {
    private val opened = mutableListOf<ConversationLink>()
    private val allowed = mutableStateOf(true)
    private val directory = mutableStateOf(RemoteDeviceDirectoryUiState())
    private var sharing = false
    private val actions =
        UserMessageActions(
            ConversationActionContext(CHAT_PERSONAL),
            ConversationLinkActions({ link, _ -> opened += link }, null, {}),
            artifacts = null,
            canInvoke = { !sharing },
        ) {
            allowed.value &&
                (it !is HistoryInlineReference.Computer ||
                    directory.value.allowsComputerLink(it.deviceId))
        }

    @Test
    fun tappingTheSecondChatRespectsReplacementAndRevocationWithoutChangingTheSentence() {
        val id = mutableStateOf(CHAT_IN_PROJECT)
        val label = "Weekly Chat Weekly / Chat Weekly!"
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
        val paragraph = text(label, useUnmergedTree = true)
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

    @Test
    fun computerOpensOnlyItsBoundDeviceAndNeverUsesAProfileOrTheSnapshotAsAUrl() {
        val entry =
            message(
                """{"type":"remote_device","deviceId":"$CHAT_PROJECT","nameSnapshot":"www.example.org","chromeProfiles":[{"profileId":"$CHAT_IN_PROJECT","name":"Work"}]}""",
            )
        val interactive = mutableStateOf(false)
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive.value,
                LocalInputModeManager provides testInputModeManager({ InputMode.Touch }),
            ) {
                ConversationMessageRow(entry, userActions = actions)
            }
        }
        val paragraph = text("Computer www.example.org · Work", useUnmergedTree = true)
        val spoken = paragraph.fetchSemanticsNode().config[SemanticsProperties.Text].first()
        val link =
            spoken.getLinkAnnotations(0, spoken.length).single().item as LinkAnnotation.Clickable
        compose.runOnIdle { checkNotNull(link.linkInteractionListener).onClick(link) }
        assertTrue(opened.isEmpty())
        compose.runOnIdle { interactive.value = true }
        val layout = paragraph.textLayoutResult()
        val point = layout.getBoundingBox(layout.layoutInput.text.text.indexOf("Work")).center
        paragraph.performTouchInput { click(point) }
        val url = (opened.single() as ConversationLink.Web).url
        assertEquals("/computers", url.encodedPath)
        assertEquals("remote-control", url.queryParameter("scope"))
        assertEquals(CHAT_PROJECT, url.queryParameter("remoteDevice"))
        assertEquals(2, url.querySize)
        compose.runOnIdle {
            directory.value =
                RemoteDeviceDirectoryUiState(directoryFailure = RemoteDeviceReadFailure.Unavailable)
        }
        val denied = paragraph.fetchSemanticsNode().config[SemanticsProperties.Text].first()
        assertTrue(denied.getLinkAnnotations(0, denied.length).isEmpty())
        paragraph.performTouchInput { click(point) }
        assertEquals(1, opened.size)
    }

    @Test
    fun plainTextPreservesPunctuationAndSkipsInvalidActionsAndCode() {
        val chat = "/chats/$CHAT_IN_PROJECT#event-$CHAT_EVENT"
        val invalid = "/chats/$CHAT_PERSONAL?remoteConnectionApproval=$CHAT_PROJECT"
        val url = "https://example.org/notes?x=1&y=2"
        val sentence = "看（$url），$chat。$invalid `https://example.org/code`"
        val entry = message("""{"type":"text","text":"$sentence"}""")
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalInputModeManager provides testInputModeManager({ InputMode.Touch }),
            ) {
                ConversationMessageRow(entry, userActions = actions)
            }
        }
        val paragraph = text(sentence, useUnmergedTree = true)
        val layout = paragraph.textLayoutResult()
        val body = paragraph.fetchSemanticsNode().config[SemanticsProperties.Text].first()
        assertEquals(sentence, body.text)
        assertEquals(sentence, layout.layoutInput.text.text)
        val ranges = body.getLinkAnnotations(0, body.length)
        assertEquals(listOf(url, chat), ranges.map { body.text.substring(it.start, it.end) })
        for (range in ranges) {
            val point = layout.getBoundingBox(range.start).center
            paragraph.performTouchInput { click(point) }
        }
        assertEquals(listOf(conversationLink(url), conversationLink(chat)), opened)
        compose.runOnIdle {
            sharing = true
            val oldUrl = ranges.first().item
            checkNotNull(oldUrl.linkInteractionListener).onClick(oldUrl)
        }
        assertEquals(2, opened.size)
    }

    private fun message(parts: String): ConversationMessage {
        val document = Json.parseToJsonElement("""{"version":1,"parts":[$parts]}""")
        return ConversationMessage(
            HistoryMessage(
                CHAT_EVENT,
                HISTORY_RUN,
                HistoryRole.User,
                projectUserMessageBlocks(document),
            ),
        )
    }
}

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.WorkspaceChatModels
import ai.okou.android.settings.*
import android.os.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationFeedbackOverlayTest : ConversationRouteTestFixture() {
    private val releaseSave = CountDownLatch(1)
    private val options =
        DefaultModelOptions(
            listOf(
                DefaultModelChoice("next-model", "Gemini 4 Carbon", true, emptyList(), null, null),
            ),
        )

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun confirmedNoticeSitsAboveTheTriggerSourceWithoutExposingModelJson() {
        fixture.setChatHistory(
            input(1, "one", "auto"),
            noticeEvent(2, "one", "output.message", """{"content":"First reply"}"""),
            noticeEvent(3, "one", "run.completed"),
            input(4, "two", "next-model", workflow = true),
        )
        openNoticeRoute()
        val notice = tag("conversation_model_change").assertIsDisplayed()
        assertDisplayed("Model: Gemini 4 Carbon")
        val source = tag("trigger_source_${scrollEventId(4)}")
        val bubble = tag("message_body_${scrollEventId(4)}")
        val previous = tag("message_${scrollEventId(2)}")
        val actionBounds = tag("conversation_reply_actions").displayedBounds()
        val noticeBounds = notice.bounds()
        val sourceBounds = source.bounds()
        assertEquals(8.dp, actionBounds.top - previous.bounds().bottom)
        assertEquals(24.dp, noticeBounds.top - actionBounds.bottom)
        assertEquals(8.dp, sourceBounds.top - noticeBounds.bottom)
        assertEquals(8.dp, bubble.bounds().top - sourceBounds.bottom)
        assertDisplayed("Input 4")
        assertMissing(text("next-model", substring = false))
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp")
    fun longModelLabelStaysOnOneLineInTheNarrowTranscriptAtDoubleFontScale() {
        fixture.setChatHistory(input(1, "one", "auto"), input(2, "two", "next-model"))
        openNoticeRoute(fontScale = 2f)
        assertEquals(1, unmergedText("Model: Gemini 4 Carbon").textLayoutResult().lineCount)
        val row = tag("conversation_model_change").bounds()
        val viewport = tag("conversation").bounds()
        assertTrue(row.left >= viewport.left && row.right <= viewport.right)
    }

    private fun openOkouRoute(
        threadId: String = CHAT_PERSONAL,
        waitForIdle: Boolean = false,
        content: @Composable (WorkspaceChatModels, State<ChatListUiState>) -> Unit,
    ) = openRoute(threadId, waitForIdle) { model, list -> OkouTheme { content(model, list) } }

    private fun openNoticeRoute(fontScale: Float = 1f) =
        openOkouRoute(waitForIdle = true) { model, list ->
            val densityOverride =
                LocalDensity provides Density(LocalDensity.current.density, fontScale)
            CompositionLocalProvider(densityOverride) {
                Column(Modifier.fillMaxSize()) {
                    Button({
                        model.list.selectConversationModel(CHAT_PERSONAL, "next-model", emptyList())
                    }) {
                        Text("Choose model")
                    }
                    ConversationRoute(
                        model.history,
                        CHAT_PERSONAL,
                        rememberWorkspaceConversationThreadState(list, CHAT_PERSONAL),
                        Modifier.weight(1f),
                        modelLabels = options.toModelLabelMap(),
                    )
                }
            }
        }

    private fun noticeEvent(
        seq: Long,
        run: String,
        type: String,
        payload: String = "null",
        thread: String = CHAT_PERSONAL,
    ) = historyEventWire(scrollEventId(seq), seq, thread, type, payload = payload, run = run)

    private fun input(seq: Long, run: String, model: String, workflow: Boolean = false): String {
        val trigger =
            if (workflow)
                ",{\"type\":\"automation\",\"workflowId\":\"$WORKFLOW_RELEASE\",\"workflowName\":\"Release checklist\"}"
            else ""
        return noticeEvent(
            seq,
            run,
            if (workflow) "input.automation" else "input.prompt",
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Input $seq"},{"type":"model","selectedModel":${JsonPrimitive(model)}}$trigger]}}""",
        )
    }

    override fun beforeClose() = releaseSave.countDown()
}

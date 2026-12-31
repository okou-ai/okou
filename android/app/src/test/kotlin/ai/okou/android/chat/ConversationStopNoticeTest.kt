package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.feature.conversation.R as ConversationR
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
internal class ConversationStopNoticeTest : ConversationRouteTestFixture() {
    private val prompt = promptPayloadWire(HISTORY_LAST_EVENT, 1, PROMPT)
    private val settled = historyEventWire(SETTLED_ID, 2, type = "run.cancelled", payload = "null")
    private val stops = ConcurrentLinkedQueue<String>()

    @Test
    fun anUnconfirmedStopStaysOnScreenUntilTheRunSettles() {
        val (history, _) = showNotice(fixture)
        val sent = stops.size
        text(ConversationR.string.conversation_stop_again).performClick()
        waitIdle { stops.size > sent }

        fixture.setChatHistory(prompt, settled)
        // A stop retry can still be reading the pre-settlement history. Queue a catch-up behind it.
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        waitIdle { history.uiState.value.transcript?.execution != HistoryExecution.Running }
        compose.onNodeWithTag("conversation_stop_notice").assertDoesNotExist()
    }

    private fun showNotice(
        control: ChatListApiFixture,
        vararg events: String = arrayOf(prompt),
    ): Pair<ConversationHistoryModel, RunControlsModel> {
        fixture.setChatHistory(*events)
        if (control !== fixture) control.setChatHistory(*events)
        control.interceptCommandPath("/api/chat/events", "POST") {
            stops += it.jsonBody().str("interruptsRunId")
            errorResponse("UNAVAILABLE", "Unknown after write", 503).setHeader("Retry-After", "0")
        }
        val shown = mutableStateOf<RunControlsModel?>(null)
        val model = openRoute { model, _ ->
            OkouTheme {
                shown.value?.let { ConversationStopNotice(it, model.history, CHAT_PERSONAL) }
            }
        }
        val controls = createRunControlsModel(model.history, control.service.conversation)
        compose.runOnIdle { shown.value = controls }
        val notice = compose.onNodeWithTag("conversation_stop_notice")
        notice.assertDoesNotExist()

        compose.runOnIdle { controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN)) }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_stop_notice"), 5_000)
        text(ConversationR.string.conversation_stop_unconfirmed).assertIsDisplayed()
        text(ConversationR.string.conversation_stop_check).assertIsDisplayed()
        assertEquals(3, stops.size)
        return model.history to controls
    }

    private fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))

    private companion object {
        const val PROMPT =
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Keep going"}]}}"""
        const val SETTLED_ID = "51385000-0000-4000-8000-000000000001"
    }
}

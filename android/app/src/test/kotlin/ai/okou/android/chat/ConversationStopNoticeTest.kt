package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.waitUntilExactlyOneExists
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
internal class ConversationStopNoticeTest : ConversationRouteTestFixture() {
    @Test
    fun anUnconfirmedStopStaysOnScreenUntilTheRunSettles() {
        val prompt =
            historyEventWire(HISTORY_LAST_EVENT, 1, type = "input.prompt", payload = PROMPT)
        fixture.setHistoryEvents(CHAT_PERSONAL, listOf(prompt))
        val stops = AtomicInteger()
        fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/chat/events") {
                stops.incrementAndGet()
                jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Unknown after write"}}""")
                    .setResponseCode(503)
            } else null
        }
        val shown = mutableStateOf<RunControlsModel?>(null)
        val model = openRoute { model, _ ->
            OkouTheme {
                shown.value?.let { ConversationStopNotice(it, model.history, CHAT_PERSONAL) }
            }
        }
        val controls = createRunControlsModel(model.history)
        compose.runOnIdle { shown.value = controls }
        val notice = compose.onNodeWithTag("conversation_stop_notice")
        notice.assertDoesNotExist()

        compose.runOnIdle { controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN)) }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_stop_notice"), 20_000)
        text(R.string.conversation_stop_unconfirmed).assertIsDisplayed()
        text(R.string.conversation_stop_check).assertIsDisplayed()

        val sent = stops.get()
        text(R.string.conversation_stop_again).performClick()
        compose.waitUntil(10_000) { compose.runOnIdle { stops.get() > sent } }

        val settled = historyEventWire(SETTLED_ID, 2, type = "run.cancelled", payload = "null")
        fixture.setHistoryEvents(CHAT_PERSONAL, listOf(prompt, settled))
        compose.runOnIdle { model.history.refresh() }
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                model.history.uiState.value.transcript?.execution != HistoryExecution.Running
            }
        }
        notice.assertDoesNotExist()
    }

    private fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))

    private companion object {
        const val PROMPT =
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Keep going"}]}}"""
        const val SETTLED_ID = "51385000-0000-4000-8000-000000000001"
    }
}

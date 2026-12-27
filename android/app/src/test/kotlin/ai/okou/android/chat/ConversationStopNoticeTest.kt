package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.feature.conversation.R as ConversationR
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import java.util.concurrent.atomic.AtomicInteger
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
    private val stops = AtomicInteger()

    @Test
    fun checkStatusReadsOnceAndKeepsRecoveryUntilTheDisplayedRunSettles() {
        // Keep the timeline live so only the control read can discover the terminal event.
        ChatListApiFixture().use { control ->
            control.setChatHistory(prompt)
            val (_, controls) = showNotice(control)
            val check = text(ConversationR.string.conversation_stop_check)
            val again = text(ConversationR.string.conversation_stop_again)
            val reads = AtomicInteger()
            val gate = LatchGate()
            control.beforeHistoryResponse = {
                reads.incrementAndGet()
                gate.hold()
            }
            fun awaitRecovery(expectedReads: Int) {
                waitIdle {
                    reads.get() >= expectedReads &&
                        controls.uiState.value.phases.values.singleOrNull() ==
                            RunControlPhase.Retryable
                }
                check.assertIsDisplayed().assertIsEnabled()
                again.assertIsEnabled()
                assertEquals(expectedReads, reads.get())
                assertEquals(3, stops.get())
            }

            gate.holdWhile {
                check.performClick()
                waitIdle { gate.isStarted }
                check.assertIsDisplayed().assertIsNotEnabled()
                again.assertIsNotEnabled()
                onIdle { controls.checkStop(controls.uiState.value.pending.single().id) }
            }
            awaitRecovery(1)

            control.historyRows = { errorResponse("UNAVAILABLE", "Read unavailable", 503) }
            check.performClick()
            awaitRecovery(2)

            control.setChatHistory(prompt, settled)
            control.historyRows = control::historyRowsResponse
            check.performClick()
            compose.waitUntilDoesNotExist(hasTestTag("conversation_stop_notice"), 5_000)
            assertEquals(3, reads.get())
            assertEquals(3, stops.get())
        }
    }

    @Test
    fun anUnconfirmedStopStaysOnScreenUntilTheRunSettles() {
        val (history, _) = showNotice(fixture)
        val sent = stops.get()
        text(ConversationR.string.conversation_stop_again).performClick()
        waitIdle { stops.get() > sent }

        fixture.setChatHistory(prompt, settled)
        compose.runOnIdle { history.refresh() }
        waitIdle { history.uiState.value.transcript?.execution != HistoryExecution.Running }
        compose.onNodeWithTag("conversation_stop_notice").assertDoesNotExist()
    }

    private fun showNotice(
        control: ChatListApiFixture,
    ): Pair<ConversationHistoryModel, RunControlsModel> {
        fixture.setChatHistory(prompt)
        control.interceptCommandPath("/api/chat/events", "POST") {
            stops.incrementAndGet()
            errorResponse("UNAVAILABLE", "Unknown after write", 503).setHeader("Retry-After", "0")
        }
        val shown = mutableStateOf<RunControlsModel?>(null)
        val model = openRoute { model, _ ->
            OkouTheme {
                shown.value?.let { ConversationStopNotice(it, model.history, CHAT_PERSONAL) }
            }
        }
        val controls = createRunControlsModel(model.history, control.service)
        compose.runOnIdle { shown.value = controls }
        val notice = compose.onNodeWithTag("conversation_stop_notice")
        notice.assertDoesNotExist()

        compose.runOnIdle { controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN)) }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_stop_notice"), 5_000)
        text(ConversationR.string.conversation_stop_unconfirmed).assertIsDisplayed()
        text(ConversationR.string.conversation_stop_check).assertIsDisplayed()
        assertEquals(3, stops.get())
        return model.history to controls
    }

    private fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))

    private companion object {
        const val PROMPT =
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Keep going"}]}}"""
        const val SETTLED_ID = "51385000-0000-4000-8000-000000000001"
    }
}

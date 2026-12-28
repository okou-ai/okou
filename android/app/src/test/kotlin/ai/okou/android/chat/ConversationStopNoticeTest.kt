package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.feature.conversation.R as ConversationR
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
internal class ConversationStopNoticeTest : ConversationRouteTestFixture() {
    private val prompt = promptPayloadWire(HISTORY_LAST_EVENT, 1, PROMPT)
    private val settled = historyEventWire(SETTLED_ID, 2, type = "run.cancelled", payload = "null")
    private val stops = ConcurrentLinkedQueue<String>()

    @Test
    fun checkStatusReadsOnceAndKeepsRecoveryUntilTheDisplayedRunSettles() {
        // Keep the timeline live so only the control read can discover the terminal event.
        ChatListApiFixture().use { control ->
            val (_, controls) = showNotice(control)
            val check = text(ConversationR.string.conversation_stop_check)
            val again = text(ConversationR.string.conversation_stop_again)
            assertEquals(check.displayedBounds().top, again.displayedBounds().top)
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
                assertEquals(3, stops.size)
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
            assertEquals(3, stops.size)
        }
    }

    @Test
    @Config(qualifiers = "es-rES-w320dp-h800dp-xhdpi", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeSpanishStopActionsStayReachableAndTargetTheDisplayedRun() {
        val olderRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val older = promptEventWire(scrollEventId(1), 1, "Earlier", run = olderRun)
        val displayed = promptPayloadWire(HISTORY_LAST_EVENT, 2, PROMPT)
        ChatListApiFixture().use { control ->
            val (_, controls) = showNotice(control, older, displayed)
            val stop = controls.uiState.value.pending.single()
            // Another window can still be showing the earlier run.
            onIdle { controls.stop(CHAT_PERSONAL, listOf(olderRun)) }
            waitIdle {
                controls.uiState.value.phases.values.count { it == RunControlPhase.Retryable } == 2
            }

            val ready = controls.uiState.value.phases
            val check = text("Comprobar estado")
            val again = text("Detener de nuevo")
            for (action in listOf(check, again)) {
                action.assertIsDisplayed().assertIsEnabled().assertWidthIsAtLeast(48.dp)
                val layout = action.textLayoutResult()
                val label = layout.layoutInput.text.text
                val visible = action.fetchSemanticsNode().boundsInRoot
                assertFalse(label, layout.didOverflowHeight)
                assertEquals(label, layout.size.height.toFloat(), visible.height, 1f)
                // String semantics can rebuild the paragraph at the full available width.
                for (line in 0 until layout.lineCount) {
                    assertFalse(label, layout.isLineEllipsized(line))
                    assertTrue(
                        label,
                        layout.getLineLeft(line) >= -1f &&
                            layout.getLineRight(line) <= visible.width + 1f,
                    )
                }
            }
            val checkTouch = check.fetchSemanticsNode().touchBoundsInRoot
            val againTouch = again.fetchSemanticsNode().touchBoundsInRoot
            assertTrue("$checkTouch overlaps $againTouch", checkTouch.bottom <= againTouch.top)

            val gate = LatchGate()
            control.beforeHistoryResponse = { gate.hold() }
            gate.holdWhile {
                check.performTouchInput { click() }
                waitIdle { gate.isStarted }
                check.assertIsNotEnabled()
                again.assertIsNotEnabled()
                assertEquals(
                    ready + (stop.id to RunControlPhase.RecheckingStop),
                    controls.uiState.value.phases,
                )
            }
            waitIdle { controls.uiState.value.phases == ready }
            check.assertIsEnabled()
            assertEquals(6, stops.size)

            again.assertIsEnabled().performTouchInput { click() }
            waitIdle { stops.size > 6 && controls.uiState.value.phases == ready }
            assertEquals(HISTORY_RUN, stops.last())
        }
    }

    @Test
    fun anUnconfirmedStopStaysOnScreenUntilTheRunSettles() {
        val (history, _) = showNotice(fixture)
        val sent = stops.size
        text(ConversationR.string.conversation_stop_again).performClick()
        waitIdle { stops.size > sent }

        fixture.setChatHistory(prompt, settled)
        compose.runOnIdle { history.refresh() }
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

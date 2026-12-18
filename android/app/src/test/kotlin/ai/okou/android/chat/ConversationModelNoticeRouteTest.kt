package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.historyEventWire
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.ModelEffort
import ai.okou.android.textLayoutResult
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationModelNoticeRouteTest : ConversationRouteTestFixture() {
    private val releaseSave = CountDownLatch(1)
    private val saves = AtomicInteger()
    private val options =
        DefaultModelOptions(
            listOf(
                DefaultModelChoice(
                    "next-model",
                    "Gemini 4 Carbon",
                    true,
                    emptyList(),
                    null,
                    null,
                ),
            ),
        )

    @Test
    fun confirmedNoticeSitsAboveTheTriggerSourceWithoutExposingModelJson() {
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                input(1, "one", "auto"),
                event(2, "one", "output.message", """{"content":"First reply"}"""),
                event(3, "one", "run.completed"),
                input(4, "two", "next-model", workflow = true),
            ),
        )
        val _ = open()
        val notice = compose.onNodeWithTag("conversation_model_change").assertIsDisplayed()
        compose.onNodeWithText("Model changed to Gemini 4 Carbon").assertIsDisplayed()
        val source = compose.onNodeWithTag("trigger_source_${scrollEventId(4)}")
        val bubble = compose.onNodeWithTag("message_body_${scrollEventId(4)}")
        val previous = compose.onNodeWithTag("message_${scrollEventId(2)}")
        val actions = compose.onNodeWithTag("conversation_reply_actions").assertIsDisplayed()
        val actionBounds = actions.getUnclippedBoundsInRoot()
        assertEquals(4.dp, actionBounds.top - previous.getUnclippedBoundsInRoot().bottom)
        assertEquals(
            20.dp,
            notice.getUnclippedBoundsInRoot().top - actionBounds.bottom,
        )
        assertEquals(
            12.dp,
            source.getUnclippedBoundsInRoot().top - notice.getUnclippedBoundsInRoot().bottom,
        )
        assertEquals(
            8.dp,
            bubble.getUnclippedBoundsInRoot().top - source.getUnclippedBoundsInRoot().bottom,
        )
        compose.onNodeWithText("Input 4").assertIsDisplayed()
        compose.onNodeWithText("next-model", substring = false).assertDoesNotExist()
    }

    @Test
    fun nextRunNoticeUsesHeldOptimisticSaveAndRollsBackWithTheExistingFailureReceipt() {
        holdModelSave()
        fixture.setHistoryEvents(CHAT_PERSONAL, listOf(input(1, "one", "auto")))
        val model = open()
        compose.onNodeWithTag("conversation_next_model").assertDoesNotExist()
        compose.onNodeWithText("Choose model").performClick()
        compose.waitUntilExactlyOneExists(hasText("Next run will use Gemini 4 Carbon"), 5_000)
        compose.onNodeWithTag("conversation_next_model").assertIsDisplayed()
        compose.waitUntil("model save entered HTTP fixture", 5_000) { saves.get() == 1 }
        releaseSave.countDown()
        compose.waitUntil("model write rolled back", 5_000) {
            compose.runOnIdle {
                model.uiState.value.conversationModelEdits[CHAT_PERSONAL]?.failures?.isNotEmpty() ==
                    true
            }
        }
        compose.onNodeWithTag("conversation_next_model").assertDoesNotExist()
        assertEquals(
            "Input 1",
            model.history.uiState.value.transcript?.messages?.first()?.blocks?.first()?.text,
        )
    }

    @Test
    fun switchBackAndReasoningOnlyEditsKeepTheActiveRunNoticeTruthful() {
        holdModelSave()
        fixture.setHistoryEvents(CHAT_PERSONAL, listOf(input(1, "one", "auto")))
        val model = open()
        compose.onNodeWithText("Choose model").performClick()
        compose.waitUntilExactlyOneExists(hasText("Next run will use Gemini 4 Carbon"), 5_000)
        compose.onNodeWithText("Use Auto").performClick()
        compose.onNodeWithTag("conversation_next_model").assertDoesNotExist()
        // Only the effective effort changes; the model remains captured as Auto.
        compose.runOnIdle {
            model.saveConversationModel(
                CHAT_PERSONAL,
                "auto",
                ModelEffort.HIGH,
                null,
                selectingModel = true,
            )
        }
        compose.onNodeWithTag("conversation_next_model").assertDoesNotExist()
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(input(1, "one", "auto"), event(2, "one", "run.completed")),
        )
        compose.runOnIdle { model.history.refresh() }
        compose.waitUntilExactlyOneExists(hasTestTag(ConversationCompletionKey), 5_000)
        compose.onNodeWithTag("conversation_next_model").assertDoesNotExist()
    }

    @Test
    fun activeNoticeChangesKeepAnOlderMessageAtItsReadingOffset() {
        holdModelSave()
        val rows = buildList {
            for (run in 1..20) {
                val seq = (run - 1) * 3L + 1
                add(input(seq, "run-$run", "auto"))
                add(event(seq + 1, "run-$run", "output.message", """{"content":"Reply $run"}"""))
                if (run < 20) add(event(seq + 2, "run-$run", "run.completed"))
            }
        }
        fixture.setHistoryEvents(CHAT_PERSONAL, rows)
        val _ = open()
        val history = compose.onNodeWithTag("conversation")
        // At the end, the new notice follows into view.
        compose.onNodeWithText("Choose model").performClick()
        compose.waitUntilExactlyOneExists(hasText("Next run will use Gemini 4 Carbon"), 5_000)
        compose.onNodeWithTag("conversation_next_model").assertIsDisplayed()
        compose.onNodeWithText("Use Auto").performClick()
        // Just above the end, the activity is the anchor and its size can change.
        history.performScrollToIndex(1)
        val latestReply = compose.onNodeWithTag("message_${scrollEventId(59)}")
        val atEdge = latestReply.getUnclippedBoundsInRoot()
        compose.onNodeWithText("Choose model").performClick()
        compose.waitForIdle()
        assertEquals(atEdge, latestReply.getUnclippedBoundsInRoot())
        compose.onNodeWithText("Use Auto").performClick()
        assertEquals(atEdge, latestReply.getUnclippedBoundsInRoot())
        history.performScrollToNode(hasTestTag("message_${scrollEventId(35)}"))
        val anchor = compose.onNodeWithTag("message_${scrollEventId(35)}")
        val before = anchor.getUnclippedBoundsInRoot()
        compose.onNodeWithText("Choose model").performClick()
        compose.waitUntil("model save entered HTTP fixture", 5_000) { saves.get() == 1 }
        compose.waitForIdle()
        assertEquals(before, anchor.getUnclippedBoundsInRoot())
        compose.onNodeWithText("Use Auto").performClick()
        assertEquals(before, anchor.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp")
    fun longModelLabelWrapsWithinTheNarrowTranscriptAtDoubleFontScale() {
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(input(1, "one", "auto"), input(2, "two", "next-model")),
        )
        val _ = open(fontScale = 2f)
        val layout =
            compose
                .onNodeWithText("Model changed to Gemini 4 Carbon", useUnmergedTree = true)
                .textLayoutResult()
        assertTrue(layout.lineCount > 1)
        assertFalse(layout.hasVisualOverflow)
        val row = compose.onNodeWithTag("conversation_model_change").getUnclippedBoundsInRoot()
        val viewport = compose.onNodeWithTag("conversation").getUnclippedBoundsInRoot()
        assertTrue(row.left >= viewport.left && row.right <= viewport.right)
    }

    private fun holdModelSave() {
        fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath?.endsWith("/model-selection") == true) {
                saves.incrementAndGet()
                check(releaseSave.await(10, TimeUnit.SECONDS)) { "Model save was not released" }
                MockResponse().setResponseCode(403)
            } else null
        }
    }

    private fun open(fontScale: Float = 1f): ChatListModel =
        openRoute(waitForIdle = true) { model, list ->
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                OkouTheme {
                    Column(Modifier.fillMaxSize()) {
                        Button({
                            model.saveConversationModel(
                                CHAT_PERSONAL,
                                "next-model",
                                null,
                                false,
                                selectingModel = true,
                            )
                        }) {
                            Text("Choose model")
                        }
                        Button({
                            model.saveConversationModel(
                                CHAT_PERSONAL,
                                null,
                                null,
                                false,
                                selectingModel = true,
                            )
                        }) {
                            Text("Use Auto")
                        }
                        ConversationRoute(
                            model.history,
                            CHAT_PERSONAL,
                            list,
                            Modifier.weight(1f),
                            modelOptions = options,
                        )
                    }
                }
            }
        }

    private fun event(seq: Long, run: String, type: String, payload: String = "null") =
        historyEventWire(scrollEventId(seq), seq, type = type, payload = payload, run = run)

    private fun input(seq: Long, run: String, model: String, workflow: Boolean = false): String {
        val trigger =
            if (workflow)
                ",{\"type\":\"automation\",\"workflowId\":\"$WORKFLOW_RELEASE\",\"workflowName\":\"Release checklist\"}"
            else ""
        return event(
            seq,
            run,
            if (workflow) "input.automation" else "input.prompt",
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Input $seq"},{"type":"model","selectedModel":${JsonPrimitive(model)}}$trigger]}}""",
        )
    }

    override fun beforeClose() = releaseSave.countDown()
}

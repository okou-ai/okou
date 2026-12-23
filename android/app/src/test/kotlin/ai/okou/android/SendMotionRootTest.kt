package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
// Real text metrics: the message has to wrap for the transcript to move by its height.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SendMotionRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as ComposerRootApplication

    private val rowIds = List(12) { UUID.randomUUID().toString() }

    @Test
    fun theTranscriptMovesUpWithTheMessageInsteadOfJumping() {
        openHistory()
        tag("message_input").performTextInput(Prompt)
        compose.waitForIdle()
        val above = tag("message_${rowIds.last()}")
        val composer = tag("chat_input_card")
        // The composer folds at the same time, so the travel is measured against its top edge.
        fun room() =
            composer.getUnclippedBoundsInRoot().top.value -
                above.getUnclippedBoundsInRoot().bottom.value
        above.assertIsDisplayed()
        val before = room()
        val rooms = mutableListOf<Float>()
        compose.runWithManualClock {
            desc("Send").performClick()
            repeat(30) {
                compose.mainClock.advanceTimeByFrame()
                rooms += room()
            }
        }
        val eventId = pendingId()
        tag("message_body_$eventId", useUnmergedTree = true).assertIsDisplayed()
        val travel = rooms.last() - before
        assertTrue("room for the message opened by $travel dp: $rooms", travel > 30f)
        assertEquals("the first frame keeps the old view", before, rooms.first(), 1f)
        val steps = (listOf(before) + rooms).zipWithNext { a, b -> b - a }
        assertTrue("the room only grows: $steps", steps.min() >= -1f)
        assertTrue("no frame covers the whole way: $steps", steps.max() < travel * 0.6f)
    }

    @Test
    fun aSlowSendShowsItsMarkOnlyAfterTwoSeconds() {
        openHistory()
        tag("message_input").performTextInput(Prompt)
        compose.runWithManualClock {
            desc("Send").performClick()
            compose.mainClock.advanceTimeBy(OkouMotion.sendingIndicatorDelayMillis - 200L)
            val eventId = pendingId()
            val sending = str(ai.okou.android.core.ui.R.string.composer_sending)
            messageDelivery(eventId, sending).assertDoesNotExist()
            tag("message_delivery_indicator", useUnmergedTree = true).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(500)
            messageDelivery(eventId, sending).assertExists()
            tag("message_delivery_indicator", useUnmergedTree = true).assertIsDisplayed()
        }
    }

    @Test
    fun theJumpToTheLatestMessageGlides() {
        openHistory()
        tag("conversation").performScrollToIndex(6)
        compose.waitForIdle()
        // The newest row joins the lazy layout late. Track a row that is visible
        // throughout the jump, even when the user bubble height changes.
        val anchor = tag("message_${rowIds[rowIds.size / 2]}").assertIsDisplayed()
        val tops = mutableListOf<Float>()
        compose.runWithManualClock {
            tag("conversation_jump").performClick()
            repeat(24) {
                compose.mainClock.advanceTimeByFrame()
                tops += anchor.top()
            }
        }
        tag("message_${rowIds.last()}").assertIsDisplayed()
        assertTrue("the transcript slides into place: $tops", tops.distinct().size > 5)
        assertEquals(tops.sortedDescending(), tops)
    }

    private fun openHistory() {
        val rows =
            rowIds.mapIndexed { index, id ->
                historyEventWire(
                    id,
                    index + 1L,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt $index"}]}}""",
                )
            } +
                historyEventWire(
                    UUID.randomUUID().toString(),
                    rowIds.size + 1L,
                    type = "run.completed",
                    payload = "null",
                )
        val api = app.fixture.chats
        api.historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
        val original = api.historyRows
        api.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) original(request)
            else {
                val since = checkNotNull(url.queryParameter("sinceSeqId")).toInt()
                val last = Json.parseToJsonElement(rows.last()).jsonObject.getValue("id")
                jsonResponse(
                    """{"rows":[${rows.drop(since).joinToString(",")}],"cursor":{"lastEventId":$last,"lastSeqId":${rows.size}},"hasMore":false}""",
                )
            }
        }
        app.contextGate.countDown()
        waitExists(hasText("Personal chat"), 10_000)
        text("Personal chat").performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        waitExists(hasTestTag("message_${rowIds.last()}"), 10_000)
        compose.waitForIdle()
    }

    private fun pendingId() =
        checkNotNull(
                editor
                    ?.uiState
                    ?.value
                    ?.entry(ai.okou.android.chat.ComposerTarget(CHAT_PERSONAL))
                    ?.pending,
            )
            .eventId

    private fun SemanticsNodeInteraction.top() = getUnclippedBoundsInRoot().top.value

    private companion object {
        const val Prompt = "Fly from the composer to the bubble and land on two lines of text"
    }
}

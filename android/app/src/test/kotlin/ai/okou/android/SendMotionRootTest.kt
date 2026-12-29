package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.compose.ui.test.*
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
// Real text metrics: the message has to wrap for the transcript to move by its height.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SendMotionRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as ComposerRootApplication

    private val rowIds = List(12) { UUID.randomUUID().toString() }

    @Test
    fun aSlowSendShowsItsMarkOnlyAfterTwoSeconds() {
        openHistory()
        tag("message_input").performTextInput(Prompt)
        compose.runWithManualClock {
            desc("Send").performClick()
            compose.mainClock.advanceTimeBy(OkouMotion.sendingIndicatorDelayMillis - 200L)
            val eventId = pendingId()
            val sending = str(UiR.string.composer_sending)
            messageDelivery(eventId, sending).assertDoesNotExist()
            tag("message_delivery_indicator", useUnmergedTree = true).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(500)
            messageDelivery(eventId, sending).assertExists()
            tag("message_delivery_indicator", useUnmergedTree = true).assertIsDisplayed()
        }
    }

    private fun openHistory() {
        val rows =
            rowIds.mapIndexed { index, id ->
                promptEventWire(id, index + 1L, "Prompt $index")
            } + completedEventWire(UUID.randomUUID().toString(), rowIds.size + 1L)
        val api = app.fixture.chats
        api.historyCatchUp = { emptyCatchUpResponse() }
        val original = api.historyRows
        api.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) original(request)
            else {
                val since = checkNotNull(url.queryParameter("sinceSeqId")).toInt()
                val last = parseJsonObject(rows.last()).getValue("id")
                """{"rows":[${rows.drop(since).joinToString(",")}],"cursor":{"lastEventId":$last,"lastSeqId":${rows.size}},"hasMore":false}"""
                    .toJsonResponse()
            }
        }
        app.contextGate.countDown()
        awaitLabel("Personal chat").performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        waitExists(hasTestTag("message_${rowIds.last()}"))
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

    private companion object {
        const val Prompt = "Fly from the composer to the bubble and land on two lines of text"
    }
}

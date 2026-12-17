package ai.okou.android

import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.TextDisposition
import ai.okou.android.core.ui.R as UiR
import android.content.ClipboardManager
import android.os.Build
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
internal class ChatSendReceiptRootTest : ChatComposerRootTestFixture() {
    @Test
    fun rejectedFirstSendRestoresBothEditsAndShowsFeedbackAgainOnRetry() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        app.fixture.rejectSend = true
        compose.onNodeWithText("New chat").performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        val prompt = "Keep my rejected first input"
        val newer = "Edited while sending"
        val input = compose.onNodeWithTag("message_input")
        val send = compose.onNodeWithContentDescription("Send")
        val destination = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)
        val message = app.getString(R.string.composer_first_send_rejected)
        val inFeedback = hasText(message) and hasAnyAncestor(hasTestTag("conversation_feedback"))
        val notice = compose.onNode(inFeedback)
        input.performTextInput(prompt)
        send.performClick()
        awaitConversation {
            app.fixture.requests.any { it.requestUrl?.encodedPath == "/api/chat/events" }
        }
        val pending = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
        messageDelivery(pending.eventId, "Sending…").assertIsDisplayed()
        messageText(pending.eventId, prompt).assertIsDisplayed()
        destination.assertDoesNotExist()
        input.assertContentDescriptionEquals("Message")
        input.performTextInput(newer)
        app.sendGate.countDown()

        compose.waitUntilExactlyOneExists(inFeedback, 10_000)
        notice.assertIsDisplayed()
        compose.onAllNodes(hasText(message)).assertCountEquals(1)
        input.assertTextContains("$prompt\n\n$newer")
        messageText(pending.eventId, prompt).assertDoesNotExist()
        send.assertIsEnabled()
        val card = compose.onNodeWithTag("chat_input_card")
        val cardBounds = card.getUnclippedBoundsInRoot()
        destination.assertHasClickAction()
        assertTrue(
            notice.getUnclippedBoundsInRoot().bottom < destination.getUnclippedBoundsInRoot().top,
        )
        send.performClick()
        awaitConversation {
            app.fixture.requests.count { it.requestUrl?.encodedPath == "/api/chat/events" } == 2 &&
                editor?.uiState?.value?.canSend(ComposerTarget()) == true
        }
        notice.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(5_500)
        compose.waitUntilExactlyOneExists(inFeedback, 10_000)
        notice.assertIsDisplayed()
        compose.onAllNodes(hasText(message)).assertCountEquals(1)
        assertEquals(cardBounds, card.getUnclippedBoundsInRoot())
        input.assertTextContains("$prompt\n\n$newer")
        assertTrue(app.fixture.created.isEmpty())
        assertTrue(app.fixture.inputs.isEmpty())

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("New chat").performClick()
        input.assertTextContains("$prompt\n\n$newer")
        compose.onNodeWithText(message).assertDoesNotExist()
    }

    @Test
    fun rejectionWhileInAnotherChatRestoresTheDraftWithoutMovingItsFeedback() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        app.fixture.rejectSend = true
        compose.onNodeWithText("New chat").performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        val prompt = "Draft stays here after leaving"
        val input = compose.onNodeWithTag("message_input")
        input.performTextInput(prompt)
        compose.onNodeWithContentDescription("Send").performClick()
        awaitConversation {
            app.fixture.requests.any { it.requestUrl?.encodedPath == "/api/chat/events" }
        }

        val back = compose.onNodeWithContentDescription("Back")
        back.performClick()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        app.sendGate.countDown()
        awaitConversation {
            editor?.uiState?.value?.entry(ComposerTarget())?.text == prompt
        }
        val notice = compose.onNodeWithText(app.getString(R.string.composer_first_send_rejected))
        notice.assertDoesNotExist()

        back.performClick()
        compose.onNodeWithText("New chat").performClick()
        input.assertTextContains(prompt)
        notice.assertDoesNotExist()
    }

    @Test
    fun rejectedExistingChatSendCanBeRetriedInTheSameSlot() {
        val app = compose.activity.application as ComposerRootApplication
        app.fixture.rejectSend = true
        app.fixture.chats.historyCatchUp = {
            jsonResponse("""{"events":{},"notFoundThreads":[]}""")
        }
        app.contextGate.countDown()
        val target = ComposerTarget(CHAT_PERSONAL)
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        val prompt = "Keep this bubble when the server refuses it"
        compose.onNodeWithTag("message_input").performTextInput(prompt)
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        awaitConversation {
            app.fixture.requests.any { it.requestUrl?.encodedPath == "/api/chat/events" }
        }
        val eventId = checkNotNull(editor?.uiState?.value?.entry(target)?.pending).eventId
        val bubble = compose.onNodeWithTag("message_body_$eventId", useUnmergedTree = true)
        val indicator = compose.onNodeWithTag("message_delivery_indicator", useUnmergedTree = true)
        messageDelivery(eventId, "Sending…").assertIsDisplayed()
        val sendingBubble = bubble.getUnclippedBoundsInRoot()
        val sendingIndicator = indicator.getUnclippedBoundsInRoot()

        app.sendGate.countDown()
        awaitConversation {
            editor?.uiState?.value?.entry(target)?.receipt?.disposition == TextDisposition.Rejected
        }
        messageDelivery(eventId, "Sending…").assertDoesNotExist()
        messageDelivery(eventId, app.getString(R.string.history_rejected)).assertIsDisplayed()
        messageText(eventId, prompt).assertIsDisplayed()
        assertEquals(sendingBubble, bubble.getUnclippedBoundsInRoot())
        assertEquals(sendingIndicator, indicator.getUnclippedBoundsInRoot())
        compose.onAllNodes(hasText(prompt), useUnmergedTree = true).assertCountEquals(1)

        val retryGate = CountDownLatch(1)
        val releaseHistory = CountDownLatch(1)
        // The queued history row can otherwise take over before the receipt-only assertion.
        app.fixture.beforeHistoryReturn = { threadId ->
            if (threadId == target.threadId && app.fixture.inputs.containsKey(eventId))
                releaseHistory.await()
        }
        app.fixture.beforeSendReturn = { retryGate.await() }
        app.fixture.rejectSend = false
        val input = compose.onNodeWithTag("message_input")
        try {
            input.performTextInput("Keep this newer draft")
            compose
                .onNode(
                    androidx.compose.ui.test.hasContentDescription(
                        app.getString(R.string.composer_retry),
                    ) and hasClickAction(),
                    useUnmergedTree = true,
                )
                .assertIsEnabled()
                .assertTouchWidthIsEqualTo(48.dp)
                .assertTouchHeightIsEqualTo(48.dp)
                .performTouchInput { click(Offset(5.dp.toPx(), center.y)) }
            awaitConversation { app.fixture.inputs.containsKey(eventId) }
            messageDelivery(eventId, "Sending…").assertIsDisplayed()
            assertEquals(sendingBubble, bubble.getUnclippedBoundsInRoot())
            assertEquals(sendingIndicator, indicator.getUnclippedBoundsInRoot())
            compose
                .onNodeWithContentDescription(app.getString(R.string.composer_retry))
                .assertDoesNotExist()
            compose.onAllNodes(hasText(prompt), useUnmergedTree = true).assertCountEquals(1)
            val sends =
                app.fixture.requests.filter { it.requestUrl?.encodedPath == "/api/chat/events" }
            assertEquals(2, sends.size)
            assertEquals(sends[0].body.clone().readUtf8(), sends[1].body.clone().readUtf8())
            input.assertTextContains("Keep this newer draft")

            retryGate.countDown()
            awaitConversation {
                editor?.uiState?.value?.entry(target)?.receipt?.disposition ==
                    TextDisposition.Accepted
            }
            messageDelivery(eventId, "Sending…").assertDoesNotExist()
            messageText(eventId, prompt).assertIsDisplayed()
            val acceptedBubble = bubble.getUnclippedBoundsInRoot()
            assertEquals(sendingBubble.left, acceptedBubble.left)
            assertEquals(sendingBubble.width, acceptedBubble.width)
            assertEquals(sendingBubble.height, acceptedBubble.height)
            input.assertTextContains("Keep this newer draft")
            val queue = hasTestTag("open_conversation_queue")
            compose.onNode(queue).assertDoesNotExist()

            releaseHistory.countDown()
            compose.waitUntilExactlyOneExists(hasText("Waiting to start"), 10_000)
            messageText(eventId, prompt).assertIsDisplayed()
            compose.onNode(queue).assertDoesNotExist()
        } finally {
            retryGate.countDown()
            releaseHistory.countDown()
        }
    }

    @Test
    fun firstSendKeepsItsAcknowledgedBubbleWhenQueueStatusArrivesBeforeHistory() =
        assertAcknowledgedSendStaysVisibleBeforeHistory(newChat = true)

    @Test
    fun firstSendKeepsOkouVisibleWhenClaimStatusArrivesBeforeHistory() =
        assertAcknowledgedSendStaysVisibleBeforeHistory(newChat = true, claimed = true)

    @Test
    fun firstSendReplacesTheWaitingHeaderWithTheAccessMessageWhenHistoryIsDenied() =
        assertAcknowledgedSendStaysVisibleBeforeHistory(newChat = true, historyDenied = true)

    @Test
    fun existingChatKeepsItsAcknowledgedBubbleWhenQueueStatusArrivesBeforeHistory() =
        assertAcknowledgedSendStaysVisibleBeforeHistory(newChat = false)

    private fun assertAcknowledgedSendStaysVisibleBeforeHistory(
        newChat: Boolean,
        claimed: Boolean = false,
        historyDenied: Boolean = false,
    ) {
        val app = compose.activity.application as ComposerRootApplication
        app.fixture.inputDisposition = if (claimed) "consumed" else "queued"
        val releaseList = CountDownLatch(if (newChat && claimed) 1 else 0)
        app.fixture.beforeListReturn = { if (it) releaseList.await() }
        val queueStatusRequested = CountDownLatch(1)
        val releaseQueueStatus = CountDownLatch(1)
        val historyRequested = CountDownLatch(1)
        val releaseHistory = CountDownLatch(1)
        val deliveredId = UUID.randomUUID().toString()
        app.fixture.beforeInputStatusReturn = {
            queueStatusRequested.countDown()
            releaseQueueStatus.await()
        }
        val api = app.fixture.chats
        api.historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
        val originalResponse = api.commandResponse
        api.commandResponse = response@{ request ->
            val url = checkNotNull(request.requestUrl)
            if (!url.encodedPath.endsWith("/event-rows")) return@response originalResponse(request)
            val (eventId, input) =
                app.fixture.inputs.entries.singleOrNull()
                    ?: return@response originalResponse(request)
            val threadId = input.getValue("threadId").jsonPrimitive.content
            val since = checkNotNull(url.queryParameter("sinceSeqId")).toLong()
            if (url.pathSegments[2] != threadId || since >= 41)
                return@response originalResponse(request)
            historyRequested.countDown()
            releaseHistory.await()
            if (historyDenied) return@response MockResponse().setResponseCode(403)
            val payload = """{"userMessage":${input.getValue("userMessage")}}"""
            val delivered =
                historyEventWire(
                    deliveredId,
                    41,
                    threadId,
                    "input.prompt",
                    payload,
                    revoke = eventId,
                )
            val events = buildList {
                if (since < 40) {
                    add(
                        historyEventWire(
                            eventId,
                            40,
                            threadId,
                            "input.prompt",
                            payload,
                            run = null,
                        ),
                    )
                }
                add(delivered)
            }
            jsonResponse(
                """{"rows":[${events.joinToString(",")}],"cursor":{"lastEventId":"$deliveredId","lastSeqId":41},"hasMore":false}""",
            )
        }
        app.contextGate.countDown()
        try {
            val title = if (newChat) "New chat" else "Personal chat"
            compose.waitUntilExactlyOneExists(hasText(title), 10_000)
            compose.onNodeWithText(title).performClick()
            captureOwners()
            val history = compose.runOnIdle {
                val session =
                    ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value
                val opening = session.opening as? OpeningWorkspace.Authorized
                checkNotNull(session.ready?.chats ?: opening?.chats).history
            }
            awaitConversation {
                editor?.uiState?.value?.journal != null &&
                    (newChat || history.uiState.value.phase == HistoryPhase.Ready)
            }
            val prompt = "Keep the acknowledged message visible"
            compose.onNodeWithTag("message_input").performTextInput(prompt)
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            // The request can reach the fixture before Compose places the pending bubble.
            awaitConversation {
                val id = app.fixture.inputs.keys.singleOrNull() ?: return@awaitConversation false
                messageText(id, prompt).isDisplayed() &&
                    messageDelivery(id, "Sending…").isDisplayed()
            }
            val (eventId, input) = app.fixture.inputs.entries.single()
            val target = ComposerTarget(input.getValue("threadId").jsonPrimitive.content)

            app.sendGate.countDown()
            awaitConversation {
                editor?.uiState?.value?.entry(target)?.receipt?.disposition ==
                    TextDisposition.Accepted
            }
            messageDelivery(eventId, "Sending…").assertDoesNotExist()
            val acknowledged =
                messageText(eventId, prompt).assertIsDisplayed().getUnclippedBoundsInRoot()
            compose.onNodeWithTag("open_conversation_queue").assertDoesNotExist()
            compose.onNodeWithText("Waiting to start").assertIsDisplayed()
            val avatar = compose.onNodeWithTag("conversation_reply_avatar", useUnmergedTree = true)
            avatar.assertIsDisplayed()

            if (newChat && claimed) {
                // Promote while the accepted prompt and waiting header are already visible.
                // Checking only after idle misses the empty layout during position restoration.
                compose.mainClock.autoAdvance = false
                try {
                    releaseList.countDown()
                    compose.waitUntil("waiting header through list confirmation", 10_000) {
                        compose.mainClock.advanceTimeByFrame()
                        messageText(eventId, prompt).assertIsDisplayed()
                        avatar.assertIsDisplayed()
                        compose.onNodeWithText("Waiting to start").assertIsDisplayed()
                        compose.onNodeWithText("New conversation").isDisplayed()
                    }
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            }
            if (!newChat) {
                // The existing composer checks the last accepted send when its activity resumes.
                compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            }
            awaitConversation { queueStatusRequested.count == 0L && historyRequested.count == 0L }
            releaseQueueStatus.countDown()
            awaitConversation {
                editor?.uiState?.value?.entry(target)?.receipt?.disposition ==
                    if (claimed) TextDisposition.Consumed else TextDisposition.Queued
            }
            compose.onNodeWithTag("open_conversation_queue").assertDoesNotExist()
            compose.onNodeWithText("Waiting to start").assertIsDisplayed()
            avatar.assertIsDisplayed()
            compose
                .onNodeWithContentDescription(app.getString(R.string.controls_stop))
                .assertDoesNotExist()
            val queued = messageText(eventId, prompt).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertEquals(acknowledged.left, queued.left)
            assertEquals(acknowledged.right, queued.right)
            messageDelivery(eventId, "Sending…").assertDoesNotExist()

            releaseHistory.countDown()
            if (historyDenied) {
                awaitConversation { history.uiState.value.phase == HistoryPhase.Missing }
                compose
                    .onNodeWithText(app.getString(UiR.string.history_missing))
                    .assertIsDisplayed()
                messageText(eventId, prompt).assertDoesNotExist()
                compose.onNodeWithText("Waiting to start").assertDoesNotExist()
                avatar.assertDoesNotExist()
                return
            }
            compose.waitUntilExactlyOneExists(hasTestTag("message_$deliveredId"), 10_000)
            messageText(deliveredId, prompt).assertIsDisplayed()
            messageText(eventId, prompt).assertDoesNotExist()
            compose.onNodeWithTag("open_conversation_queue").assertDoesNotExist()
            compose.onNodeWithText("Waiting to start").assertDoesNotExist()
            compose.onNodeWithText("Working…").assertIsDisplayed()
            avatar.assertIsDisplayed()
            assertEquals(1, app.fixture.inputs.size)
        } finally {
            releaseList.countDown()
            releaseQueueStatus.countDown()
            releaseHistory.countDown()
        }
    }

    @Test
    fun activeStopScrollsWithTheTranscriptInsteadOfAppearingInTheToolbar() {
        val app = compose.activity.application as ComposerRootApplication
        val api = app.fixture.chats
        val lastId = UUID.randomUUID().toString()
        val rows =
            (1L..24L).map { sequence ->
                historyEventWire(
                    id = if (sequence == 24L) lastId else UUID.randomUUID().toString(),
                    seq = sequence,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt $sequence"}]}}""",
                )
            }
        api.historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
        val originalHistory = api.historyRows
        api.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) originalHistory(request)
            else {
                val since = checkNotNull(url.queryParameter("sinceSeqId")).toInt()
                jsonResponse(
                    """{"rows":[${rows.drop(since).joinToString(",")}],"cursor":{"lastEventId":"$lastId","lastSeqId":${rows.size}},"hasMore":false}""",
                )
            }
        }
        app.contextGate.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        captureOwners()

        val stop = hasContentDescription(app.getString(R.string.controls_stop))
        val inlineStop = stop and hasAnyAncestor(hasTestTag("conversation"))
        compose.waitUntilExactlyOneExists(inlineStop, 10_000)
        compose.onNode(stop).assertIsDisplayed().assertHasClickAction()

        val transcript = compose.onNodeWithTag("conversation")
        transcript.performScrollToIndex(12)
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_jump"), 5_000)
        compose
            .onNodeWithContentDescription(app.getString(R.string.chat_actions))
            .assertIsDisplayed()
        compose.onNode(stop).assertIsNotDisplayed()

        compose.onNodeWithTag("conversation_jump").performClick()
        compose.waitUntilExactlyOneExists(inlineStop, 5_000)
        compose.onNode(stop).assertIsDisplayed().assertHasClickAction()
    }

    @Test
    fun unclaimedSteerKeepsItsTimelineBubbleThroughStopAndTheNextRunClaim() {
        val app = compose.activity.application as ComposerRootApplication
        val api = app.fixture.chats
        val initialId = UUID.randomUUID().toString()
        val replyId = UUID.randomUUID().toString()
        val steerId = UUID.randomUUID().toString()
        val claimedId = UUID.randomUUID().toString()
        val nextRun = UUID.randomUUID().toString()
        val reply = "The initial result"
        val steer = "Check the edge cases"
        val steerPayload =
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$steer"}]}}"""
        val rows =
            CopyOnWriteArrayList(
                listOf(
                    historyEventWire(
                        initialId,
                        1,
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Start the report"}]}}""",
                    ),
                    historyEventWire(replyId, 2, payload = """{"content":"$reply"}"""),
                    historyEventWire(
                        steerId,
                        3,
                        type = "input.prompt",
                        payload = steerPayload,
                        run = null,
                    ),
                ),
            )
        api.historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
        val originalHistory = api.historyRows
        api.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) originalHistory(request)
            else {
                val since = checkNotNull(url.queryParameter("sinceSeqId")).toInt()
                val current = rows.toList()
                val lastId = Json.parseToJsonElement(current.last()).jsonObject.getValue("id")
                jsonResponse(
                    """{"rows":[${current.drop(since).joinToString(",")}],"cursor":{"lastEventId":$lastId,"lastSeqId":${current.size}},"hasMore":false}""",
                )
            }
        }
        val originalCommand = api.commandResponse
        api.commandResponse = { request ->
            val body =
                if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events"
                )
                    Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                else null
            if (body != null && body["interruptsRunId"] == JsonPrimitive(HISTORY_RUN)) {
                val stopId = body.getValue("clientEventId").jsonPrimitive.content
                rows.add(historyEventWire(stopId, 4, type = "control.interrupt", payload = "null"))
                jsonResponse("""{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}""")
                    .setResponseCode(201)
            } else originalCommand(request)
        }
        app.contextGate.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        captureOwners()
        val bubble = messageText(steerId, steer)
        val working = hasText(app.getString(R.string.conversation_processing))
        val stop = hasContentDescription(app.getString(R.string.controls_stop)) and isEnabled()
        val waiting = hasText(app.getString(R.string.conversation_run_queued))
        val queue = compose.onNodeWithTag("open_conversation_queue")
        compose.waitUntilExactlyOneExists(working, 10_000)
        compose.waitUntilExactlyOneExists(stop, 10_000)
        val steerBounds = bubble.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(messageText(replyId, reply).getUnclippedBoundsInRoot().bottom <= steerBounds.top)
        assertTrue(compose.onNode(working).getUnclippedBoundsInRoot().top >= steerBounds.bottom)
        queue.assertDoesNotExist()

        compose.onNode(stop).performClick()
        compose.waitUntilExactlyOneExists(waiting, 10_000)
        bubble.assertIsDisplayed()
        compose.onNode(stop).assertDoesNotExist()
        queue.assertDoesNotExist()

        rows.add(
            historyEventWire(
                claimedId,
                5,
                type = "input.prompt",
                payload = steerPayload,
                run = nextRun,
                revoke = steerId,
            ),
        )
        compose.runOnIdle {
            checkNotNull(
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready,
                )
                .chats
                .history
                .refresh()
        }
        compose.waitUntilExactlyOneExists(hasTestTag("message_$claimedId"), 10_000)
        messageText(claimedId, steer).assertIsDisplayed()
        compose.onAllNodes(hasText(steer), useUnmergedTree = true).assertCountEquals(1)
        compose.onNode(working).assertIsDisplayed()
        compose.onNode(waiting).assertDoesNotExist()
        queue.assertDoesNotExist()
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun rejectedRecoveryContinuationRetriesFromItsBubbleAndKeepsTheDraft() {
        val app = compose.activity.application as DraftModelRootApplication
        val remote = RecoveryApiFixture(app.fixture.chats)
        remote.set(RecoveryApiFixture.input(), RecoveryApiFixture.failure("execution_timeout"))
        remote.send = {
            app.sendGate.await()
            jsonResponse("""{"error":{"code":"INVALID_INPUT","message":"Input rejected"}}""")
                .setResponseCode(422)
        }
        app.contextGate.countDown()
        try {
            compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
            compose.onNodeWithText("Personal chat").performClick()
            val input = compose.onNodeWithTag("message_input")
            input.performTextInput("Keep this unsent draft")
            val continueAction =
                hasText(app.getString(R.string.recovery_continue)) and hasClickAction()
            compose.waitUntilExactlyOneExists(continueAction, 10_000)
            compose.onNode(continueAction).performClick()
            awaitConversation { remote.inputs.isNotEmpty() }
            val submitted = remote.inputs.single()
            val id = submitted.getValue("clientEventId").jsonPrimitive.content
            val retry = app.getString(R.string.composer_retry)
            messageDelivery(id, "Sending…").assertExists()
            messageText(id, "continue").assertExists()
            compose.onNodeWithText(retry).assertDoesNotExist()

            app.sendGate.countDown()
            val bubbleRetry =
                hasContentDescription(retry) and
                    hasClickAction() and
                    hasAnyAncestor(hasTestTag("message_$id"))
            awaitConversation {
                compose
                    .onAllNodes(bubbleRetry, useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .size == 1
            }
            messageDelivery(id, app.getString(R.string.history_rejected)).assertExists()
            compose.onNode(continueAction).assertDoesNotExist()
            compose.onNodeWithText(retry).assertDoesNotExist()
            remote.send = {
                jsonResponse("""{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}""")
                    .setResponseCode(201)
            }
            compose.onNode(bubbleRetry, useUnmergedTree = true).performClick()
            awaitConversation { remote.inputs.size == 2 }
            assertEquals(submitted, remote.inputs.last())
            input.assertTextContains("Keep this unsent draft")
        } finally {
            app.sendGate.countDown()
        }
    }

    @Test
    @Config(sdk = [32, 35], shadows = [ConversationClipboardShadow::class])
    fun provisionalConversationKeepsUnsupportedLinksReadOnlyAndReportsCopyOutcome() {
        val app = compose.activity.application as ComposerRootApplication
        if (Build.VERSION.SDK_INT == 32) {
            shadowOf(app)
                .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
        val prompt = "Ask from a provisional conversation"
        val url = "https://example.org/provisional"
        val reply = "A provisional reply.\n\n$url\n\n| ID | Task |\n| --- | --- |\n| 1 | Ship |"
        val table = "ID\tTask\n1\tShip"
        val wholeReply = "A provisional reply.\n\n$url\n\n$table"
        app.fixture.chats.historyCatchUp = {
            jsonResponse("""{"events":{},"notFoundThreads":[]}""")
        }
        val previous = app.fixture.chats.commandResponse
        app.fixture.chats.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            val provisionalId =
                app.fixture.created.firstOrNull()?.get("clientThreadId")?.jsonPrimitive?.content
            if (
                provisionalId != null &&
                    request.method == "GET" &&
                    path == "/api/chat-threads/$provisionalId/event-rows"
            ) {
                val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0L
                val received =
                    app.fixture.inputs.values.any {
                        it["threadId"]?.jsonPrimitive?.content == provisionalId
                    }
                val rows =
                    if (since == 0L && received) {
                        // The reply arrives before the first input's canonical receipt.
                        listOf(
                            historyEventWire(
                                "55241000-0000-4000-8000-000000000002",
                                41,
                                thread = provisionalId,
                                payload = buildJsonObject { put("content", reply) }.toString(),
                            ),
                            historyEventWire(
                                "55241000-0000-4000-8000-000000000003",
                                42,
                                thread = provisionalId,
                                type = "run.completed",
                                payload = "null",
                            ),
                        )
                    } else emptyList()
                val cursor =
                    if (!received) """{"lastEventId":null,"lastSeqId":$since}"""
                    else """{"lastEventId":"55241000-0000-4000-8000-000000000003","lastSeqId":42}"""
                jsonResponse(
                    """{"rows":[${rows.joinToString(",")}],"cursor":$cursor,"hasMore":false}""",
                )
            } else previous(request)
        }
        app.contextGate.countDown()
        try {
            compose.onNodeWithText("New chat").performClick()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }
            compose.onNodeWithTag("message_input").performTextInput(prompt)
            compose.onNodeWithContentDescription("Send").performClick()
            awaitConversation { app.fixture.inputs.size == 1 }
            compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                checkNotNull(session.uiState.value.ready).chats.refresh()
            }
            compose.waitUntilExactlyOneExists(hasContentDescription("Copy reply"), 10_000)
            val firstSend = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(url, useUnmergedTree = true).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                assertTrue(it(layouts))
            }
            val rendered = layouts.single().layoutInput.text
            assertTrue(rendered.getLinkAnnotations(0, rendered.length).isEmpty())

            val copy = compose.onNodeWithContentDescription("Copy reply")
            val copied =
                hasText(app.getString(R.string.conversation_reply_copied)) and
                    hasAnyAncestor(hasTestTag("conversation_feedback"))
            val failed =
                hasText(app.getString(R.string.conversation_reply_copy_failed)) and
                    hasAnyAncestor(hasTestTag("conversation_feedback"))

            val clipboard = compose.runOnIdle {
                compose.activity.getSystemService(ClipboardManager::class.java)
            }
            compose.onNodeWithContentDescription("Copy table").performClick()
            compose.waitUntil(5_000) {
                compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == table }
            }
            val tableCopied =
                hasText(app.getString(UiR.string.conversation_table_copied)) and
                    hasAnyAncestor(hasTestTag("conversation_feedback"))
            if (Build.VERSION.SDK_INT == 32) {
                compose.waitUntilExactlyOneExists(tableCopied, 5_000)
            } else {
                compose.onNode(tableCopied).assertDoesNotExist()
            }

            copy.performClick()
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString() == wholeReply
                }
            }
            if (Build.VERSION.SDK_INT == 32) {
                compose.waitUntilExactlyOneExists(copied, 5_000)
            } else {
                compose.onNode(copied).assertDoesNotExist()
            }

            compose.runOnIdle {
                Shadow.extract<ConversationClipboardShadow>(clipboard).rejection =
                    SecurityException("Clipboard blocked by fixture")
            }
            copy.performClick()
            compose.waitUntilExactlyOneExists(failed, 5_000)
            assertEquals(
                wholeReply,
                compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() },
            )
            assertEquals(
                firstSend.threadId,
                editor?.uiState?.value?.entry(ComposerTarget())?.pending?.threadId,
            )
        } finally {
            app.sendGate.countDown()
        }
    }
}

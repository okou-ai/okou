package ai.okou.android

import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.TextDisposition
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
        val destination = compose.onNodeWithTag("composer_destination", useUnmergedTree = true)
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
                .performTouchInput { click(center) }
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
            assertEquals(sendingBubble, bubble.getUnclippedBoundsInRoot())
            input.assertTextContains("Keep this newer draft")
            val queue = hasTestTag("open_conversation_queue")
            compose.onNode(queue).assertDoesNotExist()

            releaseHistory.countDown()
            compose.waitUntilExactlyOneExists(queue, 10_000)
            compose.onNode(queue).performClick()
            compose
                .onNode(
                    hasText(prompt) and
                        hasAnyAncestor(hasTestTag("message_$eventId")) and
                        hasAnyAncestor(hasTestTag("conversation_queue")),
                    useUnmergedTree = true,
                )
                .assertIsDisplayed()
        } finally {
            retryGate.countDown()
            releaseHistory.countDown()
        }
    }

    @Test
    fun firstSendKeepsItsAcknowledgedBubbleWhenQueueStatusArrivesBeforeHistory() =
        assertAcknowledgedSendStaysVisibleBeforeHistory(newChat = true)

    @Test
    fun existingChatKeepsItsAcknowledgedBubbleWhenQueueStatusArrivesBeforeHistory() =
        assertAcknowledgedSendStaysVisibleBeforeHistory(newChat = false)

    private fun assertAcknowledgedSendStaysVisibleBeforeHistory(newChat: Boolean) {
        val app = compose.activity.application as ComposerRootApplication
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
            awaitConversation { app.fixture.inputs.size == 1 }
            val (eventId, input) = app.fixture.inputs.entries.single()
            val target = ComposerTarget(input.getValue("threadId").jsonPrimitive.content)
            messageText(eventId, prompt).assertIsDisplayed()
            messageDelivery(eventId, "Sending…").assertIsDisplayed()

            app.sendGate.countDown()
            awaitConversation {
                editor?.uiState?.value?.entry(target)?.receipt?.disposition ==
                    TextDisposition.Accepted
            }
            messageDelivery(eventId, "Sending…").assertDoesNotExist()
            val acknowledged =
                messageText(eventId, prompt).assertIsDisplayed().getUnclippedBoundsInRoot()
            compose.onNodeWithTag("open_conversation_queue").assertDoesNotExist()

            if (!newChat) {
                // The existing composer checks the last accepted send when its activity resumes.
                compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            }
            awaitConversation { queueStatusRequested.count == 0L && historyRequested.count == 0L }
            releaseQueueStatus.countDown()
            compose.waitUntilExactlyOneExists(hasTestTag("open_conversation_queue"), 10_000)
            compose
                .onNodeWithContentDescription(app.getString(R.string.conversation_queue_count, 1))
                .assertIsDisplayed()
            val queued = messageText(eventId, prompt).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertEquals(acknowledged.left, queued.left)
            assertEquals(acknowledged.right, queued.right)
            messageDelivery(eventId, "Sending…").assertDoesNotExist()

            releaseHistory.countDown()
            compose.waitUntilExactlyOneExists(hasTestTag("message_$deliveredId"), 10_000)
            messageText(deliveredId, prompt).assertIsDisplayed()
            messageText(eventId, prompt).assertDoesNotExist()
            compose.onNodeWithTag("open_conversation_queue").assertDoesNotExist()
            assertEquals(1, app.fixture.inputs.size)
        } finally {
            releaseQueueStatus.countDown()
            releaseHistory.countDown()
        }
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
}

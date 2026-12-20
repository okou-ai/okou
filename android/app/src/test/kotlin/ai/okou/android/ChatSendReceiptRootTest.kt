package ai.okou.android

import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftInput
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.TextDisposition
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.push.NotificationDestination
import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.SemanticsNodeInteraction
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
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
internal class ChatSendReceiptRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as ComposerRootApplication

    @Test
    fun rejectedFirstSendRestoresBothEditsAndShowsFeedbackAgainOnRetry() {
        val prompt = "Keep my rejected first input"
        val newer = "Edited while sending"
        val fixture = app.fixture
        startRejectedNewChat(prompt)
        val input = tag("message_input")
        val send = desc("Send")
        val destination = tag("composer_destination", useUnmergedTree = true)
        val message = str(R.string.composer_first_send_rejected)
        val inFeedback = feedbackMatcher(message)
        val notice = compose.onNode(inFeedback)
        val pending = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
        assertDisplayed(
            messageDelivery(pending.eventId, "Sending…"),
            messageText(pending.eventId, prompt),
        )
        destination.assertDoesNotExist()
        input.assertContentDescriptionEquals("Message")
        input.performTextInput(newer)
        app.sendGate.countDown()
        fun assertSingleNotice() {
            waitExists(inFeedback)
            notice.assertIsDisplayed()
            compose.onAllNodes(hasText(message)).assertCountEquals(1)
        }
        assertSingleNotice()
        input.assertTextContains("$prompt\n\n$newer")
        messageText(pending.eventId, prompt).assertDoesNotExist()
        send.assertIsEnabled()
        val card = tag("chat_input_card")
        val cardBounds = card.bounds()
        destination.assertHasClickAction()
        assertTrue(notice.bounds().bottom < destination.bounds().top)
        send.performClick()
        awaitConversation {
            fixture.sendRequests().size == 2 &&
                editor?.uiState?.value?.canSend(ComposerTarget()) == true
        }
        notice.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(5_500)
        assertSingleNotice()
        assertEquals(cardBounds, card.bounds())
        input.assertTextContains("$prompt\n\n$newer")
        assertTrue(fixture.created.isEmpty())
        assertTrue(fixture.inputs.isEmpty())
        desc("Back").performClick()
        text("New chat").performClick()
        input.assertTextContains("$prompt\n\n$newer")
        text(message).assertDoesNotExist()
    }

    @Test
    fun rejectionWhileInAnotherChatRestoresTheDraftWithoutMovingItsFeedback() {
        val prompt = "Draft stays here after leaving"
        startRejectedNewChat(prompt)
        val input = tag("message_input")
        val back = desc("Back")
        back.performClick()
        openChat("Personal chat", capture = false)
        app.sendGate.countDown()
        awaitConversation { editor?.uiState?.value?.entry(ComposerTarget())?.text == prompt }
        val notice = text(str(R.string.composer_first_send_rejected))
        notice.assertDoesNotExist()
        back.performClick()
        text("New chat").performClick()
        input.assertTextContains(prompt)
        notice.assertDoesNotExist()
    }

    @Test
    fun rejectedExistingChatSendCanBeRetriedInTheSameSlot() {
        val fixture = app.fixture
        fixture.rejectSend = true
        fixture.chats.historyCatchUp = { emptyCatchUpResponse() }
        app.contextGate.countDown()
        val target = ComposerTarget(CHAT_PERSONAL)
        openChat("Personal chat", waitJournal = true)
        val prompt = "Keep this bubble when the server refuses it"
        sendPrompt(prompt, checkEnabled = true)
        awaitConversation { fixture.sendRequests().isNotEmpty() }
        val eventId = checkNotNull(editor?.uiState?.value?.entry(target)?.pending).eventId
        val bubble = tag("message_body_$eventId", useUnmergedTree = true)
        val indicator = tag("message_delivery_indicator", useUnmergedTree = true)
        messageDelivery(eventId, "Sending…").assertIsDisplayed()
        val sendingBubble = bubble.bounds()
        val sendingIndicator = indicator.bounds()
        app.sendGate.countDown()
        awaitConversation { receipt(target) == TextDisposition.Rejected }
        messageDelivery(eventId, "Sending…").assertDoesNotExist()
        assertDisplayed(
            messageDelivery(eventId, str(R.string.history_rejected)),
            messageText(eventId, prompt),
        )
        assertEquals(sendingBubble, bubble.bounds())
        assertEquals(sendingIndicator, indicator.bounds())
        compose.onAllNodes(hasText(prompt), useUnmergedTree = true).assertCountEquals(1)
        val retryGate = CountDownLatch(1)
        val releaseHistory = CountDownLatch(1)
        // The queued history row can otherwise take over before the receipt-only assertion.
        fixture.beforeHistoryReturn = { threadId ->
            if (threadId == target.threadId && fixture.inputs.containsKey(eventId))
                releaseHistory.await()
        }
        fixture.beforeSendReturn = { retryGate.await() }
        fixture.rejectSend = false
        val input = tag("message_input")
        releaseLatches(retryGate, releaseHistory) {
            input.performTextInput("Keep this newer draft")
            val retryLabel = str(R.string.composer_retry)
            compose
                .onNode(
                    hasContentDescription(retryLabel) and hasClickAction(),
                    useUnmergedTree = true,
                )
                .assertIsEnabled()
                .assertTouchWidthIsEqualTo(48.dp)
                .assertTouchHeightIsEqualTo(48.dp)
                .performTouchInput { click(Offset(5.dp.toPx(), center.y)) }
            awaitConversation { fixture.inputs.containsKey(eventId) }
            messageDelivery(eventId, "Sending…").assertIsDisplayed()
            assertEquals(sendingBubble, bubble.bounds())
            assertEquals(sendingIndicator, indicator.bounds())
            desc(retryLabel).assertDoesNotExist()
            compose.onAllNodes(hasText(prompt), useUnmergedTree = true).assertCountEquals(1)
            val sends = fixture.sendRequests()
            assertEquals(2, sends.size)
            assertEquals(sends[0].body.clone().readUtf8(), sends[1].body.clone().readUtf8())
            input.assertTextContains("Keep this newer draft")
            retryGate.countDown()
            awaitConversation { receipt(target) == TextDisposition.Accepted }
            val queue = tag("open_conversation_queue")
            assertMissing(messageDelivery(eventId, "Sending…"), queue)
            messageText(eventId, prompt).assertIsDisplayed()
            val acceptedBubble = bubble.bounds()
            assertEquals(sendingBubble.left, acceptedBubble.left)
            assertEquals(sendingBubble.width, acceptedBubble.width)
            assertEquals(sendingBubble.height, acceptedBubble.height)
            input.assertTextContains("Keep this newer draft")
            releaseHistory.countDown()
            waitExists(hasText("Waiting to start"))
            messageText(eventId, prompt).assertIsDisplayed()
            queue.assertDoesNotExist()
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
        val fixture = app.fixture
        fixture.inputDisposition = if (claimed) "consumed" else "queued"
        val releaseList = CountDownLatch(if (newChat && claimed) 1 else 0)
        fixture.beforeListReturn = { if (it) releaseList.await() }
        val queueStatusRequested = CountDownLatch(1)
        val releaseQueueStatus = CountDownLatch(1)
        val historyRequested = CountDownLatch(1)
        val releaseHistory = CountDownLatch(1)
        val deliveredId = UUID.randomUUID().toString()
        fixture.beforeInputStatusReturn = {
            queueStatusRequested.countDown()
            releaseQueueStatus.await()
        }
        val api = fixture.chats
        api.historyCatchUp = { emptyCatchUpResponse() }
        val originalResponse = api.commandResponse
        api.commandResponse = response@{ request ->
            val url = checkNotNull(request.requestUrl)
            if (!url.encodedPath.endsWith("/event-rows")) return@response originalResponse(request)
            val (eventId, input) =
                fixture.inputs.entries.singleOrNull() ?: return@response originalResponse(request)
            val threadId = input.getValue("threadId").jsonPrimitive.content
            val since = checkNotNull(url.queryParameter("sinceSeqId")).toLong()
            if (url.pathSegments[2] != threadId || since >= 41)
                return@response originalResponse(request)
            historyRequested.countDown()
            releaseHistory.await()
            if (historyDenied) return@response httpStatusResponse(403)
            val payload = """{"userMessage":${input.getValue("userMessage")}}"""
            fun row(id: String, seq: Long, run: String? = HISTORY_RUN, revoke: String? = null) =
                historyEventWire(id, seq, threadId, "input.prompt", payload, run, revoke)
            val delivered = row(deliveredId, 41, revoke = eventId)
            val events =
                if (since < 40) listOf(row(eventId, 40, run = null), delivered)
                else listOf(delivered)
            eventRowsResponse(events, "\"$deliveredId\"", 41)
        }
        app.contextGate.countDown()
        releaseLatches(releaseList, releaseQueueStatus, releaseHistory) {
            openChat(if (newChat) "New chat" else "Personal chat")
            val history = compose.runOnIdle {
                val session =
                    ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value
                checkNotNull(
                        session.ready?.chats
                            ?: (session.opening as? OpeningWorkspace.Authorized)?.chats,
                    )
                    .history
            }
            awaitConversation {
                editor?.uiState?.value?.journal != null &&
                    (newChat || history.uiState.value.phase == HistoryPhase.Ready)
            }
            val prompt = "Keep the acknowledged message visible"
            sendPrompt(prompt, checkEnabled = true)
            // The request can reach the fixture before Compose places the pending bubble.
            awaitConversation {
                val id = fixture.inputs.keys.singleOrNull() ?: return@awaitConversation false
                messageText(id, prompt).isDisplayed() &&
                    messageDelivery(id, "Sending…").isDisplayed()
            }
            val (eventId, input) = fixture.inputs.entries.single()
            val target = ComposerTarget(input.getValue("threadId").jsonPrimitive.content)
            app.sendGate.countDown()
            awaitConversation { receipt(target) == TextDisposition.Accepted }
            messageDelivery(eventId, "Sending…").assertDoesNotExist()
            val acknowledged = messageText(eventId, prompt).assertIsDisplayed().bounds()
            val queue = tag("open_conversation_queue")
            val waiting = text("Waiting to start")
            val avatar = tag("conversation_reply_avatar", useUnmergedTree = true)
            fun assertWaitingHeader() {
                queue.assertDoesNotExist()
                assertDisplayed(waiting, avatar)
            }
            assertWaitingHeader()
            if (newChat && claimed) {
                // Promote while the accepted prompt and waiting header are already visible.
                // Checking only after idle misses the empty layout during position restoration.
                compose.runWithManualClock {
                    releaseList.countDown()
                    compose.waitUntil("waiting header through list confirmation", 10_000) {
                        compose.mainClock.advanceTimeByFrame()
                        assertDisplayed(messageText(eventId, prompt), avatar, waiting)
                        text("New conversation").isDisplayed()
                    }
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
                receipt(target) == if (claimed) TextDisposition.Consumed else TextDisposition.Queued
            }
            assertWaitingHeader()
            desc(str(R.string.controls_stop)).assertDoesNotExist()
            val queued = messageText(eventId, prompt).assertIsDisplayed().bounds()
            assertEquals(acknowledged.left, queued.left)
            assertEquals(acknowledged.right, queued.right)
            messageDelivery(eventId, "Sending…").assertDoesNotExist()
            releaseHistory.countDown()
            if (historyDenied) {
                awaitConversation { history.uiState.value.phase == HistoryPhase.Missing }
                text(str(UiR.string.history_missing)).assertIsDisplayed()
                assertMissing(messageText(eventId, prompt), waiting, avatar)
                return@releaseLatches
            }
            waitExists(hasTestTag("message_$deliveredId"))
            assertDisplayed(messageText(deliveredId, prompt), text("Working…"), avatar)
            assertMissing(messageText(eventId, prompt), queue, waiting)
            assertEquals(1, fixture.inputs.size)
        }
    }

    @Test
    fun activeStopScrollsWithTheTranscriptInsteadOfAppearingInTheToolbar() {
        val rows = (1L..24L).map { promptEvent(it, "Prompt $it") }
        installPersonalHistory(app.fixture.chats) { rows }
        app.contextGate.countDown()
        openChat("Personal chat")
        val stop = hasContentDescription(str(R.string.controls_stop))
        val inlineStop = stop and hasAnyAncestor(hasTestTag("conversation"))
        waitExists(inlineStop)
        compose.onNode(stop).assertIsDisplayed().assertHasClickAction()
        tag("conversation").performScrollToIndex(12)
        waitExists(hasTestTag("conversation_jump"), 5_000)
        desc(str(R.string.chat_actions)).assertIsDisplayed()
        compose.onNode(stop).assertIsNotDisplayed()
        tag("conversation_jump").performClick()
        waitExists(inlineStop, 5_000)
        compose.onNode(stop).assertIsDisplayed().assertHasClickAction()
    }

    @Test
    fun unclaimedSteerKeepsItsTimelineBubbleThroughStopAndTheNextRunClaim() {
        val api = app.fixture.chats
        val replyId = UUID.randomUUID().toString()
        val steerId = UUID.randomUUID().toString()
        val claimedId = UUID.randomUUID().toString()
        val reply = "The initial result"
        val steer = "Check the edge cases"
        val rows =
            CopyOnWriteArrayList(
                listOf(
                    promptEvent(1, "Start the report"),
                    historyEventWire(replyId, 2, payload = """{"content":"$reply"}"""),
                    promptEvent(3, steer, id = steerId, run = null),
                ),
            )
        installPersonalHistory(api) { rows.toList() }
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
                createdEventResponse()
            } else originalCommand(request)
        }
        app.contextGate.countDown()
        openChat("Personal chat")
        val bubble = messageText(steerId, steer)
        val working = hasText(str(R.string.conversation_processing))
        val stop = hasContentDescription(str(R.string.controls_stop)) and isEnabled()
        val waiting = hasText(str(R.string.conversation_run_queued))
        val queue = tag("open_conversation_queue")
        waitExists(working)
        waitExists(stop)
        val steerBounds = bubble.assertIsDisplayed().bounds()
        assertTrue(messageText(replyId, reply).bounds().bottom <= steerBounds.top)
        assertTrue(compose.onNode(working).bounds().top >= steerBounds.bottom)
        queue.assertDoesNotExist()
        compose.onNode(stop).performClick()
        waitExists(waiting)
        bubble.assertIsDisplayed()
        assertMissing(compose.onNode(stop), queue)
        rows.add(promptEvent(5, steer, claimedId, UUID.randomUUID().toString(), steerId))
        compose.runOnIdle { readyChats().history.invalidate(CHAT_PERSONAL) }
        waitExists(hasTestTag("message_$claimedId"))
        assertDisplayed(messageText(claimedId, steer), compose.onNode(working))
        compose.onAllNodes(hasText(steer), useUnmergedTree = true).assertCountEquals(1)
        assertMissing(compose.onNode(waiting), queue)
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun rejectedRecoveryContinuationRetriesFromItsBubbleAndKeepsTheDraft() {
        val draftApp = compose.activity.application as DraftModelRootApplication
        val sendGate = draftApp.sendGate
        val remote = RecoveryApiFixture(draftApp.fixture.chats)
        remote.set(RecoveryApiFixture.input(), RecoveryApiFixture.failure("execution_timeout"))
        remote.send = {
            sendGate.await()
            jsonResponse("""{"error":{"code":"INVALID_INPUT","message":"Input rejected"}}""")
                .setResponseCode(422)
        }
        draftApp.contextGate.countDown()
        releaseLatches(sendGate) {
            openChat("Personal chat", capture = false)
            val input = tag("message_input")
            input.performTextInput("Keep this unsent draft")
            val continueAction =
                hasText(draftApp.getString(UiR.string.conversation_action_continue)) and
                    hasClickAction()
            waitExists(continueAction)
            compose.onNode(continueAction).performClick()
            awaitConversation { remote.inputs.isNotEmpty() }
            val submitted = remote.inputs.single()
            val id = submitted.getValue("clientEventId").jsonPrimitive.content
            val retry = draftApp.getString(R.string.composer_retry)
            messageDelivery(id, "Sending…").assertExists()
            messageText(id, "continue").assertExists()
            text(retry).assertDoesNotExist()
            sendGate.countDown()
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
            messageDelivery(id, draftApp.getString(R.string.history_rejected)).assertExists()
            assertMissing(compose.onNode(continueAction), text(retry))
            remote.send = { createdEventResponse() }
            compose.onNode(bubbleRetry, useUnmergedTree = true).performClick()
            awaitConversation { remote.inputs.size == 2 }
            assertEquals(submitted, remote.inputs.last())
            input.assertTextContains("Keep this unsent draft")
        }
    }

    @Test
    @Config(sdk = [32], shadows = [ConversationClipboardShadow::class])
    fun provisionalConversationKeepsUnsupportedLinksReadOnlyAndReportsCopyOutcome() {
        val fixture = app.fixture
        shadowOf(app)
            .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val prompt = "Ask from a provisional conversation"
        val url = "https://example.org/provisional"
        val reply = "A provisional reply.\n\n$url\n\n| ID | Task |\n| --- | --- |\n| 1 | Ship |"
        val table = "ID\tTask\n1\tShip"
        val wholeReply = "A provisional reply.\n\n$url\n\n$table"
        fixture.chats.historyCatchUp = { emptyCatchUpResponse() }
        val previous = fixture.chats.commandResponse
        fixture.chats.commandResponse = response@{ request ->
            val provisionalId =
                fixture.created.firstOrNull()?.get("clientThreadId")?.jsonPrimitive?.content
                    ?: return@response previous(request)
            if (
                request.method != "GET" ||
                    request.requestUrl?.encodedPath != "/api/chat-threads/$provisionalId/event-rows"
            )
                return@response previous(request)
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0L
            val received =
                fixture.inputs.values.any {
                    it["threadId"]?.jsonPrimitive?.content == provisionalId
                }
            val replyPayload = buildJsonObject { put("content", reply) }.toString()
            val lastEventId = "55241000-0000-4000-8000-000000000003"
            // The reply arrives before the first input's canonical receipt.
            val rows =
                if (since == 0L && received)
                    listOf(
                        historyEventWire(
                            "55241000-0000-4000-8000-000000000002",
                            41,
                            provisionalId,
                            payload = replyPayload,
                        ),
                        historyEventWire(lastEventId, 42, provisionalId, "run.completed", "null"),
                    )
                else emptyList()
            eventRowsResponse(
                rows,
                if (!received) "null" else "\"$lastEventId\"",
                if (!received) since.toInt() else 42,
            )
        }
        app.contextGate.countDown()
        releaseLatches(app.sendGate) {
            openChat("New chat", waitJournal = true)
            sendPrompt(prompt)
            awaitConversation { fixture.inputs.size == 1 }
            compose.runOnIdle { readyChats().refresh() }
            waitExists(hasContentDescription("Copy reply"))
            val firstSend = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
            val rendered = text(url, useUnmergedTree = true).textLayoutResult().layoutInput.text
            assertTrue(rendered.getLinkAnnotations(0, rendered.length).isEmpty())
            val copy = desc("Copy reply")
            val clipboard = compose.runOnIdle {
                compose.activity.getSystemService(ClipboardManager::class.java)
            }
            fun verifyCopy(
                action: SemanticsNodeInteraction,
                expectedClip: String,
                feedbackRes: Int,
            ) {
                action.performClick()
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expectedClip
                    }
                }
                waitExists(feedbackMatcher(str(feedbackRes)), 5_000)
            }
            verifyCopy(desc("Copy table"), table, UiR.string.conversation_table_copied)
            verifyCopy(copy, wholeReply, R.string.conversation_reply_copied)
            compose.runOnIdle {
                Shadow.extract<ConversationClipboardShadow>(clipboard).rejection =
                    SecurityException("Clipboard blocked by fixture")
            }
            copy.performClick()
            waitExists(feedbackMatcher(str(R.string.conversation_reply_copy_failed)), 5_000)
            assertEquals(
                wholeReply,
                compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() },
            )
            assertEquals(
                firstSend.threadId,
                editor?.uiState?.value?.entry(ComposerTarget())?.pending?.threadId,
            )
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun savingAShortDraftFileKeepsTheTitleAndActionsClear() =
        checkSaveConfirmation(openAttachmentList = false)

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h210dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactDraftPreviewKeepsTheSaveConfirmationReadableAtLargeTextSize() = withLargeText {
        checkSaveConfirmation(openAttachmentList = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h480dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun widePreviewKeepsALongFilenameAndSaveActionsClear() = withLargeText {
        checkSaveConfirmation(
            openAttachmentList = false,
            fileName = "Quarterly-financial-and-project-delivery-review-".repeat(4) + "final.html",
            previewText = (1..24).joinToString("\n") { "Project update $it" },
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h480dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun tallPhonePreviewKeepsSaveFeedbackClearOfTheTitleAndActions() = withLargeText {
        checkSaveConfirmation(
            openAttachmentList = false,
            fileName = "notes.html",
            previewText = (1..24).joinToString("\n") { "Meeting note $it" },
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun previewableDraftTextOpensFullScreenAndSavesFile() {
        val fileName = "notes.txt"
        val contents = (1..24).joinToString("\n") { "Meeting note $it" }
        withStagedDraftFile(fileName, contents) { _, destination, written ->
            waitDesc(fileName)
            desc(fileName).performClick()
            waitTag("artifact_preview_title")
            waitExists(hasText(contents))
            text(str(MediaR.string.artifact_open_with)).assertDoesNotExist()
            val moreControl =
                hasContentDescription(str(UiR.string.chat_more_actions)) and
                    hasAnyAncestor(hasTestTag("artifact_image_toolbar"))
            waitExists(moreControl)
            node(moreControl).performClick()
            val saveLabel = str(MediaR.string.artifact_save)
            waitExists(hasText(saveLabel) and isEnabled())
            text(saveLabel).performClick()
            dispatchDocumentSave(fileName, destination)
            waitExists(hasText("File saved"))
            assertEquals(contents, written.toString(Charsets.UTF_8.name()))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h600dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun widePreviewableDraftAttachmentOpensInDetailPaneWithoutDialogAndKeepsChatListInteractive() {
        val fileName = "wide-draft.txt"
        val contents = "Wide route preview body"
        withStagedDraftFile(fileName, contents) { _, _, _ ->
            val personalChat = hasText("Personal chat") and hasAnyAncestor(hasTestTag("chat_list"))
            waitExists(personalChat)
            waitDesc(fileName)
            desc(fileName).performClick()
            waitTag("artifact_preview_title")
            waitExists(hasText(contents))

            assertTrue(
                "Expected workspace draft preview in detail route rather than Dialog",
                compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty(),
            )
            tag("chat_list").assertIsDisplayed()

            val expandLabel = str(MediaR.string.artifact_preview_expand)
            val collapseLabel = str(MediaR.string.artifact_preview_collapse)
            desc(expandLabel).assertIsDisplayed().performClick()
            waitDesc(collapseLabel)
            tag("chat_list").assertDoesNotExist()

            desc(collapseLabel).performClick()
            waitDesc(expandLabel)
            tag("chat_list").assertIsDisplayed()

            desc(str(UiR.string.okou_back)).performClick()
            awaitPreviewClosed()
            waitDesc(fileName)

            // Reopen preview and switch chats directly from the live list pane.
            desc(fileName).performClick()
            waitExists(hasText(contents))
            node(personalChat).performClick()
            awaitPreviewClosed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h600dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun workspaceDraftPreviewSurvivesSettingsAndRetiresStaleVisits() {
        val fileName = "stale-draft.txt"
        val contents = "Draft preview ownership check"
        withStagedDraftFile(fileName, contents) { _, _, _ ->
            val composer = checkNotNull(editor)
            waitDesc(fileName)
            desc(fileName).performClick()
            waitExists(hasText(contents))
            compose.runOnIdle { assertNotNull(composer.draftPreviewVisit) }

            // Opening and closing Settings preserves an active workspace draft preview.
            val settingsLabel = str(R.string.settings)
            compose.openChatListSettings(settings = settingsLabel)
            waitExists(hasText(settingsLabel) and hasClickAction().not())
            desc(str(UiR.string.okou_back)).performClick()
            waitExists(hasText(contents))
            compose.runOnIdle { assertNotNull(composer.draftPreviewVisit) }

            // Changing the owning draft key retires the stale visit instead of leaving it queued.
            compose.runOnIdle {
                val active = checkNotNull(composer.draftPreviewVisit)
                composer.showDraftPreview(active.copy(draftKey = "superseded-draft"))
            }
            awaitPreviewClosed(verifyVisitNull = true)

            // Reopen and verify a visit targeting another route is also retired immediately.
            desc(fileName).performClick()
            waitExists(hasText(contents))
            compose.runOnIdle {
                val active = checkNotNull(composer.draftPreviewVisit)
                composer.showDraftPreview(active.copy(targetKey = "thread:stale-chat"))
            }
            awaitPreviewClosed(verifyVisitNull = true)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun openingDraftPreviewCancelsInFlightNotificationRouting() {
        val fileName = "notify-draft.txt"
        val contents = "Keep draft preview visible"
        val resolveStarted = CountDownLatch(1)
        val releaseResolve = CountDownLatch(1)
        withStagedDraftFile(fileName, contents) { rootApp, _, _ ->
            val previousBeforeResponse = rootApp.fixture.chats.beforeResponse
            val composer = checkNotNull(editor)
            waitDesc(fileName)
            rootApp.fixture.chats.beforeResponse = {
                previousBeforeResponse()
                resolveStarted.countDown()
                check(releaseResolve.await(10, TimeUnit.SECONDS))
            }
            try {
                compose.runOnIdle {
                    rootApp.notificationTaps.submit(
                        NotificationDestination(
                            userId = "user-a",
                            workspaceId = "org-a",
                            threadId = "99999999-9999-4999-8999-999999999999",
                            runId = "run-pending",
                            notificationId = "draft-preview-notification",
                        ),
                    )
                }
                awaitConversation { resolveStarted.count == 0L }

                desc(fileName).performClick()
                waitExists(hasText(contents))
                waitIdle { rootApp.notificationTaps.pending.value == null }

                releaseResolve.countDown()
                compose.waitForIdle()
                text(contents).assertIsDisplayed()
                text(str(UiR.string.history_missing)).assertDoesNotExist()
                compose.runOnIdle { assertNotNull(composer.draftPreviewVisit) }
            } finally {
                releaseResolve.countDown()
                rootApp.fixture.chats.beforeResponse = previousBeforeResponse
            }
        }
    }

    private fun startRejectedNewChat(prompt: String) {
        val fixture = app.fixture
        app.contextGate.countDown()
        fixture.rejectSend = true
        openChat("New chat", waitJournal = true)
        sendPrompt(prompt)
        awaitConversation { fixture.sendRequests().isNotEmpty() }
    }

    private fun openChat(title: String, capture: Boolean = true, waitJournal: Boolean = false) {
        waitExists(hasText(title))
        text(title).performClick()
        if (capture) captureOwners()
        if (waitJournal) awaitConversation { editor?.uiState?.value?.journal != null }
    }

    private fun sendPrompt(prompt: String, checkEnabled: Boolean = false) {
        tag("message_input").performTextInput(prompt)
        val send = desc("Send")
        if (checkEnabled) send.assertIsEnabled()
        send.performClick()
    }

    private fun readyChats() =
        checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
            )
            .chats

    private fun feedbackMatcher(message: String) =
        hasText(message) and hasAnyAncestor(hasTestTag("conversation_feedback"))

    private fun receipt(target: ComposerTarget) =
        editor?.uiState?.value?.entry(target)?.receipt?.disposition

    private fun assertDisplayed(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
        it.assertIsDisplayed()
    }

    private fun assertMissing(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
        it.assertDoesNotExist()
    }

    private fun emptyCatchUpResponse() = jsonResponse("""{"events":{},"notFoundThreads":[]}""")

    private fun createdEventResponse() =
        jsonResponse("""{"threadId":"$CHAT_PERSONAL","createdAt":"$CHAT_DATE"}""")
            .setResponseCode(201)

    private fun promptEvent(
        seq: Long,
        text: String,
        id: String = UUID.randomUUID().toString(),
        run: String? = HISTORY_RUN,
        revoke: String? = null,
    ) =
        historyEventWire(
            id,
            seq,
            type = "input.prompt",
            payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
            run = run,
            revoke = revoke,
        )

    private fun eventRowsResponse(rows: List<String>, lastEventIdJson: String, lastSeqId: Int) =
        jsonResponse(
            """{"rows":[${rows.joinToString(",")}],"cursor":{"lastEventId":$lastEventIdJson,"lastSeqId":$lastSeqId},"hasMore":false}""",
        )

    private fun installPersonalHistory(api: ChatListApiFixture, rowsProvider: () -> List<String>) {
        api.historyCatchUp = { emptyCatchUpResponse() }
        val originalHistory = api.historyRows
        api.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) originalHistory(request)
            else {
                val since = checkNotNull(url.queryParameter("sinceSeqId")).toInt()
                val current = rowsProvider()
                val lastId = Json.parseToJsonElement(current.last()).jsonObject.getValue("id")
                eventRowsResponse(current.drop(since), lastId.toString(), current.size)
            }
        }
    }

    private fun ComposerApiFixture.sendRequests() = requests.filter {
        it.requestUrl?.encodedPath == "/api/chat/events"
    }

    private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    private fun withLargeText(check: () -> Unit) {
        withTestFontScale(2f, recreate = { recreate() }, block = check)
    }

    private fun dispatchDocumentSave(fileName: String, destination: Uri) {
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
        assertEquals(fileName, launch.intent.getStringExtra(Intent.EXTRA_TITLE))
        compose.activityRule.scenario.onActivity { activity ->
            assertTrue(
                activity.activityResultRegistry.dispatchResult(
                    launch.requestCode,
                    Activity.RESULT_OK,
                    Intent().setData(destination),
                ),
            )
        }
    }

    private fun awaitPreviewClosed(verifyVisitNull: Boolean = false) {
        compose.waitUntil(10_000) {
            compose
                .onAllNodes(hasTestTag("artifact_preview_title"))
                .fetchSemanticsNodes()
                .isEmpty() && (!verifyVisitNull || editor?.draftPreviewVisit == null)
        }
        if (verifyVisitNull)
            compose.runOnIdle { assertNull(checkNotNull(editor).draftPreviewVisit) }
    }

    private fun checkSaveConfirmation(
        openAttachmentList: Boolean,
        fileName: String = "archive.bin",
        previewText: String? = null,
    ) {
        val contents = previewText ?: "Archive bytes"
        withStagedDraftFile(fileName, contents) { _, destination, written ->
            if (openAttachmentList) {
                val count = str(R.string.chat_attachment_count, 1)
                waitDesc(count)
                desc(count).performClick()
            }
            waitDesc(fileName)
            desc(fileName).performClick()
            waitExists(hasText("Save"))

            val title = text(fileName)
            assertEquals(1, title.textLayoutResult().lineCount)
            val titleBounds = title.screenBounds()
            val buttons =
                listOf(
                        UiR.string.instructions_save,
                        MediaR.string.artifact_open_with,
                        UiR.string.updates_close,
                    )
                    .map { text(str(it)).assertIsDisplayed() }
            val buttonBounds = buttons.map { it.screenBounds() }
            buttons.first().performTouchInput { click() }
            dispatchDocumentSave(fileName, destination)
            waitExists(hasText("File saved"))
            advance(200)
            assertEquals(contents, written.toString(Charsets.UTF_8.name()))
            assertEquals(titleBounds, title.screenBounds())
            assertEquals(buttonBounds, buttons.map { it.screenBounds() })
            val label = text("File saved").assertIsDisplayed()
            val feedback =
                node(isPopup() and hasAnyDescendant(hasText("File saved"))).screenBounds()
            val layout = label.textLayoutResult()
            assertTrue(
                "The save confirmation clips the bottom of its text: $feedback",
                layout.getLineBottom(layout.lineCount - 1) <= layout.size.height,
            )
            assertTrue(
                "Save feedback $feedback covers the preview title $titleBounds",
                !feedback.overlaps(titleBounds),
            )
            assertTrue(
                "Save feedback $feedback covers a preview button $buttonBounds",
                buttonBounds.none(feedback::overlaps),
            )
        }
    }

    private fun withStagedDraftFile(
        fileName: String,
        contents: String,
        check: (ComposerRootApplication, Uri, ByteArrayOutputStream) -> Unit,
    ) {
        val rootApp = app
        val uploadStarted = CountDownLatch(1)
        val releaseUpload = CountDownLatch(1)
        val respond = rootApp.fixture.chats.commandResponse
        rootApp.fixture.chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/uploads/prepare") {
                uploadStarted.countDown()
                check(releaseUpload.await(10, TimeUnit.SECONDS))
                httpStatusResponse(400)
            } else respond(request)
        }
        rootApp.contextGate.countDown()
        val authority = "${rootApp.packageName}.chat-attachments"
        val directory = File(rootApp.cacheDir, "chat-attachments").apply { mkdirs() }
        val file = File(directory, fileName).apply { writeText(contents) }
        val source = FileProvider.getUriForFile(rootApp, authority, file)
        val destination = Uri.parse("content://save-fixture/$fileName")
        val written = ByteArrayOutputStream()
        val resolver = shadowOf(rootApp.contentResolver)
        resolver.registerOutputStream(destination, written)
        try {
            node(hasText("New chat") and hasClickAction()).performClick()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }
            val target = ComposerTarget()
            compose.runOnIdle {
                checkNotNull(editor).addAttachments(DraftInput(target.key), listOf(source))
            }
            awaitConversation { uploadStarted.count == 0L }
            check(rootApp, destination, written)
        } finally {
            releaseUpload.countDown()
            file.delete()
        }
    }

    private fun SemanticsNodeInteraction.screenBounds(): Rect {
        val node = fetchSemanticsNode()
        return compose.runOnIdle {
            val origin = node.layoutInfo.coordinates.localToScreen(Offset.Zero)
            Rect(origin, Size(node.size.width.toFloat(), node.size.height.toFloat()))
        }
    }
}

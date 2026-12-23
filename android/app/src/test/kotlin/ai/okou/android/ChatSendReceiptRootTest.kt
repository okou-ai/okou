package ai.okou.android

import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftInput
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.TextDisposition
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.click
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
internal class ChatSendReceiptRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as ComposerRootApplication

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun openingSettingsBlocksTheOldSendBeforeTheSameChatRecomposes() {
        app.contextGate.countDown()
        openChat("Personal chat", waitJournal = true)
        waitTag("conversation")
        val draft = "Keep this while in settings"
        input().performTextInput(draft)
        openSettingsBefore(sendButton())
        input().assertTextContains(draft)
        assertTrue(app.fixture.inputs.isEmpty())
        app.sendGate.countDown()
        sendButton().assertIsEnabled().performClick()
        awaitConversation { receipt(ComposerTarget(CHAT_PERSONAL)) != null }
        assertEquals(1, app.fixture.inputs.size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun coveringTheConversationBlocksRetryUntilTheUserReturns() {
        val fixture = app.fixture
        fixture.rejectSend = true
        fixture.chats.historyCatchUp = { emptyCatchUpResponse() }
        app.contextGate.countDown()
        app.sendGate.countDown()
        val target = ComposerTarget(CHAT_PERSONAL)
        openChat("Personal chat", waitJournal = true)
        waitTag("conversation")
        sendPrompt("Retry only when visible", checkEnabled = true)
        awaitConversation { receipt(target) == TextDisposition.Rejected }
        val retry =
            node(
                hasContentDescription(str(R.string.composer_retry)) and hasClickAction(),
                useUnmergedTree = true,
            )
        fixture.rejectSend = false
        openSettingsBefore(retry)
        assertEquals(TextDisposition.Rejected, receipt(target))
        assertEquals(1, fixture.sendRequests().size)
        retry.performClick()
        awaitConversation { fixture.inputs.isNotEmpty() }
        assertEquals(2, fixture.sendRequests().size)
    }

    private fun openSettingsBefore(action: SemanticsNodeInteraction) {
        val openSettings =
            checkNotNull(
                desc("Settings").fetchSemanticsNode().config[SemanticsActions.OnClick].action,
            )
        val click =
            checkNotNull(
                action
                    .assertIsEnabled()
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )

        compose.runOnIdle {
            assertTrue(openSettings())
            assertTrue(click())
        }
        waitExists(hasText("Settings") and hasClickAction().not())
        clickBack()
        waitTag("conversation")
    }

    @Test
    fun rejectedFirstSendRestoresBothEditsAndShowsFeedbackAgainOnRetry() {
        val prompt = "Keep my rejected first input"
        val newer = "Edited while sending"
        val fixture = app.fixture
        startRejectedNewChat(prompt)
        val input = tag("message_input")
        val send = desc("Send")
        val destination = unmergedTag("composer_destination")
        val message = str(R.string.composer_first_send_rejected)
        val inFeedback = feedbackMatcher(message)
        val notice = node(inFeedback)
        val pending = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
        assertSlowSendShown(pending.eventId)
        messageText(pending.eventId, prompt).assertIsDisplayed()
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
        advance(5_500)
        assertSingleNotice()
        assertEquals(cardBounds, card.bounds())
        input.assertTextContains("$prompt\n\n$newer")
        assertTrue(fixture.created.isEmpty())
        assertTrue(fixture.inputs.isEmpty())
        clickBack()
        text("New Message").performClick()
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
        text("New Message").performClick()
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
        val bubble = unmergedTag("message_body_$eventId")
        val indicator = unmergedTag("message_delivery_indicator")
        assertSlowSendShown(eventId)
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
        indicator.assertDoesNotExist()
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
            val retryLabel = str(R.string.conversation_delivery_retry)
            compose
                .onNode(
                    hasText(retryLabel) and hasClickAction(),
                    useUnmergedTree = true,
                )
                .assertIsEnabled()
                .assertTouchHeightIsEqualTo(48.dp)
                .performTouchInput { click() }
            awaitConversation { fixture.inputs.containsKey(eventId) }
            assertSlowSendShown(eventId)
            assertEquals(sendingBubble, bubble.bounds())
            assertEquals(sendingIndicator, indicator.bounds())
            text(retryLabel).assertDoesNotExist()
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
            waitExists(hasText(str(R.string.conversation_run_queued)))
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
        val queueStatusRequestedGate = LatchGate()
        val historyRequestedGate = LatchGate()
        val deliveredId = UUID.randomUUID().toString()
        fixture.beforeInputStatusReturn = {
            queueStatusRequestedGate.hold()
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
            historyRequestedGate.hold()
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
        releaseLatches(
            releaseList,
            queueStatusRequestedGate.release,
            historyRequestedGate.release,
        ) {
            openChat(if (newChat) "New Message" else "Personal chat")
            val history = compose.runOnIdle {
                val session = compose.activity.sessionModel().uiState.value
                checkNotNull(
                    session.ready?.history
                        ?: (session.opening as? OpeningWorkspace.Authorized)?.history,
                )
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
                messageText(id, prompt).isDisplayed()
            }
            val (eventId, input) = fixture.inputs.entries.single()
            val target = ComposerTarget(input.getValue("threadId").jsonPrimitive.content)
            app.sendGate.countDown()
            awaitConversation { receipt(target) == TextDisposition.Accepted }
            messageDelivery(eventId, "Sending…").assertDoesNotExist()
            val acknowledged = messageText(eventId, prompt).displayedBounds()
            val queue = tag("open_conversation_queue")
            val waiting = text(str(R.string.conversation_run_queued))
            val avatar = unmergedTag("conversation_reply_avatar")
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
                        advanceFrame()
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
            awaitConversation {
                queueStatusRequestedGate.started.count == 0L &&
                    historyRequestedGate.started.count == 0L
            }
            queueStatusRequestedGate.release.countDown()
            awaitConversation {
                receipt(target) == if (claimed) TextDisposition.Consumed else TextDisposition.Queued
            }
            assertWaitingHeader()
            desc(str(R.string.controls_stop)).assertDoesNotExist()
            val queued = messageText(eventId, prompt).displayedBounds()
            assertEquals(acknowledged.left, queued.left)
            assertEquals(acknowledged.right, queued.right)
            messageDelivery(eventId, "Sending…").assertDoesNotExist()
            historyRequestedGate.release.countDown()
            if (historyDenied) {
                awaitConversation { history.uiState.value.phase == HistoryPhase.Missing }
                text(str(UiR.string.history_missing)).assertIsDisplayed()
                assertMissing(messageText(eventId, prompt), waiting, avatar)
                return@releaseLatches
            }
            waitExists(hasTestTag("message_$deliveredId"))
            assertDisplayed(
                messageText(deliveredId, prompt),
                text(str(R.string.conversation_processing)),
                avatar,
            )
            assertMissing(messageText(eventId, prompt), queue, waiting)
            assertEquals(1, fixture.inputs.size)
        }
    }

    @Test
    fun activeStopStaysInTheComposerWhileTheTranscriptScrolls() {
        val rows = (1L..24L).map { promptEvent(it, "Prompt $it") }
        installPersonalHistory(app.fixture.chats) { rows }
        app.contextGate.countDown()
        openChat("Personal chat")
        val stop = hasContentDescription(str(R.string.controls_stop))
        waitExists(stop)
        compose.onNode(stop and inTag("conversation")).assertDoesNotExist()
        node(stop).assertIsDisplayed().assertHasClickAction()
        tag("conversation").performScrollToIndex(12)
        waitExists(hasTestTag("conversation_jump"), 5_000)
        desc(str(R.string.chat_actions)).assertIsDisplayed()
        node(stop).assertIsDisplayed().assertHasClickAction()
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
                    replyEventWire(replyId, 2, reply),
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
        val steerBounds = bubble.displayedBounds()
        assertTrue(messageText(replyId, reply).bounds().bottom <= steerBounds.top)
        assertTrue(node(working).bounds().top >= steerBounds.bottom)
        queue.assertDoesNotExist()
        node(stop).performClick()
        waitExists(waiting)
        bubble.assertIsDisplayed()
        assertMissing(node(stop), queue)
        rows.add(promptEvent(5, steer, claimedId, UUID.randomUUID().toString(), steerId))
        val history = readySession().history
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        waitTag("message_$claimedId")
        assertDisplayed(messageText(claimedId, steer), node(working))
        compose.onAllNodes(hasText(steer), useUnmergedTree = true).assertCountEquals(1)
        assertMissing(node(waiting), queue)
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
            errorResponse("INVALID_INPUT", "Input rejected", 422)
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
            node(continueAction).performClick()
            awaitConversation { remote.inputs.isNotEmpty() }
            val submitted = remote.inputs.single()
            val id = submitted.getValue("clientEventId").jsonPrimitive.content
            val retry = draftApp.getString(R.string.conversation_delivery_retry)
            assertSlowSendShown(id)
            messageText(id, "continue").assertExists()
            text(retry).assertDoesNotExist()
            sendGate.countDown()
            val bubbleRetry =
                hasText(retry) and hasClickAction() and hasAnyAncestor(hasTestTag("message_$id"))
            awaitConversation {
                nodeCount(bubbleRetry, useUnmergedTree = true) == 1
            }
            messageDelivery(id, draftApp.getString(R.string.history_rejected)).assertExists()
            // The refused bubble carries the only retry.
            node(continueAction).assertDoesNotExist()
            compose.onAllNodes(hasText(retry)).assertCountEquals(1)
            remote.send = { createdEventResponse() }
            unmergedNode(bubbleRetry).performClick()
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
                        completedEventWire(lastEventId, 42, thread = provisionalId),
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
            openChat("New Message", waitJournal = true)
            sendPrompt(prompt)
            awaitConversation { fixture.inputs.size == 1 }
            compose.runOnIdle { readyChats().refresh() }
            waitExists(hasContentDescription("Copy reply"))
            val firstSend = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
            val rendered = unmergedText(url).textLayoutResult().layoutInput.text
            assertTrue(rendered.getLinkAnnotations(0, rendered.length).isEmpty())
            val copy = desc("Copy reply")
            val clipboard = compose.runOnIdle {
                compose.activity.getSystemService(ClipboardManager::class.java)
            }
            fun verifyCopy(
                copyNow: () -> Unit,
                expectedClip: String,
                feedbackRes: Int,
            ) {
                copyNow()
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expectedClip
                    }
                }
                waitExists(feedbackMatcher(str(feedbackRes)), 5_000)
            }
            val tableNode = node(hasTableCopy)
            verifyCopy(
                { compose.runOnIdle { tableNode.copyTable() } },
                table,
                UiR.string.conversation_table_copied,
            )
            verifyCopy({ copy.performClick() }, wholeReply, R.string.conversation_reply_copied)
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
            awaitDescription(fileName).performClick()
            waitTag("artifact_preview_title")
            waitExists(hasText(contents))
            text(str(MediaR.string.artifact_open_with)).assertDoesNotExist()
            val moreControl =
                hasContentDescription(str(UiR.string.chat_more_actions)) and
                    inTag("artifact_image_toolbar")
            awaitMatch(moreControl).performClick()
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
            val personalChat = hasText("Personal chat") and inTag("chat_list")
            waitExists(personalChat)
            awaitDescription(fileName).performClick()
            waitTag("artifact_preview_title")
            waitExists(hasText(contents))

            assertTrue(
                "Expected workspace draft preview in detail route rather than Dialog",
                !hasAny(isDialog()),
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
            awaitDescription(fileName).performClick()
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
        val resolveGate = LatchGate()
        withStagedDraftFile(fileName, contents) { rootApp, _, _ ->
            val previousBeforeResponse = rootApp.fixture.chats.beforeResponse
            val composer = checkNotNull(editor)
            waitDesc(fileName)
            rootApp.fixture.chats.beforeResponse = {
                previousBeforeResponse()
                resolveGate.hold(10)
            }
            try {
                compose.runOnIdle {
                    rootApp.submitTestNotification(
                        "99999999-9999-4999-8999-999999999999",
                        "draft-preview-notification",
                        runId = "run-pending",
                    )
                }
                awaitConversation { resolveGate.started.count == 0L }

                desc(fileName).performClick()
                waitExists(hasText(contents))
                waitIdle { rootApp.notificationTaps.pending.value == null }

                resolveGate.release.countDown()
                compose.waitForIdle()
                text(contents).assertIsDisplayed()
                text(str(UiR.string.history_missing)).assertDoesNotExist()
                compose.runOnIdle { assertNotNull(composer.draftPreviewVisit) }
            } finally {
                resolveGate.release.countDown()
                rootApp.fixture.chats.beforeResponse = previousBeforeResponse
            }
        }
    }

    private fun startRejectedNewChat(prompt: String) {
        val fixture = app.fixture
        app.contextGate.countDown()
        fixture.rejectSend = true
        openChat("New Message", waitJournal = true)
        sendPrompt(prompt)
        awaitConversation { fixture.sendRequests().isNotEmpty() }
    }

    private fun openChat(title: String, capture: Boolean = true, waitJournal: Boolean = false) {
        awaitLabel(title).performClick()
        if (capture) captureOwners()
        if (waitJournal) awaitConversation { editor?.uiState?.value?.journal != null }
    }

    private fun sendPrompt(prompt: String, checkEnabled: Boolean = false) {
        input().performTextInput(prompt)
        val send = sendButton()
        if (checkEnabled) send.assertIsEnabled()
        send.performClick()
    }

    private fun feedbackMatcher(message: String) =
        hasText(message) and inTag("conversation_feedback")

    private fun receipt(target: ComposerTarget) =
        editor?.uiState?.value?.entry(target)?.receipt?.disposition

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
    ) = promptEventWire(id, seq, text, run = run, revoke = revoke)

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
            !hasAny(hasTestTag("artifact_preview_title")) &&
                (!verifyVisitNull || editor?.draftPreviewVisit == null)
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
                awaitDescription(count).performClick()
            }
            awaitDescription(fileName).performClick()
            waitExists(hasText("Save"))

            // The attachment that opened the sheet has the same name, but it is a button.
            val title = node(hasText(fileName) and !hasClickAction())
            assertEquals(1, title.textLayoutResult().lineCount)
            val titleBounds = title.screenBounds()
            val buttons =
                listOf(UiR.string.instructions_save, MediaR.string.artifact_open_with).map {
                    text(str(it)).assertIsDisplayed()
                }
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
        val uploadGate = LatchGate()
        val respond = rootApp.fixture.chats.commandResponse
        rootApp.fixture.chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/uploads/prepare") {
                uploadGate.hold(10)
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
            node(hasText("New Message") and hasClickAction()).performClick()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }
            val target = ComposerTarget()
            compose.runOnIdle {
                checkNotNull(editor).addAttachments(DraftInput(target.key), listOf(source))
            }
            awaitConversation { uploadGate.started.count == 0L }
            check(rootApp, destination, written)
        } finally {
            uploadGate.release.countDown()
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

    private fun readyChats() =
        checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
            )
            .chats
}

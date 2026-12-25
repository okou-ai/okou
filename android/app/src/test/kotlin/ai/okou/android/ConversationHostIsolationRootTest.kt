package ai.okou.android

import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.canConfirmCachedRead
import ai.okou.android.chat.withModelEdits
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R as ChatListR
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Cross-feature `:app` integration coverage verifying list, toolbar, composer mounting, preview
 * deduplication, overlay gating, thread/workspace switches, and rotation.
 */
internal class ConversationHostIsolationRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as ComposerRootApplication

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun twoPanePreservesManualMarkUnreadOptimisticModelEditAndPendingToolbarAction() {
        val modelGate = CountDownLatch(1)
        val unreadGate = CountDownLatch(1)
        app.fixture.chats.interceptCommand { request ->
            when {
                request.path?.endsWith("/model-selection") == true -> {
                    check(modelGate.await(10, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(204)
                }
                request.path?.endsWith("/mark-unread") == true -> {
                    check(unreadGate.await(10, TimeUnit.SECONDS))
                    """{"lastReadAt":null}""".toJsonResponse()
                }
                else -> null
            }
        }
        try {
            app.fixture.chats.setChatHistory(
                promptEventWire("input", 17, "Hello history"),
                replyEventWire("output", 23, "History reply"),
                historyEventWire(HISTORY_LAST_EVENT, 37, CHAT_PERSONAL, "run.completed", "null"),
            )
            app.contextGate.countDown()
            app.sendGate.countDown()
            openChat("Personal chat", waitJournal = true)
            waitTag("conversation")
            val session = readySession()
            awaitConversation { session.history.uiState.value.confirmation?.readBoundary != null }

            // Optimistic model edit surfaces pending model switch state on the list owner.
            compose.runOnIdle {
                session.chats.saveConversationModel(
                    threadId = CHAT_PERSONAL,
                    model = "gpt-5.4",
                    effort = SetThreadModelRequestReasoningEffort.MEDIUM,
                    fast = false,
                    selectingModel = true,
                )
            }
            awaitConversation {
                val state = session.chats.uiState.value
                state.hasPendingModelSwitch(CHAT_PERSONAL) &&
                    state.confirmedThreads
                        .firstOrNull { it.id == CHAT_PERSONAL }
                        ?.withModelEdits(state.conversationModelEdits(CHAT_PERSONAL))
                        ?.selectedModel == "gpt-5.4"
            }

            // Manual Mark unread disables toolbar Manage while pending and blocks cached reads.
            desc(str(UiR.string.chat_actions)).assertIsDisplayed().performClick()
            text(str(UiR.string.chat_manage)).assertIsDisplayed().assertIsEnabled().performClick()
            awaitLabel(str(ChatListR.string.chat_mark_unread)).performClick()
            awaitConversation { CHAT_PERSONAL in session.chats.uiState.value.pendingRowActions }
            val boundary = session.history.uiState.value.confirmation?.readBoundary
            assertNotNull(boundary)
            assertFalse(session.chats.uiState.value.canConfirmCachedRead(CHAT_PERSONAL, boundary))

            desc(str(UiR.string.chat_actions)).performClick()
            text(str(UiR.string.chat_manage)).assertIsDisplayed().assertIsNotEnabled()
        } finally {
            modelGate.countDown()
            unreadGate.countDown()
        }
    }

    @Test
    fun delayedAckPreviewIsReplacedOnceAndRejectedSendRetriesThroughMountedEditor() {
        val fixture = app.fixture
        app.contextGate.countDown()
        openChat("Personal chat", waitJournal = true)
        waitTag("conversation")
        val target = ComposerTarget(CHAT_PERSONAL)

        val delayedPrompt = "Delayed acknowledgement prompt"
        sendPrompt(delayedPrompt, checkEnabled = true)
        awaitConversation { fixture.sendRequests().size == 1 }
        compose.onAllNodes(hasText(delayedPrompt)).assertCountEquals(1)

        app.sendGate.countDown()
        awaitConversation {
            receipt(target) == TextDisposition.Accepted &&
                fixture.inputs.keys.singleOrNull()?.let { eventId ->
                    eventId in
                        readySession().history.uiState.value.transcript?.persistedIds.orEmpty()
                } == true
        }
        compose.onAllNodes(hasText(delayedPrompt)).assertCountEquals(1)

        fixture.rejectSend = true
        val rejectedPrompt = "Retry through active editor"
        sendPrompt(rejectedPrompt, checkEnabled = true)
        awaitConversation { receipt(target) == TextDisposition.Rejected }
        val retryMatcher = hasText(str(R.string.conversation_delivery_retry)) and hasClickAction()
        val retry = unmergedNode(retryMatcher)
        retry.assertIsDisplayed()

        fixture.rejectSend = false
        retry.performClick()
        awaitConversation {
            fixture.sendRequests().size == 3 && receipt(target) == TextDisposition.Accepted
        }
        compose.onAllNodes(hasText(rejectedPrompt)).assertCountEquals(1)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun openingComposerOverlayAndSwitchingThreadsKeepActionsBoundToCurrentEditor() {
        val fixture = app.fixture
        fixture.rejectSend = true
        fixture.chats.historyCatchUp = { emptyCatchUpResponse() }
        app.contextGate.countDown()
        app.sendGate.countDown()
        openChat("Personal chat", waitJournal = true)
        waitTag("conversation")
        val target = ComposerTarget(CHAT_PERSONAL)

        sendPrompt("Covered retry blocked", checkEnabled = true)
        awaitConversation { receipt(target) == TextDisposition.Rejected }
        val retry =
            unmergedNode(hasText(str(R.string.conversation_delivery_retry)) and hasClickAction())
        fixture.rejectSend = false

        // Opening the composer options overlay prevents retry from reaching the covered editor.
        clickBeforeNextFrame(tag("chat-options-button"), retry)
        awaitTagNode("chat-options-files").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, fixture.sendRequests().size) }
        pressDialogBack()
        waitGone(hasTestTag("connector-sheet"))

        // Switching threads mounts the target thread's editor cleanly without firing old retries.
        awaitLabel("Research").performClick()
        awaitMatch(hasText("Project chat") and hasTestTag("chat_$CHAT_IN_PROJECT")).performClick()
        waitIdle("switched to project chat", 5_000) {
            readySession().history.uiState.value.thread?.id == CHAT_IN_PROJECT
        }
        compose.runOnIdle { assertEquals(1, fixture.sendRequests().size) }
        sendPrompt("Message for project chat", checkEnabled = true)
        awaitConversation {
            receipt(ComposerTarget(CHAT_IN_PROJECT, CHAT_PROJECT)) == TextDisposition.Accepted
        }
    }

    @Test
    fun narrowRotationRemountsConversationAndKeepsActiveEditorBound() {
        app.contextGate.countDown()
        app.sendGate.countDown()
        openChat("Personal chat", waitJournal = true)
        waitTag("conversation")
        val target = ComposerTarget(CHAT_PERSONAL)

        sendPrompt("Before rotation", checkEnabled = true)
        awaitConversation { receipt(target) == TextDisposition.Accepted }

        compose.activityRule.scenario.recreate()
        waitTag("conversation")
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }

        sendPrompt("After rotation", checkEnabled = true)
        awaitConversation {
            app.fixture.sendRequests().size == 2 && receipt(target) == TextDisposition.Accepted
        }
        desc(str(UiR.string.chat_actions)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1200dp-h800dp")
    fun twoPaneWorkspaceSwitchRetiresPreviousComposerAndMountsFreshHost() {
        app.contextGate.countDown()
        app.sendGate.countDown()
        openChat("Personal chat", waitJournal = true)
        waitTag("conversation")
        val firstComposer = readySession().composer

        val switcher = desc("${str(R.string.auth_switch_workspace)}, Workspace A")
        switcher.assertIsDisplayed().performClick()
        awaitLabel("Workspace B").performClick()
        waitIdle("workspace B session ready", 10_000) {
            val current = compose.activity.sessionModel().uiState.value.ready
            current != null &&
                current.identity.workspaceId == "org-b" &&
                current.composer !== firstComposer
        }
        captureOwners()
        val secondComposer = readySession().composer
        assertNotSame(firstComposer, secondComposer)
        awaitLabel("Personal chat").performClick()
        waitTag("conversation")
        awaitConversation { editor?.uiState?.value?.journal != null }
        sendPrompt("Workspace B prompt", checkEnabled = true)
        awaitConversation {
            secondComposer.uiState.value
                .entry(ComposerTarget(CHAT_PERSONAL))
                .receipt
                ?.disposition == TextDisposition.Accepted
        }
        assertNull(firstComposer.uiState.value.entry(ComposerTarget(CHAT_PERSONAL)).receipt)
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

    private fun receipt(target: ComposerTarget) =
        editor?.uiState?.value?.entry(target)?.receipt?.disposition

    private fun ComposerApiFixture.sendRequests() = requests.filter {
        it.requestUrl?.encodedPath == "/api/chat/events"
    }
}

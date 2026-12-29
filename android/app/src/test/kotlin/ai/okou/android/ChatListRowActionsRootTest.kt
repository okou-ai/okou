package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.settings.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.*
import org.robolectric.annotation.*

private const val CHAT_DELETE_FAILED = "Couldn’t delete the chat."

internal class ChatListRowActionsRootTest : ChatListRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS")
    fun muteConfirmsAnUncertainWriteAndUnmuteRequiresAcknowledgement() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        val rejectRead = AtomicBoolean(true)
        val unread = AtomicBoolean(true)
        val indicatorsUnavailable = AtomicBoolean(false)
        val indicatorsGate = LatchGate()
        val indicatorsExited = AtomicBoolean(false)
        fixture.indicators = {
            if (indicatorsUnavailable.get()) {
                try {
                    indicatorsGate.hold(10)
                    httpStatusResponse(503)
                } finally {
                    indicatorsExited.set(true)
                }
            } else unreadIndicatorsResponse(CHAT_IN_PROJECT.takeIf { unread.get() })
        }
        fixture.interceptThread("mute", CHAT_IN_PROJECT, "POST") { request ->
            commands += request
            events +=
                24L to request.rowEvent(24, CHAT_IN_PROJECT, "sort_touched", ",\"muted\":true")
            httpStatusResponse(503)
        }
        fixture.interceptThread("mark-read", CHAT_IN_PROJECT, "POST") { request ->
            commands += request
            if (rejectRead.get()) httpStatusResponse(503)
            else {
                unread.set(false)
                """{"lastReadAt":"$CHAT_DATE"}""".toJsonResponse()
            }
        }
        fixture.interceptThread("unmute", CHAT_IN_PROJECT, "POST") { request ->
            commands += request
            events +=
                25L to request.rowEvent(25, CHAT_IN_PROJECT, "sort_touched", ",\"muted\":false")
            httpStatusResponse(204)
        }
        startList()
        setResearchExpanded(true)
        val target = hasChatRow(CHAT_IN_PROJECT)
        val row = node(target)
        scrollListTo(target)
        val unreadBadge = stateDesc("Unread")
        waitAny(target and unreadBadge)
        indicatorsUnavailable.set(true)
        val available = keyDefined(SemanticsActions.OnLongClick)
        val muted = stateDesc("Muted")
        indicatorsGate.holdWhile {
            row.secondaryClick()
            text("Mute chat").clickAndExpect { waitStarted(indicatorsGate) }
            waitAny(target and muted and available)
            assertEquals(ChatReadPhase.Loading, currentList()?.indicatorsPhase)
            assertFalse(indicatorsExited.get())
            assertMissing("Couldn’t confirm the chat change.")
            row.longClickAction()
            assertMissing("Mark as read", "Mark as unread")
            assertFalse(indicatorsExited.get())
            text("Unmute chat").clickAndExpect { waitAnyText("Couldn’t complete “Unmute chat”.") }
            row.assert(muted)
            assertMissing("Refresh chats")
            assertEquals(listOf("mute", "mark-read"), commands.map { it.lastSegment() })
            rejectRead.set(false)
            awaitRowActionSettled(CHAT_IN_PROJECT)
            row.longClickAction()
            text("Unmute chat").clickAndExpect { waitAny(target and !muted and available) }
            row.assert(!unreadBadge)
            assertEquals(ChatReadPhase.Loading, currentList()?.indicatorsPhase)
            row.longClickAction()
            assertExists(text("Mark as unread"), text("Mute chat"))
            assertFalse(indicatorsExited.get())
            val expected = listOf("mute", "mark-read", "mark-read", "unmute")
            assertEquals(expected, commands.map { it.lastSegment() })
            assertEquals(2, commands.mapNotNull { it.queryParam("eventId") }.distinct().size)
        }
        indicatorsUnavailable.set(false)
        refreshWorkspaceChats()
        waitList { it.indicatorsPhase == ChatReadPhase.Ready }
        scrollListTo(target)
        row.longClickAction()
        assertExists(text("Mark as unread"), text("Mute chat"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun deletingTheSelectedChatRequiresConfirmationAndReturnsToTheListWhilePending() =
        withGate { delete ->
            val fixture = chatApp.fixture
            val requests = AtomicInteger()
            val events = fixture.rowEventTail()
            fixture.interceptThread(method = "DELETE") { request ->
                requests.incrementAndGet()
                delete.hold()
                events += 24L to request.rowEvent(24, CHAT_PERSONAL, "deleted")
                httpStatusResponse(204)
            }
            startList()
            val row = chatRow()
            scrollListTo(hasChatRow())
            row.clickAndExpect { tag("conversation").assertExists() }
            fun openConfirmation() {
                chooseRowManagement("Delete chat")
                assertDisplayed("Delete chat?")
            }
            openConfirmation()
            text("Cancel").clickAndExpect { row.assertIsDisplayed().assertIsSelected() }
            assertEquals(0, requests.get())
            openConfirmation()
            text(UiR.string.okou_action_delete).clickAndExpect { waitStarted(delete) }
            assertMissing(row, tag("conversation"), text("Undo"))
            tag("workspace_new_chat").assertExists()
            delete.release.countDown()
            waitList { list ->
                CHAT_PERSONAL !in list.pendingRowActions &&
                    list.threads.none { it.id == CHAT_PERSONAL }
            }
            row.assertDoesNotExist()
            assertEquals(1, requests.get())
        }

    @Test
    fun deletingAnActiveConversationShowsTheRejectionInTheReturnedInbox() =
        withPendingRejectedDelete { delete ->
            setResearchExpanded(true)
            val row = chatRow()
            clickThrough(row, desc("Chat actions"))
            confirmChatDelete()
            waitStarted(delete)
            row.assertDoesNotExist()

            delete.release.countDown()
            val notice = listFeedback(CHAT_DELETE_FAILED)
            waitExists(notice)
            row.assertIsDisplayed()
            chatRow(CHAT_IN_PROJECT).performClick()
            clickBackAndExpect { assertDisplayedWithout(row, node(notice)) }
        }

    @Test
    fun inboxDeleteRejectionArrivingAfterAnExitAndReturnDoesNotReplay() =
        withPendingRejectedDelete { delete ->
            setResearchExpanded(true)
            val row = chatRow()
            row.longPress()
            confirmChatDelete()
            waitStarted(delete)
            chatRow(CHAT_IN_PROJECT).clickAndExpect { tag("chat_list").assertDoesNotExist() }
            clickBackAndExpect { tag("chat_list").assertIsDisplayed() }

            delete.release.signalAndAwait { awaitRowActionSettled(CHAT_PERSONAL) }
            assertDisplayedWithout(row, text(CHAT_DELETE_FAILED))
        }

    private fun confirmChatDelete() {
        clickThrough("Manage chat", "Delete chat")
        assertDisplayed("Delete chat?")
        text(UiR.string.okou_action_delete).performClick()
    }

    private fun withPendingRejectedDelete(exercise: (LatchGate) -> Unit) = withGate { delete ->
        chatApp.fixture.interceptThread(method = "DELETE") {
            delete.hold(10)
            httpStatusResponse(400)
        }
        startList()
        exercise(delete)
    }
}

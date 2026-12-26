package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.settings.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.UUID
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
    fun chatRowReadActionsReconcileAndSurfaceFailedWrites() {
        val fixture = chatApp.fixture
        val unread = AtomicBoolean(true)
        val rejectUnread = AtomicBoolean(true)
        fixture.indicators = { unreadIndicatorsResponse(CHAT_IN_PROJECT.takeIf { unread.get() }) }
        fixture.historyDetail = {
            if (unread.get()) """{"lastReadAt":null}""".toJsonResponse()
            else """{"lastReadAt":"$CHAT_DATE"}""".toJsonResponse()
        }
        fixture.interceptThread("mark-read", CHAT_IN_PROJECT, "POST") {
            if (it.bodySize != 0L) null
            else {
                unread.set(false)
                """{"lastReadAt":"$CHAT_DATE"}""".toJsonResponse()
            }
        }
        fixture.interceptThread("mark-unread", CHAT_IN_PROJECT, "POST") {
            if (it.bodySize != 0L) null
            else if (rejectUnread.get()) httpStatusResponse(409)
            else {
                unread.set(true)
                """{"lastReadAt":null}""".toJsonResponse()
            }
        }
        startList()
        setResearchExpanded(true)
        val target = hasChatRow(CHAT_IN_PROJECT)
        scrollListTo(target)
        val unreadStatus = stateDesc("Unread")
        val available = keyDefined(SemanticsActions.OnLongClick)
        fun awaitAction(status: SemanticsMatcher) = waitAny(target and status and available)
        fun choose(label: String) {
            node(target).longClickAction()
            // The menu names its chat, as on iOS.
            node(hasText("Project chat") and inTag("workspace_popup")).assertIsDisplayed()
            text(label).performClick()
        }
        awaitAction(unreadStatus)
        choose("Mark as read")
        awaitAction(!unreadStatus)
        choose("Mark as unread")
        waitAnyText("Couldn’t update the read status.")
        awaitAction(!unreadStatus)
        rejectUnread.set(false)
        choose("Mark as unread")
        awaitAction(unreadStatus)
        tag("conversation").assertDoesNotExist()
    }

    @Test
    fun markAllReadUsesTheWorkspaceCommandAndRefreshesActiveAndUnreadChats() {
        val fixture = chatApp.fixture
        val newer = "2026-11-13T00:01:00.000Z"
        val completed = AtomicBoolean(false)
        val indicatorRequest = AtomicReference<RecordedRequest?>()
        val writes = CopyOnWriteArrayList<RecordedRequest>()
        val writeGate = LatchGate()
        fixture.setInitialEvents(
            listOf(
                chatEventWire(),
                projectChatEvent(seq = 18, id = UUID.randomUUID().toString()),
                chatEventWire(UUID.randomUUID().toString(), 19, CHAT_IN_PROJECT, "archived"),
            ),
        )
        fixture.indicators = {
            if (completed.get()) unreadIndicatorsResponse(CHAT_PERSONAL, newer)
            else
                """{"threads":{"$CHAT_PERSONAL":"active","$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}"""
                    .toJsonResponse()
        }
        fixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                path == "/api/indicators" -> {
                    indicatorRequest.set(request)
                    null
                }
                request.method == "POST" && path.endsWith("/mark-read") -> {
                    writes.add(request)
                    awaitLatch(writeGate.release)
                    completed.set(true)
                    httpStatusResponse(204)
                }
                else -> null
            }
        }
        startList()
        val filter = desc("Filter")
        waitExists(hasText("Personal chat") and stateDesc("Active"))
        assertEquals(null, checkNotNull(indicatorRequest.get()).queryParam("includeActiveUnread"))
        openFilter("Unread")
        val projectUnreadCount = stateDesc("Unread 1")
        waitExists(hasText("Research") and projectUnreadCount)
        assertMissing("Personal chat", "Project chat")
        filter.performClick()
        writeGate.holdWhile {
            text("Mark all as read").assertEnabledAndClick()
            waitFor { writes.isNotEmpty() }
            val request = writes.single()
            assertEquals("/api/chat-thread-unreads/mark-read", request.requestUrl?.encodedPath)
            assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
            assertEquals("{}", request.body.readUtf8())
            text("Research").assert(projectUnreadCount)
            filter.clickAndExpect { text("Mark all as read").assertIsNotEnabled() }
            node(hasText("Unread") and inTag("workspace_popup")).performClick()
        }

        waitExists(hasText("Personal chat") and stateDesc("Unread"))
        assertMissing("Research")
        assertEquals(1, writes.size)
    }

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
    @KeyboardInput
    fun markingReadInUnreadCanBeUndoneThroughCanonicalReadActions() {
        val app = chatApp
        val unread = AtomicBoolean(true)
        val commands = CopyOnWriteArrayList<String>()
        val readGate = LatchGate()
        val undoGate = LatchGate()
        val fixture = app.fixture
        fixture.indicators = { unreadIndicatorsResponse(CHAT_PERSONAL.takeIf { unread.get() }) }
        fixture.interceptThread("mark-read") {
            commands += "read"
            awaitLatch(readGate.release)
            unread.set(false)
            """{"lastReadAt":"$CHAT_DATE"}""".toJsonResponse()
        }
        fixture.interceptThread("mark-unread") {
            commands += "unread"
            awaitLatch(undoGate.release)
            unread.set(true)
            """{"lastReadAt":null}""".toJsonResponse()
        }
        startList()
        openFilter("Unread")
        val row = chatRow()
        scrollListTo(hasChatRow())
        val undo = text("Undo")
        readGate.holdWhile {
            row.performTouchInput { swipe(centerLeft, centerRight) }
            waitFor { commands.size == 1 }
            assertMissing(row, undo)
        }
        waitText("Chat marked as read")
        row.assertDoesNotExist()
        undoGate.holdWhile {
            undo.press(Key.Tab)
            undo.focusAndPress(Key.Enter)
            waitFor(5_000) { commands.size == 2 }
            waitExists(hasChatRow() and isFocused(), 5_000)
            assertDisplayedWithout(row, undo)
            assertFalse(unread.get())
        }
        waitList { unread.get() && commands.size == 2 && it.rowUndo == null }
        row.assertExists()
        assertEquals(listOf("read", "unread"), commands.toList())
        undo.assertDoesNotExist()
    }

    @Test
    @KeyboardInput
    fun aCommittedArchiveSwipeOffersUndoAcrossFiltersAndRename() {
        val app = chatApp
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        val renameGate = LatchGate()
        val undoGate = LatchGate()
        app.fixture.installArchiveCommands(
            commands = commands,
            beforeUnarchive = { undoGate.release.await() },
        ) { request ->
            if (request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/rename") {
                commands += request
                renameGate.release.await()
                val body = request.jsonBody()
                add(renamedChatEvent(25, body.str("title"), id = body.str("eventId")))
                httpStatusResponse(204)
            } else null
        }
        startList()
        val row = chatRow()
        scrollListTo(hasChatRow())
        val left = row.bounds().left
        row.performTouchInput { swipe(center, center.copy(x = centerX - 44.dp.toPx())) }
        row.assertIsDisplayed()
        assertEquals(left, row.bounds().left)
        row.performTouchInput {
            swipe(center, center.copy(x = centerX - 90.dp.toPx(), y = centerY - 120.dp.toPx()))
        }
        assertEquals(left, row.bounds().left)
        row.performTouchInput {
            down(center)
            moveTo(center + Offset(-104.dp.toPx(), 0f))
            moveTo(center + Offset(-96.dp.toPx(), 72.dp.toPx()))
            up()
        }
        row.assertIsDisplayed()
        assertEquals(left, row.bounds().left)
        assertTrue(commands.isEmpty())
        row.swipeArchive()
        waitAnyText("Chat archived")
        row.assertDoesNotExist()
        openFilter("Archived")
        val undo = text("Undo").assertIsDisplayed()
        val undoBounds = undo.bounds()
        val dismissBounds = desc("Dismiss").bounds()
        val messageBounds = text("Chat archived").bounds()
        val expected = (messageBounds.top + messageBounds.bottom).value / 2
        assertEquals(expected, (undoBounds.top + undoBounds.bottom).value / 2, 1f)
        // The snackbar's actions keep the iOS 8 dp spacing.
        assertEquals(8f, (dismissBounds.left - undoBounds.right).value, 1f)
        assertMinTouchTarget(undoBounds)
        assertMinTouchTarget(dismissBounds)
        awaitRowActionSettled(CHAT_PERSONAL)
        renameGate.holdWhile {
            val chats = readySession().chats
            compose.runOnIdle { chats.renameThread(CHAT_PERSONAL, "Weekly brief") }
            waitFor { commands.size == 2 }
            undo.assertIsDisplayed().assertIsNotEnabled()
        }
        awaitRowActionSettled(CHAT_PERSONAL)
        assertEquals(2, commands.size)
        undoGate.holdWhile {
            undo.assertIsEnabled().press(Key.Tab)
            undo.focusAndPress(Key.Enter)
            waitFor(5_000) { commands.size == 3 }
            waitExists(hasTestTag("chat_list") and isFocused(), 5_000)
            assertMissing(row, undo)
            desc("Filter").assert(stateDesc("Archived"))
        }
        waitList {
            thread()?.let { t -> !t.archived && t.title == "Weekly brief" } == true &&
                commands.size == 3 &&
                it.rowUndo == null
        }
        assertEquals(listOf("archive", "rename", "unarchive"), commands.map { it.lastSegment() })
        undo.assertDoesNotExist()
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

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun twoPaneSearchRetiresLateInboxDeleteFeedbackAndKeepsConversationVisible() =
        withPendingRejectedDelete { delete ->
            setResearchExpanded(true)
            chatRow(CHAT_IN_PROJECT).performClick()
            val conversation = tag("conversation").assertIsDisplayed()
            val row = chatRow()
            row.longPress()
            confirmChatDelete()
            waitStarted(delete)
            openWorkspaceSearch()
            assertDisplayed(tag("chat_search"), conversation)

            delete.release.countDown()
            waitList { list ->
                CHAT_PERSONAL !in list.pendingRowActions &&
                    list.threads.any { it.id == CHAT_PERSONAL && it.hidden != true }
            }
            val failure = text(CHAT_DELETE_FAILED)
            failure.assertDoesNotExist()
            node(hasContentDescription("Back") and inTag("chat_search")).performClick()
            assertDisplayed(row, conversation)
            failure.assertDoesNotExist()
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

    @Test
    @Config(qualifiers = "en-rUS")
    fun aRejectedArchiveSwipeRestoresTheRowDuringRefreshAndCanBeRetried() =
        withGates { read, write ->
            val fixture = chatApp.fixture
            val requests = AtomicInteger()
            val holdRead = AtomicBoolean(false)
            val events = fixture.rowEventTail()
            val eventResponse = fixture.events
            fixture.events = { request ->
                if (holdRead.get() && request.queryParam("sinceSeqId") != null) read.hold()
                eventResponse(request)
            }
            fixture.interceptThread("archive") { request ->
                if (requests.incrementAndGet() == 1) {
                    write.hold()
                    httpStatusResponse(400)
                } else {
                    events += 24L to request.rowEvent(24, CHAT_PERSONAL, "archived")
                    httpStatusResponse(204)
                }
            }
            startList()
            val row = chatRow()
            scrollListTo(hasChatRow())
            holdRead.set(true)
            refreshWorkspaceChats()
            waitStarted(read)
            row.swipeArchive()
            waitStarted(write)
            row.assertDoesNotExist()
            write.release.signalAndAwait { waitAnyText("Couldn’t complete “Archive chat”.") }
            assertDisplayedWithout(row, text("Refresh chats"), text("Undo"))
            awaitRowActionSettled(CHAT_PERSONAL)

            read.release.countDown()
            row.swipeArchive()
            waitAnyText("Chat archived")
            row.assertDoesNotExist()
            assertEquals(2, requests.get())
        }
}

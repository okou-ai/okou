package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.settings.*
import android.view.accessibility.AccessibilityManager
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.time.Duration
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListFeedbackRootTest : ChatListRootTestFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactConversationKeepsArchiveUndoBetweenJumpAndComposer() {
        val fixture = chatApp.fixture
        fixture.historyReply = List(32) { "Reply paragraph ${it + 1}." }.joinToString("\n\n")
        fixture.installArchiveCommands()
        startChatFromRow()
        waitText("Reply paragraph 32.")
        tag("conversation").performScrollToNode(hasText("Hello history"))
        val jump = hasTestTag("conversation_jump")
        waitExists(jump)
        val composer = tag("chat_composer").assertIsDisplayed()
        val bottom = composer.bounds().bottom
        chooseConversationManagement("Archive chat")
        waitAny(hasText("Undo") and isEnabled())
        val feedbackBounds = tag("conversation_feedback").displayedBounds()
        val jumpBounds = node(jump).displayedBounds()
        val diagnostic = "Gap below the reading jump"
        assertEquals(diagnostic, 8f, (feedbackBounds.top - jumpBounds.bottom).value, 1f)
        assertEquals(8f, (composer.bounds().top - feedbackBounds.bottom).value, 1f)
        assertMinTouchTarget(text("Undo").bounds())
        text("Undo").assertIsDisplayed().clickAndExpect { tag("conversation").assertIsDisplayed() }
        assertEquals(bottom, composer.displayedBounds().bottom)
        clickBackAndExpect { waitAny(hasChatRow()) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun splitConversationKeepsArchiveFeedbackWithTheInitiatingConversation() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val accept = AtomicBoolean(false)
        fixture.interceptThread("archive") { request ->
            if (!accept.get()) httpStatusResponse(400)
            else {
                events += 24L to request.rowEvent(24, CHAT_PERSONAL, "archived")
                httpStatusResponse(204)
            }
        }
        startList()
        val row = chatRow()
        row.performClick()
        fun assertConversationFeedback(message: String) {
            waitAnyText(message)
            assertDisplayedWithout(tag("conversation_feedback"), tag("chat_list_feedback"))
        }
        chooseConversationManagement("Archive chat")
        assertConversationFeedback("Couldn’t complete “Archive chat”.")
        row.assertIsDisplayed()
        accept.set(true)
        chooseConversationManagement("Archive chat")
        assertConversationFeedback("Undo")
        row.assertDoesNotExist()
        withQualifiers("en-rUS-w400dp-h800dp", recreate = ::recreate) {
            compose.activityRule.scenario.onActivity {
                assertEquals(400, it.resources.configuration.screenWidthDp)
            }
            tag("chat_list").assertDoesNotExist()
            assertConversationFeedback("Undo")
            clickBackAndExpect { assertDisplayedWithout(tag("chat_list"), text("Undo")) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aConversationFailureAndListFeedbackAreVisibleAtTheSameTime() {
        val delete = chatApp.fixture.holdProjectDeleteGate(503, retryAfter = "0")
        chatApp.fixture.interceptThread("archive") { httpStatusResponse(400) }
        startChatFromRow()
        delete.holdWhile {
            confirmProjectDelete(viaSecondaryClick = true)
            waitStarted(delete)
            assertMissing("Delete project?")
        }
        val projectFailure = listFeedback(PROJECT_DELETE_FAILED)
        waitExists(projectFailure)
        chooseConversationManagement("Archive chat")
        waitExists(conversationFeedback("Couldn’t complete “Archive chat”."))
        node(projectFailure).assertIsDisplayed()
        assertMissing(
            node(listFeedback("Try again")),
            node(hasContentDescription("Dismiss") and inListFeedback()),
        )
    }

    @Test
    fun notificationSwitchFailurePausesOnlyTheRemainingListUndoTime() {
        archivePersonalChatForUndo()
        advanceUndoTimeBy(2_000)
        val failure = str(R.string.auth_switch_workspace_failed)
        tapUnavailableWorkspaceNotification()
        waitExists(listFeedback(failure))
        assertDisplayedWithout(text(failure), text("Undo"))
        advanceAndExpect(FEEDBACK_TIMEOUT_MILLIS) { node(listFeedback("Undo")).assertIsDisplayed() }
        advanceAndExpect(1_250) { assertDisplayed("Undo") }
        advanceAndExpect(2_750) { assertMissing("Undo") }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun notificationSwitchFailureLeavesTheAdjacentListUndoRunning() {
        archivePersonalChatForUndo()
        setResearchExpanded(true)
        chatRow(CHAT_IN_PROJECT).clickAndExpect { waitTag("conversation") }
        advanceUndoTimeBy(2_000)
        val failure = str(R.string.auth_switch_workspace_failed)
        tapUnavailableWorkspaceNotification()
        waitExists(conversationFeedback(failure))
        text(failure).assertIsDisplayed()
        node(listFeedback("Undo")).assertIsDisplayed()
        advanceAndExpect(3_500) { assertMissing("Undo") }
        node(conversationFeedback(failure)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun notificationSwitchFailureDoesNotFollowTheSharedHostToAnotherChat() {
        startList()
        setResearchExpanded(true)
        chatRow().clickAndExpect { waitTag("conversation") }
        val failure = str(R.string.auth_switch_workspace_failed)
        tapUnavailableWorkspaceNotification()
        waitExists(conversationFeedback(failure))
        chatRow(CHAT_IN_PROJECT).clickAndExpect { awaitHistoryPhase(HistoryPhase.Ready) }
        text(failure).assertDoesNotExist()
        chatRow().clickAndExpect { assertDisplayedWithout(tag("conversation"), text(failure)) }
    }

    @Test
    fun allRejectedBatchReadsTemporarilyReplaceTheListUndo() {
        chatApp.fixture.installArchiveCommands { request ->
            if (request.lastSegment() == "mark-read") httpStatusResponse(409) else null
        }
        startList()
        chooseRowAction("Archive chat")
        val undo = hasText("Undo")
        waitExists(undo)
        openFilter("Mark all as read")
        val failure = hasText("Couldn’t mark chats as read.")
        waitExists(failure)
        node(undo).assertDoesNotExist()
        text("Research").assert(stateDesc("Unread 1"))
        advanceAndExpect(FEEDBACK_TIMEOUT_MILLIS) { node(failure).assertDoesNotExist() }
        node(undo).clickAndExpect { waitExists(hasChatRow()) }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun archiveUndoExpiresAfterFiveSecondsAndReplacementRestartsFullTimeout() {
        archivePersonalChatForUndo()
        val undo = text("Undo")
        advanceAndExpect(4_500) { undo.assertIsDisplayed() }
        advanceAndExpect(800) { assertMissing(undo, chatRow()) }
        openFilter("Archived")
        waitExists(hasChatRow())
        chooseRowAction("Unarchive chat")
        waitText("Chat unarchived")
        advanceUndoTimeBy(2_000)

        openFilter("Chats")
        waitExists(hasChatRow() and keyDefined(SemanticsActions.OnLongClick))
        chooseRowAction("Archive chat")
        val replacement = awaitLabel("Chat archived")
        advanceAndExpect(3_600) { replacement.assertIsDisplayed() }
        advanceAndExpect(1_800) { replacement.assertDoesNotExist() }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun archiveUndoRetainsTheAccessibilityTimeoutAcrossActivityRecreation() {
        val accessibility =
            checkNotNull(compose.activity.getSystemService(AccessibilityManager::class.java))
        try {
            shadowOf(accessibility).setInteractiveUiTimeout(8_000)
            archivePersonalChatForUndo()
            val undo = text("Undo")
            advanceUndoTimeBy(5_500)
            undo.assertIsDisplayed()
            recreate()
            undo.assertIsDisplayed()
            advanceAndExpect(1_500) { undo.assertIsDisplayed() }
            advanceAndExpect(1_400) { undo.assertDoesNotExist() }
        } finally {
            shadowOf(accessibility).setInteractiveUiTimeout(0)
        }
    }

    private fun archivePersonalChatForUndo() {
        chatApp.fixture.installArchiveCommands()
        startList()
        chooseRowAction("Archive chat")
        waitExists(hasText("Undo") and isEnabled())
    }

    private fun advanceUndoTimeBy(millis: Long) {
        // The Compose test clock advances coroutines, while elapsed Android uptime tracks pauses.
        compose.runOnIdle { ShadowSystemClock.advanceBy(Duration.ofMillis(millis)) }
        advance(millis)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun onlyTheInterruptedUndoPausesWhileListErrorsFinishInOrder() {
        val markAllReadRequested = AtomicBoolean(false)
        chatApp.fixture.installArchiveCommands { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_IN_PROJECT/archive" -> {
                    add(25L to request.rowEvent(25, CHAT_IN_PROJECT, "archived"))
                    httpStatusResponse(204)
                }
                "/api/chat-threads/$CHAT_IN_PROJECT/unarchive" -> httpStatusResponse(400)
                "/api/chat-thread-unreads/mark-read" -> {
                    markAllReadRequested.set(true)
                    httpStatusResponse(409)
                }
                else -> null
            }
        }
        startChatFromRow()
        chooseConversationManagement("Archive chat")
        val listUndo = listFeedback("Undo")
        val conversationUndo = conversationFeedback("Undo")
        waitExists(conversationUndo)
        setResearchExpanded(true)
        chooseRowAction("Archive chat", CHAT_IN_PROJECT)
        waitExists(listUndo)
        node(conversationUndo).assertIsDisplayed()
        advanceUndoTimeBy(2_000)
        openFilter("Archived")
        chooseRowAction("Unarchive chat", CHAT_IN_PROJECT)
        val firstError = listFeedback("Couldn’t complete “Unarchive chat”.")
        waitExists(firstError)
        openFilter("Mark all as read")
        waitList { markAllReadRequested.get() && !it.markingAllRead }
        val secondError = listFeedback("Couldn’t mark chats as read.")
        assertDisplayedWithout(node(firstError), node(secondError))
        advance(FEEDBACK_TIMEOUT_MILLIS)
        assertDisplayedWithout(node(secondError), node(conversationUndo))
        advanceAndExpect(FEEDBACK_TIMEOUT_MILLIS) { node(listUndo).assertIsDisplayed() }
        advanceAndExpect(1_250) { node(listUndo).assertIsDisplayed() }
        advanceAndExpect(2_750) { node(listUndo).assertDoesNotExist() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun archiveAndRestoreUpdatePlacementAndKeepTheOpenConversation() =
        withGates { readback, unarchive ->
            val fixture = chatApp.fixture
            val commands = CopyOnWriteArrayList<RecordedRequest>()
            fixture.installArchiveCommands(
                events = fixture.rowEventTail { if (it == 23L) readback.hold() },
                commands = commands,
                beforeUnarchive = { awaitLatch(unarchive.release) },
            )
            startList()
            val target = hasChatRow()
            val row = node(target)
            scrollListTo(target)
            row.clickAndExpect { waitAnyText("Native history", substring = true) }
            row.performTouchInput {
                val second = center.copy(x = width * 0.45f)
                down(0, center.copy(x = width * 0.8f))
                down(1, second)
                up(0)
                moveTo(1, second.copy(x = second.x - 20.dp.toPx()))
                up(1)
            }
            row.assertIsDisplayed()
            row.performTouchInput {
                val first = center.copy(x = width * 0.8f)
                val second = center.copy(x = width * 0.55f)
                down(0, first)
                moveTo(0, first.copy(x = first.x - 24.dp.toPx()))
                down(1, second)
                up(0)
                moveTo(1, second.copy(x = second.x - 84.dp.toPx()))
                up(1)
            }
            row.assertIsDisplayed()
            assertTrue(commands.isEmpty())
            chooseRowAction("Archive chat")
            waitStarted(readback)
            row.assertDoesNotExist()
            tag("conversation").assertExists()
            readback.release.signalAndAwait { waitGone(target) }
            openFilter("Archived")
            desc("Filter").assert(stateDesc("Archived"))
            scrollListTo(target)
            awaitRowActionSettled(CHAT_PERSONAL)
            row.longClickAction()
            text("Unarchive chat").clickAndExpect { waitFor { commands.size == 2 } }
            assertMissing(row, text("Chat unarchived"))
            unarchive.release.signalAndAwait { waitText("Chat unarchived") }
            assertDisplayed("Undo")
            openFilter("Chats")
            scrollListTo(target)
            assertExists(row, tag("conversation"))
            awaitRowActionSettled(CHAT_PERSONAL)
            assertEquals(listOf("archive", "unarchive"), commands.map { it.lastSegment() })
            assertEquals(2, commands.mapNotNull { it.queryParam("eventId") }.distinct().size)
        }

    @Test
    fun chatTitleWaitsForConfirmationWhilePinningAppearsImmediately() =
        withGates { readback, rename, pin ->
            val renameEvent = AtomicReference<String>()
            val fixture = chatApp.fixture
            val events = fixture.rowEventTail { readback.hold() }
            val commands = CopyOnWriteArrayList<RecordedRequest>()
            fixture.interceptThread("rename", method = "POST") { request ->
                commands += request
                val body = request.jsonBody()
                renameEvent.set(
                    renamedChatEvent(24, body.str("title"), id = body.str("eventId")).second,
                )
                rename.release.await()
                httpStatusResponse(503)
            }
            fixture.interceptThread("pin", method = "POST") { request ->
                commands += request
                pin.release.await()
                val rank = request.queryParam("pinOrder")
                events +=
                    25L to request.rowEvent(25, CHAT_PERSONAL, "pinned", ",\"pinOrder\":\"$rank\"")
                httpStatusResponse(204)
            }
            fixture.interceptThread("unpin", method = "POST") { request ->
                commands += request
                events += 26L to request.rowEvent(26, CHAT_PERSONAL, "unpinned")
                httpStatusResponse(204)
            }
            startList()
            waitAnyText("Personal chat")
            val row = chatRow()
            val model = readySession().chats
            compose.runOnIdle {
                model.renameThread(CHAT_PERSONAL, "   ")
                model.renameThread(CHAT_PERSONAL, "Personal chat")
                model.renameThread(CHAT_PERSONAL, "  Weekly brief  ")
                val actual = model.uiState.value.pendingRowActions[CHAT_PERSONAL]
                assertEquals(ChatRowAction.Rename, actual)
            }
            waitIdle { renameEvent.get() != null }
            row.assert(hasText("Personal chat"))
            rename.release.signalAndAwait { awaitRowActionSettled(CHAT_PERSONAL) }
            row.assert(hasText("Personal chat"))
            assertEquals(1, commands.size)
            events += 24L to checkNotNull(renameEvent.get())
            refreshWorkspaceChats()
            // Drain Android Main so the list worker can finish a prior read and start this one.
            waitStarted(readback)
            row.assert(hasText("Personal chat"))
            readback.release.signalAndAwait { waitAnyText("Weekly brief") }
            val pinned = stateDesc("Active, Pinned")
            val personal = hasChatRow()
            row.longClickAction()
            text("Manage chat").assertExists()
            text("Pin chat").performClick()
            waitAny(personal and stateDesc("Active, Pinned, Updating chat…"))
            pin.release.signalAndAwait { awaitRowActionSettled(CHAT_PERSONAL) }
            waitAny(personal and pinned)
            row.longClickAction()
            text("Unpin chat").clickAndExpect { awaitRowActionSettled(CHAT_PERSONAL) }
            waitAny(personal and !pinned)
            tag("conversation").assertDoesNotExist()
            assertEquals(listOf("rename", "pin", "unpin"), commands.map { it.lastSegment() })
            assertEquals("Weekly brief", commands[0].jsonBody().str("title"))
            assertEquals("a0", commands[1].queryParam("pinOrder"))
            val renameId = commands[0].commandEventId()
            assertEquals(renameId, UUID.fromString(renameId).toString())
            val actualValue =
                (listOf(renameId) + commands.drop(1).mapNotNull { it.queryParam("eventId") })
                    .distinct()
                    .size
            assertEquals(3, actualValue)
        }
}

package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.displayUnreadAt
import ai.okou.android.chat.isUnread
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class CachedAutomaticReadRootTest : ChatListRootTestFixture() {
    private fun chatsModel() = compose.runOnIdle {
        checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
            )
            .chats
    }

    private fun awaitHistoryWarmed() {
        compose.waitUntil(10_000) {
            chatsModel().warming.state.value.phase == ChatReadPhase.Ready
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun compactQuickBackFromWarmedUnreadChatClearsUnreadBeforeHistorySyncFinishes() {
        val app = compose.activity.application as ChatListApplication
        val fixture = app.fixture
        val syncRequested = CountDownLatch(1)
        val syncGate = CountDownLatch(1)
        val rowsResponse = fixture.historyRows
        val snapshotResponse = fixture.historySnapshot
        val unread = AtomicBoolean(true)
        fixture.indicators = {
            if (unread.get()) {
                jsonResponse(
                    """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                )
            } else jsonResponse("""{"threads":{},"unreadAt":{}}""")
        }
        val markReadResponse = fixture.historyMarkRead
        fixture.historyMarkRead = {
            unread.set(false)
            markReadResponse()
        }
        app.responseGate.countDown()
        awaitListAndNames()
        awaitHistoryWarmed()
        try {
            fixture.historySnapshot = {
                syncRequested.countDown()
                syncGate.await()
                snapshotResponse()
            }
            fixture.historyRows = { request ->
                syncRequested.countDown()
                syncGate.await()
                rowsResponse(request)
            }

            compose.onNodeWithContentDescription("Filter").performClick()
            compose.onNodeWithText("Unread").performClick()
            setResearchExpanded(true)
            val row = compose.onNodeWithTag("chat_$CHAT_IN_PROJECT")
            row.performClick()

            compose.waitUntilExactlyOneExists(hasText("Native history", substring = true), 5_000)
            compose.waitUntil(5_000) {
                compose.runOnIdle { syncRequested.count == 0L && fixture.readRequests.get() == 1 }
            }
            assertNull(chatsModel().history.uiState.value.confirmation)

            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("No unread chats").assertIsDisplayed()
            row.assertDoesNotExist()

            syncGate.countDown()
            compose.waitUntil(10_000) {
                compose.runOnIdle { chatsModel().history.uiState.value.phase == HistoryPhase.Ready }
            }
            compose.waitForIdle()
            assertEquals(1, fixture.readRequests.get())
        } finally {
            syncGate.countDown()
            fixture.historyRows = rowsResponse
            fixture.historySnapshot = snapshotResponse
            fixture.historyMarkRead = markReadResponse
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun twoPaneWarmedUnreadChatClearsDotAndProjectCountBeforeHistorySyncAndReceiptFinish() {
        val app = compose.activity.application as ChatListApplication
        val fixture = app.fixture
        val syncGate = CountDownLatch(1)
        val receiptRequested = CountDownLatch(1)
        val receiptGate = CountDownLatch(1)
        val unread = AtomicBoolean(true)
        fixture.indicators = {
            if (unread.get()) {
                jsonResponse(
                    """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                )
            } else jsonResponse("""{"threads":{},"unreadAt":{}}""")
        }
        val markReadResponse = fixture.historyMarkRead
        fixture.historyMarkRead = {
            receiptRequested.countDown()
            receiptGate.await()
            unread.set(false)
            markReadResponse()
        }
        val rowsResponse = fixture.historyRows
        val snapshotResponse = fixture.historySnapshot
        app.responseGate.countDown()
        awaitListAndNames()
        awaitHistoryWarmed()
        try {
            fixture.historySnapshot = {
                syncGate.await()
                snapshotResponse()
            }
            fixture.historyRows = { request ->
                syncGate.await()
                rowsResponse(request)
            }

            val unreadCount =
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread 1")
            val unreadRow =
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread")
            val project =
                compose
                    .onNode(hasText("Research") and hasAnyAncestor(hasTestTag("chat_list")))
                    .assert(unreadCount)
            setResearchExpanded(true)
            val projectChat = compose.onNodeWithTag("chat_$CHAT_IN_PROJECT")
            projectChat.assert(unreadRow).performClick()

            compose.waitUntilExactlyOneExists(hasText("Native history", substring = true), 5_000)
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    receiptRequested.count == 0L &&
                        !chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT)
                }
            }
            assertNull(chatsModel().history.uiState.value.confirmation)
            projectChat.assertIsDisplayed().assert(!unreadRow)
            setResearchExpanded(false)
            project.assert(!unreadCount)

            receiptGate.countDown()
            syncGate.countDown()
            compose.waitUntil(10_000) {
                compose.runOnIdle {
                    chatsModel().history.uiState.value.phase == HistoryPhase.Ready &&
                        chatsModel().uiState.value.indicators?.unreadAt?.isEmpty() == true
                }
            }
            compose.waitForIdle()
            assertEquals(1, fixture.readRequests.get())
        } finally {
            receiptGate.countDown()
            syncGate.countDown()
            fixture.historyRows = rowsResponse
            fixture.historySnapshot = snapshotResponse
            fixture.historyMarkRead = markReadResponse
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun staleCachedTranscriptPreservesUnreadUntilNewerReplyArrives() {
        val app = compose.activity.application as ChatListApplication
        val fixture = app.fixture
        val newer = "2026-11-13T00:00:01.000Z"
        val newerEventId = "88888888-8888-4888-8888-888888888889"
        val syncGate = CountDownLatch(1)
        val unreadAt = AtomicBoolean(false)
        val readSettled = AtomicBoolean(false)
        fixture.indicators = {
            when {
                readSettled.get() -> jsonResponse("""{"threads":{},"unreadAt":{}}""")
                unreadAt.get() ->
                    jsonResponse(
                        """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$newer"}}""",
                    )
                else ->
                    jsonResponse(
                        """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                    )
            }
        }
        val markReadResponse = fixture.historyMarkRead
        fixture.historyMarkRead = {
            readSettled.set(true)
            jsonResponse("""{"lastReadAt":"$newer"}""")
        }
        val rowsResponse = fixture.historyRows
        val snapshotResponse = fixture.historySnapshot
        app.responseGate.countDown()
        awaitListAndNames()
        awaitHistoryWarmed()
        try {
            unreadAt.set(true)
            fixture.setHistoryEvents(
                CHAT_IN_PROJECT,
                listOf(
                    historyEventWire(
                        "input",
                        17,
                        CHAT_IN_PROJECT,
                        "input.prompt",
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello history"}]}}""",
                    ),
                    historyEventWire(
                        "output",
                        23,
                        CHAT_IN_PROJECT,
                        payload = """{"content":"**Native history** reply"}""",
                    ),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        37,
                        CHAT_IN_PROJECT,
                        "run.completed",
                        "null",
                    ),
                    historyEventWire(
                        "output-newer",
                        38,
                        CHAT_IN_PROJECT,
                        payload = """{"content":"**Fresh reply** after warming"}""",
                        run = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                        createdAt = newer,
                    ),
                    historyEventWire(
                        newerEventId,
                        39,
                        CHAT_IN_PROJECT,
                        "run.completed",
                        "null",
                        run = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                        createdAt = newer,
                    ),
                ),
            )
            fixture.historySnapshot = {
                syncGate.await()
                snapshotResponse()
            }
            fixture.historyRows = { request ->
                syncGate.await()
                rowsResponse(request)
            }

            compose.runOnIdle { chatsModel().refreshIndicators() }
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    chatsModel().uiState.value.displayUnreadAt?.get(CHAT_IN_PROJECT) == newer
                }
            }

            val unreadRow =
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread")
            setResearchExpanded(true)
            val projectChat = compose.onNodeWithTag("chat_$CHAT_IN_PROJECT")
            projectChat.assert(unreadRow).performClick()

            compose.waitUntilExactlyOneExists(hasText("Native history", substring = true), 5_000)
            compose.waitForIdle()
            assertEquals(0, fixture.readRequests.get())
            assertTrue(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            projectChat.assert(unreadRow)

            syncGate.countDown()
            compose.waitUntilExactlyOneExists(hasText("Fresh reply", substring = true), 10_000)
            compose.waitUntil(10_000) { compose.runOnIdle { fixture.readRequests.get() == 1 } }
            assertFalse(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            projectChat.assert(!unreadRow)
        } finally {
            syncGate.countDown()
            fixture.historyRows = rowsResponse
            fixture.historySnapshot = snapshotResponse
            fixture.historyMarkRead = markReadResponse
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun scrolledUpCachedUnreadChatPreservesUnreadAndMarksReadOnNewReplyJumpBeforeSyncFinishes() {
        val app = compose.activity.application as ChatListApplication
        val fixture = app.fixture
        val longRows =
            (1..12).flatMap { turn ->
                val inputSeq = turn * 2L - 1
                val replySeq = turn * 2L
                val turnRun = "99999999-9999-4999-8999-${turn.toString().padStart(12, '0')}"
                val promptText = if (turn == 1) "First turn question" else "Question $turn"
                val id = "00000000-0000-4000-8000-${replySeq.toString().padStart(12, '0')}"
                listOf(
                    historyEventWire(
                        "00000000-0000-4000-8000-${inputSeq.toString().padStart(12, '0')}",
                        inputSeq,
                        CHAT_IN_PROJECT,
                        "input.prompt",
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$promptText"}]}}""",
                        run = turnRun,
                    ),
                    historyEventWire(
                        id,
                        replySeq,
                        CHAT_IN_PROJECT,
                        payload =
                            """{"content":"Detailed answer $turn\n\nLine two for turn $turn"}""",
                        run = turnRun,
                    ),
                )
            } +
                historyEventWire(
                    HISTORY_LAST_EVENT,
                    37,
                    CHAT_IN_PROJECT,
                    "run.completed",
                    "null",
                    run = "99999999-9999-4999-8999-000000000012",
                )
        fixture.setHistoryEvents(CHAT_IN_PROJECT, longRows)
        val unread = AtomicBoolean(false)
        fixture.indicators = {
            if (unread.get()) {
                jsonResponse(
                    """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                )
            } else jsonResponse("""{"threads":{},"unreadAt":{}}""")
        }
        val rowsResponse = fixture.historyRows
        val snapshotResponse = fixture.historySnapshot
        val markReadResponse = fixture.historyMarkRead
        fixture.historyMarkRead = {
            unread.set(false)
            markReadResponse()
        }
        val syncGate = CountDownLatch(1)
        app.responseGate.countDown()
        awaitListAndNames()
        try {
            setResearchExpanded(true)
            compose.onNodeWithTag("chat_$CHAT_IN_PROJECT").performClick()
            compose.waitUntil(10_000) {
                compose.runOnIdle { chatsModel().history.uiState.value.phase == HistoryPhase.Ready }
            }
            compose.waitUntil(5_000) { compose.runOnIdle { fixture.readRequests.get() == 1 } }

            // Scroll away from the latest reply so a reading anchor is persisted.
            compose
                .onNodeWithTag("conversation")
                .performScrollToNode(hasText("First turn question", substring = true))
            compose.waitUntilExactlyOneExists(
                hasText("First turn question", substring = true),
                5_000,
            )
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("chat_list"), 5_000)

            unread.set(true)
            compose.runOnIdle { chatsModel().refreshIndicators() }
            compose.waitUntil(5_000) {
                compose.runOnIdle { chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT) }
            }

            fixture.historySnapshot = {
                syncGate.await()
                snapshotResponse()
            }
            fixture.historyRows = { request ->
                syncGate.await()
                rowsResponse(request)
            }

            compose.onNodeWithTag("chat_$CHAT_IN_PROJECT").performClick()
            val newReply = hasText(app.getString(R.string.conversation_new_reply))
            compose.waitUntilExactlyOneExists(newReply, 10_000)
            compose.waitForIdle()
            assertEquals(1, fixture.readRequests.get())
            assertTrue(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))

            // Jumping to the latest cached reply marks read immediately while sync is still gated.
            compose.onNode(newReply).performClick()
            compose.waitUntil(5_000) { compose.runOnIdle { fixture.readRequests.get() == 2 } }
            assertFalse(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            assertNull(chatsModel().history.uiState.value.confirmation)

            syncGate.countDown()
            compose.waitUntil(10_000) {
                compose.runOnIdle { chatsModel().history.uiState.value.phase == HistoryPhase.Ready }
            }
            compose.waitForIdle()
            assertEquals(2, fixture.readRequests.get())
        } finally {
            syncGate.countDown()
            fixture.historyRows = rowsResponse
            fixture.historySnapshot = snapshotResponse
            fixture.historyMarkRead = markReadResponse
        }
    }
}

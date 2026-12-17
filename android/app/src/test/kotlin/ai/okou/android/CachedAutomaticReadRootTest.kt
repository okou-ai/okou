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
    private val unreadRow =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread")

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

    private fun awaitHistoryReady() {
        compose.waitUntil(10_000) {
            compose.runOnIdle { chatsModel().history.uiState.value.phase == HistoryPhase.Ready }
        }
    }

    private fun awaitReadRequests(fixture: ChatListApiFixture, count: Int) {
        compose.waitUntil(5_000) { compose.runOnIdle { fixture.readRequests.get() == count } }
    }

    private fun unreadIndicators(timestamp: String?) =
        if (timestamp != null) {
            jsonResponse(
                """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$timestamp"}}""",
            )
        } else jsonResponse("""{"threads":{},"unreadAt":{}}""")

    private fun withCachedFixture(
        warm: Boolean = true,
        setup: (ChatListApiFixture) -> Unit = {},
        block:
            (
                ChatListApplication,
                ChatListApiFixture,
                (CountDownLatch, CountDownLatch?) -> Unit,
            ) -> Unit,
    ) {
        val app = compose.activity.application as ChatListApplication
        val fixture = app.fixture
        val rowsResponse = fixture.historyRows
        val snapshotResponse = fixture.historySnapshot
        val markReadResponse = fixture.historyMarkRead
        val activeGates = mutableListOf<CountDownLatch>()
        setup(fixture)
        app.responseGate.countDown()
        awaitListAndNames()
        if (warm) awaitHistoryWarmed()
        try {
            block(app, fixture) { gate, requested ->
                activeGates += gate
                fixture.historySnapshot = {
                    requested?.countDown()
                    gate.await()
                    snapshotResponse()
                }
                fixture.historyRows = { request ->
                    requested?.countDown()
                    gate.await()
                    rowsResponse(request)
                }
            }
        } finally {
            activeGates.forEach { it.countDown() }
            fixture.historyRows = rowsResponse
            fixture.historySnapshot = snapshotResponse
            fixture.historyMarkRead = markReadResponse
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun compactQuickBackFromWarmedUnreadChatClearsUnreadBeforeHistorySyncFinishes() {
        val syncRequested = CountDownLatch(1)
        val syncGate = CountDownLatch(1)
        val unread = AtomicBoolean(true)
        withCachedFixture(
            setup = { fixture ->
                fixture.indicators = { unreadIndicators(CHAT_DATE.takeIf { unread.get() }) }
                val markRead = fixture.historyMarkRead
                fixture.historyMarkRead = {
                    unread.set(false)
                    markRead()
                }
            },
        ) { _, fixture, gateHistory ->
            gateHistory(syncGate, syncRequested)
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
            awaitHistoryReady()
            compose.waitForIdle()
            assertEquals(1, fixture.readRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun twoPaneWarmedUnreadChatClearsDotAndProjectCountBeforeHistorySyncAndReceiptFinish() {
        val syncGate = CountDownLatch(1)
        val receiptRequested = CountDownLatch(1)
        val receiptGate = CountDownLatch(1)
        val unread = AtomicBoolean(true)
        try {
            withCachedFixture(
                setup = { fixture ->
                    fixture.indicators = { unreadIndicators(CHAT_DATE.takeIf { unread.get() }) }
                    val markRead = fixture.historyMarkRead
                    fixture.historyMarkRead = {
                        receiptRequested.countDown()
                        receiptGate.await()
                        unread.set(false)
                        markRead()
                    }
                },
            ) { _, fixture, gateHistory ->
                gateHistory(syncGate, null)
                val unreadCount =
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Unread 1")
                val project =
                    compose
                        .onNode(hasText("Research") and hasAnyAncestor(hasTestTag("chat_list")))
                        .assert(unreadCount)
                setResearchExpanded(true)
                val projectChat = compose.onNodeWithTag("chat_$CHAT_IN_PROJECT")
                projectChat.assert(unreadRow).performClick()

                compose.waitUntilExactlyOneExists(
                    hasText("Native history", substring = true),
                    5_000,
                )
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
            }
        } finally {
            receiptGate.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun staleCachedTranscriptPreservesUnreadUntilNewerReplyArrives() {
        val newer = "2026-11-13T00:00:01.000Z"
        val newerEventId = "88888888-8888-4888-8888-888888888889"
        val syncGate = CountDownLatch(1)
        val unreadAt = AtomicBoolean(false)
        val readSettled = AtomicBoolean(false)
        withCachedFixture(
            setup = { fixture ->
                fixture.indicators = {
                    unreadIndicators(
                        when {
                            readSettled.get() -> null
                            unreadAt.get() -> newer
                            else -> CHAT_DATE
                        },
                    )
                }
                fixture.historyMarkRead = {
                    readSettled.set(true)
                    jsonResponse("""{"lastReadAt":"$newer"}""")
                }
            },
        ) { _, fixture, gateHistory ->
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
            gateHistory(syncGate, null)

            compose.runOnIdle { chatsModel().refreshIndicators() }
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    chatsModel().uiState.value.displayUnreadAt?.get(CHAT_IN_PROJECT) == newer
                }
            }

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
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun scrolledUpCachedUnreadChatPreservesUnreadAndMarksReadOnNewReplyJumpBeforeSyncFinishes() {
        val longRows =
            (1..12).flatMap { turn ->
                val inputSeq = turn * 2L - 1
                val replySeq = turn * 2L
                val turnRun = "99999999-9999-4999-8999-${turn.toString().padStart(12, '0')}"
                val promptText = if (turn == 1) "First turn question" else "Question $turn"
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
                        "00000000-0000-4000-8000-${replySeq.toString().padStart(12, '0')}",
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
        val unread = AtomicBoolean(false)
        val syncGate = CountDownLatch(1)
        withCachedFixture(
            warm = false,
            setup = { fixture ->
                fixture.setHistoryEvents(CHAT_IN_PROJECT, longRows)
                fixture.indicators = { unreadIndicators(CHAT_DATE.takeIf { unread.get() }) }
                val markRead = fixture.historyMarkRead
                fixture.historyMarkRead = {
                    unread.set(false)
                    markRead()
                }
            },
        ) { app, fixture, gateHistory ->
            setResearchExpanded(true)
            compose.onNodeWithTag("chat_$CHAT_IN_PROJECT").performClick()
            awaitHistoryReady()
            awaitReadRequests(fixture, 1)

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

            gateHistory(syncGate, null)
            compose.onNodeWithTag("chat_$CHAT_IN_PROJECT").performClick()
            val newReply = hasText(app.getString(R.string.conversation_new_reply))
            compose.waitUntilExactlyOneExists(newReply, 10_000)
            compose.waitForIdle()
            assertEquals(1, fixture.readRequests.get())
            assertTrue(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))

            // Jumping to the latest cached reply marks read immediately while sync is still gated.
            compose.onNode(newReply).performClick()
            awaitReadRequests(fixture, 2)
            assertFalse(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            assertNull(chatsModel().history.uiState.value.confirmation)

            syncGate.countDown()
            awaitHistoryReady()
            compose.waitForIdle()
            assertEquals(2, fixture.readRequests.get())
        }
    }
}

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListAutomaticReadModelTest : ChatListModelTestFixture() {
    private val read = Indicators(emptyMap(), emptyMap())

    private fun unread(at: String) =
        Indicators(
            mapOf(CHAT_IN_PROJECT to IndicatorsThreadsValue.UNREAD),
            mapOf(CHAT_IN_PROJECT to at),
        )

    private inner class HistoryService : Service() {
        var mark: suspend () -> ReadState = { ReadState(CHAT_DATE) }
        var markExplicitlyUnread: suspend () -> ReadState = { ReadState(null) }

        init {
            listRead = {
                page(
                    listOf(
                        chatEventWire(),
                        chatEventWire(
                            id = "77777777-7777-4777-8777-777777777777",
                            seq = 23,
                            thread = CHAT_IN_PROJECT,
                            extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                        ),
                    ),
                )
            }
            statusRead = { unread(CHAT_DATE) }
        }

        override suspend fun historySnapshot(threadId: String): Nothing =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            val end = HistoryCursor(HISTORY_LAST_EVENT, 37)
            if (cursor == end) return HistoryPage(emptyList(), end, false)
            val row = historyEventWire(thread = threadId, type = "run.completed")
            return HistoryPage(
                listOf(HistoryEvent.decode(json.parseToJsonElement(row).jsonObject)),
                end,
                false,
            )
        }

        override suspend fun threadDetail(threadId: String) = ThreadDetail(null, false)

        override suspend fun markRead(threadId: String) = mark()

        override suspend fun markUnread(threadId: String) = markExplicitlyUnread()
    }

    private suspend fun displayLatest(model: ChatListModel): ConversationReadSession {
        val chat = model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }
        val history = model.history
        history.open(chat)
        val visit = checkNotNull(history.beginVisit(chat.id, history.uiState.value.generation))
        val displayed = history.uiState.first { it.confirmation != null }.confirmation
        visit.confirmDisplayed(checkNotNull(displayed))
        return visit
    }

    @Test
    fun staleIndicatorsStayHiddenAndAReceiptDoesNotConsumeANewerUnreadTerminal() = runTest {
        val receipt = CompletableDeferred<ReadState>()
        val nextIndicators = CompletableDeferred<Indicators>()
        val newer = "2026-11-13T00:00:01.000Z"
        val service = HistoryService().apply { mark = { receipt.await() } }
        withCatchUpModel(service) { model ->
            model.refresh()
            advanceUntilIdle()
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            displayLatest(model)
            runCurrent()

            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            assertFalse(CHAT_IN_PROJECT in model.uiState.value.projectUnreadChatIds())
            model.refreshIndicators()
            advanceUntilIdle()
            assertEquals(mapOf(CHAT_IN_PROJECT to CHAT_DATE), model.cache.loadUnread()?.unreadAt)
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            service.statusRead = { unread(newer) }
            model.refreshIndicators()
            advanceUntilIdle()
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            service.statusRead = { nextIndicators.await() }
            receipt.complete(ReadState(newer))
            runCurrent()
            assertEquals(mapOf(CHAT_IN_PROJECT to newer), model.uiState.value.indicators?.unreadAt)
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            nextIndicators.complete(unread(newer))
        }
    }

    @Test
    fun leavingTheReaderKeepsTheProjectionUntilSafeRetriesAreExhausted() = runTest {
        var submissions = 0
        val service =
            HistoryService().apply {
                mark = {
                    submissions++
                    throw ApiFailure.Network(ConnectException("Could not connect"))
                }
            }
        withCatchUpModel(service) { model ->
            model.refresh()
            advanceUntilIdle()
            val visit = displayLatest(model)
            runCurrent()
            assertEquals(1, submissions)
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            model.history.endVisit(visit)

            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(2, submissions)
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(3, submissions)
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun aNewerKnownUnreadTerminalWaitsForItsOwnDisplay() = runTest {
        var submissions = 0
        val newer = "2026-11-13T00:00:01.000Z"
        val service =
            HistoryService().apply {
                statusRead = { unread(newer) }
                mark = {
                    submissions++
                    ReadState(newer)
                }
            }
        withCatchUpModel(service) { model ->
            model.refresh()
            advanceUntilIdle()
            displayLatest(model)
            runCurrent()
            assertEquals(0, submissions)
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun anUncertainReceiptKeepsReadbackFromAnotherDevice() = runTest {
        val receipt = CompletableDeferred<ReadState>()
        val service = HistoryService().apply { mark = { receipt.await() } }
        withCatchUpModel(service) { model ->
            model.refresh()
            advanceUntilIdle()
            val visit = displayLatest(model)
            runCurrent()
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            service.statusRead = { read }
            model.refreshIndicators()
            advanceUntilIdle()
            receipt.completeExceptionally(ApiFailure.Network(IOException("Response lost")))
            runCurrent()

            assertEquals(HistoryReadState.Failed, visit.readState.value)
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun markingUnreadAfterSwitchingChatsTakesPrecedenceOverTheOutstandingAutomaticRead() = runTest {
        val receipt = CompletableDeferred<ReadState>()
        val explicit = CompletableDeferred<ReadState>()
        var markingUnread = false
        val service =
            HistoryService().apply {
                mark = { receipt.await() }
                markExplicitlyUnread = {
                    markingUnread = true
                    explicit.await()
                }
            }
        withCatchUpModel(service) { model ->
            model.refresh()
            advanceUntilIdle()
            displayLatest(model)
            runCurrent()
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
            model.performRowAction(CHAT_IN_PROJECT, ChatRowAction.MarkUnread)
            runCurrent()
            assertFalse(markingUnread)
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            receipt.complete(ReadState(CHAT_DATE))
            runCurrent()
            assertTrue(markingUnread)
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            explicit.complete(ReadState(null))
            advanceUntilIdle()
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))
            assertFalse(model.uiState.value.isUnread(CHAT_PERSONAL))
        }
    }

    @Test
    fun aReceiptAfterWorkspaceRetirementCannotChangeConfirmedIndicators() = runTest {
        val receipt = CompletableDeferred<ReadState>()
        var active = true
        val service = HistoryService().apply { mark = { receipt.await() } }
        withCatchUpModel(service, authorized = { active }) { model ->
            model.refresh()
            advanceUntilIdle()
            displayLatest(model)
            runCurrent()
            assertFalse(model.uiState.value.isUnread(CHAT_IN_PROJECT))

            active = false
            receipt.complete(ReadState(CHAT_DATE))
            runCurrent()

            assertEquals(
                mapOf(CHAT_IN_PROJECT to CHAT_DATE),
                model.uiState.value.indicators?.unreadAt,
            )
            assertTrue(model.uiState.value.isUnread(CHAT_IN_PROJECT))
        }
    }
}

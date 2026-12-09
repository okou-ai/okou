package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.ReadState
import ai.okou.android.chatEventWire
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatListMuteCompletionModelTest : ChatListModelTestFixture() {
    private val read = Indicators(emptyMap(), emptyMap())
    private val unread = Indicators(emptyMap(), mapOf(CHAT_PERSONAL to CHAT_DATE))

    private inner class MuteService(initiallyMuted: Boolean = false) : Service() {
        val events = mutableListOf(chatEventWire())
        val commands = mutableListOf<String>()
        var acknowledgeRead: suspend () -> ReadState = { ReadState(CHAT_DATE) }

        init {
            if (initiallyMuted) {
                events.add(
                    chatEventWire(
                        id = HISTORY_LAST_EVENT,
                        seq = 18,
                        kind = "sort_touched",
                        extra = ",\"muted\":true",
                    ),
                )
            }
            listRead = { page(events) }
            statusRead = { unread }
        }

        override suspend fun markRead(threadId: String, throughEventId: String?): ReadState {
            commands.add("mark-read")
            return acknowledgeRead()
        }

        override suspend fun markUnread(threadId: String): ReadState {
            commands.add("mark-unread")
            return ReadState(null)
        }

        override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) {
            commands.add(if (muted) "mute" else "unmute")
            events.add(
                chatEventWire(
                    id = eventId,
                    seq = 17L + events.size,
                    thread = threadId,
                    kind = "sort_touched",
                    extra = ",\"muted\":$muted",
                ),
            )
        }
    }

    @Test
    fun muteWaitsForItsListConfirmationThenAllowsUnmuteWhileIndicatorsAreHeld() = runTest {
        val service = MuteService()
        val listResponse = CompletableDeferred<Unit>()
        val statusResponse = CompletableDeferred<Indicators>()
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            service.listRead = {
                listResponse.await()
                page(service.events)
            }
            service.statusRead = { statusResponse.await() }

            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Mute))
            runCurrent()
            val pending = model.uiState.value
            assertEquals(true, pending.threads.single().muted)
            assertTrue(pending.confirmedThreads.single().muted != true)
            assertEquals(ChatRowAction.Mute, pending.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unmute))
            assertEquals(listOf("mute"), service.commands)

            listResponse.complete(Unit)
            runCurrent()
            val confirmed = model.uiState.value
            assertEquals(true, confirmed.confirmedThreads.single().muted)
            assertNull(confirmed.pendingRowActions[CHAT_PERSONAL])
            assertEquals(ChatReadPhase.Loading, confirmed.indicatorsPhase)
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unmute))
            runCurrent()
            assertEquals(listOf("mute", "mark-read", "unmute"), service.commands)
            assertEquals(false, model.uiState.value.confirmedThreads.single().muted)
            assertNull(model.uiState.value.pendingRowActions[CHAT_PERSONAL])

            statusResponse.complete(read)
            runCurrent()
            assertEquals(false, model.uiState.value.threads.single().muted)
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun anOlderMuteIndicatorResponseDoesNotReleaseANewerUnmuteWrite() = runTest {
        val service = MuteService()
        val statusResponse = CompletableDeferred<Indicators>()
        val readReceipt = CompletableDeferred<ReadState>()
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            service.statusRead = { statusResponse.await() }
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Mute))
            runCurrent()
            assertEquals(true, model.uiState.value.confirmedThreads.single().muted)
            assertNull(model.uiState.value.pendingRowActions[CHAT_PERSONAL])

            service.acknowledgeRead = { readReceipt.await() }
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unmute))
            runCurrent()
            assertEquals(listOf("mute", "mark-read"), service.commands)
            assertEquals(ChatRowAction.Unmute, model.uiState.value.pendingRowActions[CHAT_PERSONAL])

            statusResponse.complete(read)
            runCurrent()
            assertEquals(ChatRowAction.Unmute, model.uiState.value.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Mute))
            assertEquals(listOf("mute", "mark-read"), service.commands)

            readReceipt.complete(ReadState(CHAT_DATE))
            runCurrent()
            assertEquals(listOf("mute", "mark-read", "unmute"), service.commands)
            assertEquals(false, model.uiState.value.confirmedThreads.single().muted)
            assertNull(model.uiState.value.pendingRowActions[CHAT_PERSONAL])
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun unmuteAcknowledgesReadBeforeItsWriteAndRetainsANewerUnreadIntent() = runTest {
        val service = MuteService(initiallyMuted = true)
        val oldStatus = CompletableDeferred<Indicators>()
        val nextStatus = CompletableDeferred<Indicators>()
        val readReceipt = CompletableDeferred<ReadState>()
        var reads = 0
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            service.statusRead = { if (++reads == 1) oldStatus.await() else nextStatus.await() }
            model.refreshIndicators()
            runCurrent()

            service.acknowledgeRead = { readReceipt.await() }
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unmute))
            runCurrent()
            assertEquals(listOf("mark-read"), service.commands)
            assertEquals(ChatRowAction.Unmute, model.uiState.value.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))

            readReceipt.complete(ReadState(CHAT_DATE))
            runCurrent()
            assertEquals(listOf("mark-read", "unmute"), service.commands)
            assertEquals(false, model.uiState.value.confirmedThreads.single().muted)
            assertNull(model.uiState.value.pendingRowActions[CHAT_PERSONAL])
            assertFalse(model.uiState.value.isUnread(CHAT_PERSONAL))

            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkUnread))
            runCurrent()
            assertEquals(listOf("mark-read", "unmute", "mark-unread"), service.commands)
            assertTrue(model.uiState.value.isUnread(CHAT_PERSONAL))
            oldStatus.complete(read)
            runCurrent()
            assertEquals(2, reads)
            assertTrue(model.uiState.value.isUnread(CHAT_PERSONAL))
            assertEquals(
                ChatRowAction.MarkUnread,
                model.uiState.value.readIntents[CHAT_PERSONAL]?.action,
            )

            nextStatus.complete(unread)
            runCurrent()
            assertTrue(model.uiState.value.isUnread(CHAT_PERSONAL))
            assertTrue(model.uiState.value.readIntents.isEmpty())
            assertTrue(model.uiState.value.rowActionFailures.isEmpty())
        }
    }

    @Test
    fun ownerRetirementCancelsIndicatorVerificationAfterTheMuteHasCompleted() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val service = MuteService()
        val response = CompletableDeferred<Indicators>()
        var finishedIndicatorReads = 0
        try {
            val model =
                unreadModel(store, cache(temporary.newFolder(), dispatcher), service, dispatcher) {
                    1_000L
                }
            model.refresh()
            runCurrent()
            service.statusRead = {
                try {
                    response.await()
                } finally {
                    finishedIndicatorReads++
                }
            }
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Mute))
            runCurrent()
            assertEquals(true, model.uiState.value.confirmedThreads.single().muted)
            assertNull(model.uiState.value.pendingRowActions[CHAT_PERSONAL])
            assertEquals(ChatReadPhase.Loading, model.uiState.value.indicatorsPhase)

            store.clear()
            runCurrent()
            val retired = model.uiState.value
            assertEquals(1, finishedIndicatorReads)
            response.complete(read)
            runCurrent()
            assertEquals(retired, model.uiState.value)
            assertFalse(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Unmute))
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}

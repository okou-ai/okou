@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.chat.ChatRowAction as Action
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Test

internal class ChatListRealtimeIntegrationTest : ChatListWorkspaceTestFixture() {
    @Test
    fun lostReadResponseRollsBackAndLaterAcceptsAnAuthoritativeWatermark() {
        var confirmedAt: String? = null
        var writes = 0
        foregroundModelTest({
            statusRead = { unreadIndicators() }
            readWrite = { _, _ ->
                writes++
                throw lostResponse()
            }
            detailRead = { ThreadDetail(confirmedAt) }
        }) { _, realtime, model ->
            model.selectFilter(Filter.Unread)
            runRowAction(model, Action.MarkRead, settle = true)
            val pending = model.state
            assertTrue(pending.isUnread(CHAT_PERSONAL))
            assertTrue(pending.hasRowActionFailures)
            assertNull(pending.rowUndo)
            confirmedAt = CHAT_DATE
            settleAfter { realtime.invalidate(ChatChanges(readCursor = true)) }
            val confirmed = model.state
            assertEquals(1, writes)
            assertFalse(confirmed.isUnread(CHAT_PERSONAL))
            assertTrue(confirmed.unreadChatIds().isEmpty())
            confirmed.assertRowIdle(checkUndo = true, checkFailed = false)
        }
    }

    @Test
    fun realtimeReadStartedBeforeWriteResponseCanConfirmWithoutAnotherListRead() {
        val events = mutableListOf(chatEventWire())
        val writeResponse = gate()
        val readResponse = gate()
        val statusResponse = deferred<Indicators>()
        var reads = 0
        foregroundModelTest({
            listRead = {
                reads++
                page(events)
            }
            muteWrite = { threadId, muted, eventId ->
                events.add(mutedEvent(18, muted, eventId, threadId))
                writeResponse.await()
            }
        }) { source, realtime, model ->
            val initialReads = reads
            source.statusRead = { statusResponse.await() }
            model.refreshIndicators()
            runRowAction(model, Action.Mute)
            source.listRead = {
                reads++
                val captured = page(events)
                readResponse.await()
                captured
            }
            runStep { realtime.invalidate(ChatChanges(list = true)) }
            assertEquals(initialReads + 1, reads)
            release(writeResponse)
            release(readResponse)
            model.assertPhases(list = Phase.Ready, indicators = Phase.Loading)
            complete(statusResponse, EmptyIndicators, settle = true)
            assertEquals(initialReads + 1, reads)
            val state = model.state
            assertEquals(true, state.threads.single().muted)
            state.assertRowIdle()
        }
    }
}

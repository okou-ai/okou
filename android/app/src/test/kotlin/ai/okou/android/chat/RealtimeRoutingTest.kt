package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.httpStatusResponse
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RealtimeRoutingTest : AppFilesFixture() {

    private val threadPath = "/api/chat-threads/$CHAT_PERSONAL"
    private val indicatorsChange = ChatChanges(indicators = true)
    private val readCursorChange = ChatChanges(readCursor = true)

    private fun ReadyChatListModel.deliver(changes: ChatChanges) = runStep {
        realtime.invalidate(changes)
    }

    private fun detailChanges(id: String = CHAT_PERSONAL) = ChatChanges(detailThreads = setOf(id))

    private fun messageChanges(id: String = CHAT_PERSONAL) = ChatChanges(messageThreads = setOf(id))

    private fun record(api: ChatListApiFixture): ConcurrentLinkedQueue<String> =
        ConcurrentLinkedQueue<String>().also { paths ->
            api.commandResponse = { request ->
                paths.add(checkNotNull(request.requestUrl).encodedPath)
                null
            }
        }

    private fun indicators(api: ChatListApiFixture, stamp: String) {
        api.indicators = {
            """{"threads":{"$CHAT_PERSONAL":"unread"},"unreadAt":{"$CHAT_PERSONAL":"$stamp"}}"""
                .toJsonResponse()
        }
    }

    private suspend fun ChatListModel.observedIndicators(stamp: String) {
        uiState.first {
            it.indicatorsPhase == ChatReadPhase.Ready &&
                it.indicators?.unreadAt?.get(CHAT_PERSONAL) == stamp
        }
    }

    private fun withReadyWorkspace(block: suspend ReadyChatListModel.() -> Unit) =
        withReadyChatListModel(
            temporary.newFolder(),
            onError = { throw it },
            refreshMetadata = true,
            block = block,
        )

    @Test
    fun heldDetailFailureDoesNotDelayMessageHistoryOrEraseItsConfirmation() = withReadyWorkspace {
        val paths = record(api)
        val previous = history.uiState.value.confirmation
        withGate { gate ->
            api.historyDetail = { gate.hold { httpStatusResponse(503) } }
            deliver(detailChanges())
            gate.awaitEnteredBlocking()
            realtime.invalidate(messageChanges())
            val confirmed =
                history.uiState.first {
                    it.phase == HistoryPhase.Ready && it.confirmation != previous
                }
            assertEquals(ChatReadPhase.Loading, confirmed.detailPhase)
            gate.open()
            val failed = history.uiState.first { it.detailPhase == ChatReadPhase.Failed }
            assertEquals(503, (failed.detailFailure as ApiFailure.Http).status)
            assertEquals(confirmed.confirmation, failed.confirmation)
            assertEquals(confirmed.transcript, failed.transcript)
            assertEquals(HistoryPhase.Ready, failed.phase)
            assertEquals(3, paths.count { it == threadPath })
            assertEquals(1, paths.count { it.endsWith("/event-rows") })
        }
    }

    @Test
    fun laterStatusDemandCannotDowngradeAReadCursorQueuedBehindAnActiveRead() = withReadyWorkspace {
        withGate { gate ->
            api.indicators = { gate.hold { emptyIndicatorsResponse() } }
            scope.advanceTimeBy(1_000)
            deliver(indicatorsChange)
            gate.awaitEntered()
            val immediateAt = scope.testScheduler.currentTime
            val stamp = "2026-11-13T00:00:04Z"
            indicators(api, stamp)
            deliver(readCursorChange)
            deliver(indicatorsChange)
            gate.open()
            model.observedIndicators(stamp)
            assertEquals(immediateAt, scope.testScheduler.currentTime)
        }
    }
}

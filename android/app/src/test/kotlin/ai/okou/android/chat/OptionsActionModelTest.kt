package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.historyEventWire
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class OptionsTestComposer : ChatComposerService by TestChatComposerService() {
    val observations = mutableListOf<Pair<String, String>>()
    val writes = mutableListOf<SendRequestVariant1>()
    var observe: suspend (threadId: String, eventId: String) -> InputObservation =
        { thread, event ->
            InputObservation(thread, event, disposition = null)
        }
    var send: suspend () -> Unit = {}

    override suspend fun observeInput(threadId: String, eventId: String): InputObservation {
        observations += threadId to eventId
        return observe(threadId, eventId)
    }

    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
        writes += request
        send()
        return AcceptedInput(checkNotNull(request.threadId))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class OptionsActionModelTest {
    private val request = optionsFixtureRequest()

    private inner class Env(
        private val scope: TestScope,
        val api: OptionsTestComposer,
        val model: OptionsActionModel,
        val history: MutableStateFlow<ConversationUiState>,
        val accepted: List<String>,
    ) {
        fun runCurrent() = scope.runCurrent()

        suspend fun card(r: OptionsActionRequest = request) = model.observe(r).first()
    }

    private fun runWithModel(
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        block: suspend Env.() -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val api = OptionsTestComposer()
        val history = MutableStateFlow(ConversationUiState())
        val accepted = mutableListOf<String>()
        val store = ViewModelStore()
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                optionsActions =
                    OptionsActionModel(api, history, { accepted += it }, onSessionFailure, scope),
            )
        }
        store.put("options", cards)
        val model = checkNotNull(cards.optionsActions)
        try {
            Env(this, api, model, history, accepted).block()
        } finally {
            val owner = cards.viewModelScope.coroutineContext[Job]
            store.clear()
            runCurrent()
            if (owner != null) owner.join()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun activateChecksInputStatusAndUnlocksControlsWhenPending() = runWithModel {
        val gate = CompletableDeferred<Unit>()
        api.observe = { thread, event ->
            gate.await()
            InputObservation(thread, event, disposition = null)
        }
        model.activate(request)
        runCurrent()
        val loading = card()
        assertEquals(OptionsReadStatus.Loading, loading.readStatus)
        assertTrue(loading.controlsDisabled)

        gate.complete(Unit)
        runCurrent()
        val pending = card()
        assertEquals(OptionsReadStatus.Pending, pending.readStatus)
        assertFalse(pending.controlsDisabled)
        assertEquals("direct", pending.selectedOption.id)
        assertEquals(listOf(request.threadId to request.requestId), api.observations)
    }

    @Test
    fun observeInput404MarksCardUnavailableAndResyncCanRecover() = runWithModel {
        var failNotFound = true
        api.observe = { thread, event ->
            if (failNotFound) throw ApiFailure.Http(404, null, "Not found", null)
            InputObservation(thread, event, disposition = null)
        }
        model.activate(request)
        runCurrent()
        assertTrue(card().isUnavailable)
        assertTrue(card().controlsDisabled)

        failNotFound = false
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        assertFalse(card().isUnavailable)
        assertEquals(OptionsReadStatus.Pending, card().readStatus)
    }

    @Test
    fun observeInputAlreadySubmittedLocksCardWithFallbackLabel() = runWithModel {
        api.observe = { thread, event ->
            InputObservation(thread, event, disposition = TextDisposition.Completed)
        }
        model.activate(request)
        runCurrent()
        val settled = card()
        assertTrue(settled.isSettled)
        assertEquals(FollowupState.Sent, settled.followup)
        assertNull(settled.confirmedLabel)
        assertTrue(settled.controlsDisabled)
    }

    @Test
    fun observeInputReadFailureKeepsControlsInteractiveForIdempotentConfirm() = runWithModel {
        api.observe = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        model.activate(request)
        runCurrent()
        val failed = card()
        assertEquals(OptionsReadStatus.LoadFailed, failed.readStatus)
        assertFalse(failed.controlsDisabled)

        model.selectOption(request, "warm")
        model.confirm(request)
        runCurrent()
        val confirmed = card()
        assertEquals(FollowupState.Sent, confirmed.followup)
        assertEquals("warm", confirmed.selectedOption.id)
        assertEquals("Warm intro", confirmed.confirmedLabel)
        assertEquals(listOf(request.threadId), accepted)
    }

    @Test
    fun passiveTranscriptReceiptSkipsStatusApiAndLocksConfirmedOption() = runWithModel {
        val replacementEventId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
        val prompt =
            formatChatOptionsSelectionMessage(
                requestId = request.requestId,
                title = request.payload.title,
                optionId = "warm",
                optionLabel = "Warm intro",
            )
        val transcript =
            projectHistory(
                checkpoint(
                    promptRow(
                        id = replacementEventId,
                        seq = 1L,
                        revokesId = request.requestId,
                        text = prompt,
                    ),
                ),
            )
        history.value = uiStateWithTranscript(request.threadId, transcript)

        model.activate(request)
        runCurrent()
        val settled = card()
        assertTrue(api.observations.isEmpty())
        assertTrue(settled.isSettled)
        assertEquals(FollowupState.Sent, settled.followup)
        assertEquals("warm", settled.selectedOption.id)
        assertEquals("Warm intro", settled.confirmedLabel)
    }

    @Test
    fun revokedTranscriptEventClearsSelectionAndShowsRevokedReceipt() = runWithModel {
        val prompt =
            formatChatOptionsSelectionMessage(
                requestId = request.requestId,
                title = request.payload.title,
                optionId = "warm",
                optionLabel = "Warm intro",
            )
        val transcript =
            projectHistory(
                checkpoint(
                    promptRow(id = request.requestId, seq = 1L, revokesId = null, text = prompt),
                    revokeRow(
                        id = "ffffffff-ffff-4fff-8fff-ffffffffffff",
                        seq = 2L,
                        revokesId = request.requestId,
                    ),
                ),
            )
        assertTrue(transcript.optionsSelections.isEmpty())
        history.value = uiStateWithTranscript(request.threadId, transcript)

        model.activate(request)
        runCurrent()
        val revoked = card()
        assertEquals(FollowupState.Revoked, revoked.followup)
        assertNull(revoked.confirmedLabel)
        assertTrue(revoked.controlsDisabled)
    }

    @Test
    fun confirmUsesDeterministicIdsRejectsDuplicateTapsAndRetriesAfterFailure() = runWithModel {
        val gate = CompletableDeferred<Unit>()
        var failNext = true
        api.send = {
            gate.await()
            if (failNext) throw ApiFailure.Network(IOException("timeout"))
        }
        model.activate(request)
        runCurrent()
        model.selectOption(request, "warm")
        model.confirm(request)
        model.confirm(request)
        model.selectOption(request, "direct")
        runCurrent()
        assertEquals(FollowupState.Sending, card().followup)
        assertEquals("warm", card().selectedOption.id)
        assertEquals(1, api.writes.size)

        gate.complete(Unit)
        runCurrent()
        assertEquals(FollowupState.Failed, card().followup)
        assertEquals("warm", card().selectedOption.id)
        assertFalse(card().controlsDisabled)

        failNext = false
        model.confirm(request)
        runCurrent()
        val confirmed = card()
        assertEquals(FollowupState.Sent, confirmed.followup)
        assertEquals("Warm intro", confirmed.confirmedLabel)
        assertEquals(2, api.writes.size)
        val sent = api.writes.last()
        assertEquals(request.requestId, sent.clientEventId)
        assertEquals(request.requestId, sent.chatThreadSortEventId)
        assertEquals(
            ChatOptionsSelection(request.requestId, "warm", "Warm intro"),
            parseChatOptionsSelectionMessage(sent.prompt.orEmpty(), request.requestId),
        )
    }

    @Test
    fun sessionFailuresForwardToCallbackWithoutMarkingCardFailed() {
        val sessionErrors = mutableListOf<ApiFailure>()
        runWithModel(onSessionFailure = { sessionErrors += it }) {
            api.send = { throw ApiFailure.Unauthenticated() }
            model.activate(request)
            runCurrent()
            model.confirm(request)
            runCurrent()
            assertEquals(1, sessionErrors.size)
            assertEquals(FollowupState.Idle, card().followup)
        }
    }

    @Test
    fun readSessionFailureForwardsToCallbackWithoutUnlockingControls() {
        val sessionErrors = mutableListOf<ApiFailure>()
        runWithModel(onSessionFailure = { sessionErrors += it }) {
            api.observe = { _, _ -> throw ApiFailure.Unauthenticated() }
            model.activate(request)
            runCurrent()
            assertEquals(1, sessionErrors.size)
            assertEquals(OptionsReadStatus.Loading, card().readStatus)
            assertTrue(card().controlsDisabled)
        }
    }

    @Test
    fun confirmCancelsInFlightStatusResyncAndSubmitsSelectedOption() = runWithModel {
        val resyncGate = CompletableDeferred<Unit>()
        var failFirstRead = true
        api.observe = { thread, event ->
            if (failFirstRead) {
                failFirstRead = false
                throw ApiFailure.Network(IOException("offline"))
            }
            resyncGate.await()
            InputObservation(thread, event, disposition = null)
        }
        model.activate(request)
        runCurrent()
        assertEquals(OptionsReadStatus.LoadFailed, card().readStatus)

        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        assertEquals(2, api.observations.size)

        model.selectOption(request, "warm")
        model.confirm(request)
        runCurrent()
        val confirmed = card()
        assertEquals(FollowupState.Sent, confirmed.followup)
        assertEquals("warm", confirmed.selectedOption.id)
        assertEquals("Warm intro", confirmed.confirmedLabel)
        assertEquals(1, api.writes.size)
        resyncGate.complete(Unit)
        runCurrent()
        assertEquals(FollowupState.Sent, card().followup)
    }

    @Test
    fun authoritativeTranscriptSelectionOverridesOptimisticLocalChoice() = runWithModel {
        model.activate(request)
        runCurrent()
        model.confirm(request)
        runCurrent()
        assertEquals("direct", card().selectedOption.id)
        assertEquals("Direct pitch", card().confirmedLabel)

        val prompt =
            formatChatOptionsSelectionMessage(
                requestId = request.requestId,
                title = request.payload.title,
                optionId = "warm",
                optionLabel = "Warm intro",
            )
        val transcript =
            projectHistory(
                checkpoint(
                    promptRow(id = request.requestId, seq = 1L, revokesId = null, text = prompt),
                ),
            )
        history.value = uiStateWithTranscript(request.threadId, transcript)
        runCurrent()
        val reconciled = card()
        assertEquals("warm", reconciled.selectedOption.id)
        assertEquals("Warm intro", reconciled.confirmedLabel)
    }

    private fun checkpoint(vararg rows: HistoryEvent): HistoryCheckpoint =
        HistoryCheckpoint(
            request.threadId,
            rows.toList(),
            HistoryCursor(rows.last().id, rows.last().seqId),
        )

    private fun promptRow(
        id: String,
        seq: Long,
        revokesId: String?,
        text: String,
    ): HistoryEvent {
        val payload = buildJsonObject {
            put(
                "userMessage",
                buildJsonObject {
                    put("version", 1)
                    put(
                        "parts",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", text)
                                },
                            )
                        },
                    )
                },
            )
        }
        return HistoryEvent.decode(
            historyEventWire(
                id = id,
                seq = seq,
                thread = request.threadId,
                type = "input.prompt",
                payload = payload.toString(),
                run = null,
                revoke = revokesId,
            ),
        )
    }

    private fun revokeRow(id: String, seq: Long, revokesId: String): HistoryEvent =
        HistoryEvent.decode(
            historyEventWire(
                id = id,
                seq = seq,
                thread = request.threadId,
                type = "control.revoke",
                payload = "{}",
                run = null,
                revoke = revokesId,
            ),
        )

    private fun uiStateWithTranscript(
        threadId: String,
        transcript: HistoryTranscript,
    ): ConversationUiState =
        ConversationUiState(
            thread =
                ConfirmedChat(
                    id = threadId,
                    title = "Chat",
                    sortAt = CHAT_DATE,
                    createdAt = CHAT_DATE,
                    updatedAt = CHAT_DATE,
                    pinnedAt = null,
                    archived = false,
                    renamedAt = null,
                    projectId = null,
                ),
            transcript = transcript,
        )
}

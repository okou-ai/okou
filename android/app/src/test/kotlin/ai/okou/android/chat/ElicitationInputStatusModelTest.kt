package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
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
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ElicitationInputStatusModelTest {
    private val questionForm =
        elicitationFixtureRequest(
            """"name":{"type":"string","title":"Display name"}""",
            """"name"""",
        )
    private val fieldless = elicitationFixtureRequest()

    private inner class Env(
        private val scope: TestScope,
        val api: ElicitationTestComposer,
        val model: ElicitationActionModel,
        val history: MutableStateFlow<ConversationUiState>,
        val accepted: List<String>,
        val sessionFailures: List<ApiFailure>,
    ) {
        fun runCurrent() = scope.runCurrent()

        suspend fun card(r: ElicitationActionRequest = questionForm) = model.observe(r).first()
    }

    private fun runWithModel(block: suspend Env.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val api = ElicitationTestComposer()
        val history = MutableStateFlow(ConversationUiState())
        val accepted = mutableListOf<String>()
        val sessionFailures = mutableListOf<ApiFailure>()
        val store = ViewModelStore()
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                elicitationActions =
                    ElicitationActionModel(
                        composer = api,
                        history = history,
                        onAccepted = { accepted += it },
                        onSessionFailure = { sessionFailures += it },
                        scope = scope,
                    ),
            )
        }
        store.put("elicitation-status", cards)
        val model = checkNotNull(cards.elicitationActions)
        try {
            Env(this, api, model, history, accepted, sessionFailures).block()
        } finally {
            val owner = cards.viewModelScope.coroutineContext[Job]
            store.clear()
            runCurrent()
            owner?.join()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun nonMemberCardChecksInputStatusOnActivateAndUnlocksWhenPending() = runWithModel {
        val gate = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> gate.await() }

        model.activate(questionForm)
        runCurrent()
        val loading = card()
        assertEquals(ElicitationReadStatus.Loading, loading.readStatus)
        assertTrue(loading.isCheckingStatus)
        assertFalse(model.open(questionForm))

        gate.complete(InputObservation(questionForm.threadId, questionForm.requestId, null))
        runCurrent()
        val pending = card()
        assertEquals(ElicitationReadStatus.Pending, pending.readStatus)
        assertFalse(pending.isCheckingStatus)
        assertTrue(model.open(questionForm))
        assertEquals(1, api.observations.size)
    }

    @Test
    fun observeInputSettledDispositionsLockCardAndCloseOpenEditor() = runWithModel {
        for ((disposition, expected) in
            listOf(
                TextDisposition.Consumed to FollowupState.Sent,
                TextDisposition.Rejected to FollowupState.Rejected,
                TextDisposition.Revoked to FollowupState.Revoked,
            )) {
            val request =
                questionForm.copy(
                    requestId =
                        when (disposition) {
                            TextDisposition.Consumed -> "11111111-1111-4111-8111-111111111111"
                            TextDisposition.Rejected -> "22222222-2222-4222-8222-222222222222"
                            else -> "33333333-3333-4333-8333-333333333333"
                        },
                )
            api.observe = { threadId, eventId -> InputObservation(threadId, eventId, disposition) }
            model.activate(request)
            runCurrent()
            val state = card(request)
            assertEquals(expected, state.entry)
            assertEquals(ElicitationReadStatus.Pending, state.readStatus)
            assertNull(state.editor)
            assertFalse(model.open(request))
        }
    }

    @Test
    fun observeInput404MarksCardUnavailableClosesEditorAndRecoversOnResync() = runWithModel {
        model.activate(questionForm)
        runCurrent()
        assertTrue(model.open(questionForm))

        api.observe = { _, _ -> throw ApiFailure.Http(404, null, null, null) }
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        val unavailable = card()
        assertTrue(unavailable.isUnavailable)
        assertEquals(ElicitationReadStatus.Unavailable, unavailable.readStatus)
        assertNull(unavailable.editor)
        assertFalse(model.open(questionForm))

        api.observe = { threadId, eventId -> InputObservation(threadId, eventId, null) }
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        assertEquals(ElicitationReadStatus.Pending, card().readStatus)
        assertFalse(card().isUnavailable)

        // A transcript receipt takes precedence over a prior 404 Unavailable state.
        api.observe = { _, _ -> throw ApiFailure.Http(404, null, null, null) }
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        assertTrue(card().isUnavailable)
        history.value = historyWithInput(questionForm.threadId, questionForm.requestId)
        val settled = card()
        assertFalse(settled.isUnavailable)
        assertEquals(FollowupState.Sent, settled.entry)
        assertEquals(ElicitationReadStatus.Pending, settled.readStatus)
    }

    @Test
    fun observeInputTransientErrorSetsLoadFailedKeepsControlsInteractiveAndCancelsReadOnSubmit() =
        runWithModel {
            api.observe = { _, _ -> throw ApiFailure.Network(IOException("timeout")) }
            model.activate(questionForm)
            runCurrent()
            assertEquals(ElicitationReadStatus.LoadFailed, card().readStatus)
            assertTrue(model.open(questionForm))
            model.edit(questionForm, "name", JsonPrimitive("Ada"))

            val readStarted = CompletableDeferred<Unit>()
            val readBlocked = CompletableDeferred<InputObservation>()
            api.observe = { _, _ ->
                readStarted.complete(Unit)
                readBlocked.await()
            }
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            assertTrue(readStarted.isCompleted)

            // Submitting while a resync status read is in flight cancels the read and writes
            // cleanly.
            model.submit(questionForm)
            runCurrent()
            val settled = card()
            assertEquals(FollowupState.Sent, settled.entry)
            assertEquals(ElicitationReadStatus.Pending, settled.readStatus)
            assertEquals(1, api.writes.size)
        }

    @Test
    fun observeInputSessionFailureForwardsWithoutUnlockingControls() = runWithModel {
        api.observe = { _, _ -> throw ApiFailure.Http(401, null, null, null) }
        model.activate(questionForm)
        runCurrent()
        assertEquals(1, sessionFailures.size)
        assertEquals(ElicitationReadStatus.Loading, card().readStatus)
        assertFalse(model.open(questionForm))
    }

    @Test
    fun submitAndDeclineEmitTwoPartQuestionAnswerDocumentWhileCancelAndFieldlessUsePlainText() =
        runWithModel {
            model.activate(questionForm)
            runCurrent()
            assertTrue(model.open(questionForm))
            model.edit(questionForm, "name", JsonPrimitive("Ada"))
            model.submit(
                questionForm,
                labels = ChatQuestionAnswerLabels(yes = "是", no = "否", skipped = "已跳过"),
            )
            runCurrent()

            val acceptWrite = api.writes.single()
            assertTrue(
                acceptWrite.prompt
                    .orEmpty()
                    .contains(""""action":"accept","content":{"name":"Ada"}"""),
            )
            val acceptParts = checkNotNull(acceptWrite.userMessage).parts
            assertEquals(2, acceptParts.size)
            val info = acceptParts[0] as SendRequestVariant1UserMessagePartsItemVariant7
            val text = acceptParts[1] as SendRequestVariant1UserMessagePartsItemVariant1
            assertTrue(info.text.startsWith(QuestionAnswerContextPrefix))
            assertEquals("Display name\nAda", text.text)

            val declineForm = questionForm.copy(requestId = "33333333-3333-4333-8333-333333333333")
            model.activate(declineForm)
            runCurrent()
            model.decline(
                declineForm,
                labels = ChatQuestionAnswerLabels(yes = "是", no = "否", skipped = "已跳过"),
            )
            runCurrent()
            val declineWrite = api.writes.last()
            assertTrue(declineWrite.prompt.orEmpty().contains(""""action":"decline"}"""))
            val declineParts = checkNotNull(declineWrite.userMessage).parts
            assertEquals(2, declineParts.size)
            val declineInfo = declineParts[0] as SendRequestVariant1UserMessagePartsItemVariant7
            val declineText = declineParts[1] as SendRequestVariant1UserMessagePartsItemVariant1
            assertTrue(declineInfo.text.startsWith(QuestionAnswerContextPrefix))
            assertEquals("Display name\n已跳过", declineText.text)

            val cancelForm = questionForm.copy(requestId = "44444444-4444-4444-8444-444444444444")
            model.activate(cancelForm)
            runCurrent()
            model.cancelRequest(cancelForm)
            runCurrent()
            val cancelParts = checkNotNull(api.writes.last().userMessage).parts
            assertEquals(1, cancelParts.size)
            assertTrue(cancelParts.single() is SendRequestVariant1UserMessagePartsItemVariant1)

            val plainFieldless = fieldless.copy(requestId = "55555555-5555-4555-8555-555555555555")
            model.activate(plainFieldless)
            runCurrent()
            model.submit(plainFieldless)
            runCurrent()
            val fieldlessParts = checkNotNull(api.writes.last().userMessage).parts
            assertEquals(1, fieldlessParts.size)
            assertTrue(fieldlessParts.single() is SendRequestVariant1UserMessagePartsItemVariant1)
        }

    @Test
    fun memberConfirmationNeverCallsObserveInputOnActivateOrResync() = runWithModel {
        val member = memberConfirmationFixtureRequest()
        model.activate(member)
        runCurrent()
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()

        assertTrue(api.observations.isEmpty())
        assertNull(card(member).readStatus)
        assertEquals(MemberConfirmationState.Unloaded, card(member).memberConfirmation)
    }

    @Test
    fun transcriptReceiptShortCircuitsObserveInputWithoutNetworkRead() = runWithModel {
        history.value = historyWithInput(questionForm.threadId, questionForm.requestId)
        model.activate(questionForm)
        runCurrent()

        assertTrue(api.observations.isEmpty())
        assertEquals(FollowupState.Sent, card().entry)
        assertEquals(ElicitationReadStatus.Pending, card().readStatus)
    }
}

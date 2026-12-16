package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.auth.WorkspaceFeatureSwitches
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

internal class ElicitationTestComposer : ChatComposerService by TestChatComposerService() {
    val writes = mutableListOf<SendRequestVariant1>()
    var send: suspend () -> Unit = {}

    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
        writes += request
        send()
        return AcceptedInput(checkNotNull(request.threadId))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ElicitationActionModelTest {
    private val confirmation = elicitationFixtureRequest()
    private val form =
        elicitationFixtureRequest(
            """"name":{"type":"string","title":"Display name"}""",
            """"name"""",
        )

    @Test
    fun externalNavigationClosesTheFormWhileItsSubmittedResponseFinishes() = runTest {
        withModel { api, model, _, _, _ ->
            val reply = CompletableDeferred<Unit>()
            api.send = { reply.await() }
            show(model, form)
            assertTrue(model.open(form))
            model.edit(form, "name", JsonPrimitive("Ada"))
            model.submit(form)
            runCurrent()
            try {
                model.closeEditor(form)
                val hidden = model.observe(form).first()
                assertNull(hidden.editor)
                assertEquals(ElicitationOperation.Responding, hidden.entry.operation)
            } finally {
                reply.complete(Unit)
            }
            runCurrent()
            assertEquals(ElicitationReceipt.Answered, model.observe(form).first().entry.receipt)
            assertEquals(form.requestId, api.writes.single().clientEventId)
        }
    }

    @Test
    fun confirmationAndDeclineUseTheOriginalEventIdsAndRejectConcurrentDuplicateActions() =
        runTest {
            withModel { api, model, _, _, _ ->
                val complete = CompletableDeferred<Unit>()
                api.send = { complete.await() }
                show(model, confirmation)
                model.submit(confirmation)
                runCurrent()
                model.decline(confirmation)
                model.submit(confirmation.copy(encodedPayload = "another-link"))
                runCurrent()
                complete.complete(Unit)
                runCurrent()

                val sent = api.writes.single()
                assertEquals(confirmation.requestId, sent.clientEventId)
                assertEquals(confirmation.requestId, sent.chatThreadSortEventId)
                assertTrue(sent.prompt.orEmpty().contains(""""action":"accept","content":{}"""))
                assertEquals(
                    ElicitationReceipt.Answered,
                    model.observe(confirmation).first().entry.receipt,
                )
            }
            withModel { api, model, _, _, _ ->
                show(model, form)
                model.decline(form)
                runCurrent()
                assertTrue(api.writes.single().prompt.orEmpty().contains(""""action":"decline"}"""))
                assertEquals(ElicitationReceipt.Answered, model.observe(form).first().entry.receipt)
            }
        }

    @Test
    fun invalidFormStaysEditableAndRejectedSendPreservesTheDraft() = runTest {
        withModel { api, model, _, _, _ ->
            show(model, form)
            assertTrue(model.open(form))
            model.submit(form)
            assertTrue(model.observe(form).first().editor?.showValidation == true)
            assertTrue(api.writes.isEmpty())
            model.edit(form, "name", JsonPrimitive("Ada"))
            api.send = { throw ApiFailure.Http(400, null, null, null) }
            model.submit(form)
            runCurrent()
            val rejected = model.observe(form).first()
            assertEquals(ElicitationProblem.WriteFailed, rejected.entry.problem)
            assertEquals(JsonPrimitive("Ada"), rejected.editor?.draft?.get("name"))
            assertEquals("ElicitationEditor", rejected.editor.toString())
            assertTrue(rejected.entry.canRespond)
            api.send = {}
            model.submit(form)
            runCurrent()
            assertTrue(api.writes.last().prompt.orEmpty().contains(""""name":"Ada""""))
            assertNull(model.observe(form).first().editor)
        }
    }

    @Test
    fun networkSendFailureSetsWriteFailedAndPreservesDraftForIdempotentRetry() = runTest {
        withModel { api, model, _, _, accepted ->
            show(model, form)
            model.open(form)
            model.edit(form, "name", JsonPrimitive("Ada"))
            api.send = { throw ApiFailure.Network(IOException("Response lost")) }
            model.submit(form)
            runCurrent()
            val failed = model.observe(form).first()
            assertEquals(ElicitationReceipt.Pending, failed.entry.receipt)
            assertEquals(ElicitationProblem.WriteFailed, failed.entry.problem)
            assertEquals(JsonPrimitive("Ada"), failed.editor?.draft?.get("name"))
            assertTrue(failed.entry.canRespond)
            assertTrue(accepted.isEmpty())

            api.send = {}
            model.submit(form)
            runCurrent()
            val answered = model.observe(form).first()
            assertEquals(ElicitationReceipt.Answered, answered.entry.receipt)
            assertNull(answered.editor)
            assertEquals(listOf(form.threadId), accepted)
            assertEquals(2, api.writes.size)
            assertEquals(
                listOf(form.requestId, form.requestId),
                api.writes.map { it.clientEventId },
            )
        }
    }

    @Test
    fun recordedTranscriptAnswerClosesTheEditorAndPreventsAnotherWrite() = runTest {
        withModel { api, model, history, _, _ ->
            show(model, form)
            model.open(form)
            val thread =
                ConfirmedChat(
                    id = CHAT_PERSONAL,
                    title = "Test",
                    sortAt = CHAT_DATE,
                    createdAt = CHAT_DATE,
                    updatedAt = CHAT_DATE,
                    pinnedAt = null,
                    archived = false,
                    renamedAt = null,
                )
            history.value =
                ConversationUiState(
                    thread = thread,
                    transcript =
                        HistoryTranscript(
                            messages = emptyList(),
                            execution = HistoryExecution.Idle,
                            workSteps = 0,
                            inputReceipts = mapOf(form.requestId to FollowupDelivery.Sent),
                        ),
                )
            runCurrent()
            model.decline(form)
            assertTrue(api.writes.isEmpty())
            val answered = model.observe(form).first()
            assertEquals(ElicitationReceipt.Answered, answered.entry.receipt)
            assertNull(answered.editor)
        }
    }

    @Test
    fun unavailableSwitchIsRecheckedOnResync() = runTest {
        var enabled = false
        withModel(enabled = { enabled }) { api, model, _, changes, _ ->
            show(model, confirmation)
            assertEquals(
                ElicitationReceipt.Unavailable,
                model.observe(confirmation).first().entry.receipt,
            )
            enabled = true
            changes.emit(ChatChanges(resync = true))
            runCurrent()
            assertTrue(model.observe(confirmation).first().entry.canRespond)
            enabled = false
            changes.emit(ChatChanges(resync = true))
            runCurrent()
            model.decline(confirmation)
            runCurrent()
            assertTrue(api.writes.isEmpty())
            assertEquals(
                ElicitationReceipt.Unavailable,
                model.observe(confirmation).first().entry.receipt,
            )
        }
    }

    @Test
    fun failedForegroundRefreshPreservesThePendingRequestButNotTheClosedDraft() = runTest {
        var failSwitch: ApiFailure? = null
        withModel(enabled = { failSwitch?.let { throw it } ?: true }) { api, model, _, _, _ ->
            show(model, form)
            assertTrue(model.open(form))
            model.edit(form, "name", JsonPrimitive("Ada"))
            model.closeEditor(form)
            model.deactivate(form)
            failSwitch = ApiFailure.Http(422, null, null, null)
            show(model, form)

            val card = model.currentCard(form)
            assertEquals(ElicitationProblem.ReadFailed, card.entry.problem)
            assertTrue(card.entry.canRespond)
            assertNull(card.editor)
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    fun failedFeatureReadRecoversOnResumeAndMissingSwitchStaysUnavailable() = runTest {
        var failSwitch: ApiFailure? = ApiFailure.Http(503, null, null, null)
        withModel(enabled = { failSwitch?.let { throw it } ?: true }) { _, model, _, _, _ ->
            show(model, confirmation)
            advanceUntilIdle()
            assertEquals(
                ElicitationProblem.ReadFailed,
                model.observe(confirmation).first().entry.problem,
            )
            model.deactivate(confirmation)
            failSwitch = ApiFailure.Http(404, null, null, null)
            model.activate(confirmation)
            runCurrent()
            assertEquals(
                ElicitationReceipt.Unavailable,
                model.observe(confirmation).first().entry.receipt,
            )
        }
    }

    @Test
    fun previouslyRecordedReceiptSettlesTheCardWhenReopened() = runTest {
        withModel { api, model, history, _, _ ->
            history.value =
                historyWithInput(
                    confirmation.threadId,
                    confirmation.requestId,
                    FollowupDelivery.Sent,
                )
            show(model, confirmation)
            assertEquals(
                ElicitationReceipt.Answered,
                model.observe(confirmation).first().entry.receipt,
            )
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    fun reconnectDuringFeatureReadKeepsOnePendingRefresh() = runTest {
        val first = CompletableDeferred<Boolean>()
        var switchReads = 0
        withModel(
            enabled = {
                switchReads++
                if (switchReads == 1) first.await() else false
            },
        ) { api, model, _, changes, _ ->
            show(model, confirmation)
            changes.emit(ChatChanges(resync = true))
            changes.emit(ChatChanges(resync = true))
            runCurrent()
            assertEquals(1, switchReads)
            first.complete(true)
            runCurrent()
            assertEquals(2, switchReads)
            assertEquals(
                ElicitationReceipt.Unavailable,
                model.observe(confirmation).first().entry.receipt,
            )
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    fun unauthorizedSendReportsSessionFailureAndRemainsRespondable() = runTest {
        val failures = mutableListOf<ApiFailure>()
        withModel(onSessionFailure = { failures += it }) { api, model, _, _, _ ->
            show(model, confirmation)
            api.send = { throw ApiFailure.Http(401, null, null, null) }
            model.decline(confirmation)
            runCurrent()
            assertEquals(1, failures.size)
            assertTrue(model.observe(confirmation).first().entry.canRespond)
        }
    }

    @Test
    fun atomicMultiSelectTogglePreservesRapidSelectionsWithoutDuplicates() = runTest {
        val multi = elicitationFixtureRequest(ElicitationFixtureFields)
        withModel { _, model, _, _, _ ->
            show(model, multi)
            assertTrue(model.open(multi))
            model.toggleOption(multi, "tags", "work", checked = true)
            model.toggleOption(multi, "tags", "work", checked = true)
            model.toggleOption(multi, "tags", "home", checked = true)
            assertEquals(
                JsonArray(listOf(JsonPrimitive("work"), JsonPrimitive("home"))),
                model.observe(multi).first().editor?.draft?.get("tags"),
            )
            model.toggleOption(multi, "tags", "work", checked = false)
            assertEquals(
                JsonArray(listOf(JsonPrimitive("home"))),
                model.observe(multi).first().editor?.draft?.get("tags"),
            )
        }
    }

    @Test
    fun transcriptAnswerRecoversLoadingReadFailureCaseInsensitively() = runTest {
        var failSwitch: ApiFailure? = ApiFailure.Http(503, null, null, null)
        withModel(enabled = { failSwitch?.let { throw it } ?: true }) { _, model, history, _, _ ->
            show(model, confirmation)
            advanceUntilIdle()
            assertEquals(
                ElicitationProblem.ReadFailed,
                model.observe(confirmation).first().entry.problem,
            )
            failSwitch = null
            val thread =
                ConfirmedChat(
                    id = CHAT_PERSONAL.uppercase(),
                    title = "Test",
                    sortAt = CHAT_DATE,
                    createdAt = CHAT_DATE,
                    updatedAt = CHAT_DATE,
                    pinnedAt = null,
                    archived = false,
                    renamedAt = null,
                )
            history.value =
                ConversationUiState(
                    thread = thread,
                    transcript =
                        HistoryTranscript(
                            messages = emptyList(),
                            execution = HistoryExecution.Idle,
                            workSteps = 0,
                            inputReceipts = mapOf(confirmation.requestId to FollowupDelivery.Sent),
                        ),
                )
            runCurrent()
            assertEquals(
                ElicitationReceipt.Answered,
                model.observe(confirmation).first().entry.receipt,
            )
        }
    }

    @Test
    fun messageEventDuringWriteDoesNotTriggerExtraSwitchReadAfterSuccess() = runTest {
        var switchReads = 0
        withModel(
            enabled = {
                switchReads++
                true
            },
        ) { api, model, _, changes, _ ->
            show(model, confirmation)
            val sendGate = CompletableDeferred<Unit>()
            api.send = { sendGate.await() }
            model.decline(confirmation)
            runCurrent()
            val switchReadsBeforeEvent = switchReads
            changes.emit(ChatChanges(messageThreads = setOf(CHAT_PERSONAL)))
            runCurrent()
            sendGate.complete(Unit)
            runCurrent()
            assertEquals(switchReadsBeforeEvent, switchReads)
            assertEquals(
                ElicitationReceipt.Answered,
                model.observe(confirmation).first().entry.receipt,
            )
        }
    }

    @Test
    fun revokedReceiptDuringWriteSuppressesAcceptedRefreshCallback() = runTest {
        withModel { api, model, history, _, accepted ->
            show(model, confirmation)
            val sendGate = CompletableDeferred<Unit>()
            api.send = { sendGate.await() }
            model.submit(confirmation)
            runCurrent()
            history.value =
                historyWithInput(
                    confirmation.threadId,
                    confirmation.requestId,
                    FollowupDelivery.Revoked,
                )
            runCurrent()
            sendGate.complete(Unit)
            runCurrent()
            assertEquals(
                ElicitationReceipt.Answered,
                model.observe(confirmation).first().entry.receipt,
            )
            assertTrue(accepted.isEmpty())
        }
    }

    @Test
    fun failedWriteWithRecordedReceiptSettlesEditorReportsSessionFailureAndUnblocksOtherForms() =
        runTest {
            val sessionFailures = mutableListOf<ApiFailure>()
            withModel(onSessionFailure = { sessionFailures += it }) { api, model, history, _, _ ->
                val sendGate = CompletableDeferred<Unit>()
                api.send = {
                    sendGate.await()
                    throw ApiFailure.Http(401, null, null, null)
                }
                show(model, form)
                assertTrue(model.open(form))
                model.edit(form, "name", JsonPrimitive("Ada"))
                model.submit(form)
                runCurrent()
                history.value =
                    historyWithInput(form.threadId, form.requestId, FollowupDelivery.Revoked)
                runCurrent()
                sendGate.complete(Unit)
                runCurrent()
                assertEquals(1, sessionFailures.size)

                history.value = ConversationUiState()
                runCurrent()
                val settled = model.observe(form).first()
                assertEquals(ElicitationReceipt.Answered, settled.entry.receipt)
                assertNull(settled.editor)

                val otherForm =
                    form.copy(
                        requestId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                        threadId = "11111111-1111-4111-8111-111111111111",
                    )
                show(model, otherForm)
                assertTrue(model.open(otherForm))
                assertEquals(otherForm, model.observe(otherForm).first().editor?.request)
            }
        }

    private fun TestScope.show(model: ElicitationActionModel, request: ElicitationActionRequest) {
        model.activate(request)
        runCurrent()
    }

    private suspend fun TestScope.withModel(
        enabled: suspend () -> Boolean = { true },
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        block:
            suspend (
                ElicitationTestComposer,
                ElicitationActionModel,
                MutableStateFlow<ConversationUiState>,
                MutableSharedFlow<ChatChanges>,
                List<String>,
            ) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val api = ElicitationTestComposer()
        val history = MutableStateFlow(ConversationUiState())
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val accepted = mutableListOf<String>()
        val store = ViewModelStore()
        val switches =
            WorkspaceFeatureSwitches({
                if (enabled()) setOf("mcpFormElicitation") else emptySet()
            })
        store.put("switches", switches)
        val cards =
            ConversationActionCards.forTesting(changes) { scope ->
                ConversationActionCardStores(
                    elicitationActions =
                        ElicitationActionModel(
                            api,
                            switches,
                            history,
                            { accepted.add(it) },
                            onSessionFailure,
                            scope = scope,
                        ),
                )
            }
        store.put("elicitation", cards)
        val model = checkNotNull(cards.elicitationActions)
        try {
            block(api, model, history, changes, accepted)
        } finally {
            val owner = cards.viewModelScope.coroutineContext[Job]
            store.clear()
            runCurrent()
            owner?.join()
            Dispatchers.resetMain()
        }
    }
}

package ai.okou.android.chat

import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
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
        withModel { api, model, _, _ ->
            val reply = CompletableDeferred<Unit>()
            api.send = { reply.await() }
            model.activate(form)
            assertTrue(model.open(form))
            model.edit(form, "name", JsonPrimitive("Ada"))
            model.submit(form)
            runCurrent()
            try {
                model.closeEditor(form)
                val hidden = model.observe(form).first()
                assertNull(hidden.editor)
                assertEquals(FollowupState.Sending, hidden.entry)
            } finally {
                reply.complete(Unit)
            }
            runCurrent()
            assertEquals(FollowupState.Sent, model.observe(form).first().entry)
            assertEquals(form.requestId, api.writes.single().clientEventId)
        }
    }

    @Test
    fun confirmationAndDeclineUseTheOriginalEventIdsAndRejectConcurrentDuplicateActions() =
        runTest {
            withModel { api, model, _, _ ->
                val complete = CompletableDeferred<Unit>()
                api.send = { complete.await() }
                model.activate(confirmation)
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
                    FollowupState.Sent,
                    model.observe(confirmation).first().entry,
                )
            }
            withModel { api, model, _, _ ->
                model.activate(form)
                model.decline(form)
                runCurrent()
                assertTrue(api.writes.single().prompt.orEmpty().contains(""""action":"decline"}"""))
                assertEquals(FollowupState.Sent, model.observe(form).first().entry)
            }
        }

    @Test
    fun invalidFormStaysEditableAndRejectedSendPreservesTheDraft() = runTest {
        withModel { api, model, _, _ ->
            model.activate(form)
            assertTrue(model.open(form))
            model.submit(form)
            assertTrue(model.observe(form).first().editor?.showValidation == true)
            assertTrue(api.writes.isEmpty())
            model.edit(form, "name", JsonPrimitive("Ada"))
            api.send = { throw ApiFailure.Http(400, null, null, null) }
            model.submit(form)
            runCurrent()
            val rejected = model.observe(form).first()
            assertEquals(FollowupState.Failed, rejected.entry)
            assertEquals(JsonPrimitive("Ada"), rejected.editor?.draft?.get("name"))
            assertEquals("ElicitationEditor", rejected.editor.toString())
            assertTrue(rejected.entry.canSend)
            api.send = {}
            model.submit(form)
            runCurrent()
            assertTrue(api.writes.last().prompt.orEmpty().contains(""""name":"Ada""""))
            assertNull(model.observe(form).first().editor)
        }
    }

    @Test
    fun networkSendFailureSetsWriteFailedAndPreservesDraftForIdempotentRetry() = runTest {
        withModel { api, model, _, accepted ->
            model.activate(form)
            model.open(form)
            model.edit(form, "name", JsonPrimitive("Ada"))
            api.send = { throw ApiFailure.Network(IOException("Response lost")) }
            model.submit(form)
            runCurrent()
            val failed = model.observe(form).first()
            assertEquals(FollowupState.Failed, failed.entry)
            assertEquals(JsonPrimitive("Ada"), failed.editor?.draft?.get("name"))
            assertTrue(failed.entry.canSend)
            assertTrue(accepted.isEmpty())

            api.send = {}
            model.submit(form)
            runCurrent()
            val answered = model.observe(form).first()
            assertEquals(FollowupState.Sent, answered.entry)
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
        withModel { api, model, history, _ ->
            model.activate(form)
            model.open(form)
            history.value = historyWithInput(form.threadId, form.requestId)
            runCurrent()
            model.decline(form)
            assertTrue(api.writes.isEmpty())
            val answered = model.observe(form).first()
            assertEquals(FollowupState.Sent, answered.entry)
            assertNull(answered.editor)
        }
    }

    @Test
    fun previouslyRecordedReceiptSettlesTheCardWhenReopened() = runTest {
        withModel { api, model, history, _ ->
            history.value =
                historyWithInput(
                    confirmation.threadId,
                    confirmation.requestId,
                    FollowupDelivery.Sent,
                )
            model.activate(confirmation)
            assertEquals(
                FollowupState.Sent,
                model.observe(confirmation).first().entry,
            )
            assertTrue(api.writes.isEmpty())
        }
    }

    @Test
    fun unauthorizedSendReportsSessionFailureAndRemainsRespondable() = runTest {
        val failures = mutableListOf<ApiFailure>()
        withModel(onSessionFailure = { failures += it }) { api, model, _, _ ->
            model.activate(confirmation)
            api.send = { throw ApiFailure.Http(401, null, null, null) }
            model.decline(confirmation)
            runCurrent()
            assertEquals(1, failures.size)
            assertTrue(model.observe(confirmation).first().entry.canSend)
        }
    }

    @Test
    fun atomicMultiSelectTogglePreservesRapidSelectionsWithoutDuplicates() = runTest {
        val multi = elicitationFixtureRequest(ElicitationFixtureFields)
        withModel { _, model, _, _ ->
            model.activate(multi)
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
    fun transcriptAnswerMatchesThreadCaseInsensitively() = runTest {
        withModel { _, model, history, _ ->
            val request = confirmation.copy(threadId = "abcd1234-1111-4111-8111-111111111111")
            model.activate(request)
            history.value = historyWithInput(request.threadId.uppercase(), request.requestId)
            assertEquals(FollowupState.Sent, model.observe(request).first().entry)
        }
    }

    @Test
    fun revokedReceiptDuringWriteSuppressesAcceptedRefreshCallback() = runTest {
        withModel { api, model, history, accepted ->
            model.activate(confirmation)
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
                FollowupState.Revoked,
                model.observe(confirmation).first().entry,
            )
            assertTrue(accepted.isEmpty())
        }
    }

    @Test
    fun rejectedAndRevokedReceiptsSupersedeAnswered() = runTest {
        withModel { _, model, history, _ ->
            model.activate(confirmation)
            history.value =
                historyWithInput(
                    confirmation.threadId,
                    confirmation.requestId,
                    FollowupDelivery.Sent,
                )
            runCurrent()
            assertEquals(
                FollowupState.Sent,
                model.observe(confirmation).first().entry,
            )
            history.value =
                historyWithInput(
                    confirmation.threadId,
                    confirmation.requestId,
                    FollowupDelivery.Rejected,
                )
            runCurrent()
            assertEquals(
                FollowupState.Rejected,
                model.observe(confirmation).first().entry,
            )
            history.value =
                historyWithInput(
                    confirmation.threadId,
                    confirmation.requestId,
                    FollowupDelivery.Revoked,
                )
            runCurrent()
            assertEquals(
                FollowupState.Revoked,
                model.observe(confirmation).first().entry,
            )
        }
    }

    @Test
    fun failedWriteWithRecordedReceiptSettlesEditorReportsSessionFailureAndUnblocksOtherForms() =
        runTest {
            val sessionFailures = mutableListOf<ApiFailure>()
            withModel(onSessionFailure = { sessionFailures += it }) { api, model, history, _ ->
                val sendGate = CompletableDeferred<Unit>()
                api.send = {
                    sendGate.await()
                    throw ApiFailure.Http(401, null, null, null)
                }
                model.activate(form)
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
                assertEquals(FollowupState.Revoked, settled.entry)
                assertNull(settled.editor)

                val otherForm =
                    form.copy(
                        requestId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                        threadId = "11111111-1111-4111-8111-111111111111",
                    )
                model.activate(otherForm)
                assertTrue(model.open(otherForm))
                assertEquals(otherForm, model.observe(otherForm).first().editor?.request)
            }
        }

    @Test
    fun inlineChoicePersistsAcrossOffscreenScrollAndClearsOnReceipt() = runTest {
        val inlineChoice =
            elicitationFixtureRequest(
                """"env":{"type":"string","title":"Environment","enum":["dev","staging","prod"]}""",
                """"env"""",
            )
        withModel { api, model, _, _ ->
            model.activate(inlineChoice)
            model.selectInlineChoice(inlineChoice, JsonPrimitive("staging"))
            assertEquals(
                mapOf("env" to JsonPrimitive("staging")),
                model.currentCard(inlineChoice).inlineDraft,
            )

            // Scrolling offscreen and returning retains the model-owned selection.
            model.deactivate(inlineChoice)
            model.activate(inlineChoice)
            assertEquals(
                mapOf("env" to JsonPrimitive("staging")),
                model.observe(inlineChoice).first().inlineDraft,
            )

            model.submit(inlineChoice)
            runCurrent()
            assertTrue(api.writes.single().prompt.orEmpty().contains(""""env":"staging""""))
            val settled = model.observe(inlineChoice).first()
            assertEquals(FollowupState.Sent, settled.entry)
            assertTrue(settled.inlineDraft.isEmpty())
        }
    }

    @Test
    fun editorTextInputsFeedSubmitAndClearOnCloseOrClear() = runTest {
        withModel { api, model, _, _ ->
            model.activate(form)
            assertTrue(model.open(form))
            val nameInput =
                checkNotNull(model.observe(form).first().editor?.textInputs?.get("name"))
            nameInput.state.setTextAndPlaceCursorAtEnd("Ada")
            assertEquals(
                JsonPrimitive("Ada"),
                model.observe(form).first().editor?.currentDraft()?.get("name"),
            )

            model.submit(form)
            runCurrent()
            assertTrue(api.writes.single().prompt.orEmpty().contains(""""name":"Ada""""))
            assertEquals(FollowupState.Sent, model.observe(form).first().entry)
            assertEquals("", nameInput.state.text.toString())
        }

        withModel { _, model, _, _ ->
            model.activate(form)
            assertTrue(model.open(form))
            val nameInput =
                checkNotNull(model.observe(form).first().editor?.textInputs?.get("name"))
            nameInput.state.setTextAndPlaceCursorAtEnd("Secret draft")
            model.closeEditor(form)
            assertNull(model.observe(form).first().editor)
            assertEquals("", nameInput.state.text.toString())
        }
    }

    @Test
    fun invalidSubmitIncrementsValidationAttemptForRepeatedAttempts() = runTest {
        withModel { api, model, _, _ ->
            model.activate(form)
            assertTrue(model.open(form))
            assertEquals(0, model.observe(form).first().editor?.validationAttempt)

            model.submit(form)
            runCurrent()
            val firstAttempt = checkNotNull(model.observe(form).first().editor)
            assertEquals(1, firstAttempt.validationAttempt)
            assertTrue(firstAttempt.showValidation)
            assertTrue(api.writes.isEmpty())

            model.submit(form)
            runCurrent()
            assertEquals(2, model.observe(form).first().editor?.validationAttempt)
            assertTrue(api.writes.isEmpty())

            model.edit(form, "name", JsonPrimitive("Ada"))
            model.submit(form)
            runCurrent()
            assertEquals(FollowupState.Sent, model.observe(form).first().entry)
            assertNull(model.observe(form).first().editor)
        }
    }

    private suspend fun TestScope.withModel(
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        block:
            suspend (
                ElicitationTestComposer,
                ElicitationActionModel,
                MutableStateFlow<ConversationUiState>,
                List<String>,
            ) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val api = ElicitationTestComposer()
        val history = MutableStateFlow(ConversationUiState())
        val accepted = mutableListOf<String>()
        val store = ViewModelStore()
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                elicitationActions =
                    ElicitationActionModel(
                        api,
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
            block(api, model, history, accepted)
        } finally {
            val owner = cards.viewModelScope.coroutineContext[Job]
            store.clear()
            runCurrent()
            owner?.join()
            Dispatchers.resetMain()
        }
    }
}

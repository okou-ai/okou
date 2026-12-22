package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.FollowupState.*
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ElicitationActionModelTest {
    private val confirmation = elicitationFixtureRequest()
    private val form =
        elicitationFixtureRequest(
            """"name":{"type":"string","title":"Display name"}""",
            """"name"""",
        )

    private fun ActionCardModelEnv<ElicitationActionModel>.activateReady(
        r: ElicitationActionRequest,
    ) {
        model.activate(r)
        runCurrent()
    }

    private fun ActionCardModelEnv<ElicitationActionModel>.openForm(
        r: ElicitationActionRequest = form,
    ) {
        activateReady(r)
        assertTrue(model.open(r))
    }

    private fun ActionCardModelEnv<ElicitationActionModel>.editName() =
        model.edit(form, "name", JsonPrimitive("Ada"))

    private fun ActionCardModelEnv<ElicitationActionModel>.submit(
        r: ElicitationActionRequest = form,
    ) {
        model.submit(r)
        runCurrent()
    }

    private fun ActionCardModelEnv<ElicitationActionModel>.decline(
        r: ElicitationActionRequest = confirmation,
    ) {
        model.decline(r)
        runCurrent()
    }

    private fun ActionCardModelEnv<ElicitationActionModel>.holdSend(
        then: suspend () -> Unit = {},
    ): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { g ->
            api.send = {
                g.await()
                then()
            }
        }

    private fun ActionCardModelEnv<ElicitationActionModel>.release(g: CompletableDeferred<Unit>) {
        g.complete(Unit)
        runCurrent()
    }

    private suspend fun ActionCardModelEnv<ElicitationActionModel>.card(
        r: ElicitationActionRequest = form,
    ) = model.observe(r).first()

    private suspend fun ActionCardModelEnv<ElicitationActionModel>.entry(
        r: ElicitationActionRequest = form,
    ) = card(r).entry

    private suspend fun ActionCardModelEnv<ElicitationActionModel>.editor(
        r: ElicitationActionRequest = form,
    ) = card(r).editor

    private suspend fun ActionCardModelEnv<ElicitationActionModel>.nameInput() =
        checkNotNull(editor()?.textInputs?.get("name"))

    private fun ActionCardModelEnv<ElicitationActionModel>.assertPromptContains(
        sub: String,
        last: Boolean = false,
    ) =
        assertTrue(
            (if (last) api.writes.last() else api.writes.single()).prompt.orEmpty().contains(sub),
        )

    private suspend fun ActionCardModelEnv<ElicitationActionModel>.assertEditorClosed(
        expected: FollowupState = Sent,
    ) {
        val c = card()
        assertEquals(expected, c.entry)
        assertNull(c.editor)
    }

    private fun ActionCardModelEnv<ElicitationActionModel>.recordReceipt(
        r: ElicitationActionRequest = confirmation,
        delivery: FollowupDelivery = FollowupDelivery.Sent,
        run: Boolean = true,
    ) {
        history.value = historyWithInput(r.threadId, r.requestId, delivery)
        if (run) runCurrent()
    }

    private fun runWithModel(
        onSessionFailure: ((ApiFailure) -> Unit)? = { throw it },
        block: suspend ActionCardModelEnv<ElicitationActionModel>.() -> Unit,
    ) =
        runComposerActionCardModel(
            key = "elicitation",
            onSessionFailure = onSessionFailure,
            buildStores = { api, history, onAccepted, fail, scope ->
                ConversationActionCardStores(
                    elicitationActions =
                        ElicitationActionModel(api, history, onAccepted, fail, scope),
                )
            },
            selectModel = { it.elicitationActions },
            block = block,
        )

    @Test
    fun deniedRefreshClosesAndClearsTheFormAndBlocksStaleActions() = runWithModel {
        openForm()
        editName()
        val input = nameInput()
        assertEquals("Ada", input.state.text.toString())
        val gate = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> gate.await() }
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        model.onChatChanges(ChatChanges(resync = true))
        gate.completeExceptionally(ApiFailure.Http(410, null, null, null))
        runCurrent()
        assertEquals(2, api.observations.size)
        assertTrue(card().isUnavailable)
        assertNull(editor())
        assertEquals("", input.state.text.toString())

        api.observe = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
        model.onChatChanges(ChatChanges(resync = true))
        scope.advanceUntilIdle()
        assertTrue(card().isUnavailable)
        assertFalse(model.open(form))
        model.submit(form)
        model.decline(form)
        model.cancelRequest(form)
        runCurrent()
        assertTrue(api.writes.isEmpty())
    }

    @Test
    fun forbiddenInlineChoiceDoesNotReappearAfterReactivation() = runWithModel {
        val choice =
            elicitationFixtureRequest(
                """"env":{"type":"string","enum":["dev","prod"]}""",
                """"env"""",
            )
        activateReady(choice)
        val initial = card(choice).inlineDraft
        model.selectInlineChoice(choice, JsonPrimitive("prod"))
        assertEquals(JsonPrimitive("prod"), card(choice).inlineDraft["env"])
        api.observe = { _, _ -> throw ApiFailure.Http(403, null, null, null) }
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        assertTrue(card(choice).isUnavailable)
        model.deactivate(choice)
        api.observe = { thread, event -> InputObservation(thread, event, null) }
        activateReady(choice)
        assertEquals(ElicitationReadStatus.Pending, card(choice).readStatus)
        assertEquals(initial, card(choice).inlineDraft)
    }

    @Test
    fun temporaryRefreshFailureKeepsDraftAndReceiptStopsFurtherRetries() = runWithModel {
        openForm()
        editName()
        api.observe = { _, _ -> throw ApiFailure.Http(503, null, null, null) }
        model.onChatChanges(ChatChanges(resync = true))
        scope.advanceUntilIdle()
        assertEquals(4, api.observations.size)
        assertEquals(ElicitationReadStatus.LoadFailed, card().readStatus)
        assertEquals("Ada", nameInput().state.text.toString())
        model.onChatChanges(ChatChanges(resync = true))
        runCurrent()
        recordReceipt(form)
        scope.advanceUntilIdle()
        assertEquals(5, api.observations.size)
        assertEditorClosed()
    }

    @Test
    fun externalNavigationClosesTheFormWhileItsSubmittedResponseFinishes() = runWithModel {
        val reply = holdSend()
        openForm()
        editName()
        submit()
        try {
            model.closeEditor(form)
            assertEditorClosed(Sending)
        } finally {
            reply.complete(Unit)
        }
        runCurrent()
        assertEquals(Sent, entry())
        assertEquals(form.requestId, api.writes.single().clientEventId)
    }

    @Test
    fun confirmationAndDeclineUseTheOriginalEventIdsAndRejectConcurrentDuplicateActions() {
        runWithModel {
            val complete = holdSend()
            activateReady(confirmation)
            submit(confirmation)
            model.decline(confirmation)
            submit(confirmation.copy(encodedPayload = "another-link"))
            release(complete)

            val sent = api.writes.single()
            assertEquals(confirmation.requestId, sent.clientEventId)
            assertEquals(confirmation.requestId, sent.chatThreadSortEventId)
            assertPromptContains(""""action":"accept","content":{}""")
            assertEquals(Sent, entry(confirmation))
        }
        runWithModel {
            activateReady(form)
            decline(form)
            assertPromptContains(""""action":"decline"}""")
            assertEquals(Sent, entry())
        }
    }

    @Test
    fun staleSheetActionsCannotDiscardAnswersOrSubmitAnEmptyAcceptance() = runWithModel {
        val question = elicitationFixtureRequest(ElicitationFixtureFields)
        openForm(question)
        submit(question)
        assertTrue(api.writes.isEmpty())

        model.edit(question, "include", JsonPrimitive(false))
        model.edit(question, "limit", JsonPrimitive("0"))
        model.submit(question, skipAll = true)
        runCurrent()
        assertTrue(api.writes.isEmpty())
        submit(question)
        assertPromptContains(""""action":"accept","content":{"include":false,"limit":0}""")
    }

    @Test
    fun emptyProviderApprovalKeepsItsOriginalSubmitDecision() = runWithModel {
        val form =
            elicitationFixtureRequest(""""decision":{"type":"string","enum":["allow","deny"]}""")
        val approval = form.copy(payload = form.payload.copy(source = "google-drive"))
        openForm(approval)
        submit(approval)
        assertPromptContains(""""action":"accept","content":{}""")
    }

    @Test
    fun invalidFormStaysEditableAndRejectedSendPreservesTheDraft() = runWithModel {
        openForm()
        model.submit(form)
        assertTrue(editor()?.showValidation == true)
        assertTrue(api.writes.isEmpty())
        editName()
        api.send = { throw ApiFailure.Http(400, null, null, null) }
        submit()
        val rejected = card()
        assertEquals(Failed, rejected.entry)
        assertEquals(JsonPrimitive("Ada"), rejected.editor?.draft?.get("name"))
        assertEquals("ElicitationEditor", rejected.editor.toString())
        assertTrue(rejected.entry.canSend)
        api.send = {}
        submit()
        assertPromptContains(""""name":"Ada"""", last = true)
        assertNull(editor())
    }

    @Test
    fun networkSendFailureSetsWriteFailedAndPreservesDraftForIdempotentRetry() = runWithModel {
        openForm()
        editName()
        api.send = { throw ApiFailure.Network(IOException("Response lost")) }
        submit()
        val failed = card()
        assertEquals(Failed, failed.entry)
        assertEquals(JsonPrimitive("Ada"), failed.editor?.draft?.get("name"))
        assertTrue(failed.entry.canSend)
        assertTrue(accepted.isEmpty())

        api.send = {}
        submit()
        assertEditorClosed()
        assertEquals(listOf(form.threadId), accepted)
        assertEquals(2, api.writes.size)
        assertEquals(listOf(form.requestId, form.requestId), api.writes.map { it.clientEventId })
    }

    @Test
    fun recordedTranscriptAnswerClosesTheEditorAndPreventsAnotherWrite() = runWithModel {
        openForm()
        recordReceipt(form)
        model.decline(form)
        assertTrue(api.writes.isEmpty())
        assertEditorClosed()
    }

    @Test
    fun previouslyRecordedReceiptSettlesTheCardWhenReopened() = runWithModel {
        recordReceipt(run = false)
        model.activate(confirmation)
        runCurrent()
        assertTrue(api.observations.isEmpty())
        assertEquals(Sent, entry(confirmation))
        assertEquals(ElicitationReadStatus.Pending, card(confirmation).readStatus)
        assertTrue(api.writes.isEmpty())
    }

    @Test
    fun unauthorizedSendReportsSessionFailureAndRemainsRespondable() =
        runWithModel(onSessionFailure = null) {
            activateReady(confirmation)
            api.send = { throw ApiFailure.Http(401, null, null, null) }
            decline()
            assertEquals(1, sessionFailures.size)
            assertTrue(entry(confirmation).canSend)
        }

    @Test
    fun atomicMultiSelectTogglePreservesRapidSelectionsWithoutDuplicates() = runWithModel {
        val multi = elicitationFixtureRequest(ElicitationFixtureFields)
        openForm(multi)
        model.toggleOption(multi, "tags", "work", checked = true)
        model.toggleOption(multi, "tags", "work", checked = true)
        model.toggleOption(multi, "tags", "home", checked = true)
        assertEquals(
            JsonArray(listOf(JsonPrimitive("work"), JsonPrimitive("home"))),
            editor(multi)?.draft?.get("tags"),
        )
        model.toggleOption(multi, "tags", "work", checked = false)
        assertEquals(JsonArray(listOf(JsonPrimitive("home"))), editor(multi)?.draft?.get("tags"))
    }

    @Test
    fun transcriptAnswerMatchesThreadCaseInsensitively() = runWithModel {
        val request = confirmation.copy(threadId = "abcd1234-1111-4111-8111-111111111111")
        model.activate(request)
        history.value = historyWithInput(request.threadId.uppercase(), request.requestId)
        assertEquals(Sent, entry(request))
    }

    @Test
    fun revokedReceiptDuringWriteSuppressesAcceptedRefreshCallback() = runWithModel {
        activateReady(confirmation)
        val sendGate = holdSend()
        submit(confirmation)
        recordReceipt(delivery = FollowupDelivery.Revoked)
        release(sendGate)
        assertEquals(Revoked, entry(confirmation))
        assertTrue(accepted.isEmpty())
    }

    @Test
    fun rejectedAndRevokedReceiptsSupersedeAnswered() = runWithModel {
        model.activate(confirmation)
        for ((delivery, expected) in
            listOf(
                FollowupDelivery.Sent to Sent,
                FollowupDelivery.Rejected to Rejected,
                FollowupDelivery.Revoked to Revoked,
            )) {
            recordReceipt(delivery = delivery)
            assertEquals(delivery.name, expected, entry(confirmation))
        }
    }

    @Test
    fun failedWriteWithRecordedReceiptSettlesEditorReportsSessionFailureAndUnblocksOtherForms() =
        runWithModel(onSessionFailure = null) {
            val sendGate = holdSend { throw ApiFailure.Http(401, null, null, null) }
            openForm()
            editName()
            submit()
            recordReceipt(form, FollowupDelivery.Revoked)
            release(sendGate)
            assertEquals(1, sessionFailures.size)

            history.value = ConversationUiState()
            runCurrent()
            assertEditorClosed(Revoked)

            val otherForm =
                form.copy(
                    requestId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                    threadId = "11111111-1111-4111-8111-111111111111",
                )
            openForm(otherForm)
            assertEquals(otherForm, editor(otherForm)?.request)
        }

    @Test
    fun inlineChoicePersistsAcrossOffscreenScrollAndClearsOnReceipt() = runWithModel {
        val inlineChoice =
            elicitationFixtureRequest(
                """"env":{"type":"string","title":"Environment","enum":["dev","staging","prod"]}""",
                """"env"""",
            )
        activateReady(inlineChoice)
        model.selectInlineChoice(inlineChoice, JsonPrimitive("staging"))
        val expected = mapOf("env" to JsonPrimitive("staging"))
        assertEquals(expected, model.currentCard(inlineChoice).inlineDraft)
        // Scrolling offscreen and returning retains the model-owned selection.
        model.deactivate(inlineChoice)
        activateReady(inlineChoice)
        assertEquals(expected, card(inlineChoice).inlineDraft)

        submit(inlineChoice)
        assertPromptContains(""""env":"staging"""")
        val settled = card(inlineChoice)
        assertEquals(Sent, settled.entry)
        assertTrue(settled.inlineDraft.isEmpty())
    }

    @Test
    fun editorTextInputsFeedSubmitAndClearOnCloseOrClear() {
        runWithModel {
            openForm()
            val input = nameInput()
            input.state.setTextAndPlaceCursorAtEnd("Ada")
            assertEquals(JsonPrimitive("Ada"), editor()?.currentDraft()?.get("name"))
            submit()
            assertPromptContains(""""name":"Ada"""")
            assertEquals(Sent, entry())
            assertEquals("", input.state.text.toString())
        }
        runWithModel {
            openForm()
            val input = nameInput()
            input.state.setTextAndPlaceCursorAtEnd("Secret draft")
            model.closeEditor(form)
            assertNull(editor())
            assertEquals("", input.state.text.toString())
        }
    }

    @Test
    fun invalidSubmitIncrementsValidationAttemptForRepeatedAttempts() = runWithModel {
        openForm()
        assertEquals(0, editor()?.validationAttempt)
        submit()
        val firstAttempt = checkNotNull(editor())
        assertEquals(1, firstAttempt.validationAttempt)
        assertTrue(firstAttempt.showValidation)
        assertTrue(api.writes.isEmpty())

        submit()
        assertEquals(2, editor()?.validationAttempt)
        assertTrue(api.writes.isEmpty())

        editName()
        submit()
        assertEditorClosed()
    }
}

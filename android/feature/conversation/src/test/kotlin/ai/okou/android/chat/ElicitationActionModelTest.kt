package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
import ai.okou.android.chat.FollowupState.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.serialization.json.*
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

    private fun ElicitationModelFixture.openForm(
        r: ElicitationActionRequest = form,
    ) {
        activateReady(r)
        assertTrue(model.open(r))
    }

    private fun ElicitationModelFixture.editName() = model.edit(form, "name", JsonPrimitive("Ada"))

    private fun ElicitationModelFixture.submit(
        r: ElicitationActionRequest = form,
    ) = runStep { model.submit(r) }

    private fun ElicitationModelFixture.decline(
        r: ElicitationActionRequest = confirmation,
    ) = runStep { model.decline(r) }

    private fun ElicitationModelFixture.holdSend(
        then: suspend () -> Unit = {},
    ): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { g ->
            continuation.onSend = {
                g.await()
                then()
                FollowupDelivery.Sent
            }
        }

    private fun ElicitationModelFixture.release(g: CompletableDeferred<Unit>) = runStep {
        g.complete(Unit)
    }

    private suspend fun ElicitationModelFixture.card(
        r: ElicitationActionRequest = form,
    ) = model.observe(r).first()

    private suspend fun ElicitationModelFixture.entry(
        r: ElicitationActionRequest = form,
    ) = card(r).entry

    private suspend fun ElicitationModelFixture.editor(
        r: ElicitationActionRequest = form,
    ) = card(r).editor

    private suspend fun ElicitationModelFixture.nameInput() =
        checkNotNull(editor()?.textInputs?.get("name"))

    private fun ElicitationModelFixture.assertPromptContains(
        sub: String,
        last: Boolean = false,
    ) =
        assertTrue(
            (if (last) continuation.writes.last() else continuation.writes.single())
                .prompt
                .contains(sub),
        )

    private suspend fun ElicitationModelFixture.assertEditorClosed(
        expected: FollowupState = Sent,
    ) {
        val c = card()
        assertEquals(expected, c.entry)
        assertNull(c.editor)
    }

    private fun ElicitationModelFixture.recordReceipt(
        r: ElicitationActionRequest = confirmation,
        delivery: FollowupDelivery = FollowupDelivery.Sent,
        run: Boolean = true,
    ) {
        history.value = historyWithInput(r.threadId, r.requestId, delivery)
        if (run) runCurrent()
    }

    @Test
    fun deniedRefreshClosesAndClearsTheFormAndBlocksStaleActions() = runElicitationModel {
        openForm()
        editName()
        val input = nameInput()
        assertEquals("Ada", input.state.text.toString())
        val gate = CompletableDeferred<FollowupState?>()
        continuation.observe = { gate.await() }
        runStep { model.onChatChanges(ChatChanges(resync = true)) }
        model.onChatChanges(ChatChanges(resync = true))
        runStep { gate.completeExceptionally(httpError(410)) }
        assertEquals(2, continuation.observations.size)
        assertTrue(card().isUnavailable)
        assertNull(editor())
        assertEquals("", input.state.text.toString())

        continuation.observe = { throw ApiFailure.Network(IOException("offline")) }
        model.onChatChanges(ChatChanges(resync = true))
        scope.advanceUntilIdle()
        assertTrue(card().isUnavailable)
        assertFalse(model.open(form))
        model.submit(form)
        model.decline(form)
        runStep { model.cancelRequest(form) }
        assertTrue(continuation.writes.isEmpty())
    }

    @Test
    fun forbiddenInlineChoiceDoesNotReappearAfterReactivation() = runElicitationModel {
        val jsonText = """"env":{"type":"string","enum":["dev","prod"]}"""
        val choice = elicitationFixtureRequest(jsonText, """"env"""")
        activateReady(choice)
        val initial = card(choice).inlineDraft
        model.selectInlineChoice(choice, JsonPrimitive("prod"))
        assertEquals(JsonPrimitive("prod"), card(choice).inlineDraft["env"])
        continuation.observe = { throw httpError(403) }
        runStep { model.onChatChanges(ChatChanges(resync = true)) }
        assertTrue(card(choice).isUnavailable)
        model.deactivate(choice)
        continuation.observe = { null }
        activateReady(choice)
        assertEquals(ElicitationReadStatus.Pending, card(choice).readStatus)
        assertEquals(initial, card(choice).inlineDraft)
    }

    @Test
    fun temporaryRefreshFailureKeepsDraftAndReceiptStopsFurtherRetries() = runElicitationModel {
        openForm()
        editName()
        continuation.observe = { throw httpError(503) }
        model.onChatChanges(ChatChanges(resync = true))
        scope.advanceUntilIdle()
        assertEquals(4, continuation.observations.size)
        assertEquals(ElicitationReadStatus.LoadFailed, card().readStatus)
        assertEquals("Ada", nameInput().state.text.toString())
        runStep { model.onChatChanges(ChatChanges(resync = true)) }
        recordReceipt(form)
        scope.advanceUntilIdle()
        assertEquals(5, continuation.observations.size)
        assertEditorClosed()
    }

    @Test
    fun externalNavigationClosesTheFormWhileItsSubmittedResponseFinishes() = runElicitationModel {
        val reply = holdSend()
        openForm()
        editName()
        submit()
        completeOnExit(reply) {
            model.closeEditor(form)
            assertEditorClosed(Sending)
        }
        runCurrent()
        assertEquals(Sent, entry())
        val sent = continuation.writes.single()
        assertEquals(form.threadId, sent.threadId)
        assertEquals(form.requestId, sent.actionId)
        assertEquals(form.requestId, sent.sortEventId)
        val parts = checkNotNull(sent.userMessage).parts
        assertEquals(2, parts.size)
        val context = (parts.first() as SendRequestVariant1UserMessagePartsItemVariant7).text
        assertTrue(context.startsWith(QuestionAnswerContextPrefix))
        val answer = parseJsonObject(context.removePrefix(QuestionAnswerContextPrefix))
        assertEquals(form.requestId, answer.str("elicitationId"))
        assertEquals("accept", answer.str("action"))
        assertEquals(JsonPrimitive("Ada"), answer.getValue("content").jsonObject["name"])
        assertEquals(
            "Display name\nAda",
            (parts.last() as SendRequestVariant1UserMessagePartsItemVariant1).text,
        )
        assertEquals(listOf(form.threadId), accepted)
    }

    @Test
    fun confirmationAndDeclineUseTheOriginalEventIdsAndRejectConcurrentDuplicateActions() {
        runElicitationModel {
            val complete = holdSend()
            activateReady(confirmation)
            submit(confirmation)
            model.decline(confirmation)
            submit(confirmation.copy(encodedPayload = "another-link"))
            release(complete)

            val sent = continuation.writes.single()
            assertEquals(confirmation.requestId, sent.actionId)
            assertEquals(confirmation.requestId, sent.sortEventId)
            assertPromptContains(""""action":"accept","content":{}""")
            assertNull(sent.userMessage)
            assertEquals(listOf(confirmation.threadId), accepted)
            assertEquals(Sent, entry(confirmation))
        }
        runElicitationModel {
            activateReady(form)
            decline(form)
            assertPromptContains(""""action":"decline"}""")
            assertNotNull(continuation.writes.single().userMessage)
            assertEquals(Sent, entry())
        }
    }

    @Test
    fun staleSheetActionsCannotDiscardAnswersOrSubmitAnEmptyAcceptance() = runElicitationModel {
        val question = elicitationFixtureRequest(ElicitationFixtureFields)
        openForm(question)
        submit(question)
        assertTrue(continuation.writes.isEmpty())

        model.edit(question, "include", JsonPrimitive(false))
        model.edit(question, "limit", JsonPrimitive("0"))
        runStep { model.submit(question, skipAll = true) }
        assertTrue(continuation.writes.isEmpty())
        submit(question)
        assertPromptContains(""""action":"accept","content":{"include":false,"limit":0}""")
    }

    @Test
    fun emptyProviderApprovalKeepsItsOriginalSubmitDecision() = runElicitationModel {
        val form =
            elicitationFixtureRequest(""""decision":{"type":"string","enum":["allow","deny"]}""")
        val approval = form.copy(payload = form.payload.copy(source = "google-drive"))
        openForm(approval)
        submit(approval)
        assertPromptContains(""""action":"accept","content":{}""")
    }

    @Test
    fun invalidFormStaysEditableAndRejectedSendPreservesTheDraft() = runElicitationModel {
        openForm()
        model.submit(form)
        assertTrue(editor()?.showValidation == true)
        assertTrue(continuation.writes.isEmpty())
        editName()
        continuation.onSend = { throw httpError(400) }
        submit()
        val rejected = card()
        assertEquals(Failed, rejected.entry)
        assertEquals(JsonPrimitive("Ada"), rejected.editor?.draft?.get("name"))
        assertEquals("ElicitationEditor", rejected.editor.toString())
        assertTrue(rejected.entry.canSend)
        continuation.onSend = { FollowupDelivery.Sent }
        submit()
        assertPromptContains(""""name":"Ada"""", last = true)
        assertNull(editor())
    }

    @Test
    fun networkSendFailureSetsWriteFailedAndPreservesDraftForIdempotentRetry() =
        runElicitationModel {
            openForm()
            editName()
            continuation.onSend = { throw ApiFailure.Network(IOException("Response lost")) }
            submit()
            val failed = card()
            assertEquals(Failed, failed.entry)
            assertEquals(JsonPrimitive("Ada"), failed.editor?.draft?.get("name"))
            assertAllTrue(failed.entry.canSend, accepted.isEmpty())

            continuation.onSend = { FollowupDelivery.Sent }
            submit()
            assertEditorClosed()
            assertEquals(listOf(form.threadId), accepted)
            val expectedList = listOf(form.requestId, form.requestId)
            assertEquals(expectedList, continuation.writes.map { it.actionId })
        }

    @Test
    fun recordedTranscriptAnswerClosesTheEditorAndPreventsAnotherWrite() = runElicitationModel {
        openForm()
        recordReceipt(form)
        model.decline(form)
        assertTrue(continuation.writes.isEmpty())
        assertEditorClosed()
    }

    @Test
    fun previouslyRecordedReceiptSettlesTheCardWhenReopened() = runElicitationModel {
        recordReceipt(run = false)
        runStep { model.activate(confirmation) }
        assertTrue(continuation.observations.isEmpty())
        assertEquals(Sent, entry(confirmation))
        assertEquals(ElicitationReadStatus.Pending, card(confirmation).readStatus)
        assertTrue(continuation.writes.isEmpty())
    }

    @Test
    fun unauthorizedSendReportsSessionFailureAndRemainsRespondable() =
        runElicitationModel(expectSessionFailure = true) {
            activateReady(confirmation)
            continuation.onSend = { throw httpError(401) }
            decline()
            assertEquals(1, sessionFailures.size)
            assertTrue(entry(confirmation).canSend)
        }

    @Test
    fun transcriptAnswerMatchesThreadCaseInsensitively() = runElicitationModel {
        val request = confirmation.copy(threadId = "abcd1234-1111-4111-8111-111111111111")
        model.activate(request)
        history.value = historyWithInput(request.threadId.uppercase(), request.requestId)
        assertEquals(Sent, entry(request))
    }

    @Test
    fun rejectedAndRevokedReceiptsSupersedeAnswered() = runElicitationModel {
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
        runElicitationModel(expectSessionFailure = true) {
            val sendGate = holdSend { throw httpError(401) }
            openForm()
            editName()
            submit()
            recordReceipt(form, FollowupDelivery.Revoked)
            release(sendGate)
            assertEquals(1, sessionFailures.size)
            assertTrue(accepted.isEmpty())

            runStep { history.value = ConversationUiState() }
            assertEditorClosed(Revoked)

            val threadId = "11111111-1111-4111-8111-111111111111"
            val otherForm =
                form.copy(requestId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", threadId = threadId)
            openForm(otherForm)
            assertEquals(otherForm, editor(otherForm)?.request)
        }

    @Test
    fun invalidSubmitIncrementsValidationAttemptForRepeatedAttempts() = runElicitationModel {
        openForm()
        assertEquals(0, editor()?.validationAttempt)
        submit()
        val firstAttempt = checkNotNull(editor())
        assertEquals(1, firstAttempt.validationAttempt)
        assertAllTrue(firstAttempt.showValidation, continuation.writes.isEmpty())

        submit()
        assertEquals(2, editor()?.validationAttempt)
        assertTrue(continuation.writes.isEmpty())

        editName()
        submit()
        assertEditorClosed()
    }
}

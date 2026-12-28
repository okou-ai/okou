package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import ai.okou.android.chat.BrowserUserActionState as ActionState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import java.io.IOException
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

internal class BrowserUserActionModelTest : BrowserUserActionModelFixture() {
    @Test
    fun externalNavigationClosesTheEditorWhileItsSubmittedApplyFinishes() =
        modelTest { api, model, _ ->
            val reply = CountDownLatch(1)
            api.apply = {
                check(reply.await(5, TimeUnit.SECONDS))
                api.jsonState(ActionState.SUCCEEDED)
            }
            releaseLatches(reply) {
                model.editPasswordAndSubmit("fixture input")
                model.observe(request).first { it?.operation == BrowserActionOperation.Applying }
                model.closeEditor(request)
                val hidden = model.observe(request).first()
                assertNull(hidden?.editor)
                assertEquals(BrowserActionOperation.Applying, hidden?.operation)
            }
            model.settled { it.followup == FollowupState.Sent }
            assertEquals(1, api.requestCount("/apply"))
        }

    @Test
    fun websiteValidationPreservesEditsAcrossFreshPreflightAndSendsSeparateSuccessIds() =
        modelTest { api, model, _ ->
            api.apply = { errorJson("BROWSER_USER_ACTION_INVALID_VALUE", "Invalid", 409) }
            model.editPasswordAndSubmit()
            val rejected = model.settled { it.editor?.problem == BrowserEditorProblem.InvalidValue }
            val expected = BrowserFieldEdit.Text("fixture secret")
            assertEquals(expected, rejected.editor?.form?.edits?.get("password"))
            model.submit(request)
            model.preflight(request)
            model.settled { it.editor?.form != null && it.editor.problem == null }
            api.apply = { api.jsonState(ActionState.SUCCEEDED) }
            model.submit(request)
            assertNull(model.settled { it.followup == FollowupState.Sent }.editor)
            val callback = api.response.callbackIds.success
            val input = api.continuation.sends.single { it.actionId == callback.clientEventId }
            assertEquals(callback.chatThreadSortEventId, input.sortEventId)
            assertEquals(request.callbackPrompt, input.prompt)
            assertFalse(input.toString().contains("fixture secret"))
            assertEquals(2, api.requestCount("/apply"))
            assertEquals(2, api.requestCount("/preflight"))
        }

    @Test
    fun rejectedAppliesPreserveDraftAndAllowDirectRetry() = modelTest { api, model, _ ->
        model.openEditor()
        model.edit(request, "password", BrowserFieldEdit.Text("fixture input"))
        for (status in listOf(429, 422, 413)) {
            api.apply = { httpStatusResponse(status) }
            model.submit(request)
            model.assertWriteFailedDraft(
                "fixture input",
                checkCannotStart = true,
                label = "HTTP $status",
            )
        }
        assertEquals(3, api.requestCount("/apply"))
        model.dismissAndAssertReady()
    }

    @Test
    fun connectionFailurePreservesDraftAndDismissRestoresCardActions() =
        modelTest { api, model, _ ->
            val preflight = api.preflight
            api.preflight = { preflight().setHeader("Connection", "close") }
            model.openEditor()
            model.edit(request, "password", BrowserFieldEdit.Text("fixture input"))
            api.server.shutdown()
            model.submit(request)
            model.assertWriteFailedDraft("fixture input")
            model.dismissAndAssertReady()
            assertEquals(0, api.requestCount("/apply"))
        }

    @Test
    fun serverApplyingStateShowsCheckUntilSucceededAndFollowupFailureRemainsRetryable() {
        val accepted = mutableListOf<String>()
        modelTest(onAccepted = { accepted += it }) { api, model, _ ->
            api.apply = { api.jsonState(ActionState.APPLYING) }
            model.editPasswordAndSubmit()
            val applying = model.settled { it.action?.state == ActionState.APPLYING }
            assertNull(applying.editor)
            assertTrue(applying.showsCheck)
            assertFalse(applying.canStart)
            model.open(request)
            model.submit(request)
            api.response = api.response.copy(state = ActionState.SUCCEEDED)
            model.check(request)
            assertTrue(model.settled { it.action?.state == ActionState.SUCCEEDED }.canContinue)

            api.continuation.onSend = { throw ApiFailure.Network(IOException("Follow-up failed")) }
            model.continueRequest(request)
            val failed = model.settled { it.followup == FollowupState.Failed }
            assertTrue(failed.canContinue)
            assertFalse(failed.showsCheck)
            assertTrue(accepted.isEmpty())

            api.continuation.onSend = null
            model.continueRequest(request)
            model.settled { it.followup == FollowupState.Sent }
            assertEquals(listOf(request.threadId), accepted)
            assertEquals(1, api.requestCount("/apply"))
            val expected = setOf(api.response.callbackIds.success.clientEventId)
            assertEquals(expected, api.continuation.sends.mapTo(mutableSetOf()) { it.actionId })
        }
    }

    @Test
    fun lostApplyStillPendingPreservesDraftUntilDismissWithoutReplayingApply() =
        modelTest { api, model, _ ->
            api.apply = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            model.editPasswordAndSubmit()
            model.assertWriteFailedDraft("fixture secret", checkCannotStart = true)
            assertEquals(1, api.requestCount("/apply"))
            model.dismissAndAssertReady()
            assertTrue(model.openEditor().editor!!.form!!.edits.isEmpty())
            assertEquals(1, api.requestCount("/apply"))
        }

    @Test
    fun realtimeIsScopedAndConfirmedCancelUsesOnlyItsOwnCallbackIds() =
        modelTest { api, model, changes ->
            api.response = api.response.copy(title = "Updated")
            changes.emit(
                ChatChanges(
                    browserUserActionThreads = setOf("55555555-5555-4555-8555-555555555555"),
                ),
            )
            assertEquals("Complete your profile", model.settled { it.pending }.action?.title)
            changes.emit(ChatChanges(browserUserActionThreads = setOf(request.threadId)))
            model.settled { it.action?.title == "Updated" }
            model.cancel(request)
            model.settled { it.followup == FollowupState.Sent }
            model.continueRequest(request)
            val callback = api.response.callbackIds.cancellation
            val input = api.continuation.sends.single { it.actionId == callback.clientEventId }
            assertEquals(callback.chatThreadSortEventId, input.sortEventId)
            assertEquals("The user cancelled the browser input request.", input.prompt)
            val expected = setOf(callback.clientEventId)
            assertEquals(expected, api.continuation.sends.mapTo(mutableSetOf()) { it.actionId })
            assertEquals(1, api.requestCount("/cancel"))
        }

    @Test
    fun mismatchedResponsesNeverOpenTheFormOrContinue() = modelTest { api, model, _ ->
        api.response = api.response.copy(threadId = "55555555-5555-4555-8555-555555555555")
        model.open(request)
        model.settled { it.problem == BrowserActionProblem.Unavailable }
        model.continueRequest(request)
        assertTrue(api.continuation.sends.isEmpty())
        assertEquals(1, api.methodCount("POST"))
    }

    @Test
    fun recordedRevocationTakesPrecedenceOverTheBrowserDeliveryFlag() = runTest {
        val accepted = mutableListOf<String>()
        val continuation = FakeBrowserContinuation()
        withModel(onAccepted = { accepted += it }, continuation = continuation) { api, model, _ ->
            api.response =
                api.response.copy(state = ActionState.SUCCEEDED, callbackDelivered = true)
            model.reactivate()
            assertEquals(FollowupState.Sent, model.settled { true }.followup)

            val id = api.response.callbackIds.success.clientEventId
            continuation.setReceipt(request.threadId, id, FollowupDelivery.Revoked)
            val recorded = model.settled { it.followup == FollowupState.Revoked }
            assertEquals(FollowupState.Revoked, recorded.followup)
            assertFalse(recorded.canContinue)

            model.reactivate()
            val refreshed = model.settled { true }
            assertEquals(FollowupState.Revoked, refreshed.followup)
            assertNull(refreshed.problem)
            assertFalse(refreshed.showsCheck)
            model.continueRequest(request)
            assertAllTrue(continuation.sends.isEmpty(), accepted.isEmpty())
        }
    }

    @Test
    fun nonInvalidConflictRefreshesStaleStateAndFollowupSessionLossClearsAction() = runTest {
        withModel { api, model, _ ->
            api.apply = {
                api.response = api.response.copy(state = ActionState.STALE)
                errorJson("BROWSER_USER_ACTION_CONFLICT", "Claimed", 409)
            }
            model.editPasswordAndSubmit()
            val reconciled = model.settled { it.action?.state == ActionState.STALE }
            assertAllNull(reconciled.editor, reconciled.problem)
        }
        val sessionFailures = mutableListOf<ApiFailure>()
        withModel(
            initialState = ActionState.SUCCEEDED,
            onSessionFailure = { sessionFailures += it },
        ) { api, model, _ ->
            api.continuation.onSend = {
                throw httpError(401)
            }
            model.continueRequest(request)
            val lost = model.settled { it.problem == BrowserActionProblem.Unavailable }
            assertNull(lost.action)
            assertFalse(lost.canContinue)
            assertEquals(401, (sessionFailures.single() as ApiFailure.Http).status)
        }
    }

    @Test
    fun expiredAndBadRequestAndPreflightConflictSettleEntryStateCleanly() = runTest {
        withModel { api, model, _ ->
            api.apply = { errorJson("BROWSER_USER_ACTION_EXPIRED", "Gone", 410) }
            model.editPasswordAndSubmit()
            val expired = model.settled { it.problem == BrowserActionProblem.Expired }
            assertNull(expired.editor)
            assertEquals(FollowupState.Idle, expired.followup)
            model.deactivate(request)
            api.readFailure = httpStatusResponse(422)
            model.activate(request)
            val refreshed = model.settled { it.problem != null }
            assertEquals(BrowserActionProblem.Expired, refreshed.problem)
            assertFalse(refreshed.canStart)
            val posts = api.methodCount("POST")
            model.open(request)
            model.cancel(request)
            model.continueRequest(request)
            assertEquals(posts, api.methodCount("POST"))
        }
        withModel { api, model, _ ->
            api.apply = { errorJson("BAD_REQUEST", "Bad", 400) }
            model.editPasswordAndSubmit()
            model.assertWriteFailedDraft("fixture secret")
            model.dismissAndAssertReady()
        }
        withModel { api, model, _ ->
            api.preflight = {
                api.response = api.response.copy(state = ActionState.STALE)
                errorJson("BROWSER_USER_ACTION_CONFLICT", "Stale", 409)
            }
            model.open(request)
            val stale = model.settled { it.action?.state == ActionState.STALE }
            assertAllNull(stale.editor, stale.problem)
        }
    }

    @Test
    fun dismissCancelsPreflightAndPauseCancelsRead() = runTest {
        withModel { api, model, _ ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            var call = 0
            api.preflight = {
                if (++call == 1) {
                    entered.signalAndAwait { release.await(5, TimeUnit.SECONDS) }
                    errorJson("BAD", "Stale", 500)
                } else api.jsonState()
            }
            releaseLatches(release) {
                model.open(request)
                entered.await()
                model.dismiss(request)
                assertTrue(model.settled { it.editor == null }.canStart)
                assertNull(model.openEditor().editor?.problem)
                release.countDown()
                assertNull(model.settled { it.editor?.form != null }.editor?.problem)
            }
        }
        withModel { api, model, changes ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            api.beforeRead = {
                entered.signalAndAwait { release.await(5, TimeUnit.SECONDS) }
            }
            releaseLatches(release) {
                changes.emit(ChatChanges(browserUserActionThreads = setOf(request.threadId)))
                entered.await()
                model.deactivate(request)
                val paused = checkNotNull(model.currentEntry(request))
                assertNull(paused.operation)
                assertTrue(paused.canStart)
            }
        }
    }

    @Test
    fun pendingLinkCanBeReplacedOnlyAfterItsLastPresentationCloses() = modelTest { _, model, _ ->
        val updated = request.copy(callbackPrompt = "Resume with the updated prompt")
        model.activate(request)
        model.deactivate(request)
        assertEquals(BrowserActionProblem.Unavailable, model.currentEntry(updated)?.problem)
        model.deactivate(request)
        model.activate(updated)
        val loaded = model.observe(updated).first { it != null && it.operation == null }
        assertTrue(checkNotNull(loaded).canStart)
        assertEquals(updated, loaded.request)
    }

    @Test
    fun failedFollowupWithRecordedReceiptPersistsRevocationAcrossHistorySwitch() {
        val continuation = FakeBrowserContinuation()
        modelTest(initialState = ActionState.SUCCEEDED, continuation = continuation) { api, model, _
            ->
            val requestGate = SuspendGate()
            continuation.onSend = {
                requestGate.hold()
                throw httpError(503)
            }
            completeOnExit(requestGate.release) {
                model.continueRequest(request)
                requestGate.started.await()
                continuation.setReceipt(
                    request.threadId,
                    api.response.callbackIds.success.clientEventId,
                    FollowupDelivery.Revoked,
                )
                requestGate.release.complete(Unit)
                val settled = model.settled { it.followup == FollowupState.Revoked }
                assertEquals(FollowupState.Revoked, settled.followup)
                continuation.clearReceipts()
                assertEquals(FollowupState.Revoked, model.currentEntry(request)?.followup)
                assertEquals(FollowupState.Revoked, model.observe(request).first()?.followup)
            }
        }
    }

    @Test
    fun settledStatesSkipResyncAndReactivationReads() = runTest {
        for (state in listOf(ActionState.STALE, ActionState.UNCERTAIN)) {
            withModel(initialState = state) { api, model, changes ->
                val readsAfterInit = api.methodCount("GET")
                changes.emit(ChatChanges(resync = true))
                model.reactivate()
                val entry = model.settled { it.action?.state == state }
                assertTrue("state=$state", entry.isSettled)
                assertEquals("state=$state", readsAfterInit, api.methodCount("GET"))
            }
        }
        val continuation = FakeBrowserContinuation()
        withModel(initialState = ActionState.SUCCEEDED, continuation = continuation) {
            api,
            model,
            changes ->
            continuation.setReceipt(
                request.threadId,
                api.response.callbackIds.success.clientEventId,
                FollowupDelivery.Sent,
            )
            assertTrue(model.settled { it.followup == FollowupState.Sent }.isSettled)
            val readsBefore = api.methodCount("GET")
            changes.emit(ChatChanges(resync = true))
            model.reactivate()
            assertEquals(FollowupState.Sent, model.currentEntry(request)?.followup)
            assertEquals(readsBefore, api.methodCount("GET"))
        }
    }

    @Test
    fun editorTextInputsFlushOnPreflightAndSubmitReconcileUnchangedAndClearOnClose() = runTest {
        withModel { api, model, _ ->
            api.response = browserInputResponse(nameField, passwordField)
            val openedEditor = checkNotNull(model.openEditor().editor)
            val nameInput = checkNotNull(openedEditor.textInputs["name"])
            val secretInput = checkNotNull(openedEditor.textInputs["password"])
            nameInput.input.setTextAndPlaceCursorAtEnd("Ada")
            secretInput.input.setTextAndPlaceCursorAtEnd("s3cr3t")

            // Preflight drops password field while keeping unchanged name field intact.
            api.response = browserInputResponse(nameField)
            model.preflight(request)
            val reconciled = model.settled { it.editor?.form?.action?.fields?.size == 1 }
            assertEquals(BrowserFieldEdit.Text("Ada"), reconciled.editor?.form?.edits?.get("name"))
            assertSame(nameInput, reconciled.editor?.textInputs?.get("name"))
            assertEquals("", secretInput.input.text.toString())

            // Direct TextFieldState edit flushes on submit() without calling model.edit().
            nameInput.input.setTextAndPlaceCursorAtEnd("Ada Lovelace")
            api.apply = { api.jsonState(ActionState.SUCCEEDED) }
            model.submit(request)
            model.settled { it.followup == FollowupState.Sent }
            val appliedBody =
                api.requests.single { it.path.orEmpty().endsWith("/apply") }.body.readUtf8()
            assertTrue(appliedBody.contains(""""value":"Ada Lovelace""""))
            assertEquals("", nameInput.input.text.toString())
        }

        // closeEditor() clears sensitive text from model-owned TextFieldState immediately.
        withModel { _, model, _ ->
            val secretInput = checkNotNull(model.openEditor().editor?.textInputs?.get("password"))
            secretInput.input.setTextAndPlaceCursorAtEnd("top-secret")
            model.closeEditor(request)
            assertNull(model.currentEntry(request)?.editor)
            assertEquals("", secretInput.input.text.toString())
        }
    }

    @Test
    fun invalidSubmitRecordsInvalidFieldsAndValidationAttemptAndPreflightClearsThem() =
        modelTest { api, model, _ ->
            api.response = browserInputResponse(passwordField)
            val opened = model.openEditor()
            assertEquals(emptySet<String>(), opened.editor?.invalidFields)
            assertEquals(0, opened.editor?.validationAttempt)

            model.submit(request)
            val firstInvalid = checkNotNull(model.currentEntry(request)?.editor)
            assertEquals(setOf("password"), firstInvalid.invalidFields)
            assertEquals(1, firstInvalid.validationAttempt)
            assertEquals(0, api.requestCount("/apply"))

            model.submit(request)
            val secondInvalid = checkNotNull(model.currentEntry(request)?.editor)
            assertEquals(setOf("password"), secondInvalid.invalidFields)
            assertEquals(2, secondInvalid.validationAttempt)

            // Preflight with unchanged fields clears invalidFields while preserving attempt count.
            model.preflight(request)
            val refreshedSame = model.settled { it.editor?.invalidFields?.isEmpty() == true }
            assertEquals(2, refreshedSame.editor?.validationAttempt)

            // Preflight with replaced fields resets validationAttempt back to 0.
            api.response = browserInputResponse(nameField)
            model.preflight(request)
            val refreshedChanged = model.settled {
                it.editor?.form?.action?.fields?.single()?.key == "name"
            }
            assertEquals(emptySet<String>(), refreshedChanged.editor?.invalidFields)
            assertEquals(0, refreshedChanged.editor?.validationAttempt)

            // Valid submit clears invalidFields and completes.
            model.submit(request)
            assertEquals(setOf("name"), model.currentEntry(request)?.editor?.invalidFields)
            model.edit(request, "name", BrowserFieldEdit.Text("Ada"))
            api.apply = { api.jsonState(ActionState.SUCCEEDED) }
            model.submit(request)
            model.settled { it.followup == FollowupState.Sent }
            assertNull(model.currentEntry(request)?.editor)
        }

    @Test
    fun fractionalDateStepValidationRejectsMismatchBeforeApplyAndSubmitsRoundedStep() =
        modelTest { api, model, _ ->
            val dateField =
                browserInputField("date", FieldKind.DATE_TIME, InputType.DATE, label = "Date") {
                    it.copy(min = "2026-01-01", step = "1.5")
                }
            api.response = browserInputResponse(dateField)
            model.openEditor()

            model.edit(request, "date", BrowserFieldEdit.Text("2026-01-04"))
            model.submit(request)
            val invalid = checkNotNull(model.currentEntry(request)?.editor)
            assertEquals(setOf("date"), invalid.invalidFields)
            assertEquals(1, invalid.validationAttempt)
            assertEquals(0, api.requestCount("/apply"))

            model.edit(request, "date", BrowserFieldEdit.Text("2026-01-03"))
            api.apply = { api.jsonState(ActionState.SUCCEEDED) }
            model.submit(request)
            model.settled { it.followup == FollowupState.Sent }
            val appliedBody =
                api.requests.single { it.path.orEmpty().endsWith("/apply") }.body.readUtf8()
            assertTrue(appliedBody.contains(""""value":"2026-01-03""""))
            assertNull(model.currentEntry(request)?.editor)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelDuringPreflightPreemptsQueuedResyncWhileDismissalAndWritesStayProtected() = runTest {
        withModel { api, model, changes ->
            val openedEditor = checkNotNull(model.openEditor().editor)
            val secretInput = checkNotNull(openedEditor.textInputs["password"])
            secretInput.input.setTextAndPlaceCursorAtEnd("top-secret")
            val preflightEntered = CompletableDeferred<Unit>()
            val releasePreflight = CountDownLatch(1)
            val readGate = CountDownLatch(1)
            val readsBefore = api.methodCount("GET")
            api.preflight = {
                preflightEntered.complete(Unit)
                releasePreflight.await(5, TimeUnit.SECONDS)
                api.jsonState()
            }
            api.beforeRead = { check(readGate.await(5, TimeUnit.SECONDS)) }
            releaseLatches(releasePreflight, readGate) {
                model.preflight(request)
                preflightEntered.await()
                changes.emit(ChatChanges(resync = true))
                runCurrent()
                model.cancel(request)
                val cancelling = checkNotNull(model.currentEntry(request))
                assertNull(cancelling.editor)
                assertEquals(BrowserActionOperation.Cancelling, cancelling.operation)
                assertEquals("", secretInput.input.text.toString())
                val settled = model.settled {
                    it.action?.state == ActionState.CANCELLED && it.followup == FollowupState.Sent
                }
                assertEquals(ActionState.CANCELLED, settled.action?.state)
                assertEquals(ActionState.CANCELLED, api.response.state)
                assertEquals(1, api.requestCount("/cancel"))
                assertEquals(readsBefore, api.methodCount("GET"))
                val expectedId = listOf(api.response.callbackIds.cancellation.clientEventId)
                assertEquals(expectedId, api.continuation.sends.map { it.actionId })
                assertEquals(
                    "The user cancelled the browser input request.",
                    api.continuation.sends.single().prompt,
                )
            }
        }
        withModel { api, model, changes ->
            val preflightEntered = CompletableDeferred<Unit>()
            val releasePreflight = CountDownLatch(1)
            api.preflight = {
                preflightEntered.complete(Unit)
                releasePreflight.await(5, TimeUnit.SECONDS)
                api.jsonState()
            }
            releaseLatches(releasePreflight) {
                model.open(request)
                preflightEntered.await()
                api.response = api.response.copy(title = "Refreshed after dismiss")
                changes.emit(ChatChanges(resync = true))
                runCurrent()
                assertTrue(model.dismiss(request))
                val refreshed = model.settled { it.action?.title == "Refreshed after dismiss" }
                assertNull(refreshed.editor)
                assertEquals(0, api.requestCount("/cancel"))
            }
        }
        withModel { api, model, _ ->
            val applyEntered = CompletableDeferred<Unit>()
            val releaseApply = CountDownLatch(1)
            api.apply = {
                applyEntered.complete(Unit)
                check(releaseApply.await(5, TimeUnit.SECONDS))
                api.jsonState(ActionState.SUCCEEDED)
            }
            releaseLatches(releaseApply) {
                model.editPasswordAndSubmit("fixture secret")
                applyEntered.await()
                model.cancel(request)
                val applying = checkNotNull(model.currentEntry(request))
                assertNotNull(applying.editor)
                assertEquals(BrowserActionOperation.Applying, applying.operation)
                releaseApply.countDown()
                val settled = model.settled { it.followup == FollowupState.Sent }
                assertEquals(ActionState.SUCCEEDED, settled.action?.state)
                assertEquals(0, api.requestCount("/cancel"))
                assertEquals(1, api.requestCount("/apply"))
            }
        }
        withModel { api, model, changes ->
            model.openEditor()
            val readEntered = CompletableDeferred<Unit>()
            val releaseRead = CountDownLatch(1)
            api.beforeRead = {
                readEntered.complete(Unit)
                check(releaseRead.await(5, TimeUnit.SECONDS))
            }
            releaseLatches(releaseRead) {
                changes.emit(ChatChanges(resync = true))
                readEntered.await()
                model.cancel(request)
                val reading = checkNotNull(model.currentEntry(request))
                assertNotNull(reading.editor)
                assertEquals(BrowserActionOperation.Reading, reading.operation)
                releaseRead.countDown()
                model.settled { it.editor != null }
                assertEquals(0, api.requestCount("/cancel"))
            }
        }
    }
}

private val nameField = browserInputField("name", FieldKind.TEXT, InputType.TEXT, label = "Name")
private val passwordField =
    browserInputField("password", FieldKind.PASSWORD, InputType.PASSWORD, label = "Password")

private fun errorJson(code: String, message: String, status: Int) =
    errorResponse(code, message, status)

private fun BrowserUserActionTestFixture.requestCount(suffix: String) = requests.count {
    it.path.orEmpty().endsWith(suffix)
}

private fun BrowserUserActionTestFixture.methodCount(method: String) = requests.count {
    it.method == method
}

internal suspend fun BrowserUserActionModel.settled(
    predicate: (BrowserActionEntry) -> Boolean,
): BrowserActionEntry =
    checkNotNull(
        observe(browserInputRequest).first { it != null && it.operation == null && predicate(it) },
    )

private suspend fun BrowserUserActionModel.openEditor(): BrowserActionEntry {
    open(browserInputRequest)
    return settled { it.editor?.form != null }
}

private suspend fun BrowserUserActionModel.editPasswordAndSubmit(value: String = "fixture secret") {
    openEditor()
    edit(browserInputRequest, "password", BrowserFieldEdit.Text(value))
    submit(browserInputRequest)
}

private suspend fun BrowserUserActionModel.assertWriteFailedDraft(
    expectedPassword: String,
    checkCannotStart: Boolean = false,
    label: String = "",
) {
    val failed = settled { it.problem == BrowserActionProblem.WriteFailed }
    val prefix = if (label.isEmpty()) "" else "$label: "
    assertEquals("${prefix}problem", BrowserActionProblem.WriteFailed, failed.problem)
    assertNotNull("${prefix}keeps editor open", failed.editor)
    assertEquals(
        "${prefix}preserves draft",
        BrowserFieldEdit.Text(expectedPassword),
        failed.editor?.form?.edits?.get("password"),
    )
    assertFalse("${prefix}hides check", failed.showsCheck)
    if (checkCannotStart) assertFalse("${prefix}cannot start", failed.canStart)
}

private suspend fun BrowserUserActionModel.dismissAndAssertReady() {
    assertTrue(dismiss(browserInputRequest))
    assertTrue(settled { it.editor == null }.canStart)
}

private fun BrowserUserActionModel.reactivate() {
    deactivate(browserInputRequest)
    activate(browserInputRequest)
}

@OptIn(ExperimentalCoroutinesApi::class)
abstract class BrowserUserActionModelFixture {
    internal val request = browserInputRequest
    private val password = browserInputField("password", FieldKind.PASSWORD, InputType.PASSWORD)

    internal fun modelTest(
        initialState: ActionState = ActionState.PENDING,
        onAccepted: (String) -> Unit = {},
        continuation: FakeBrowserContinuation = FakeBrowserContinuation(),
        block:
            suspend (
                BrowserUserActionTestFixture,
                BrowserUserActionModel,
                MutableSharedFlow<ChatChanges>,
            ) -> Unit,
    ) = runTest {
        withModel(initialState, onAccepted, continuation = continuation, test = block)
    }

    internal suspend fun TestScope.withModel(
        initialState: ActionState = ActionState.PENDING,
        onAccepted: (String) -> Unit = {},
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        continuation: FakeBrowserContinuation = FakeBrowserContinuation(),
        configure: (BrowserUserActionTestFixture) -> Unit = {},
        test:
            suspend (
                BrowserUserActionTestFixture,
                BrowserUserActionModel,
                MutableSharedFlow<ChatChanges>,
            ) -> Unit,
    ) {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)
        val ownerJob = SupervisorJob()
        val ownerScope = CoroutineScope(ownerJob + mainDispatcher)
        var model: BrowserUserActionModel? = null
        try {
            BrowserUserActionTestFixture(continuation = continuation).use { api ->
                api.response = browserInputResponse(password, state = initialState)
                configure(api)
                val changes = MutableSharedFlow<ChatChanges>()
                val activeModel =
                    BrowserUserActionModel(
                        api.service,
                        api.continuation,
                        onAccepted,
                        onSessionFailure,
                        ownerScope,
                    )
                model = activeModel
                ownerScope.launch { changes.collect(activeModel::onChatChanges) }
                try {
                    activeModel.activate(request)
                    activeModel.settled { it.action != null }
                    test(api, activeModel, changes)
                } finally {
                    activeModel.clear()
                    ownerJob.cancel()
                }
            }
        } finally {
            model?.clear()
            ownerJob.cancel()
            ownerJob.join()
            Dispatchers.resetMain()
        }
    }
}

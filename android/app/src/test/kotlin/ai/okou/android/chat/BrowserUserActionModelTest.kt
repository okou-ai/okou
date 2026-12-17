package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import ai.okou.android.api.generated.BrowserUserActionResponseState as ActionState
import ai.okou.android.jsonResponse
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class BrowserUserActionModelTest : BrowserUserActionModelFixture() {
    private fun modelTest(
        onAccepted: (String) -> Unit = {},
        block:
            suspend (
                BrowserUserActionFixture,
                BrowserUserActionModel,
                MutableSharedFlow<ChatChanges>,
            ) -> Unit,
    ) = runTest { withModel(onAccepted = onAccepted, test = block) }

    @Test
    fun externalNavigationClosesTheEditorWhileItsSubmittedApplyFinishes() =
        modelTest { api, model, _ ->
            val reply = CountDownLatch(1)
            api.apply = {
                check(reply.await(5, TimeUnit.SECONDS))
                api.jsonState(ActionState.SUCCEEDED)
            }
            try {
                model.editPasswordAndSubmit("fixture input")
                model.observe(request).first { it?.operation == BrowserActionOperation.Applying }
                model.closeEditor(request)
                val hidden = model.observe(request).first()
                assertNull(hidden?.editor)
                assertEquals(BrowserActionOperation.Applying, hidden?.operation)
            } finally {
                reply.countDown()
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
            assertEquals(
                BrowserFieldEdit.Text("fixture secret"),
                rejected.editor?.form?.edits?.get("password"),
            )
            model.submit(request)
            model.preflight(request)
            model.settled { it.editor?.form != null && it.editor.problem == null }
            api.apply = { api.jsonState(ActionState.SUCCEEDED) }
            model.submit(request)
            assertNull(model.settled { it.followup == FollowupState.Sent }.editor)
            val callback = api.response.callbackIds.success
            val input = api.composer.inputs.getValue(callback.clientEventId)
            assertEquals(
                callback.chatThreadSortEventId,
                input.getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
            assertEquals(request.callbackPrompt, input.getValue("prompt").jsonPrimitive.content)
            assertFalse(input.toString().contains("fixture secret"))
            assertEquals(2, api.requestCount("/apply"))
            assertEquals(2, api.requestCount("/preflight"))
        }

    @Test
    fun rejectedAppliesPreserveDraftAndAllowDirectRetry() = modelTest { api, model, _ ->
        model.openEditor()
        model.edit(request, "password", BrowserFieldEdit.Text("fixture input"))
        for (status in listOf(429, 422, 413)) {
            api.apply = { MockResponse().setResponseCode(status) }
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
            api.composer.chats.server.shutdown()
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

            api.composer.disconnectSend = true
            model.continueRequest(request)
            val failed = model.settled { it.followup == FollowupState.Failed }
            assertTrue(failed.canContinue)
            assertFalse(failed.showsCheck)
            assertTrue(accepted.isEmpty())

            api.composer.disconnectSend = false
            model.continueRequest(request)
            model.settled { it.followup == FollowupState.Sent }
            assertEquals(listOf(request.threadId), accepted)
            assertEquals(1, api.requestCount("/apply"))
            assertEquals(
                setOf(api.response.callbackIds.success.clientEventId),
                api.composer.inputs.keys,
            )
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
            val input = api.composer.inputs.getValue(callback.clientEventId)
            assertEquals(
                callback.chatThreadSortEventId,
                input.getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
            assertEquals(
                "The user cancelled the browser input request.",
                input.getValue("prompt").jsonPrimitive.content,
            )
            assertEquals(setOf(callback.clientEventId), api.composer.inputs.keys)
            assertEquals(1, api.requestCount("/cancel"))
        }

    @Test
    fun mismatchedResponsesNeverOpenTheFormOrContinue() = modelTest { api, model, _ ->
        api.response = api.response.copy(threadId = "55555555-5555-4555-8555-555555555555")
        model.open(request)
        model.settled { it.problem == BrowserActionProblem.Unavailable }
        model.continueRequest(request)
        assertTrue(api.composer.inputs.isEmpty())
        assertEquals(1, api.methodCount("POST"))
    }

    @Test
    fun recordedRevocationTakesPrecedenceOverTheBrowserDeliveryFlag() =
        checkFinalReceipt(FollowupDelivery.Revoked, FollowupState.Revoked)

    @Test
    fun recordedRejectionTakesPrecedenceOverTheBrowserDeliveryFlag() =
        checkFinalReceipt(FollowupDelivery.Rejected, FollowupState.Rejected)

    private fun checkFinalReceipt(delivery: FollowupDelivery, expected: FollowupState) = runTest {
        val accepted = mutableListOf<String>()
        val history = MutableStateFlow(ConversationUiState())
        withModel(onAccepted = { accepted += it }, history = history) { api, model, _ ->
            api.response =
                api.response.copy(state = ActionState.SUCCEEDED, callbackDelivered = true)
            model.reactivate()
            assertEquals(FollowupState.Sent, model.settled { true }.followup)

            val id = api.response.callbackIds.success.clientEventId
            history.value = historyWithInput(request.threadId, id, delivery)
            val recorded = model.settled { it.followup == expected }
            assertEquals(expected, recorded.followup)
            assertFalse(recorded.canContinue)

            model.reactivate()
            val refreshed = model.settled { true }
            assertEquals(expected, refreshed.followup)
            assertNull(refreshed.problem)
            assertFalse(refreshed.showsCheck)
            model.continueRequest(request)
            assertTrue(api.composer.requests.none { it.method == "POST" })
            assertTrue(accepted.isEmpty())
        }
    }

    @Test
    fun priorCallbackProofPreventsAnotherFollowupOnReopen() = modelTest { api, model, _ ->
        api.response = api.response.copy(state = ActionState.CANCELLED, callbackDelivered = true)
        model.reactivate()
        model.settled { it.followup == FollowupState.Sent }
        model.continueRequest(request)
        assertTrue(api.composer.inputs.isEmpty())
    }

    @Test
    fun nonInvalidConflictRefreshesStaleStateAndSessionFailureReportsFollowupError() = runTest {
        withModel { api, model, _ ->
            api.apply = {
                api.response = api.response.copy(state = ActionState.STALE)
                errorJson("BROWSER_USER_ACTION_CONFLICT", "Claimed", 409)
            }
            model.editPasswordAndSubmit()
            val reconciled = model.settled { it.action?.state == ActionState.STALE }
            assertNull(reconciled.editor)
            assertNull(reconciled.problem)
        }
        val sessionFailures = mutableListOf<ApiFailure>()
        withModel(
            initialState = ActionState.SUCCEEDED,
            onSessionFailure = { sessionFailures += it },
        ) { api, model, _ ->
            val handler = api.composer.chats.commandResponse
            api.composer.chats.commandResponse = { call ->
                if (call.method == "POST") MockResponse().setResponseCode(401) else handler(call)
            }
            model.continueRequest(request)
            assertTrue(model.settled { it.followup == FollowupState.Failed }.canContinue)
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
            api.readFailure = MockResponse().setResponseCode(422)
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
            assertNull(stale.editor)
            assertNull(stale.problem)
        }
    }
}

internal class BrowserUserActionLifecycleTest : BrowserUserActionModelFixture() {
    private fun modelTest(
        initialState: ActionState = ActionState.PENDING,
        history: MutableStateFlow<ConversationUiState>? = null,
        block:
            suspend (
                BrowserUserActionFixture,
                BrowserUserActionModel,
                MutableSharedFlow<ChatChanges>,
            ) -> Unit,
    ) = runTest { withModel(initialState = initialState, history = history, test = block) }

    @Test
    fun dismissCancelsPreflightAndPauseCancelsRead() = runTest {
        withModel { api, model, _ ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            var call = 0
            api.preflight = {
                if (++call == 1) {
                    entered.complete(Unit)
                    release.await(5, TimeUnit.SECONDS)
                    errorJson("BAD", "Stale", 500)
                } else api.jsonState()
            }
            try {
                model.open(request)
                entered.await()
                model.dismiss(request)
                assertTrue(model.settled { it.editor == null }.canStart)
                assertNull(model.openEditor().editor?.problem)
                release.countDown()
                assertNull(model.settled { it.editor?.form != null }.editor?.problem)
            } finally {
                release.countDown()
            }
        }
        withModel { api, model, changes ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            api.beforeRead = {
                entered.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
            }
            try {
                changes.emit(ChatChanges(browserUserActionThreads = setOf(request.threadId)))
                entered.await()
                model.deactivate(request)
                val paused = checkNotNull(model.currentEntry(request))
                assertNull(paused.operation)
                assertTrue(paused.canStart)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun failedForegroundRefreshKeepsTheKnownBrowserRequest() = modelTest { api, model, _ ->
        val action = checkNotNull(model.currentEntry(request)?.action)
        model.deactivate(request)
        api.readFailure = MockResponse().setResponseCode(422)
        model.activate(request)
        val refreshed = model.settled { it.problem == BrowserActionProblem.ReadFailed }
        assertEquals(action, refreshed.action)
        assertTrue(refreshed.canStart)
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
        val history = MutableStateFlow(ConversationUiState())
        modelTest(initialState = ActionState.SUCCEEDED, history = history) { api, model, _ ->
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val handler = api.composer.chats.commandResponse
            api.composer.chats.commandResponse = { call ->
                if (call.method == "POST") {
                    entered.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(503)
                } else handler(call)
            }
            try {
                model.continueRequest(request)
                entered.await()
                history.value =
                    historyWithInput(
                        request.threadId,
                        api.response.callbackIds.success.clientEventId,
                        FollowupDelivery.Revoked,
                    )
                release.countDown()
                val settled = model.settled { it.followup == FollowupState.Revoked }
                assertEquals(FollowupState.Revoked, settled.followup)
                history.value = ConversationUiState()
                assertEquals(FollowupState.Revoked, model.currentEntry(request)?.followup)
                assertEquals(FollowupState.Revoked, model.observe(request).first()?.followup)
            } finally {
                release.countDown()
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
        val history = MutableStateFlow(ConversationUiState())
        withModel(initialState = ActionState.SUCCEEDED, history = history) { api, model, changes ->
            history.value =
                historyWithInput(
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
            api.response = browserInputResponse(fields = listOf(nameField, passwordField))
            val openedEditor = checkNotNull(model.openEditor().editor)
            val nameInput = checkNotNull(openedEditor.textInputs["name"])
            val secretInput = checkNotNull(openedEditor.textInputs["password"])
            nameInput.input.setTextAndPlaceCursorAtEnd("Ada")
            secretInput.input.setTextAndPlaceCursorAtEnd("s3cr3t")

            // Preflight drops password field while keeping unchanged name field intact.
            api.response = browserInputResponse(fields = listOf(nameField))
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
            api.response = browserInputResponse(fields = listOf(passwordField))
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
            api.response = browserInputResponse(fields = listOf(nameField))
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
}

private val nameField = browserInputField("name", FieldKind.TEXT, InputType.TEXT, label = "Name")
private val passwordField =
    browserInputField("password", FieldKind.PASSWORD, InputType.PASSWORD, label = "Password")

private fun BrowserUserActionFixture.jsonState(state: ActionState? = null): MockResponse {
    if (state != null) response = response.copy(state = state)
    return jsonResponse(Json.encodeToString(response))
}

private fun errorJson(code: String, message: String, status: Int) =
    jsonResponse("""{"error":{"code":"$code","message":"$message"}}""").setResponseCode(status)

private fun BrowserUserActionFixture.requestCount(suffix: String) = requests.count {
    it.path.orEmpty().endsWith(suffix)
}

private fun BrowserUserActionFixture.methodCount(method: String) = requests.count {
    it.method == method
}

private suspend fun BrowserUserActionModel.settledDefault(
    predicate: (BrowserActionEntry) -> Boolean,
) =
    checkNotNull(
        observe(browserInputRequest).first { it != null && it.operation == null && predicate(it) },
    )

private suspend fun BrowserUserActionModel.openEditor(): BrowserActionEntry {
    open(browserInputRequest)
    return settledDefault { it.editor?.form != null }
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
    val failed = settledDefault { it.problem == BrowserActionProblem.WriteFailed }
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
    assertTrue(settledDefault { it.editor == null }.canStart)
}

private fun BrowserUserActionModel.reactivate() {
    deactivate(browserInputRequest)
    activate(browserInputRequest)
}

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class BrowserUserActionModelFixture {
    protected val request = browserInputRequest
    private val password = browserInputField("password", FieldKind.PASSWORD, InputType.PASSWORD)

    protected suspend fun TestScope.withModel(
        initialState: ActionState = ActionState.PENDING,
        onAccepted: (String) -> Unit = {},
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        history: MutableStateFlow<ConversationUiState>? = null,
        test:
            suspend (
                BrowserUserActionFixture,
                BrowserUserActionModel,
                MutableSharedFlow<ChatChanges>,
            ) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var scopeJob: Job? = null
        try {
            BrowserUserActionFixture().use { api ->
                api.response = browserInputResponse(state = initialState, fields = listOf(password))
                val changes = MutableSharedFlow<ChatChanges>()
                val cards =
                    ConversationActionCards.forTesting(changes) { scope ->
                        ConversationActionCardStores(
                            browserUserActions =
                                BrowserUserActionModel(
                                    api.service,
                                    api.composer.service,
                                    onAccepted,
                                    onSessionFailure,
                                    scope,
                                    history,
                                ),
                        )
                    }
                scopeJob = checkNotNull(cards.viewModelScope.coroutineContext[Job])
                store.put("cards", cards)
                val model = checkNotNull(cards.browserUserActions)
                try {
                    model.activate(request)
                    model.settled { it.action != null }
                    test(api, model, changes)
                } finally {
                    store.clear()
                }
            }
        } finally {
            store.clear()
            scopeJob?.join()
            Dispatchers.resetMain()
        }
    }

    protected suspend fun BrowserUserActionModel.settled(test: (BrowserActionEntry) -> Boolean) =
        checkNotNull(observe(request).first { it != null && it.operation == null && test(it) })
}

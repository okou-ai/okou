package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import ai.okou.android.api.generated.BrowserUserActionResponseState as ActionState
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class BrowserUserActionModelTest : BrowserUserActionModelFixture() {
    @Test
    fun externalNavigationClosesTheEditorWhileItsSubmittedApplyFinishes() = runTest {
        withModel { api, model, _ ->
            val reply = CountDownLatch(1)
            api.apply = {
                check(reply.await(5, TimeUnit.SECONDS))
                api.response = api.response.copy(state = ActionState.SUCCEEDED)
                jsonResponse(kotlinx.serialization.json.Json.encodeToString(api.response))
            }
            try {
                model.open(request)
                model.settled { it.editor?.form != null }
                model.edit(request, "password", BrowserFieldEdit.Text("fixture input"))
                model.submit(request)
                model.observe(request).first { it?.operation == BrowserActionOperation.Applying }
                model.closeEditor(request)
                val hidden = model.observe(request).first()
                assertNull(hidden?.editor)
                assertEquals(BrowserActionOperation.Applying, hidden?.operation)
            } finally {
                reply.countDown()
            }
            model.settled { it.followup == FollowupState.Sent }
            assertEquals(1, api.requests.count { it.path.orEmpty().endsWith("/apply") })
        }
    }

    @Test
    fun websiteValidationPreservesEditsAcrossFreshPreflightAndSendsSeparateSuccessIds() = runTest {
        withModel { api, model, _ ->
            api.apply = {
                jsonResponse(
                        """{"error":{"code":"BROWSER_USER_ACTION_INVALID_VALUE","message":"Invalid"}}""",
                    )
                    .setResponseCode(409)
            }
            model.open(request)
            model.settled { it.editor?.form != null }
            model.edit(request, "password", BrowserFieldEdit.Text("fixture secret"))
            model.submit(request)
            val rejected = model.settled { it.editor?.problem == BrowserEditorProblem.InvalidValue }
            assertEquals(
                BrowserFieldEdit.Text("fixture secret"),
                rejected.editor?.form?.edits?.get("password"),
            )
            model.submit(request)
            model.preflight(request)
            model.settled { it.editor?.form != null && it.editor.problem == null }
            api.apply = {
                api.response = api.response.copy(state = ActionState.SUCCEEDED)
                jsonResponse(kotlinx.serialization.json.Json.encodeToString(api.response))
            }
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
            assertEquals(2, api.requests.count { it.path.orEmpty().endsWith("/apply") })
            assertEquals(2, api.requests.count { it.path.orEmpty().endsWith("/preflight") })
        }
    }

    @Test
    fun rejectedAppliesAllowAnotherAttempt() = runTest {
        withModel { api, model, _ ->
            for (status in listOf(429, 422, 413)) {
                api.apply = { MockResponse().setResponseCode(status) }
                model.open(request)
                model.settled { it.editor?.form != null }
                model.edit(request, "password", BrowserFieldEdit.Text("fixture input"))
                model.submit(request)

                val rejected = model.settled { true }
                assertEquals("HTTP $status", BrowserActionProblem.WriteFailed, rejected.problem)
                assertNull(rejected.editor)
                assertFalse(rejected.showsCheck)
                assertTrue(rejected.canStart)
            }
            assertEquals(3, api.requests.count { it.path.orEmpty().endsWith("/apply") })
        }
    }

    @Test
    fun connectionFailureKeepsActionsAvailable() = runTest {
        withModel { api, model, _ ->
            val preflight = api.preflight
            api.preflight = { preflight().setHeader("Connection", "close") }
            model.open(request)
            model.settled { it.editor?.form != null }
            model.edit(request, "password", BrowserFieldEdit.Text("fixture input"))
            api.composer.chats.server.shutdown()
            model.submit(request)

            val rejected = model.settled { true }
            assertEquals(BrowserActionProblem.WriteFailed, rejected.problem)
            assertFalse(rejected.showsCheck)
            assertTrue(rejected.canStart)
            assertTrue(api.requests.none { it.path.orEmpty().endsWith("/apply") })
        }
    }

    @Test
    fun lostApplyWipesDraftAndReconcilesServerApplyingState() = runTest {
        withModel { api, model, _ ->
            api.apply = {
                api.response = api.response.copy(state = ActionState.APPLYING)
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
            model.open(request)
            model.settled { it.editor?.form != null }
            model.edit(request, "password", BrowserFieldEdit.Text("fixture secret"))
            model.submit(request)
            val lost = model.settled { it.action?.state == ActionState.APPLYING }
            assertNull(lost.editor)
            assertTrue(lost.showsCheck)
            assertFalse(lost.canStart)
            model.open(request)
            model.submit(request)
            api.response = api.response.copy(state = ActionState.SUCCEEDED)
            model.check(request)
            val succeeded = model.settled { it.action?.state == ActionState.SUCCEEDED }
            assertTrue(succeeded.canContinue)
            api.composer.disconnectSend = true
            model.continueRequest(request)
            model.settled { it.followup == FollowupState.Sent }
            assertEquals(1, api.requests.count { it.path.orEmpty().endsWith("/apply") })
            assertEquals(
                setOf(api.response.callbackIds.success.clientEventId),
                api.composer.inputs.keys,
            )
        }
    }

    @Test
    fun lostCancellationReconcilesReadbackAndSendsItsContinuation() = runTest {
        withModel { api, model, _ ->
            api.cancel = {
                api.response = api.response.copy(state = ActionState.CANCELLED)
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
            model.cancel(request)
            model.settled { it.followup == FollowupState.Sent }
            assertEquals(1, api.requests.count { it.path.orEmpty().endsWith("/cancel") })
            assertEquals(
                setOf(api.response.callbackIds.cancellation.clientEventId),
                api.composer.inputs.keys,
            )
        }
    }

    @Test
    fun lostApplyStillPendingWipesSecretAndAllowsRetryWithoutReplayingApply() = runTest {
        withModel { api, model, _ ->
            api.apply = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            model.open(request)
            model.settled { it.editor?.form != null }
            model.edit(request, "password", BrowserFieldEdit.Text("fixture secret"))
            model.submit(request)
            val failed = model.settled { it.problem == BrowserActionProblem.WriteFailed }
            assertNull(failed.editor)
            assertTrue(failed.canStart)
            assertFalse(failed.showsCheck)
            model.open(request)
            val fresh = model.settled { it.editor?.form != null }
            assertTrue(fresh.editor!!.form!!.edits.isEmpty())
            assertEquals(1, api.requests.count { it.path.orEmpty().endsWith("/apply") })
        }
    }

    @Test
    fun realtimeIsScopedAndConfirmedCancelUsesOnlyItsOwnCallbackIds() = runTest {
        withModel { api, model, changes ->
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
            assertEquals(1, api.requests.count { it.path.orEmpty().endsWith("/cancel") })
        }
    }

    @Test
    fun mismatchedResponsesNeverOpenTheFormOrContinue() = runTest {
        withModel { api, model, _ ->
            api.response = api.response.copy(threadId = "55555555-5555-4555-8555-555555555555")
            model.open(request)
            model.settled { it.problem == BrowserActionProblem.Unavailable }
            model.continueRequest(request)
            assertTrue(api.composer.inputs.isEmpty())
            assertEquals(1, api.requests.count { it.method == "POST" })
        }
    }

    @Test
    fun failedReceiptReadBeforeFollowupKeepsContinueAndSendsOnlyAfterRetry() = runTest {
        withModel { api, model, _ ->
            val handler = api.composer.chats.commandResponse
            api.composer.chats.commandResponse = { call ->
                if (call.requestUrl?.encodedPath.orEmpty().endsWith("/status"))
                    MockResponse().setResponseCode(503)
                else handler(call)
            }

            model.cancel(request)
            val failed = model.settled { true }
            assertEquals(ActionState.CANCELLED, failed.action?.state)
            assertEquals(BrowserActionProblem.ReadFailed, failed.problem)
            assertEquals(FollowupState.Ready, failed.followup)
            assertTrue(failed.canContinue)
            assertFalse(failed.showsCheck)
            assertTrue(api.composer.requests.none { it.method == "POST" })

            api.composer.chats.commandResponse = handler
            model.continueRequest(request)
            val sent = model.settled { true }
            assertEquals(FollowupState.Sent, sent.followup)
            assertNull(sent.problem)
            assertEquals(1, api.requests.count { it.path.orEmpty().endsWith("/cancel") })
            val callback = api.response.callbackIds.cancellation
            val input = api.composer.inputs.getValue(callback.clientEventId)
            assertEquals(
                callback.chatThreadSortEventId,
                input.getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
            assertEquals(1, api.composer.requests.count { it.method == "POST" })
        }
    }

    @Test
    fun explicitReceiptCheckReportsFailureAndKeepsProofUntilTheOriginalSendIsFound() = runTest {
        val sessionFailures = mutableListOf<ApiFailure>()
        val accepted = mutableListOf<String>()
        withModel(
            initialState = ActionState.SUCCEEDED,
            onAccepted = { accepted += it },
            onSessionFailure = { sessionFailures += it },
        ) { api, model, _ ->
            val handler = api.composer.chats.commandResponse
            val status = AtomicInteger(404)
            api.composer.disconnectSend = true
            api.composer.chats.commandResponse = { call ->
                if (
                    call.requestUrl?.encodedPath.orEmpty().endsWith("/status") &&
                        api.composer.inputs.isNotEmpty()
                )
                    MockResponse().setResponseCode(status.get())
                else handler(call)
            }

            model.continueRequest(request)
            val uncertain = model.settled { true }
            assertNull(uncertain.problem)
            assertEquals(FollowupState.Unconfirmed, uncertain.followup)

            model.check(request)
            val failed = model.settled { true }
            assertEquals(BrowserActionProblem.ReadFailed, failed.problem)
            assertTrue(failed.showsCheck)
            assertFalse(failed.canContinue)
            assertEquals(FollowupState.Unconfirmed, failed.followup)
            assertTrue(sessionFailures.isEmpty())

            status.set(401)
            model.check(request)
            val sessionFailed = model.settled { true }
            assertNull(sessionFailed.problem)
            assertEquals(FollowupState.Unconfirmed, sessionFailed.followup)
            assertEquals(401, (sessionFailures.single() as ApiFailure.Http).status)

            api.composer.chats.commandResponse = handler
            model.check(request)
            val found = model.settled { true }
            assertEquals(FollowupState.Sent, found.followup)
            assertNull(found.problem)
            assertEquals(listOf(request.threadId), accepted)
            assertEquals(1, api.composer.requests.count { it.method == "POST" })
        }
    }

    @Test
    fun failedExplicitReceiptCheckStaysVisibleWhenRealtimeCheckAlsoFails() = runTest {
        withModel(initialState = ActionState.SUCCEEDED) { api, model, changes ->
            val handler = api.composer.chats.commandResponse
            api.composer.disconnectSend = true
            api.composer.chats.commandResponse = { call ->
                if (
                    call.requestUrl?.encodedPath.orEmpty().endsWith("/status") &&
                        api.composer.inputs.isNotEmpty()
                )
                    MockResponse().setResponseCode(503)
                else handler(call)
            }
            model.continueRequest(request)
            assertEquals(FollowupState.Unconfirmed, model.settled { true }.followup)

            val explicitReadStarted = CompletableDeferred<Unit>()
            val finishExplicitRead = CountDownLatch(1)
            val receiptReads = AtomicInteger()
            api.composer.chats.commandResponse = { call ->
                if (call.requestUrl?.encodedPath.orEmpty().endsWith("/status")) {
                    if (receiptReads.incrementAndGet() == 1) {
                        explicitReadStarted.complete(Unit)
                        check(finishExplicitRead.await(5, TimeUnit.SECONDS))
                    }
                    MockResponse().setResponseCode(503)
                } else handler(call)
            }

            model.check(request)
            try {
                explicitReadStarted.await()
                changes.emit(ChatChanges(browserUserActionThreads = setOf(request.threadId)))
                testScheduler.runCurrent()
            } finally {
                finishExplicitRead.countDown()
            }

            val failed = model.settled { receiptReads.get() == 2 }
            assertEquals(BrowserActionProblem.ReadFailed, failed.problem)
            assertTrue(failed.showsCheck)
            assertEquals(FollowupState.Unconfirmed, failed.followup)
            assertEquals(1, api.composer.requests.count { it.method == "POST" })
        }
    }

    @Test
    fun prerequisiteReadCanConfirmCallbackWithoutSendingAgain() = runTest {
        for (revoked in listOf(false, true)) {
            val accepted = mutableListOf<String>()
            val history = MutableStateFlow(ConversationUiState())
            withModel(
                initialState = ActionState.SUCCEEDED,
                onAccepted = { accepted += it },
                history = history,
            ) { api, model, _ ->
                api.response = api.response.copy(callbackDelivered = true)
                if (revoked) {
                    val id = api.response.callbackIds.success.clientEventId
                    api.beforeRead = {
                        history.value =
                            historyWithInput(request.threadId, id, FollowupDelivery.Sent)
                        api.composer.inputs[id] =
                            JsonObject(mapOf("threadId" to JsonPrimitive(request.threadId)))
                        api.composer.inputDisposition = "revoked"
                    }
                }
                model.continueRequest(request)
                assertEquals(
                    if (revoked) FollowupState.Revoked else FollowupState.Sent,
                    model.settled { true }.followup,
                )
                assertEquals(if (revoked) emptyList() else listOf(request.threadId), accepted)
                assertTrue(api.composer.requests.none { it.method == "POST" })
            }
        }
    }

    private suspend fun BrowserUserActionFixture.submitFromAnotherClient() {
        val ids = response.callbackIds.success
        ChatActionContinuation(composer.service)
            .sendOnce(
                request.threadId,
                ids.clientEventId,
                request.callbackPrompt,
                ids.chatThreadSortEventId,
            )
    }

    @Test
    fun recordedRevocationTakesPrecedenceOverTheBrowserDeliveryFlag() = runTest {
        checkFinalReceipt("revoked", FollowupState.Revoked)
    }

    @Test
    fun recordedRejectionTakesPrecedenceOverTheBrowserDeliveryFlag() = runTest {
        checkFinalReceipt("rejected", FollowupState.Rejected)
    }

    private suspend fun TestScope.checkFinalReceipt(
        disposition: String,
        expected: FollowupState,
    ) {
        val accepted = mutableListOf<String>()
        withModel(onAccepted = { accepted += it }) { api, model, _ ->
            api.submitFromAnotherClient()
            api.response =
                api.response.copy(state = ActionState.SUCCEEDED, callbackDelivered = true)
            model.deactivate(request)
            model.activate(request)
            assertEquals(FollowupState.Sent, model.settled { true }.followup)

            api.composer.inputDisposition = disposition
            model.deactivate(request)
            model.activate(request)
            val recorded = model.settled { true }
            assertEquals(expected, recorded.followup)
            assertFalse(recorded.canContinue)

            val handler = api.composer.chats.commandResponse
            api.composer.chats.commandResponse = { call ->
                if (call.requestUrl?.encodedPath.orEmpty().endsWith("/status"))
                    MockResponse().setResponseCode(503)
                else handler(call)
            }
            model.deactivate(request)
            model.activate(request)
            val refreshed = model.settled { true }
            assertEquals(expected, refreshed.followup)
            assertNull(refreshed.problem)
            assertFalse(refreshed.showsCheck)
            model.continueRequest(request)
            assertEquals(1, api.composer.requests.count { it.method == "POST" })
            assertTrue(accepted.isEmpty())
        }
    }

    @Test
    fun newReceiptAfterLocalRefusalUpdatesTheCardWithoutResending() = runTest {
        withModel(initialState = ActionState.SUCCEEDED) { api, model, _ ->
            api.composer.rejectSend = true
            model.continueRequest(request)
            assertEquals(FollowupState.Refused, model.settled { true }.followup)
            assertTrue(api.composer.inputs.isEmpty())
            model.deactivate(request)
            model.activate(request)
            assertFalse(model.settled { true }.canContinue)
            assertEquals(1, api.composer.requests.count { it.method == "POST" })

            // Another client submits the same input, which is then revoked.
            api.composer.rejectSend = false
            api.submitFromAnotherClient()
            api.composer.inputDisposition = "revoked"
            api.response = api.response.copy(callbackDelivered = true)
            model.deactivate(request)
            model.activate(request)
            val refreshed = model.settled { true }
            assertEquals(FollowupState.Revoked, refreshed.followup)
            assertFalse(refreshed.canContinue)
            assertEquals(2, api.composer.requests.count { it.method == "POST" })
        }
    }

    @Test
    fun priorCallbackProofPreventsAnotherFollowupOnReopen() = runTest {
        withModel { api, model, _ ->
            api.response =
                api.response.copy(state = ActionState.CANCELLED, callbackDelivered = true)
            model.deactivate(request)
            model.activate(request)
            model.settled { it.followup == FollowupState.Sent }
            model.continueRequest(request)
            assertTrue(api.composer.inputs.isEmpty())
        }
    }

    @Test
    fun callbackDeliveredProofNotifiesAcceptedAndNonInvalidConflictReconcilesState() = runTest {
        val accepted = mutableListOf<String>()
        withModel(
            initialState = ActionState.SUCCEEDED,
            onAccepted = { accepted += it },
        ) { api, model, _ ->
            val handler = api.composer.chats.commandResponse
            api.composer.disconnectSend = true
            api.composer.chats.commandResponse = { call ->
                if (
                    call.requestUrl?.encodedPath.orEmpty().endsWith("/status") &&
                        api.composer.inputs.isNotEmpty()
                )
                    MockResponse().setResponseCode(503)
                else handler(call)
            }
            model.continueRequest(request)
            assertEquals(FollowupState.Unconfirmed, model.settled { true }.followup)
            api.composer.inputs.clear()
            api.composer.chats.commandResponse = handler
            api.response =
                api.response.copy(state = ActionState.SUCCEEDED, callbackDelivered = true)
            model.check(request)
            model.settled { it.followup == FollowupState.Sent }
            assertEquals(listOf(request.threadId), accepted)
        }
        withModel { api, model, _ ->
            api.apply = {
                api.response = api.response.copy(state = ActionState.STALE)
                jsonResponse(
                        """{"error":{"code":"BROWSER_USER_ACTION_CONFLICT","message":"Claimed"}}""",
                    )
                    .setResponseCode(409)
            }
            model.open(request)
            model.settled { it.editor?.form != null }
            model.edit(request, "password", BrowserFieldEdit.Text("fixture secret"))
            model.submit(request)
            val reconciled = model.settled { it.action?.state == ActionState.STALE }
            assertNull(reconciled.editor)
            assertNull(reconciled.problem)
        }
        withModel(initialState = ActionState.SUCCEEDED) { api, model, _ ->
            api.readFailure = MockResponse().setResponseCode(503)
            model.continueRequest(request)
            val failed = model.settled { it.problem == BrowserActionProblem.ReadFailed }
            assertEquals(FollowupState.Ready, failed.followup)
            assertFalse(failed.showsCheck)
            assertTrue(failed.canContinue)
        }
    }

    @Test
    fun expiredAndBadRequestAndPreflightConflictSettleEntryStateCleanly() = runTest {
        withModel { api, model, _ ->
            api.apply = {
                jsonResponse(
                        """{"error":{"code":"BROWSER_USER_ACTION_EXPIRED","message":"Gone"}}""",
                    )
                    .setResponseCode(410)
            }
            model.open(request)
            model.settled { it.editor?.form != null }
            model.edit(request, "password", BrowserFieldEdit.Text("fixture secret"))
            model.submit(request)
            val expired = model.settled { it.problem == BrowserActionProblem.Expired }
            assertNull(expired.editor)
            assertEquals(FollowupState.Ready, expired.followup)
            model.deactivate(request)
            api.readFailure = MockResponse().setResponseCode(422)
            model.activate(request)
            val refreshed = model.settled { it.problem != null }
            assertEquals(BrowserActionProblem.Expired, refreshed.problem)
            assertFalse(refreshed.canStart)
            val posts = api.requests.count { it.method == "POST" }
            model.open(request)
            model.cancel(request)
            model.continueRequest(request)
            assertEquals(posts, api.requests.count { it.method == "POST" })
        }
        withModel { api, model, _ ->
            api.apply = {
                jsonResponse("""{"error":{"code":"BAD_REQUEST","message":"Bad"}}""")
                    .setResponseCode(400)
            }
            model.open(request)
            model.settled { it.editor?.form != null }
            model.edit(request, "password", BrowserFieldEdit.Text("fixture secret"))
            model.submit(request)
            val bad = model.settled { it.problem == BrowserActionProblem.WriteFailed }
            assertNull(bad.editor)
            assertFalse(bad.showsCheck)
            assertTrue(bad.canStart)
        }
        withModel { api, model, _ ->
            api.preflight = {
                api.response = api.response.copy(state = ActionState.STALE)
                jsonResponse(
                        """{"error":{"code":"BROWSER_USER_ACTION_CONFLICT","message":"Stale"}}""",
                    )
                    .setResponseCode(409)
            }
            model.open(request)
            val stale = model.settled { it.action?.state == ActionState.STALE }
            assertNull(stale.editor)
            assertNull(stale.problem)
        }
    }
}

internal class BrowserUserActionLifecycleTest : BrowserUserActionModelFixture() {
    @Test
    fun dismissCancelsPreflightPauseCancelsReadAndQueuedCheckKeepsExplicitFlag() = runTest {
        withModel { api, model, _ ->
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CountDownLatch(1)
            var call = 0
            api.preflight = {
                call++
                if (call == 1) {
                    firstEntered.complete(Unit)
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    jsonResponse("""{"error":{"code":"BAD","message":"Stale"}}""")
                        .setResponseCode(500)
                } else {
                    jsonResponse(kotlinx.serialization.json.Json.encodeToString(api.response))
                }
            }
            try {
                model.open(request)
                firstEntered.await()
                model.dismiss(request)
                val dismissed = model.settled { it.editor == null }
                assertTrue(dismissed.canStart)
                model.open(request)
                val reopened = model.settled { it.editor?.form != null }
                assertNull(reopened.editor?.problem)
                releaseFirst.countDown()
                assertNull(model.settled { it.editor?.form != null }.editor?.problem)
            } finally {
                releaseFirst.countDown()
            }
        }
        withModel(initialState = ActionState.SUCCEEDED) { api, model, changes ->
            val handler = api.composer.chats.commandResponse
            api.composer.disconnectSend = true
            api.composer.chats.commandResponse = { call ->
                if (
                    call.requestUrl?.encodedPath.orEmpty().endsWith("/status") &&
                        api.composer.inputs.isNotEmpty()
                )
                    MockResponse().setResponseCode(503)
                else handler(call)
            }
            model.continueRequest(request)
            assertEquals(FollowupState.Unconfirmed, model.settled { true }.followup)
            api.composer.inputs.clear()
            api.composer.chats.commandResponse = handler

            val readEntered = CompletableDeferred<Unit>()
            val releaseRead = CountDownLatch(1)
            var blocked = true
            api.beforeRead = {
                if (blocked) {
                    blocked = false
                    readEntered.complete(Unit)
                    releaseRead.await(5, TimeUnit.SECONDS)
                }
            }
            try {
                changes.emit(ChatChanges(browserUserActionThreads = setOf(request.threadId)))
                readEntered.await()
                model.check(request)
                releaseRead.countDown()
                assertTrue(model.settled { it.canContinue }.canContinue)
            } finally {
                releaseRead.countDown()
            }
        }
        withModel { api, model, changes ->
            val readEntered = CompletableDeferred<Unit>()
            val releaseRead = CountDownLatch(1)
            api.beforeRead = {
                readEntered.complete(Unit)
                releaseRead.await(5, TimeUnit.SECONDS)
            }
            try {
                changes.emit(ChatChanges(browserUserActionThreads = setOf(request.threadId)))
                readEntered.await()
                model.deactivate(request)
                val paused = checkNotNull(model.currentEntry(request))
                assertNull(paused.operation)
                assertTrue(paused.canStart)
            } finally {
                releaseRead.countDown()
            }
        }
    }

    @Test
    fun failedForegroundRefreshKeepsTheKnownBrowserRequest() = runTest {
        withModel { api, model, _ ->
            val action = checkNotNull(model.currentEntry(request)?.action)
            model.deactivate(request)
            api.readFailure = MockResponse().setResponseCode(422)
            model.activate(request)

            val refreshed = model.settled { it.problem == BrowserActionProblem.ReadFailed }
            assertEquals(action, refreshed.action)
            assertTrue(refreshed.canStart)
        }
    }

    @Test
    fun pendingLinkCanBeReplacedOnlyAfterItsLastPresentationCloses() = runTest {
        withModel { _, model, _ ->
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
    }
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

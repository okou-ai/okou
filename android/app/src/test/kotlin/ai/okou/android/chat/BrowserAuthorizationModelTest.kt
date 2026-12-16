package ai.okou.android.chat

import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.BrowserAuthorizationRequest
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.BrowserAuthorizationModel.ApprovalState
import ai.okou.android.chat.BrowserAuthorizationModel.Entry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class BrowserAuthorizationModelTest {
    private val thread = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val browserId = "11111111-1111-4111-8111-111111111111"

    @Test
    fun cancelsAnOffscreenReadImmediatelyAndRetriesApplySafelyAfterFailure() = runTest {
        val loading = ConversationWorkspaceRequest.Browser("visible-request", thread, null)
        val readStarted = CompletableDeferred<Unit>()
        val holdRead = CompletableDeferred<BrowserAuthorizationRequest>()
        var cancelled = false
        val blockingService =
            fakeService(
                read = {
                    readStarted.complete(Unit)
                    try {
                        holdRead.await()
                    } finally {
                        cancelled = true
                    }
                },
            )
        withModel(service = blockingService) { model ->
            model.activate(loading)
            runCurrent()
            readStarted.await()
            assertEquals(ApprovalState.Reading, model.state.value[loading]?.approval)
            model.deactivate(loading)
            runCurrent()
            assertEquals(true, cancelled)
            assertEquals(null, model.state.value[loading])
        }

        val uncertain = ConversationWorkspaceRequest.Browser("uncertain", thread, "Continue")
        val resynced = ConversationWorkspaceRequest.Browser("resynced", thread, "Continue")
        val resyncedId = "22222222-2222-4222-8222-222222222222"
        var allowWrites = 0
        var failRead = false
        var failAllow = true
        val authorized = mutableSetOf<String>()
        val sent = mutableListOf<String?>()
        val service =
            fakeService(
                read = { token ->
                    if (failRead) throw ApiFailure.Http(400, null, null, null)
                    val enabled = token in authorized
                    BrowserAuthorizationRequest(
                        id = if (token == resynced.token) resyncedId else browserId,
                        chatThreadId = thread,
                        expiresAt = "2026-12-08T01:00:00Z",
                        completedAt = if (enabled) "2026-12-08T00:00:00Z" else null,
                        cloudBrowserEnabled = enabled,
                    )
                },
                allow = { token ->
                    allowWrites++
                    if (failAllow) throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                    authorized += token
                },
            )
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request.clientEventId
                    return AcceptedInput(thread)
                }
            }
        val invalidations = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        withModel(service = service, composer = composer, invalidations = invalidations) { model ->
            model.activate(uncertain)
            runCurrent()
            model.allow(uncertain)
            advanceUntilIdle()
            assertEquals(ApprovalState.ApplyFailed, model.state.value[uncertain]?.approval)
            model.deactivate(uncertain)
            assertEquals(ApprovalState.ApplyFailed, model.state.value[uncertain]?.approval)

            // Retrying allow calls apply directly and sends the follow-up once on success.
            failAllow = false
            model.allow(uncertain)
            advanceUntilIdle()
            assertEquals(2, allowWrites)
            assertEquals(ApprovalState.Authorized, model.state.value[uncertain]?.approval)
            assertEquals(FollowupState.Sent, model.state.value[uncertain]?.followup)
            assertEquals(listOf(browserId), sent)

            // Failed resync read preserves ApplyFailed; successful resync confirming
            // completion offers Continue without auto-sending.
            failAllow = true
            model.activate(resynced)
            runCurrent()
            model.allow(resynced)
            advanceUntilIdle()
            assertEquals(ApprovalState.ApplyFailed, model.state.value[resynced]?.approval)

            failRead = true
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            advanceUntilIdle()
            assertEquals(ApprovalState.ApplyFailed, model.state.value[resynced]?.approval)
            assertEquals(false, model.state.value[resynced]?.reading)

            failRead = false
            authorized += resynced.token
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            advanceUntilIdle()
            assertEquals(3, allowWrites)
            assertEquals(ApprovalState.Authorized, model.state.value[resynced]?.approval)
            assertEquals(FollowupState.Idle, model.state.value[resynced]?.followup)
            assertEquals(listOf(browserId), sent)
        }
    }

    @Test
    fun failedFollowupRemainsRetryableWithSameIdempotentId() = runTest {
        val request = ConversationWorkspaceRequest.Browser("token", thread, "Continue")
        val sent = mutableListOf<SendRequestVariant1>()
        val invalidations = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        var failRead = false
        var failSend = true
        val service =
            fakeService(
                read = {
                    if (failRead) throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                    BrowserAuthorizationRequest(
                        id = browserId,
                        chatThreadId = thread,
                        expiresAt = "2026-12-08T01:00:00Z",
                        completedAt = "2026-12-08T00:00:00Z",
                        cloudBrowserEnabled = true,
                    )
                },
            )
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request
                    if (failSend) throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                    return AcceptedInput(thread)
                }
            }
        withModel(service = service, composer = composer, invalidations = invalidations) { model ->
            model.activate(request)
            runCurrent()
            assertEquals(
                Entry(ApprovalState.Authorized, browserId, FollowupState.Idle),
                model.state.value[request],
            )

            model.allow(request)
            advanceUntilIdle()
            assertEquals(
                Entry(ApprovalState.Authorized, browserId, FollowupState.Failed),
                model.state.value[request],
            )

            failRead = true
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            advanceUntilIdle()
            assertEquals(
                Entry(ApprovalState.Authorized, browserId, FollowupState.Failed),
                model.state.value[request],
            )

            failRead = false
            failSend = false
            model.allow(request)
            advanceUntilIdle()
            assertEquals(
                Entry(ApprovalState.Authorized, browserId, FollowupState.Sent),
                model.state.value[request],
            )
            assertEquals(listOf(browserId, browserId), sent.map { it.clientEventId })
            assertEquals(listOf(browserId, browserId), sent.map { it.chatThreadSortEventId })
        }
    }

    @Test
    fun unavailableRequestDoesNotResurrectOnResyncOrHistoryReceipt() = runTest {
        val request = ConversationWorkspaceRequest.Browser("token", thread, "Continue")
        val history = MutableStateFlow(ConversationUiState())
        val invalidations = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        var reads = 0
        val service =
            fakeService(
                read = {
                    reads++
                    throw ApiFailure.Http(404, null, null, null)
                },
            )
        withModel(service = service, invalidations = invalidations, history = history) { model ->
            model.activate(request)
            runCurrent()
            assertEquals(Entry(ApprovalState.Unavailable), model.state.value[request])

            check(invalidations.tryEmit(ChatChanges(resync = true)))
            advanceUntilIdle()
            assertEquals(1, reads)

            history.value = historyWithInput(thread, browserId, FollowupDelivery.Sent)
            assertEquals(ApprovalState.Unavailable, model.observe(request).first().approval)
        }
    }

    @Test
    fun observeReconcilesHistoryReceiptsAndPreservesFinalDisposition() = runTest {
        val authorizedWithPrompt =
            ConversationWorkspaceRequest.Browser("with-prompt", thread, "Continue")
        val unapproved = ConversationWorkspaceRequest.Browser("unapproved", thread, "Continue")
        val noPrompt = ConversationWorkspaceRequest.Browser("no-prompt", thread, null)
        val unapprovedId = "33333333-3333-4333-8333-333333333333"
        val history = MutableStateFlow(ConversationUiState())
        val service =
            fakeService(
                read = { token ->
                    val approved = token != "unapproved"
                    BrowserAuthorizationRequest(
                        id = if (token == "unapproved") unapprovedId else browserId,
                        chatThreadId = thread,
                        expiresAt = "2026-12-08T01:00:00Z",
                        completedAt = if (approved) "2026-12-08T00:00:00Z" else null,
                        cloudBrowserEnabled = approved,
                    )
                },
            )
        withModel(service = service, history = history) { model ->
            model.activate(authorizedWithPrompt)
            model.activate(unapproved)
            model.activate(noPrompt)
            runCurrent()

            history.value = historyWithInput(thread, browserId, FollowupDelivery.Sent)
            assertEquals(FollowupState.Sent, model.observe(authorizedWithPrompt).first().followup)
            assertEquals(ApprovalState.Ready, model.observe(unapproved).first().approval)
            assertEquals(FollowupState.Idle, model.observe(unapproved).first().followup)
            assertEquals(FollowupState.Idle, model.observe(noPrompt).first().followup)

            history.value = historyWithInput(thread, browserId, FollowupDelivery.Revoked)
            assertEquals(
                FollowupState.Revoked,
                model.observe(authorizedWithPrompt).first().followup,
            )
        }

        history.value = historyWithInput(thread, browserId, FollowupDelivery.Rejected)
        withModel(service = service, history = history) { model ->
            model.activate(authorizedWithPrompt)
            runCurrent()
            assertEquals(
                FollowupState.Rejected,
                model.observe(authorizedWithPrompt).first().followup,
            )
            history.value = historyWithInput(thread, browserId, FollowupDelivery.Sent)
            assertEquals(
                FollowupState.Rejected,
                model.observe(authorizedWithPrompt).first().followup,
            )
        }
    }

    @Test
    fun observeIsolatesSiblingBrowserUpdates() = runTest {
        val first = ConversationWorkspaceRequest.Browser("first", thread, null)
        val second = ConversationWorkspaceRequest.Browser("second", thread, null)
        val service =
            fakeService(
                read = { token ->
                    BrowserAuthorizationRequest(
                        id = "id-$token",
                        chatThreadId = thread,
                        expiresAt = "2026-12-08T01:00:00Z",
                        completedAt = null,
                        cloudBrowserEnabled = false,
                    )
                },
            )
        withModel(service = service) { model ->
            model.activate(first)
            runCurrent()
            val emissions = mutableListOf<Entry>()
            val job = launch { model.observe(first).collect { emissions += it } }
            runCurrent()
            assertEquals(1, emissions.size)

            model.activate(second)
            runCurrent()
            model.cancel(second)
            runCurrent()

            assertEquals(1, emissions.size)
            job.cancel()
        }
    }

    @Test
    fun settledHistoryReceiptSkipsResyncReadsAndSurvivesExpiredToken() = runTest {
        val settled = ConversationWorkspaceRequest.Browser("settled", thread, "Continue")
        val inFlight = ConversationWorkspaceRequest.Browser("in-flight", thread, "Continue")
        val inFlightId = "44444444-4444-4444-8444-444444444444"
        val history = MutableStateFlow(ConversationUiState())
        val invalidations = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        var settledReads = 0
        var failSettled = false
        var inFlightReads = 0
        val holdInFlightRead = CompletableDeferred<Unit>()
        val service =
            fakeService(
                read = { token ->
                    if (token == settled.token) {
                        settledReads++
                        if (failSettled) throw ApiFailure.Http(404, null, null, null)
                        BrowserAuthorizationRequest(
                            id = browserId,
                            chatThreadId = thread,
                            expiresAt = "2026-12-08T01:00:00Z",
                            completedAt = "2026-12-08T00:00:00Z",
                            cloudBrowserEnabled = true,
                        )
                    } else {
                        if (++inFlightReads == 1) {
                            BrowserAuthorizationRequest(
                                id = inFlightId,
                                chatThreadId = thread,
                                expiresAt = "2026-12-08T01:00:00Z",
                                completedAt = null,
                                cloudBrowserEnabled = false,
                            )
                        } else {
                            holdInFlightRead.await()
                            throw ApiFailure.Http(404, null, null, null)
                        }
                    }
                },
            )
        withModel(service = service, invalidations = invalidations, history = history) { model ->
            model.activate(settled)
            runCurrent()
            assertEquals(1, settledReads)

            history.value = historyWithInput(thread, browserId, FollowupDelivery.Sent)
            failSettled = true
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            advanceUntilIdle()
            model.deactivate(settled)
            model.activate(settled)
            advanceUntilIdle()
            assertEquals(1, settledReads)
            assertEquals(
                Entry(ApprovalState.Authorized, browserId, FollowupState.Sent),
                model.observe(settled).first(),
            )

            model.activate(inFlight)
            runCurrent()
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            runCurrent()
            assertEquals(2, inFlightReads)

            history.value = historyWithInput(thread, inFlightId, FollowupDelivery.Sent)
            holdInFlightRead.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                Entry(ApprovalState.Authorized, inFlightId, FollowupState.Sent),
                model.observe(inFlight).first(),
            )
        }
    }

    @Test
    fun failedFollowupWithRecordedReceiptPersistsRevocationAcrossHistorySwitch() = runTest {
        val request = ConversationWorkspaceRequest.Browser("revoked-followup", thread, "Continue")
        val history = MutableStateFlow(ConversationUiState())
        val sendGate = CompletableDeferred<Unit>()
        val service =
            fakeService(
                read = {
                    BrowserAuthorizationRequest(
                        id = browserId,
                        chatThreadId = thread,
                        expiresAt = "2026-12-08T01:00:00Z",
                        completedAt = "2026-12-08T00:00:00Z",
                        cloudBrowserEnabled = true,
                    )
                },
            )
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sendGate.await()
                    throw ApiFailure.Http(503, null, null, null)
                }
            }
        withModel(service = service, composer = composer, history = history) { model ->
            model.activate(request)
            runCurrent()
            model.allow(request)
            runCurrent()
            history.value = historyWithInput(thread, browserId, FollowupDelivery.Revoked)
            sendGate.complete(Unit)
            advanceUntilIdle()

            history.value = ConversationUiState()
            assertEquals(
                Entry(ApprovalState.Authorized, browserId, FollowupState.Revoked),
                model.state.value[request],
            )
            assertEquals(FollowupState.Revoked, model.observe(request).first().followup)
        }
    }

    @Test
    fun refreshFailurePreservesUsableStateWhileInitialReadFailureShowsReadFailed() = runTest {
        val request = ConversationWorkspaceRequest.Browser("refresh-token", thread, "Continue")
        val invalidations = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        var failRead = true
        var authorized = false
        var holdRead: CompletableDeferred<Unit>? = null
        val service =
            fakeService(
                read = {
                    holdRead?.await()
                    if (failRead) throw ApiFailure.Http(400, null, null, null)
                    BrowserAuthorizationRequest(
                        id = browserId,
                        chatThreadId = thread,
                        expiresAt = "2026-12-08T01:00:00Z",
                        completedAt = if (authorized) "2026-12-08T00:00:00Z" else null,
                        cloudBrowserEnabled = authorized,
                    )
                },
            )
        withModel(service = service, invalidations = invalidations) { model ->
            model.activate(request)
            advanceUntilIdle()
            assertEquals(
                Entry(ApprovalState.ReadFailed, browserId = null, reading = false),
                model.state.value[request],
            )

            failRead = false
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            advanceUntilIdle()
            assertEquals(
                Entry(ApprovalState.Ready, browserId, reading = false),
                model.state.value[request],
            )

            // Refresh in-flight keeps Ready visible with reading = true; refresh failure preserves
            // Ready.
            val refreshGate = CompletableDeferred<Unit>()
            holdRead = refreshGate
            failRead = true
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            runCurrent()
            assertEquals(
                Entry(ApprovalState.Ready, browserId, reading = true),
                model.state.value[request],
            )
            refreshGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                Entry(ApprovalState.Ready, browserId, reading = false),
                model.state.value[request],
            )

            // Refresh failure on Authorized (pending Continue) also preserves Authorized.
            holdRead = null
            failRead = false
            authorized = true
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            advanceUntilIdle()
            assertEquals(
                Entry(ApprovalState.Authorized, browserId, FollowupState.Idle, reading = false),
                model.state.value[request],
            )

            failRead = true
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            advanceUntilIdle()
            assertEquals(
                Entry(ApprovalState.Authorized, browserId, FollowupState.Idle, reading = false),
                model.state.value[request],
            )
        }
    }

    @Test
    fun cancelledReadFailureDoesNotClobberReactivatedRead() = runTest {
        val request = ConversationWorkspaceRequest.Browser("cancel-race", thread, "Continue")
        var calls = 0
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val service =
            fakeService(
                read = {
                    if (++calls == 1) {
                        firstStarted.complete(Unit)
                        withContext(NonCancellable) {
                            releaseFirst.await()
                            throw ApiFailure.Http(400, null, null, null)
                        }
                    } else {
                        secondStarted.complete(Unit)
                        releaseSecond.await()
                        BrowserAuthorizationRequest(
                            id = browserId,
                            chatThreadId = thread,
                            expiresAt = "2026-12-08T01:00:00Z",
                            completedAt = null,
                            cloudBrowserEnabled = false,
                        )
                    }
                },
            )
        withModel(service = service) { model ->
            model.activate(request)
            runCurrent()
            firstStarted.await()

            model.deactivate(request)
            runCurrent()
            assertEquals(null, model.state.value[request])

            model.activate(request)
            runCurrent()
            secondStarted.await()
            assertEquals(Entry(ApprovalState.Reading, reading = true), model.state.value[request])

            // Cancelled first read throws ApiFailure after second read starts; must be ignored.
            releaseFirst.complete(Unit)
            runCurrent()
            assertEquals(Entry(ApprovalState.Reading, reading = true), model.state.value[request])

            releaseSecond.complete(Unit)
            advanceUntilIdle()
            assertEquals(
                Entry(ApprovalState.Ready, browserId, reading = false),
                model.state.value[request],
            )
        }
    }

    private fun fakeService(
        read: suspend (String) -> BrowserAuthorizationRequest = {
            BrowserAuthorizationRequest(
                id = browserId,
                chatThreadId = thread,
                expiresAt = "2026-12-08T01:00:00Z",
                completedAt = null,
                cloudBrowserEnabled = false,
            )
        },
        allow: suspend (String) -> Unit = {},
    ): BrowserAuthorizationService =
        object : BrowserAuthorizationService {
            override suspend fun browserRequest(token: String) = read(token)

            override suspend fun allowBrowser(token: String) = allow(token)
        }

    private suspend fun TestScope.withModel(
        service: BrowserAuthorizationService,
        composer: ChatComposerService = TestChatComposerService(),
        onAccepted: (String) -> Unit = {},
        onFailure: (ApiFailure) -> Unit = { throw it },
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        block: suspend (BrowserAuthorizationModel) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val cards =
            ConversationActionCards.forTesting(invalidations) { scope ->
                ConversationActionCardStores(
                    browserAuthorizations =
                        BrowserAuthorizationModel(
                            service = service,
                            composer = composer,
                            onAccepted = onAccepted,
                            onFailure = onFailure,
                            scope = scope,
                            history = history,
                        ),
                )
            }
        store.put("cards", cards)
        val model = checkNotNull(cards.browserAuthorizations)
        try {
            block(model)
        } finally {
            val owner = cards.viewModelScope.coroutineContext[Job]
            store.clear()
            runCurrent()
            owner?.join()
            Dispatchers.resetMain()
        }
    }
}

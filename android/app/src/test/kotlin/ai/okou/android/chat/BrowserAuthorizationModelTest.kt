package ai.okou.android.chat

import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.BrowserAuthorizationRequest
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.BrowserAuthorizationModel.ApprovalState
import ai.okou.android.chat.BrowserAuthorizationModel.Entry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class BrowserAuthorizationModelTest {
    private val thread = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val browserId = "11111111-1111-4111-8111-111111111111"

    @Test
    fun prunesAnOffscreenReadWhenItSettlesAndReconcilesRetryApplyBeforeWriting() = runTest {
        val loading = ConversationWorkspaceRequest.Browser("visible-request", thread, null)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400))
            val api =
                ApiClient(
                    server.url("/"),
                    { "fixture-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
            api.use {
                withModel(service = WorkspaceConversationActionService(api)) { model ->
                    model.activate(loading)
                    model.deactivate(loading)
                    assertEquals(ApprovalState.Reading, model.state.value[loading]?.approval)
                    model.state.first { loading !in it }
                    assertEquals(1, server.requestCount)
                }
            }
        }

        val uncertain = ConversationWorkspaceRequest.Browser("uncertain", thread, "Continue")
        val resynced = ConversationWorkspaceRequest.Browser("resynced", thread, "Continue")
        val resyncedId = "22222222-2222-4222-8222-222222222222"
        var reads = 0
        var allowWrites = 0
        val written = mutableSetOf<String>()
        val authorized = mutableSetOf<String>()
        val sent = mutableListOf<String?>()
        val service =
            fakeService(
                read = { token ->
                    reads++
                    if (token in written && token !in authorized) {
                        throw ApiFailure.Http(400, null, null, null)
                    }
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
                    written += token
                    throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                },
            )
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(threadId: String, eventId: String) =
                    InputObservation(threadId, eventId, null)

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
            assertEquals(ApprovalState.RetryApply, model.state.value[uncertain]?.approval)
            model.deactivate(uncertain)
            assertEquals(ApprovalState.RetryApply, model.state.value[uncertain]?.approval)

            // Failed retry readback or resync keeps RetryApply instead of dropping to ReadFailed.
            model.allow(uncertain)
            advanceUntilIdle()
            assertEquals(ApprovalState.RetryApply, model.state.value[uncertain]?.approval)
            model.activate(uncertain)
            advanceUntilIdle()
            assertEquals(ApprovalState.RetryApply, model.state.value[uncertain]?.approval)
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            advanceUntilIdle()
            assertEquals(ApprovalState.RetryApply, model.state.value[uncertain]?.approval)
            assertEquals(1, allowWrites)

            authorized += uncertain.token
            model.allow(uncertain)
            advanceUntilIdle()
            assertEquals(1, allowWrites)
            assertEquals(ApprovalState.Authorized, model.state.value[uncertain]?.approval)
            assertEquals(FollowupState.Sent, model.state.value[uncertain]?.followup)
            assertEquals(listOf(browserId), sent)
            assertEquals(7, reads)

            // Realtime resync confirming RetryApply offers Continue without auto-sending.
            model.activate(resynced)
            runCurrent()
            model.allow(resynced)
            advanceUntilIdle()
            assertEquals(ApprovalState.RetryApply, model.state.value[resynced]?.approval)

            authorized += resynced.token
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            advanceUntilIdle()
            assertEquals(2, allowWrites)
            assertEquals(ApprovalState.Authorized, model.state.value[resynced]?.approval)
            assertEquals(FollowupState.Ready, model.state.value[resynced]?.followup)
            assertEquals(listOf(browserId), sent)
        }
    }

    @Test
    fun prerequisiteLostDuringFollowupRetryTransitionsToUnavailableAndIgnoresHistoryReceipts() =
        runTest {
            val request = ConversationWorkspaceRequest.Browser("token", thread, "Continue")
            val history = MutableStateFlow(ConversationUiState())
            var disabled = false
            var sends = 0
            val service =
                fakeService(
                    read = {
                        BrowserAuthorizationRequest(
                            id = browserId,
                            chatThreadId = thread,
                            expiresAt = "2026-12-08T01:00:00Z",
                            completedAt = "2026-12-08T00:00:00Z",
                            cloudBrowserEnabled = !disabled,
                        )
                    },
                )
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun observeInput(threadId: String, eventId: String) =
                        InputObservation(threadId, eventId, null)

                    override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                        sends++
                        disabled = true
                        throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                    }
                }
            withModel(service = service, composer = composer, history = history) { model ->
                model.activate(request)
                runCurrent()
                assertEquals(
                    Entry(ApprovalState.Authorized, browserId, FollowupState.Ready),
                    model.state.value[request],
                )

                model.allow(request)
                advanceUntilIdle()
                assertEquals(1, sends)
                assertEquals(ApprovalState.Unavailable, model.state.value[request]?.approval)
                assertEquals(FollowupState.Idle, model.state.value[request]?.followup)

                history.value = historyWithInput(thread, browserId, FollowupDelivery.Sent)
                assertEquals(ApprovalState.Unavailable, model.observe(request).first().approval)
            }
        }

    @Test
    fun targetUnavailableDuringFollowupClearsPendingFollowupAndDoesNotResurrectOnResync() =
        runTest {
            val request = ConversationWorkspaceRequest.Browser("token", thread, "Continue")
            val invalidations = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            var reads = 0
            var sends = 0
            val service =
                fakeService(
                    read = {
                        reads++
                        if (reads >= 3) throw ApiFailure.Http(404, null, null, null)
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
                    override suspend fun observeInput(threadId: String, eventId: String) =
                        InputObservation(threadId, eventId, null)

                    override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                        sends++
                        throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                    }
                }
            withModel(
                service = service,
                composer = composer,
                invalidations = invalidations,
            ) { model ->
                model.activate(request)
                runCurrent()
                model.allow(request)
                advanceUntilIdle()

                assertEquals(1, sends)
                assertEquals(3, reads)
                assertEquals(
                    Entry(ApprovalState.Unavailable, browserId, FollowupState.Idle),
                    model.state.value[request],
                )

                check(invalidations.tryEmit(ChatChanges(resync = true)))
                advanceUntilIdle()
                assertEquals(1, sends)
                assertEquals(3, reads)
                assertEquals(
                    Entry(ApprovalState.Unavailable, browserId, FollowupState.Idle),
                    model.state.value[request],
                )

                model.deactivate(request)
                model.activate(request)
                advanceUntilIdle()
                assertEquals(1, sends)
                assertEquals(3, reads)
                assertEquals(
                    Entry(ApprovalState.Unavailable, browserId, FollowupState.Idle),
                    model.state.value[request],
                )
            }
        }

    @Test
    fun externalApprovalContinuePreflightFailureReportsReadFailedWithoutSending() = runTest {
        val request = ConversationWorkspaceRequest.Browser("token", thread, "Continue")
        var failRead = false
        var allowWrites = 0
        var sendWrites = 0
        val service =
            fakeService(
                read = {
                    if (failRead) throw ApiFailure.Http(400, null, null, null)
                    BrowserAuthorizationRequest(
                        id = browserId,
                        chatThreadId = thread,
                        expiresAt = "2026-12-08T01:00:00Z",
                        completedAt = "2026-12-08T00:00:00Z",
                        cloudBrowserEnabled = true,
                    )
                },
                allow = { allowWrites++ },
            )
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(threadId: String, eventId: String) =
                    InputObservation(threadId, eventId, null)

                override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                    sendWrites++
                    error("Preflight failed before sending")
                }
            }
        withModel(service = service, composer = composer) { model ->
            model.activate(request)
            runCurrent()
            assertEquals(
                Entry(ApprovalState.Authorized, browserId, FollowupState.Ready),
                model.state.value[request],
            )

            failRead = true
            model.allow(request)
            runCurrent()
            assertEquals(ApprovalState.ReadFailed, model.state.value[request]?.approval)
            assertEquals(FollowupState.Ready, model.state.value[request]?.followup)
            assertEquals(0, allowWrites)
            assertEquals(0, sendWrites)
        }
    }

    @Test
    fun observeReconcilesHistoryReceiptsAndPreservesFinalDisposition() = runTest {
        val authorizedWithPrompt =
            ConversationWorkspaceRequest.Browser("with-prompt", thread, "Continue")
        val unapproved = ConversationWorkspaceRequest.Browser("unapproved", thread, "Continue")
        val noPrompt = ConversationWorkspaceRequest.Browser("no-prompt", thread, null)
        val history = MutableStateFlow(ConversationUiState())
        val service =
            fakeService(
                read = { token ->
                    val approved = token != "unapproved"
                    BrowserAuthorizationRequest(
                        id = browserId,
                        chatThreadId = thread,
                        expiresAt = "2026-12-08T01:00:00Z",
                        completedAt = if (approved) "2026-12-08T00:00:00Z" else null,
                        cloudBrowserEnabled = approved,
                    )
                },
            )
        val emptyComposer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(threadId: String, eventId: String) =
                    InputObservation(threadId, eventId, null)
            }
        withModel(service = service, composer = emptyComposer, history = history) { model ->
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

        history.value = ConversationUiState()
        val rejectedComposer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(threadId: String, eventId: String) =
                    InputObservation(threadId, eventId, TextDisposition.Rejected)
            }
        withModel(service = service, composer = rejectedComposer, history = history) { model ->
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

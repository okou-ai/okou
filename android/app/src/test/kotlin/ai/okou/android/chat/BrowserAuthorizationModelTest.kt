package ai.okou.android.chat

import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.chat.BrowserAuthorizationModel.ApprovalState.*
import ai.okou.android.chat.BrowserAuthorizationModel.Entry
import ai.okou.android.chat.FollowupState.*
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class BrowserAuthorizationModelTest {
    private val thread = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val browserId = "11111111-1111-4111-8111-111111111111"

    private fun gate() = CompletableDeferred<Unit>()

    private fun http(code: Int, retryAfter: Long? = null) =
        ApiFailure.Http(code, null, null, retryAfter)

    private fun req(token: String, prompt: String? = "Continue") =
        ConversationWorkspaceRequest.Browser(token, thread, prompt)

    private fun auth(id: String = browserId, enabled: Boolean) =
        BrowserAuthorizationRequest(
            id = id,
            chatThreadId = thread,
            expiresAt = "2026-12-08T01:00:00Z",
            completedAt = if (enabled) "2026-12-08T00:00:00Z" else null,
            cloudBrowserEnabled = enabled,
        )

    private fun authEntry(f: FollowupState = Idle, id: String = browserId) =
        Entry(Authorized, id, f)

    private fun readyEntry(reading: Boolean = false) = Entry(Ready, browserId, reading = reading)

    private inner class Env(
        val scope: TestScope,
        val model: BrowserAuthorizationModel,
        val invalidations: MutableSharedFlow<ChatChanges>,
        val history: MutableStateFlow<ConversationUiState>,
        val sent: List<SendRequestVariant1>,
    ) {
        fun entry(r: ConversationWorkspaceRequest.Browser) = model.state.value[r]

        suspend fun observed(r: ConversationWorkspaceRequest.Browser) = model.observe(r).first()

        fun setReceipt(d: FollowupDelivery = FollowupDelivery.Sent, id: String = browserId) {
            history.value = historyWithInput(thread, id, d)
        }

        fun activate(r: ConversationWorkspaceRequest.Browser, settle: Boolean = false) {
            model.activate(r)
            if (settle) scope.advanceUntilIdle() else scope.runCurrent()
        }

        fun deactivate(r: ConversationWorkspaceRequest.Browser) {
            model.deactivate(r)
            scope.runCurrent()
        }

        fun allow(r: ConversationWorkspaceRequest.Browser, settle: Boolean = true) {
            model.allow(r)
            if (settle) scope.advanceUntilIdle() else scope.runCurrent()
        }

        fun resync(settle: Boolean = true) {
            check(invalidations.tryEmit(ChatChanges(resync = true)))
            if (settle) scope.advanceUntilIdle() else scope.runCurrent()
        }

        fun release(g: CompletableDeferred<Unit>, settle: Boolean = false) {
            g.complete(Unit)
            if (settle) scope.advanceUntilIdle() else scope.runCurrent()
        }
    }

    private fun browserTest(
        read: suspend (String) -> BrowserAuthorizationRequest,
        allow: suspend (String) -> Unit = {},
        onSend: (suspend (SendRequestVariant1) -> Unit)? = null,
        history: MutableStateFlow<ConversationUiState> = MutableStateFlow(ConversationUiState()),
        block: suspend Env.() -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val invalidations = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val sent = mutableListOf<SendRequestVariant1>()
        val service =
            object : BrowserAuthorizationService {
                override suspend fun browserRequest(token: String) = read(token)

                override suspend fun allowBrowser(token: String) = allow(token)
            }
        val baseComposer = TestChatComposerService()
        val composer =
            object : ChatComposerService by baseComposer {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request
                    if (onSend == null) return baseComposer.sendInput(request)
                    onSend(request)
                    return AcceptedInput(thread)
                }
            }
        val store = ViewModelStore()
        val cards =
            ConversationActionCards.forTesting(invalidations) {
                ConversationActionCardStores(
                    browserAuthorizations =
                        BrowserAuthorizationModel(service, composer, {}, { throw it }, it, history),
                )
            }
        store.put("cards", cards)
        val model = checkNotNull(cards.browserAuthorizations)
        try {
            Env(this, model, invalidations, history, sent).block()
            if (onSend == null) assertTrue("Unexpected sendInput: $sent", sent.isEmpty())
        } finally {
            val owner = cards.viewModelScope.coroutineContext[Job]
            store.clear()
            runCurrent()
            if (owner != null) owner.join()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun cancelsAnOffscreenReadImmediatelyAndRetriesApplySafelyAfterFailure() {
        val loading = req("visible-request", null)
        val readStarted = gate()
        val holdRead = CompletableDeferred<BrowserAuthorizationRequest>()
        var cancelled = false
        browserTest(
            read = {
                readStarted.complete(Unit)
                try {
                    holdRead.await()
                } finally {
                    cancelled = true
                }
            },
        ) {
            activate(loading)
            readStarted.await()
            assertEquals(Reading, entry(loading)?.approval)
            deactivate(loading)
            assertEquals(true, cancelled)
            assertEquals(null, entry(loading))
        }

        val uncertain = req("uncertain")
        val resynced = req("resynced")
        val resyncedId = "22222222-2222-4222-8222-222222222222"
        var allowWrites = 0
        var failRead = false
        var failAllow = true
        val authorized = mutableSetOf<String>()
        browserTest(
            read = { token ->
                if (failRead) throw http(400)
                auth(if (token == resynced.token) resyncedId else browserId, token in authorized)
            },
            allow = { token ->
                allowWrites++
                if (failAllow) throw http(503, 0)
                authorized += token
            },
            onSend = {},
        ) {
            activate(uncertain)
            allow(uncertain)
            assertEquals(ApplyFailed, entry(uncertain)?.approval)
            model.deactivate(uncertain)
            assertEquals(ApplyFailed, entry(uncertain)?.approval)

            // Retrying allow calls apply directly and sends the follow-up once on success.
            failAllow = false
            allow(uncertain)
            assertEquals(2, allowWrites)
            assertEquals(Authorized, entry(uncertain)?.approval)
            assertEquals(Sent, entry(uncertain)?.followup)
            assertEquals(listOf(browserId), sent.map { it.clientEventId })

            // Failed resync read preserves ApplyFailed; successful resync confirming
            // completion offers Continue without auto-sending.
            failAllow = true
            activate(resynced)
            allow(resynced)
            assertEquals(ApplyFailed, entry(resynced)?.approval)
            failRead = true
            resync()
            assertEquals(ApplyFailed, entry(resynced)?.approval)
            assertEquals(false, entry(resynced)?.reading)
            failRead = false
            authorized += resynced.token
            resync()
            assertEquals(3, allowWrites)
            assertEquals(Authorized, entry(resynced)?.approval)
            assertEquals(Idle, entry(resynced)?.followup)
            assertEquals(listOf(browserId), sent.map { it.clientEventId })
        }
    }

    @Test
    fun failedFollowupRemainsRetryableWithSameIdempotentId() {
        val request = req("token")
        var failRead = false
        var failSend = true
        browserTest(
            read = { if (failRead) throw http(503, 0) else auth(enabled = true) },
            onSend = { if (failSend) throw http(503, 0) },
        ) {
            activate(request)
            assertEquals(authEntry(), entry(request))
            allow(request)
            assertEquals(authEntry(Failed), entry(request))
            failRead = true
            resync()
            assertEquals(authEntry(Failed), entry(request))
            failRead = false
            failSend = false
            allow(request)
            assertEquals(authEntry(Sent), entry(request))
            assertEquals(listOf(browserId, browserId), sent.map { it.clientEventId })
            assertEquals(listOf(browserId, browserId), sent.map { it.chatThreadSortEventId })
        }
    }

    @Test
    fun unavailableRequestDoesNotResurrectOnResyncOrHistoryReceipt() {
        val request = req("token")
        var reads = 0
        browserTest(
            read = {
                reads++
                throw http(404)
            },
        ) {
            activate(request)
            assertEquals(Entry(Unavailable), entry(request))
            resync()
            assertEquals(1, reads)
            setReceipt()
            assertEquals(Unavailable, observed(request).approval)
        }
    }

    @Test
    fun observeReconcilesHistoryReceiptsAndPreservesFinalDisposition() {
        val withPrompt = req("with-prompt")
        val unapproved = req("unapproved")
        val noPrompt = req("no-prompt", null)
        val unapprovedId = "33333333-3333-4333-8333-333333333333"
        val read: suspend (String) -> BrowserAuthorizationRequest = { token ->
            val approved = token != "unapproved"
            auth(if (approved) browserId else unapprovedId, approved)
        }
        browserTest(read) {
            model.activate(withPrompt)
            model.activate(unapproved)
            activate(noPrompt)
            setReceipt()
            assertEquals(Sent, observed(withPrompt).followup)
            assertEquals(Ready, observed(unapproved).approval)
            assertEquals(Idle, observed(unapproved).followup)
            assertEquals(Idle, observed(noPrompt).followup)
            setReceipt(FollowupDelivery.Revoked)
            assertEquals(Revoked, observed(withPrompt).followup)
        }
        browserTest(
            read,
            history =
                MutableStateFlow(historyWithInput(thread, browserId, FollowupDelivery.Rejected)),
        ) {
            activate(withPrompt)
            assertEquals(Rejected, observed(withPrompt).followup)
            setReceipt()
            assertEquals(Rejected, observed(withPrompt).followup)
        }
    }

    @Test
    fun settledHistoryReceiptSkipsResyncReadsAndSurvivesExpiredToken() {
        val settled = req("settled")
        val inFlight = req("in-flight")
        val inFlightId = "44444444-4444-4444-8444-444444444444"
        var settledReads = 0
        var failSettled = false
        var inFlightReads = 0
        val holdInFlightRead = gate()
        browserTest(
            read = { token ->
                if (token == settled.token) {
                    settledReads++
                    if (failSettled) throw http(404)
                    auth(enabled = true)
                } else if (++inFlightReads == 1) {
                    auth(inFlightId, enabled = false)
                } else {
                    holdInFlightRead.await()
                    throw http(404)
                }
            },
        ) {
            activate(settled)
            assertEquals(1, settledReads)
            setReceipt()
            failSettled = true
            resync()
            model.deactivate(settled)
            activate(settled, settle = true)
            assertEquals(1, settledReads)
            assertEquals(authEntry(Sent), observed(settled))

            activate(inFlight)
            resync(settle = false)
            assertEquals(2, inFlightReads)
            setReceipt(id = inFlightId)
            release(holdInFlightRead, settle = true)
            assertEquals(authEntry(Sent, inFlightId), observed(inFlight))
        }
    }

    @Test
    fun failedFollowupWithRecordedReceiptPersistsRevocationAcrossHistorySwitch() {
        val request = req("revoked-followup")
        val sendGate = gate()
        browserTest(
            read = { auth(enabled = true) },
            onSend = {
                sendGate.await()
                throw http(503)
            },
        ) {
            activate(request)
            allow(request, settle = false)
            setReceipt(FollowupDelivery.Revoked)
            release(sendGate, settle = true)
            history.value = ConversationUiState()
            assertEquals(authEntry(Revoked), entry(request))
            assertEquals(Revoked, observed(request).followup)
        }
    }

    @Test
    fun refreshFailurePreservesUsableStateWhileInitialReadFailureShowsReadFailed() {
        val request = req("refresh-token")
        var failRead = true
        var authorized = false
        var holdRead: CompletableDeferred<Unit>? = null
        browserTest(
            read = {
                val gate = holdRead
                if (gate != null) gate.await()
                if (failRead) throw http(400)
                auth(enabled = authorized)
            },
        ) {
            activate(request, settle = true)
            assertEquals(Entry(ReadFailed, reading = false), entry(request))
            failRead = false
            resync()
            assertEquals(readyEntry(), entry(request))

            // Refresh in-flight keeps Ready visible with reading = true; refresh failure preserves
            // Ready.
            val refreshGate = gate()
            holdRead = refreshGate
            failRead = true
            resync(settle = false)
            assertEquals(readyEntry(reading = true), entry(request))
            release(refreshGate, settle = true)
            assertEquals(readyEntry(), entry(request))

            // Refresh failure on Authorized (pending Continue) also preserves Authorized.
            holdRead = null
            failRead = false
            authorized = true
            resync()
            assertEquals(authEntry(), entry(request))
            failRead = true
            resync()
            assertEquals(authEntry(), entry(request))
        }
    }

    @Test
    fun cancelledReadFailureDoesNotClobberReactivatedRead() {
        val request = req("cancel-race")
        var calls = 0
        val firstStarted = gate()
        val releaseFirst = gate()
        val secondStarted = gate()
        val releaseSecond = gate()
        browserTest(
            read = {
                if (++calls == 1) {
                    firstStarted.complete(Unit)
                    withContext(NonCancellable) {
                        releaseFirst.await()
                        throw http(400)
                    }
                } else {
                    secondStarted.complete(Unit)
                    releaseSecond.await()
                    auth(enabled = false)
                }
            },
        ) {
            activate(request)
            firstStarted.await()
            deactivate(request)
            assertEquals(null, entry(request))

            activate(request)
            secondStarted.await()
            val reading = Entry(Reading, reading = true)
            assertEquals(reading, entry(request))
            // Cancelled first read throws ApiFailure after second read starts; must be ignored.
            release(releaseFirst)
            assertEquals(reading, entry(request))
            release(releaseSecond, settle = true)
            assertEquals(readyEntry(), entry(request))
        }
    }
}

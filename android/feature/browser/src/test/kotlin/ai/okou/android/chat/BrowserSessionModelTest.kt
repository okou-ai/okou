package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.BrowserAuthorizationModel.ApprovalState.*
import ai.okou.android.chat.BrowserAuthorizationModel.Entry as AuthEntry
import ai.okou.android.chat.FollowupState.*
import ai.okou.android.requireRequest
import ai.okou.android.withMockApiTransport
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserSessionModelTest {
    private val otherThread = "55555555-5555-4555-8555-555555555555"

    private class BlockingDispatch(
        val entered: CompletableDeferred<Unit>,
        val release: CountDownLatch,
        val reads: AtomicInteger,
        val dispatcher: Dispatcher,
    )

    private fun blockingDispatcher(
        holdAttempt: Int = 1,
        response: (Int) -> MockResponse,
    ): BlockingDispatch {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val attempt = reads.incrementAndGet()
                    if (attempt == holdAttempt) {
                        entered.complete(Unit)
                        assertTrue(release.await(10, TimeUnit.SECONDS))
                    }
                    return response(attempt)
                }
            }
        return BlockingDispatch(entered, release, reads, dispatcher)
    }

    private fun sessionResponse(body: String = browserSessionWire()) = MockResponse().setBody(body)

    private fun MockWebServer.enqueueSession(body: String = browserSessionWire()) =
        enqueue(sessionResponse(body))

    private suspend fun BrowserSessionModel.awaitEntry(
        threadId: String = BROWSER_TEST_THREAD,
        predicate: (BrowserSessionModel.Entry) -> Boolean,
    ) {
        state.first { it[threadId]?.let(predicate) == true }
    }

    private suspend fun withService(
        dispatcher: Dispatcher? = null,
        block: suspend (MockWebServer, BrowserSessionService) -> Unit,
    ) =
        withMockApiTransport(
            tokens = { "token" },
            version = "0.1.0",
            dispatcher = dispatcher,
        ) { server, transport ->
            block(server, CanonicalBrowserSessionService(transport))
        }

    private fun withModelServer(
        dispatcher: Dispatcher? = null,
        changes: Flow<ChatChanges> = emptyFlow(),
        onSessionFailure: (ApiFailure) -> Unit = { fail("Unexpected session failure") },
        onFinally: () -> Unit = {},
        block: suspend TestScope.(MockWebServer, BrowserSessionModel, () -> Unit) -> Unit,
    ) = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)
        val ownerJob = SupervisorJob()
        val ownerScope = CoroutineScope(ownerJob + mainDispatcher)
        try {
            withService(dispatcher) { server, service ->
                val model = BrowserSessionModel(service, onSessionFailure, ownerScope)
                ownerScope.launch { changes.collect(model::onChatChanges) }
                try {
                    block(server, model, ownerJob::cancel)
                } finally {
                    try {
                        onFinally()
                    } finally {
                        ownerJob.cancel()
                    }
                }
            }
        } finally {
            try {
                onFinally()
            } finally {
                try {
                    ownerJob.cancel()
                    runCurrent()
                    ownerJob.join()
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }
    }

    @Test
    fun summariesFollowMountedConversationsAndRetainForegroundHandoffContent() =
        withModelServer { server, model, _ ->
            server.enqueueSession()
            server.enqueueSession(
                browserSessionWire(threadId = otherThread, name = "Other browser"),
            )
            server.enqueueSession(
                browserSessionWire(threadId = otherThread, name = "Refreshed browser"),
            )
            model.activate(BROWSER_TEST_THREAD)
            model.awaitEntry { it.summary != null }
            model.activate(otherThread)
            model.awaitEntry(otherThread) { it.summary != null }
            assertEquals("Research browser", model.state.value[BROWSER_TEST_THREAD]?.summary?.name)
            model.deactivate(BROWSER_TEST_THREAD)
            model.deactivate(otherThread)
            model.activate(otherThread)
            assertEquals(setOf(otherThread), model.state.value.keys)
            assertEquals("Other browser", model.state.value[otherThread]?.summary?.name)
            model.awaitEntry(otherThread) { it.summary?.name == "Refreshed browser" }
        }

    @Test
    fun hiddenOrRetiredReadsCannotOverwriteTheNextForegroundResult() {
        val held = blockingDispatcher { attempt ->
            sessionResponse(browserSessionWire(name = if (attempt == 1) "Obsolete" else "Fresh"))
        }
        withModelServer(dispatcher = held.dispatcher, onFinally = held.release::countDown) {
            _,
            model,
            retire ->
            model.activate(BROWSER_TEST_THREAD)
            held.entered.await()
            model.deactivate(BROWSER_TEST_THREAD)
            model.activate(BROWSER_TEST_THREAD)
            model.awaitEntry { it.summary?.name == "Fresh" }
            held.release.countDown()
            retire()
            runCurrent()
            assertEquals("Fresh", model.state.value[BROWSER_TEST_THREAD]?.summary?.name)
        }
    }

    @Test
    fun summaryReadsOmitViewerAcquisitionAndMapCanonicalStates() = runTest {
        withService { server, service ->
            server.enqueueSession()
            assertEquals(BrowserSessionStatus.Live, service.read(BROWSER_TEST_THREAD).status)
            val request = server.requireRequest()
            assertEquals("GET", request.method)
            assertEquals("/api/chat-threads/$BROWSER_TEST_THREAD/browser", request.path)
            assertEquals("Bearer token", request.getHeader("Authorization"))
            assertEquals(0L, request.bodySize)
            server.enqueueSession(
                browserSessionWire(
                    active = false,
                    screenshotUrl = "https://storage.example/stopped.png",
                ),
            )
            assertEquals(
                BrowserSessionSummary(
                    BrowserSessionStatus.Stopped,
                    "Research browser",
                    "https://storage.example/stopped.png",
                ),
                service.read(BROWSER_TEST_THREAD),
            )
            server.enqueue(httpStatusResponse(404))
            assertEquals(
                BrowserSessionSummary(BrowserSessionStatus.Stopped),
                service.read(BROWSER_TEST_THREAD),
            )
            server.enqueue(
                httpStatusResponse(403)
                    .setBody(
                        """{"error":{"code":"BROWSER_AUTHORIZATION_REQUIRED","message":"Enable browser"}}""",
                    ),
            )
            assertEquals(
                BrowserSessionStatus.AuthorizationRequired,
                service.read(BROWSER_TEST_THREAD).status,
            )
            server.enqueue(
                httpStatusResponse(403)
                    .setBody("""{"error":{"code":"FORBIDDEN","message":"No access"}}"""),
            )
            try {
                service.read(BROWSER_TEST_THREAD)
                fail("Generic forbidden must remain a read failure")
            } catch (error: ApiFailure.Http) {
                assertEquals("FORBIDDEN", error.code)
            }
        }
    }

    @Test
    fun mountedDuplicatesShareReadsAndRetainInvalidationDuringAnInflightRead() {
        val changes = MutableSharedFlow<ChatChanges>()
        val held = blockingDispatcher { attempt ->
            sessionResponse(browserSessionWire(name = if (attempt == 1) "Old" else "Latest"))
        }
        withModelServer(
            dispatcher = held.dispatcher,
            changes = changes,
            onFinally = held.release::countDown,
        ) { _, model, _ ->
            model.activate(BROWSER_TEST_THREAD)
            model.activate(BROWSER_TEST_THREAD)
            held.entered.await()
            changes.emit(ChatChanges(browserSessionThreads = setOf(BROWSER_TEST_THREAD)))
            changes.emit(ChatChanges(resync = true))
            held.release.countDown()
            model.awaitEntry { it.summary?.name == "Latest" && !it.reading }
            assertEquals(2, held.reads.get())
            model.deactivate(BROWSER_TEST_THREAD)
            changes.emit(ChatChanges(browserSessionThreads = setOf(otherThread)))
            runCurrent()
            assertEquals("Latest", model.state.value[BROWSER_TEST_THREAD]?.summary?.name)
            assertEquals(2, held.reads.get())
            model.deactivate(BROWSER_TEST_THREAD)
            model.activate(BROWSER_TEST_THREAD)
            runCurrent()
            model.awaitEntry { !it.reading }
            assertEquals(3, held.reads.get())
        }
    }

    @Test
    fun failedRefreshRetainsSummaryAndForegroundEntryRecovers() {
        val changes = MutableSharedFlow<ChatChanges>()
        withModelServer(changes = changes) { server, model, _ ->
            server.enqueueSession()
            server.enqueue(httpStatusResponse(400))
            server.enqueueSession(browserSessionWire(active = false))
            model.activate(BROWSER_TEST_THREAD)
            model.awaitEntry { it.summary != null }
            changes.emit(ChatChanges(resync = true))
            model.awaitEntry { it.failed }
            assertEquals(
                BrowserSessionStatus.Live,
                model.state.value[BROWSER_TEST_THREAD]?.summary?.status,
            )
            model.deactivate(BROWSER_TEST_THREAD)
            model.activate(BROWSER_TEST_THREAD)
            model.awaitEntry { it.summary?.status == BrowserSessionStatus.Stopped }
            assertFalse(model.state.value[BROWSER_TEST_THREAD]!!.failed)
        }
    }

    @Test
    fun workspaceSessionFailureClearsSummaryAndStopsPendingInvalidations() {
        val changes = MutableSharedFlow<ChatChanges>()
        val failures = mutableListOf<ApiFailure>()
        val held =
            blockingDispatcher(holdAttempt = 2) { attempt ->
                if (attempt == 2) {
                    httpStatusResponse(401)
                        .setBody("""{"error":{"code":"UNAUTHORIZED","message":"Expired"}}""")
                } else sessionResponse()
            }
        withModelServer(
            dispatcher = held.dispatcher,
            changes = changes,
            onSessionFailure = { failures.add(it) },
            onFinally = held.release::countDown,
        ) { _, model, _ ->
            model.activate(BROWSER_TEST_THREAD)
            model.awaitEntry { it.summary != null }
            changes.emit(ChatChanges(browserSessionThreads = setOf(BROWSER_TEST_THREAD)))
            held.entered.await()
            changes.emit(ChatChanges(resync = true))
            held.release.countDown()
            model.awaitEntry { it.failed }
            runCurrent()
            assertNull(model.state.value[BROWSER_TEST_THREAD]?.summary)
            assertEquals(1, failures.size)
            assertTrue(
                failures[0] is ApiFailure.Http && (failures[0] as ApiFailure.Http).status == 401,
            )
            assertEquals(2, held.reads.get())
        }
    }

    @Test
    fun observeIsolatesSiblingThreadUpdates() {
        val changes = MutableSharedFlow<ChatChanges>()
        withModelServer(changes = changes) { server, model, _ ->
            server.enqueueSession(browserSessionWire(name = "First browser"))
            server.enqueueSession(
                browserSessionWire(threadId = otherThread, name = "Other browser"),
            )
            server.enqueueSession(
                browserSessionWire(threadId = otherThread, name = "Updated other"),
            )
            model.activate(BROWSER_TEST_THREAD)
            model.awaitEntry { it.summary?.name == "First browser" }
            val emissions = mutableListOf<BrowserSessionModel.Entry>()
            val collector = launch {
                model.observe(BROWSER_TEST_THREAD).collect { emissions += it }
            }
            runCurrent()
            assertEquals(1, emissions.size)

            model.activate(otherThread)
            model.awaitEntry(otherThread) { it.summary?.name == "Other browser" }
            changes.emit(ChatChanges(browserSessionThreads = setOf(otherThread)))
            model.awaitEntry(otherThread) { it.summary?.name == "Updated other" }
            runCurrent()

            assertEquals(1, emissions.size)
            collector.cancel()
        }
    }

    @Test
    fun nonAuthorization403ClearsSummaryAndStopsPendingInvalidationsWithoutSessionFailure() {
        val changes = MutableSharedFlow<ChatChanges>()
        val failures = mutableListOf<ApiFailure>()
        val held =
            blockingDispatcher(holdAttempt = 2) { attempt ->
                if (attempt == 2) {
                    httpStatusResponse(403)
                        .setBody("""{"error":{"code":"ACCESS_DENIED","message":"Forbidden"}}""")
                } else sessionResponse()
            }
        withModelServer(
            dispatcher = held.dispatcher,
            changes = changes,
            onSessionFailure = { failures.add(it) },
            onFinally = held.release::countDown,
        ) { _, model, _ ->
            model.activate(BROWSER_TEST_THREAD)
            model.awaitEntry { it.summary != null }
            changes.emit(ChatChanges(browserSessionThreads = setOf(BROWSER_TEST_THREAD)))
            held.entered.await()
            changes.emit(ChatChanges(resync = true))
            held.release.countDown()
            model.awaitEntry { it.failed }
            runCurrent()
            assertNull(model.state.value[BROWSER_TEST_THREAD]?.summary)
            assertTrue(failures.isEmpty())
            assertEquals(2, held.reads.get())
        }
    }

    private val targetThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val browserId = "11111111-1111-4111-8111-111111111111"

    private fun gate() = CompletableDeferred<Unit>()

    private fun http(code: Int, retryAfter: Long? = null) =
        ApiFailure.Http(code, null, null, retryAfter)

    private fun req(token: String, prompt: String? = "Continue") =
        BrowserAuthorizationTarget(token, targetThreadId, prompt)

    private fun auth(id: String = browserId, enabled: Boolean) =
        BrowserAuthorizationSnapshot(
            id = id,
            chatThreadId = targetThreadId,
            expiresAt = "2026-12-08T01:00:00Z",
            completedAt = if (enabled) "2026-12-08T00:00:00Z" else null,
            cloudBrowserEnabled = enabled,
        )

    private fun authEntry(f: FollowupState = Idle, id: String = browserId) =
        AuthEntry(Authorized, id, f)

    private fun readyEntry(reading: Boolean = false) =
        AuthEntry(Ready, browserId, reading = reading)

    private inner class AuthEnv(
        val scope: TestScope,
        val model: BrowserAuthorizationModel,
        val invalidations: MutableSharedFlow<ChatChanges>,
        val continuation: FakeBrowserContinuation,
    ) {
        val sent: List<RecordedContinuationSend>
            get() = continuation.sends

        fun entry(r: BrowserAuthorizationTarget) = model.state.value[r]

        suspend fun observed(r: BrowserAuthorizationTarget) = model.observe(r).first()

        fun setReceipt(d: FollowupDelivery = FollowupDelivery.Sent, id: String = browserId) {
            continuation.setReceipt(targetThreadId, id, d)
        }

        fun activate(r: BrowserAuthorizationTarget, settle: Boolean = false) {
            model.activate(r)
            if (settle) scope.advanceUntilIdle() else scope.runCurrent()
        }

        fun deactivate(r: BrowserAuthorizationTarget) {
            model.deactivate(r)
            scope.runCurrent()
        }

        fun allow(r: BrowserAuthorizationTarget, settle: Boolean = true) {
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
        read: suspend (String) -> BrowserAuthorizationSnapshot,
        allow: suspend (String) -> Unit = {},
        onSend: (suspend (RecordedContinuationSend) -> Unit)? = null,
        initialReceipts: Map<Pair<String, String>, FollowupDelivery> = emptyMap(),
        block: suspend AuthEnv.() -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val invalidations = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val service =
            object : BrowserAuthorizationService {
                override suspend fun browserRequest(token: String) = read(token)

                override suspend fun allowBrowser(token: String) = allow(token)
            }
        val continuation =
            FakeBrowserContinuation(
                initialReceipts = initialReceipts,
                onSend =
                    onSend?.let { send ->
                        { call ->
                            send(call)
                            FollowupDelivery.Sent
                        }
                    },
            )
        val ownerJob = SupervisorJob()
        val ownerScope = CoroutineScope(ownerJob + dispatcher)
        val model = BrowserAuthorizationModel(service, continuation, {}, { throw it }, ownerScope)
        ownerScope.launch { invalidations.collect(model::onChatChanges) }
        try {
            AuthEnv(this, model, invalidations, continuation).block()
            if (onSend == null) {
                assertTrue(
                    "Unexpected sendInput: ${continuation.sends}",
                    continuation.sends.isEmpty(),
                )
            }
        } finally {
            ownerJob.cancel()
            runCurrent()
            ownerJob.join()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun cancelsAnOffscreenReadImmediatelyAndRetriesApplySafelyAfterFailure() {
        val loading = req("visible-request", null)
        val readStarted = gate()
        val holdRead = CompletableDeferred<BrowserAuthorizationSnapshot>()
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
            assertEquals(listOf(browserId), sent.map { it.actionId })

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
            assertEquals(listOf(browserId), sent.map { it.actionId })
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
            assertEquals(listOf(browserId, browserId), sent.map { it.actionId })
            assertEquals(listOf(browserId, browserId), sent.map { it.sortEventId })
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
            assertEquals(AuthEntry(Unavailable), entry(request))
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
        val read: suspend (String) -> BrowserAuthorizationSnapshot = { token ->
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
            initialReceipts = mapOf((targetThreadId to browserId) to FollowupDelivery.Rejected),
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
            continuation.clearReceipts()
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
            assertEquals(AuthEntry(ReadFailed, reading = false), entry(request))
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
            val reading = AuthEntry(Reading, reading = true)
            assertEquals(reading, entry(request))
            // Cancelled first read throws ApiFailure after second read starts; must be ignored.
            release(releaseFirst)
            assertEquals(reading, entry(request))
            release(releaseSecond, settle = true)
            assertEquals(readyEntry(), entry(request))
        }
    }
}

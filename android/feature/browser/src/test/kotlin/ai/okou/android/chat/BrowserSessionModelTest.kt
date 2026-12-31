package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.chat.FollowupState.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserSessionModelTest {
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
                        entered.signalAndAwait { assertTrue(release.await(10, TimeUnit.SECONDS)) }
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
        withMockApiTransport(tokens = { "token" }, dispatcher = dispatcher) { server, transport ->
            block(server, CanonicalBrowserSessionService(transport))
        }

    private suspend fun TestScope.withBrowserOwner(
        block: suspend (CoroutineScope, () -> Unit) -> Unit,
    ) {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        val ownerJob = SupervisorJob()
        val ownerScope = CoroutineScope(ownerJob + mainDispatcher)
        Dispatchers.setMain(mainDispatcher)
        try {
            block(ownerScope, ownerJob::cancel)
        } finally {
            try {
                cancelAndJoinFixtureJobs(listOf(ownerJob))
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private fun withModelServer(
        dispatcher: Dispatcher? = null,
        changes: Flow<ChatChanges> = emptyFlow(),
        onSessionFailure: (ApiFailure) -> Unit = { fail("Unexpected session failure") },
        onFinally: () -> Unit = {},
        block: suspend TestScope.(MockWebServer, BrowserSessionModel, () -> Unit) -> Unit,
    ) = runTest {
        withService(dispatcher) { server, service ->
            withBrowserOwner { ownerScope, retire ->
                try {
                    val model = BrowserSessionModel(service, onSessionFailure, ownerScope)
                    ownerScope.launch { changes.collect(model::onChatChanges) }
                    block(server, model, retire)
                } finally {
                    onFinally()
                }
            }
        }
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
            val request =
                server.requireRequest("GET", "/api/chat-threads/$BROWSER_TEST_THREAD/browser")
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
            val expected = BrowserSessionSummary(BrowserSessionStatus.Stopped)
            assertEquals(expected, service.read(BROWSER_TEST_THREAD))
            server.enqueue(
                httpStatusResponse(403)
                    .setBody(
                        """{"error":{"code":"BROWSER_AUTHORIZATION_REQUIRED","message":"Enable browser"}}""",
                    ),
            )
            val actualStatus = service.read(BROWSER_TEST_THREAD).status
            assertEquals(BrowserSessionStatus.AuthorizationRequired, actualStatus)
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

    private fun assertFailureClearsSummary(
        status: Int,
        body: String,
        assertFailures: (List<ApiFailure>) -> Unit,
    ) {
        val changes = MutableSharedFlow<ChatChanges>()
        val failures = mutableListOf<ApiFailure>()
        val held =
            blockingDispatcher(holdAttempt = 2) { attempt ->
                if (attempt == 2) httpStatusResponse(status).setBody(body) else sessionResponse()
            }
        withModelServer(
            held.dispatcher,
            changes,
            onSessionFailure = { failures.add(it) },
            onFinally = held.release::countDown,
        ) { _, model, _ ->
            model.activate(BROWSER_TEST_THREAD)
            model.awaitEntry { it.summary != null }
            changes.emit(ChatChanges(browserSessionThreads = setOf(BROWSER_TEST_THREAD)))
            held.entered.await()
            changes.emit(ChatChanges(resync = true))
            held.release.signalAndAwait { model.awaitEntry { it.failed } }
            runCurrent()
            assertNull(model.state.value[BROWSER_TEST_THREAD]?.summary)
            assertFailures(failures)
            assertEquals(2, held.reads.get())
        }
    }

    @Test
    fun workspaceSessionFailureClearsSummaryAndStopsPendingInvalidations() =
        assertFailureClearsSummary(
            status = 401,
            body = """{"error":{"code":"UNAUTHORIZED","message":"Expired"}}""",
        ) {
            assertTrue((it.single() as? ApiFailure.Http)?.status == 401)
        }

    @Test
    fun nonAuthorization403ClearsSummaryAndStopsPendingInvalidationsWithoutSessionFailure() =
        assertFailureClearsSummary(
            status = 403,
            body = """{"error":{"code":"ACCESS_DENIED","message":"Forbidden"}}""",
        ) {
            assertTrue(it.isEmpty())
        }
}

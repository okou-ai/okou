package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.requireRequest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
    ) {
        MockWebServer().use { server ->
            if (dispatcher != null) server.dispatcher = dispatcher
            server.start()
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport -> block(server, CanonicalBrowserSessionService(transport)) }
        }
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
}

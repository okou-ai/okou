package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.requireRequest
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

    private suspend fun withService(
        dispatcher: Dispatcher? = null,
        block: suspend (MockWebServer, BrowserSessionService) -> Unit,
    ) {
        MockWebServer().use { server ->
            if (dispatcher != null) server.dispatcher = dispatcher
            server.start()
            ApiClient(
                    server.url("/"),
                    WorkspaceTokenProvider { "token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api -> block(server, BrowserSessionService(api)) }
        }
    }

    private fun withModelServer(
        dispatcher: Dispatcher? = null,
        changes: Flow<ChatChanges> = emptyFlow(),
        onSessionFailure: (ApiFailure) -> Unit = { fail("Unexpected session failure") },
        onFinally: () -> Unit = {},
        block: suspend TestScope.(MockWebServer, BrowserSessionModel, ViewModelStore) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            withService(dispatcher) { server, service ->
                val model = createModel(store, service, changes, onSessionFailure)
                try {
                    block(server, model, store)
                } finally {
                    onFinally()
                    store.clear()
                }
            }
        } finally {
            onFinally()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun summariesFollowMountedConversationsAndRetainForegroundHandoffContent() =
        withModelServer { server, model, _ ->
            server.enqueue(MockResponse().setBody(browserSessionWire()))
            server.enqueue(
                MockResponse()
                    .setBody(browserSessionWire(threadId = otherThread, name = "Other browser")),
            )
            server.enqueue(
                MockResponse()
                    .setBody(
                        browserSessionWire(threadId = otherThread, name = "Refreshed browser"),
                    ),
            )
            model.activate(CHAT_PERSONAL)
            model.state.first { it[CHAT_PERSONAL]?.summary != null }
            model.activate(otherThread)
            model.state.first { it[otherThread]?.summary != null }
            assertEquals("Research browser", model.state.value[CHAT_PERSONAL]?.summary?.name)
            model.deactivate(CHAT_PERSONAL)
            model.deactivate(otherThread)
            model.activate(otherThread)
            assertEquals(setOf(otherThread), model.state.value.keys)
            assertEquals("Other browser", model.state.value[otherThread]?.summary?.name)
            model.state.first { it[otherThread]?.summary?.name == "Refreshed browser" }
        }

    @Test
    fun hiddenOrRetiredReadsCannotOverwriteTheNextForegroundResult() {
        val release = CountDownLatch(1)
        val entered = CompletableDeferred<Unit>()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val first = reads.incrementAndGet() == 1
                    if (first) {
                        entered.complete(Unit)
                        assertTrue(release.await(10, TimeUnit.SECONDS))
                    }
                    return MockResponse()
                        .setBody(browserSessionWire(name = if (first) "Obsolete" else "Fresh"))
                }
            }
        withModelServer(dispatcher = dispatcher, onFinally = { release.countDown() }) {
            _,
            model,
            store ->
            model.activate(CHAT_PERSONAL)
            entered.await()
            model.deactivate(CHAT_PERSONAL)
            model.activate(CHAT_PERSONAL)
            model.state.first { it[CHAT_PERSONAL]?.summary?.name == "Fresh" }
            release.countDown()
            store.clear()
            runCurrent()
            assertEquals("Fresh", model.state.value[CHAT_PERSONAL]?.summary?.name)
        }
    }

    @Test
    fun summaryReadsOmitViewerAcquisitionAndMapCanonicalStates() = runTest {
        withService { server, service ->
            server.enqueue(MockResponse().setBody(browserSessionWire()))
            assertEquals(BrowserSessionStatus.Live, service.read(CHAT_PERSONAL).status)
            val request = server.requireRequest()
            assertEquals("GET", request.method)
            assertEquals("/api/chat-threads/$CHAT_PERSONAL/browser", request.path)
            assertEquals("Bearer token", request.getHeader("Authorization"))
            assertEquals(0L, request.bodySize)
            server.enqueue(
                MockResponse()
                    .setBody(
                        browserSessionWire(
                            active = false,
                            screenshotUrl = "https://storage.example/stopped.png",
                        ),
                    ),
            )
            assertEquals(
                BrowserSessionSummary(
                    BrowserSessionStatus.Stopped,
                    "Research browser",
                    "https://storage.example/stopped.png",
                ),
                service.read(CHAT_PERSONAL),
            )
            server.enqueue(MockResponse().setResponseCode(404))
            assertEquals(
                BrowserSessionSummary(BrowserSessionStatus.Stopped),
                service.read(CHAT_PERSONAL),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .setBody(
                        """{"error":{"code":"BROWSER_AUTHORIZATION_REQUIRED","message":"Enable browser"}}""",
                    ),
            )
            assertEquals(
                BrowserSessionStatus.AuthorizationRequired,
                service.read(CHAT_PERSONAL).status,
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(403)
                    .setBody("""{"error":{"code":"FORBIDDEN","message":"No access"}}"""),
            )
            try {
                service.read(CHAT_PERSONAL)
                fail("Generic forbidden must remain a read failure")
            } catch (error: ApiFailure.Http) {
                assertEquals("FORBIDDEN", error.code)
            }
        }
    }

    @Test
    fun mountedDuplicatesShareReadsAndRetainInvalidationDuringAnInflightRead() {
        val gate = CountDownLatch(1)
        val entered = CompletableDeferred<Unit>()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val changes = MutableSharedFlow<ChatChanges>()
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val count = reads.incrementAndGet()
                    if (count == 1) {
                        entered.complete(Unit)
                        assertTrue(gate.await(10, TimeUnit.SECONDS))
                    }
                    return MockResponse()
                        .setBody(browserSessionWire(name = if (count == 1) "Old" else "Latest"))
                }
            }
        withModelServer(
            dispatcher = dispatcher,
            changes = changes,
            onFinally = { gate.countDown() },
        ) { _, model, _ ->
            model.activate(CHAT_PERSONAL)
            model.activate(CHAT_PERSONAL)
            entered.await()
            changes.emit(ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL)))
            changes.emit(ChatChanges(resync = true))
            gate.countDown()
            model.state.first {
                it[CHAT_PERSONAL]?.summary?.name == "Latest" && it[CHAT_PERSONAL]?.reading == false
            }
            assertEquals(2, reads.get())
            model.deactivate(CHAT_PERSONAL)
            changes.emit(ChatChanges(browserSessionThreads = setOf(otherThread)))
            runCurrent()
            assertEquals("Latest", model.state.value[CHAT_PERSONAL]?.summary?.name)
            assertEquals(2, reads.get())
            model.deactivate(CHAT_PERSONAL)
            model.activate(CHAT_PERSONAL)
            runCurrent()
            model.state.first { it[CHAT_PERSONAL]?.reading == false }
            assertEquals(3, reads.get())
        }
    }

    @Test
    fun failedRefreshRetainsSummaryAndForegroundEntryRecovers() {
        val changes = MutableSharedFlow<ChatChanges>()
        withModelServer(changes = changes) { server, model, _ ->
            server.enqueue(MockResponse().setBody(browserSessionWire()))
            server.enqueue(MockResponse().setResponseCode(400))
            server.enqueue(MockResponse().setBody(browserSessionWire(active = false)))
            model.activate(CHAT_PERSONAL)
            model.state.first { it[CHAT_PERSONAL]?.summary != null }
            changes.emit(ChatChanges(resync = true))
            model.state.first { it[CHAT_PERSONAL]?.failed == true }
            assertEquals(
                BrowserSessionStatus.Live,
                model.state.value[CHAT_PERSONAL]?.summary?.status,
            )
            model.deactivate(CHAT_PERSONAL)
            model.activate(CHAT_PERSONAL)
            model.state.first {
                it[CHAT_PERSONAL]?.summary?.status == BrowserSessionStatus.Stopped
            }
            assertFalse(model.state.value[CHAT_PERSONAL]!!.failed)
        }
    }

    @Test
    fun workspaceSessionFailureClearsSummaryAndStopsPendingInvalidations() {
        val gate = CountDownLatch(1)
        val secondEntered = CompletableDeferred<Unit>()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val changes = MutableSharedFlow<ChatChanges>()
        val failures = mutableListOf<ApiFailure>()
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (reads.incrementAndGet()) {
                        1 -> MockResponse().setBody(browserSessionWire())
                        2 -> {
                            secondEntered.complete(Unit)
                            assertTrue(gate.await(10, TimeUnit.SECONDS))
                            MockResponse()
                                .setResponseCode(401)
                                .setBody(
                                    """{"error":{"code":"UNAUTHORIZED","message":"Expired"}}""",
                                )
                        }
                        else -> MockResponse().setBody(browserSessionWire())
                    }
            }
        withModelServer(
            dispatcher = dispatcher,
            changes = changes,
            onSessionFailure = { failures.add(it) },
            onFinally = { gate.countDown() },
        ) { _, model, _ ->
            model.activate(CHAT_PERSONAL)
            model.state.first { it[CHAT_PERSONAL]?.summary != null }
            changes.emit(ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL)))
            secondEntered.await()
            changes.emit(ChatChanges(resync = true))
            gate.countDown()
            model.state.first { it[CHAT_PERSONAL]?.failed == true }
            runCurrent()
            assertNull(model.state.value[CHAT_PERSONAL]?.summary)
            assertEquals(1, failures.size)
            assertTrue(
                failures[0] is ApiFailure.Http && (failures[0] as ApiFailure.Http).status == 401,
            )
            assertEquals(2, reads.get())
        }
    }

    @Test
    fun observeIsolatesSiblingThreadUpdates() {
        val changes = MutableSharedFlow<ChatChanges>()
        withModelServer(changes = changes) { server, model, _ ->
            server.enqueue(MockResponse().setBody(browserSessionWire(name = "First browser")))
            server.enqueue(
                MockResponse()
                    .setBody(browserSessionWire(threadId = otherThread, name = "Other browser")),
            )
            server.enqueue(
                MockResponse()
                    .setBody(browserSessionWire(threadId = otherThread, name = "Updated other")),
            )
            model.activate(CHAT_PERSONAL)
            model.state.first { it[CHAT_PERSONAL]?.summary?.name == "First browser" }
            val emissions = mutableListOf<BrowserSessionModel.Entry>()
            val collector = launch { model.observe(CHAT_PERSONAL).collect { emissions += it } }
            runCurrent()
            assertEquals(1, emissions.size)

            model.activate(otherThread)
            model.state.first { it[otherThread]?.summary?.name == "Other browser" }
            changes.emit(ChatChanges(browserSessionThreads = setOf(otherThread)))
            model.state.first { it[otherThread]?.summary?.name == "Updated other" }
            runCurrent()

            assertEquals(1, emissions.size)
            collector.cancel()
        }
    }

    private fun createModel(
        store: ViewModelStore,
        service: BrowserSessionService,
        changes: Flow<ChatChanges> = emptyFlow(),
        onSessionFailure: (ApiFailure) -> Unit = { fail("Unexpected session failure") },
    ): BrowserSessionModel {
        val cards =
            ConversationActionCards.forTesting(changes) { scope ->
                ConversationActionCardStores(
                    browserSessions = BrowserSessionModel(service, onSessionFailure, scope),
                )
            }
        store.put("cards", cards)
        return checkNotNull(cards.browserSessions)
    }
}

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
    @Test
    fun summariesFollowMountedConversationsAndRetainForegroundHandoffContent() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val other = "55555555-5555-4555-8555-555555555555"
        try {
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse().setBody(browserSessionWire()))
                server.enqueue(
                    MockResponse()
                        .setBody(browserSessionWire(threadId = other, name = "Other browser")),
                )
                server.enqueue(
                    MockResponse()
                        .setBody(browserSessionWire(threadId = other, name = "Refreshed browser")),
                )
                val api =
                    ApiClient(
                        server.url("/"),
                        WorkspaceTokenProvider { "token" },
                        version = "0.1.0",
                        allowLoopbackCleartext = true,
                    )
                api.use {
                    val model = createModel(store, BrowserSessionService(api))
                    model.activate(CHAT_PERSONAL)
                    model.state.first { it[CHAT_PERSONAL]?.summary != null }
                    model.activate(other)
                    model.state.first { it[other]?.summary != null }
                    assertEquals(
                        "Research browser",
                        model.state.value[CHAT_PERSONAL]?.summary?.name,
                    )
                    model.deactivate(CHAT_PERSONAL)
                    model.deactivate(other)
                    model.activate(other)
                    assertEquals(setOf(other), model.state.value.keys)
                    assertEquals("Other browser", model.state.value[other]?.summary?.name)
                    model.state.first { it[other]?.summary?.name == "Refreshed browser" }
                    store.clear()
                }
            }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun hiddenOrRetiredReadsCannotOverwriteTheNextForegroundResult() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val release = CountDownLatch(1)
        try {
            MockWebServer().use { server ->
                val entered = CompletableDeferred<Unit>()
                val reads = java.util.concurrent.atomic.AtomicInteger()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val first = reads.incrementAndGet() == 1
                            if (first) {
                                entered.complete(Unit)
                                assertTrue(release.await(10, TimeUnit.SECONDS))
                            }
                            return MockResponse()
                                .setBody(
                                    browserSessionWire(name = if (first) "Obsolete" else "Fresh"),
                                )
                        }
                    }
                server.start()
                val api =
                    ApiClient(
                        server.url("/"),
                        WorkspaceTokenProvider { "token" },
                        version = "0.1.0",
                        allowLoopbackCleartext = true,
                    )
                api.use {
                    try {
                        val model = createModel(store, BrowserSessionService(api))
                        model.activate(CHAT_PERSONAL)
                        entered.await()
                        model.deactivate(CHAT_PERSONAL)
                        model.activate(CHAT_PERSONAL)
                        model.state.first { it[CHAT_PERSONAL]?.summary?.name == "Fresh" }
                        release.countDown()
                        store.clear()
                        runCurrent()
                        assertEquals("Fresh", model.state.value[CHAT_PERSONAL]?.summary?.name)
                    } finally {
                        release.countDown()
                        store.clear()
                    }
                }
            }
        } finally {
            release.countDown()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun summaryReadsOmitViewerAcquisitionAndMapCanonicalStates() = runTest {
        MockWebServer().use { server ->
            server.start()
            val api =
                ApiClient(
                    server.url("/"),
                    WorkspaceTokenProvider { "token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
            api.use {
                val service = BrowserSessionService(api)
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
    }

    @Test
    fun mountedDuplicatesShareReadsAndRetainInvalidationDuringAnInflightRead() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val gate = CountDownLatch(1)
        try {
            MockWebServer().use { server ->
                val entered = CompletableDeferred<Unit>()
                val reads = java.util.concurrent.atomic.AtomicInteger()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val count = reads.incrementAndGet()
                            if (count == 1) {
                                entered.complete(Unit)
                                assertTrue(gate.await(10, TimeUnit.SECONDS))
                            }
                            return MockResponse()
                                .setBody(
                                    browserSessionWire(name = if (count == 1) "Old" else "Latest"),
                                )
                        }
                    }
                server.start()
                val api =
                    ApiClient(
                        server.url("/"),
                        WorkspaceTokenProvider { "token" },
                        version = "0.1.0",
                        allowLoopbackCleartext = true,
                    )
                api.use {
                    try {
                        val changes = MutableSharedFlow<ChatChanges>()
                        val model = createModel(store, BrowserSessionService(api), changes)
                        model.activate(CHAT_PERSONAL)
                        model.activate(CHAT_PERSONAL)
                        entered.await()
                        changes.emit(ChatChanges(browserSessionThreads = setOf(CHAT_PERSONAL)))
                        changes.emit(ChatChanges(resync = true))
                        gate.countDown()
                        model.state.first {
                            it[CHAT_PERSONAL]?.summary?.name == "Latest" &&
                                it[CHAT_PERSONAL]?.reading == false
                        }
                        assertEquals(2, reads.get())
                        model.deactivate(CHAT_PERSONAL)
                        changes.emit(
                            ChatChanges(
                                browserSessionThreads =
                                    setOf("55555555-5555-4555-8555-555555555555"),
                            ),
                        )
                        runCurrent()
                        assertEquals("Latest", model.state.value[CHAT_PERSONAL]?.summary?.name)
                        assertEquals(2, reads.get())
                        model.deactivate(CHAT_PERSONAL)
                        model.activate(CHAT_PERSONAL)
                        runCurrent()
                        model.state.first { it[CHAT_PERSONAL]?.reading == false }
                        assertEquals(3, reads.get())
                    } finally {
                        gate.countDown()
                        store.clear()
                    }
                }
            }
        } finally {
            gate.countDown()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedRefreshRetainsSummaryAndForegroundEntryRecovers() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse().setBody(browserSessionWire()))
                server.enqueue(MockResponse().setResponseCode(400))
                server.enqueue(MockResponse().setBody(browserSessionWire(active = false)))
                val api =
                    ApiClient(
                        server.url("/"),
                        WorkspaceTokenProvider { "token" },
                        version = "0.1.0",
                        allowLoopbackCleartext = true,
                    )
                api.use {
                    val changes = MutableSharedFlow<ChatChanges>()
                    val model = createModel(store, BrowserSessionService(api), changes)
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
                    store.clear()
                }
            }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun workspaceSessionFailureClearsSummaryAndStopsPendingInvalidations() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val gate = CountDownLatch(1)
        try {
            MockWebServer().use { server ->
                val secondEntered = CompletableDeferred<Unit>()
                val reads = java.util.concurrent.atomic.AtomicInteger()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val count = reads.incrementAndGet()
                            return when (count) {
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
                    }
                server.start()
                val api =
                    ApiClient(
                        server.url("/"),
                        WorkspaceTokenProvider { "token" },
                        version = "0.1.0",
                        allowLoopbackCleartext = true,
                    )
                api.use {
                    try {
                        val changes = MutableSharedFlow<ChatChanges>()
                        val failures = mutableListOf<ApiFailure>()
                        val model =
                            createModel(store, BrowserSessionService(api), changes) {
                                failures.add(it)
                            }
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
                            failures[0] is ApiFailure.Http &&
                                (failures[0] as ApiFailure.Http).status == 401,
                        )
                        assertEquals(2, reads.get())
                    } finally {
                        gate.countDown()
                        store.clear()
                    }
                }
            }
        } finally {
            gate.countDown()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun observeIsolatesSiblingThreadUpdates() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val other = "55555555-5555-4555-8555-555555555555"
        try {
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse().setBody(browserSessionWire(name = "First browser")))
                server.enqueue(
                    MockResponse()
                        .setBody(browserSessionWire(threadId = other, name = "Other browser")),
                )
                server.enqueue(
                    MockResponse()
                        .setBody(browserSessionWire(threadId = other, name = "Updated other")),
                )
                val api =
                    ApiClient(
                        server.url("/"),
                        WorkspaceTokenProvider { "token" },
                        version = "0.1.0",
                        allowLoopbackCleartext = true,
                    )
                api.use {
                    val changes = MutableSharedFlow<ChatChanges>()
                    val model = createModel(store, BrowserSessionService(api), changes)
                    model.activate(CHAT_PERSONAL)
                    model.state.first { it[CHAT_PERSONAL]?.summary?.name == "First browser" }
                    val emissions = mutableListOf<BrowserSessionModel.Entry>()
                    val collector = launch {
                        model.observe(CHAT_PERSONAL).collect { emissions += it }
                    }
                    runCurrent()
                    assertEquals(1, emissions.size)

                    model.activate(other)
                    model.state.first { it[other]?.summary?.name == "Other browser" }
                    changes.emit(ChatChanges(browserSessionThreads = setOf(other)))
                    model.state.first { it[other]?.summary?.name == "Updated other" }
                    runCurrent()

                    assertEquals(1, emissions.size)
                    collector.cancel()
                    store.clear()
                }
            }
        } finally {
            store.clear()
            Dispatchers.resetMain()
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

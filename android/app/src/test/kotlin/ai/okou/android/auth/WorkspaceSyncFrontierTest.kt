@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SyncFrontierCursors
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.SyncFrontierResponse
import ai.okou.android.api.generated.SyncFrontierStream
import ai.okou.android.api.generated.SyncFrontierStreamAction
import ai.okou.android.cache.AuthorizedSnapshotFile
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.chat.*
import ai.okou.android.connectors.ConnectorSyncDecision
import ai.okou.android.remotedevices.SavedComputers
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.*
import org.junit.Test

class WorkspaceSyncFrontierTest : AppFilesFixture() {
    private suspend fun WorkspaceSnapshot.seed(json: String) =
        write(JsonElement.serializer(), Json.parseToJsonElement(json))

    @Test
    fun earlyReadersShareAllSevenCursorsBeforeRealtimeAttachment() = runChatApiTest { api ->
        val dispatcher = StandardTestDispatcher(testScheduler)
        val lock = Mutex()
        val devices =
            WorkspaceSnapshot(
                AuthorizedSnapshotFile(temporary.root, "devices.json", "devices", "member") {},
                dispatcher,
                lock,
            )
        devices.seed(
            """{"userId":"user-a","orgId":"org-a","reset":true,"throughSeq":7,
               "more":false,"upserts":[],"deletes":[]}""",
        )
        lock.lock()
        withTestMain(dispatcher) {
            testChatCacheStore(temporary.newFolder(), dispatcher).useCache { cache ->
                cache
                    .open(api.identity) { true }
                    .use { lease ->
                        seedCursors(lease)
                        val store = ViewModelStore()
                        try {
                            val realtime = store.workspaceModel { WorkspaceRealtime() }
                            val session = api.service
                            realtime.startSyncFrontier(
                                session,
                                api.identity,
                                lease,
                                SavedComputers("user-a", "org-a", devices),
                                MutableStateFlow(true),
                                authorized = { true },
                                onFailure = { throw it },
                            )
                            checkReaders(api, lock)
                        } finally {
                            store.clear()
                            runCurrent()
                        }
                    }
            }
        }
    }

    private suspend fun TestScope.checkReaders(api: ChatListApiFixture, lock: Mutex) {
        val list = api.service.chatList
        val frontier = api.service.syncFrontier
        val chat =
            async(start = CoroutineStart.UNDISPATCHED) {
                list.takeChatThreadsFrontier()
            }
        val cancelled = async { list.takeProjectsFrontier() }
        val projects = async { list.takeProjectsFrontier() }
        val artifacts = async { frontier.takeArtifacts() }
        val connectors = async { frontier.takeConnectors() }
        val computers = async { frontier.takeDevicesCurrent() }
        runCurrent()
        assertEquals(0, api.server.requestCount)
        assertTrue(
            listOf(chat, projects, artifacts, connectors, computers).all {
                it.isActive
            },
        )
        cancelled.cancelAndJoin()
        lock.unlock()
        assertEquals(
            SyncFrontierStream(SyncFrontierStreamAction.DELTA, 2),
            chat.await(),
        )
        assertNull(list.takeChatThreadsFrontier())
        assertEquals(
            SyncFrontierStream(SyncFrontierStreamAction.DELTA, 3),
            projects.await(),
        )
        assertNull(list.takeProjectsFrontier())
        val pair = checkNotNull(artifacts.await())
        assertFalse(pair.artifactsCurrent)
        assertFalse(pair.favoritesCurrent)
        assertNull(frontier.takeArtifacts())
        assertEquals(ConnectorSyncDecision(false, false), connectors.await())
        assertNull(frontier.takeConnectors())
        assertEquals(false, computers.await())
        assertNull(frontier.takeDevicesCurrent())
        val request =
            api.server.requireRequest(
                "GET",
                "/api/sync/frontier?chatThreads=1&projects=2&artifacts=3&artifactFavorites=4" +
                    "&connectorAccounts=5&connectorPermissions=6&devices=7",
            )
        assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
        assertEquals(1, api.server.requestCount)
    }

    private suspend fun seedCursors(lease: ChatCacheStore.Lease) {
        assertTrue(lease.save(ChatReplayFixture.snapshot(emptyList(), seq = 1), 100))
        val projects = ProjectCheckpoint(ProjectArchive(emptyList(), CHAT_EVENT, 2))
        assertTrue(lease.saveProjects(projects, 100))
        lease.artifactDirectory.seed(
            """{"userId":"user-a","orgId":"org-a","reset":true,"throughSeq":3,
               "more":false,"upserts":[],"deletes":[],
               "favorites":{"reset":true,"throughSeq":4,"more":false,"upserts":[],"deletes":[]}}""",
        )
        lease.connectorDirectory.seed(
            """{"userId":"user-a","orgId":"org-a",
               "accounts":{"reset":true,"throughSeq":5,"upserts":[],"deletes":[]},
               "permissions":{"reset":true,"throughSeq":6,"upserts":[],"deletes":[]}}""",
        )
    }

    @Test
    fun reconnectAndForegroundWhileReadingCursorsProduceOneTrailingRequest() =
        runChatApiTest { api ->
            val changes = MutableSharedFlow<ChatChanges>()
            val foreground = MutableStateFlow(true)
            val first = CompletableDeferred<Unit>()
            val second = CompletableDeferred<Unit>()
            var round = 0L
            api.service.syncFrontier.start(
                backgroundScope,
                changes,
                foreground,
                { true },
                { throw it },
            ) {
                if (++round == 1L) first.await() else second.complete(Unit)
                SyncFrontierCursors(chatThreads = round)
            }
            val list = api.service.chatList
            val initial = async { list.takeChatThreadsFrontier() }
            runCurrent()
            repeat(3) { runStep { changes.emit(ChatChanges(resync = true)) } }
            runStep { foreground.value = false }
            runStep { foreground.value = true }
            first.complete(Unit)
            assertEquals(2L, initial.await()?.headSeq)
            second.await()
            assertEquals(3L, list.takeChatThreadsFrontier()?.headSeq)
            runStep { changes.emit(ChatChanges(list = true)) }
            assertEquals(2L, round)
            api.server.requireRequest("GET", "/api/sync/frontier?chatThreads=1")
            api.server.requireRequest("GET", "/api/sync/frontier?chatThreads=2")
            assertEquals(2, api.server.requestCount)
        }

    @Test
    fun directoriesCatchingUpAcrossResyncsConsumeThePendingDecision() = runTest {
        val changes = MutableSharedFlow<ChatChanges>()
        val first = CompletableDeferred<SyncFrontierResponse>()
        val second = CompletableDeferred<SyncFrontierResponse>()
        var requests = 0
        val frontier =
            WorkspaceSyncFrontier(identity) {
                if (++requests == 1) first.await() else second.await()
            }
        frontier.start(backgroundScope, changes, MutableStateFlow(true), { true }, { throw it }) {
            SyncFrontierCursors()
        }
        val early = async { frontier.takeChatThreads() }
        runCurrent()
        repeat(2) { runStep { changes.emit(ChatChanges(resync = true)) } }
        // The two directories have finished an older read and can now process the burst.
        val artifacts = async { frontier.takeArtifacts() }
        val connectors = async { frontier.takeConnectors() }
        runCurrent()
        assertEquals(1, requests)
        val current = response("user-a", "org-a")
        val delta = SyncFrontierStream(SyncFrontierStreamAction.DELTA, 1)
        first.complete(
            current.copy(chatThreads = delta, artifacts = delta, connectorPermissions = delta),
        )
        runCurrent()
        assertEquals(delta, early.await())
        assertEquals(2, requests)
        assertTrue(artifacts.isActive)
        assertTrue(connectors.isActive)

        val caughtUp = delta.copy(action = SyncFrontierStreamAction.UPTODATE)
        second.complete(
            current.copy(
                chatThreads = caughtUp,
                artifacts = caughtUp,
                connectorPermissions = caughtUp,
            ),
        )
        assertTrue(checkNotNull(artifacts.await()).artifactsCurrent)
        assertEquals(ConnectorSyncDecision(true, true), connectors.await())
        // A later directory-only notification must not find an unused frontier decision.
        assertNull(frontier.takeArtifacts())
        assertNull(frontier.takeConnectors())
        assertEquals(2, requests)
    }

    @Test
    fun wrongUserOrWorkspaceAndFailedReadsDiscardOutstandingDecisions() = runChatApiTest { api ->
        val failures = mutableListOf<Exception>()
        val changes = MutableSharedFlow<ChatChanges>()
        val session = api.service
        session.syncFrontier.start(
            backgroundScope,
            changes,
            MutableStateFlow(true),
            { true },
            { failures += it },
        ) {
            SyncFrontierCursors()
        }
        assertNotNull(session.chatList.takeChatThreadsFrontier())
        for ((user, org) in listOf("other" to "org-a", "user-a" to "other")) {
            api.interceptCommandPath("/api/sync/frontier") {
                Json.encodeToString(response(user, org)).toJsonResponse()
            }
            runStep { changes.emit(ChatChanges(resync = true)) }
            assertNull(session.chatList.takeProjectsFrontier())
            assertNull(session.syncFrontier.takeArtifacts())
            assertTrue(failures.last() is ApiFailure.IncompatibleResponse)
        }
        api.interceptCommandPath("/api/sync/frontier") { httpStatusResponse(404) }
        runStep { changes.emit(ChatChanges(resync = true)) }
        assertNull(session.chatList.takeChatThreadsFrontier())
        assertTrue(failures.last() is ApiFailure.Http)
        assertEquals(3, failures.size)
        assertEquals(4, api.server.requestCount)
    }

    private val identity = WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a")

    private fun response(user: String, org: String): SyncFrontierResponse {
        val current = SyncFrontierStream(SyncFrontierStreamAction.UPTODATE, 0)
        return SyncFrontierResponse(
            user,
            org,
            current,
            current,
            current,
            current,
            current,
            current,
            current,
        )
    }

    @Test
    fun absentResponseAndAuthorizationLossReleaseWaiters() = runTest {
        val changes = MutableSharedFlow<ChatChanges>()
        var authorized = true
        var result = CompletableDeferred<SyncFrontierResponse?>()
        val frontier = WorkspaceSyncFrontier(identity) { result.await() }
        frontier.start(
            backgroundScope,
            changes,
            MutableStateFlow(true),
            { authorized },
            { throw it },
        ) {
            SyncFrontierCursors()
        }
        val first = async { frontier.takeChatThreads() }
        runCurrent()
        result.complete(null)
        assertNull(first.await())

        result = CompletableDeferred()
        runStep { changes.emit(ChatChanges(resync = true)) }
        val second = async { frontier.takeConnectors() }
        runCurrent()
        authorized = false
        result.complete(response("user-a", "org-a"))
        assertNull(second.await())
        assertNull(frontier.takeProjects())
    }

    @Test
    fun cancellationBeforeForegroundReleasesTheInitialWait() = runTest {
        val frontier = WorkspaceSyncFrontier(identity) { error("No foreground request expected") }
        val owner = launch {
            frontier.start(this, emptyFlow(), MutableStateFlow(false), { true }, { throw it }) {
                SyncFrontierCursors()
            }
        }
        val waiting = async { frontier.takeChatThreads() }
        runCurrent()
        assertTrue(waiting.isActive)
        owner.cancelAndJoin()
        assertNull(waiting.await())
    }

    @Test
    fun retiringDuringAReadCannotPublishToTheReplacement() = runTest {
        val foreground = MutableStateFlow(true)
        val changes = MutableSharedFlow<ChatChanges>()
        val late = CompletableDeferred<SyncFrontierResponse>()
        val old = WorkspaceSyncFrontier(identity) { late.await() }
        val owner = launch {
            old.start(this, changes, foreground, { true }, { throw it }) {
                SyncFrontierCursors()
            }
        }
        val waiting = async { old.takeProjects() }
        runCurrent()
        runStep { changes.emit(ChatChanges(resync = true)) }
        val pending = async { old.takeConnectors() }
        runCurrent()
        assertTrue(pending.isActive)
        old.close()
        runCurrent()
        assertTrue(waiting.isCompleted)
        assertTrue(pending.isCompleted)
        assertNull(waiting.await())
        assertNull(pending.await())

        val replacement =
            WorkspaceSyncFrontier(identity.copy(workspaceId = "org-b")) {
                response("user-a", "org-b")
            }
        replacement.start(backgroundScope, emptyFlow(), foreground, { true }, { throw it }) {
            SyncFrontierCursors()
        }
        runStep { late.complete(response("user-a", "org-a")) }
        owner.cancelAndJoin()
        assertNull(old.takeArtifacts())
        assertNotNull(replacement.takeProjects())
        assertNull(replacement.takeProjects())
    }
}

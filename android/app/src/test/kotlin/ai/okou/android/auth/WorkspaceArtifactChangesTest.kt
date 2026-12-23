package ai.okou.android.auth

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConversationShareApiFixture
import ai.okou.android.SHARE_ANSWER_ID
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.withGate
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.rowEventTail
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class WorkspaceArtifactChangesTest : SessionModelTestFixture() {
    private val query = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
    private val targeted = ChatChanges(artifactThreads = setOf(CHAT_PERSONAL))
    private val sources = mutableListOf<TestRealtimeService>()
    private val jobs = mutableListOf<Job>()

    @Test
    fun workspaceDirectoryFollowsAnyChatAndReconnectOnlyInItsOwnWorkspace() =
        workspaceTest { session, _, fixture, _ ->
            val files = ArtifactQuery(ArtifactFilter.Files, keyword = "summary")
            suspend fun openDirectory(ready: ReadyWorkspace) = ready.run {
                startRealtime(ready)
                artifacts.setActive(true, files)
                artifacts.observeCatalog(files).also { it.first { state -> state.page != null } }
            }

            val directory = openDirectory(session.readyWorkspace())
            assertEquals(fixture.summary.id, directory.value.page?.items?.single()?.id)
            val source = sources.single()
            fixture.removedCatalogIds = setOf(fixture.summary.id)
            source.invalidate(ChatChanges(list = true, messageThreads = setOf(CHAT_PERSONAL)))
            runCurrent()
            assertNull(directory.value.reading)
            source.invalidate(ChatChanges(artifactThreads = setOf(CHAT_IN_PROJECT)))
            directory.first { it.page?.items?.isEmpty() == true }

            session.chooseWorkspace("org-b", session.uiState.value.generation)
            runCurrent()
            val next = openDirectory(session.readyWorkspace())
            assertTrue(checkNotNull(next.value.page).items.isEmpty())
            fixture.removedCatalogIds = emptySet()
            source.invalidate(targeted)
            runCurrent()
            assertNull(next.value.reading)
            sources.last().invalidate()
            next.first { it.page?.items?.singleOrNull()?.id == fixture.summary.id }
            assertEquals(List(4) { "file" to "summary" }, fixture.catalogQueries)
            assertTrue(fixture.catalogScopes.all { it.first == null })
        }

    @Test
    fun catalogFollowsItsThreadAndOnlyTheCurrentWorkspace() =
        workspaceTest { session, _, fixture, _ ->
            val first = openCatalog(session.readyWorkspace())
            val source = sources.single()
            fixture.removedCatalogIds = setOf(fixture.summary.id)
            source.invalidate(
                ChatChanges(
                    messageThreads = setOf(CHAT_IN_PROJECT),
                    artifactThreads = setOf(CHAT_IN_PROJECT),
                ),
            )
            runCurrent()
            assertNull(first.value.reading)
            assertFalse(first.value.relatedChats.checking)
            source.invalidate(targeted)
            first.first { it.page?.items?.none { item -> item.id == fixture.summary.id } == true }
            assertEquals(2, fixture.catalogScopes.size)

            session.chooseWorkspace("org-b", session.uiState.value.generation)
            runCurrent()
            val next = session.readyWorkspace()
            assertEquals("org-b", next.identity.workspaceId)
            val second = openCatalog(next)
            val reads = fixture.catalogScopes.size
            fixture.removedCatalogIds = emptySet()
            source.invalidate()
            runCurrent()
            assertNull(second.value.reading)
            sources.last().invalidate()
            second.first { it.page?.items?.any { item -> item.id == fixture.summary.id } == true }
            assertEquals(reads + 1, fixture.catalogScopes.size)
        }

    @Test
    fun workflowCreationRefreshesOnlyTheMatchingChatsExistingReferences() =
        workspaceTest { session, api, fixture, _ ->
            val workflows = WorkflowApiFixture(chats = api)
            val ready = session.readyWorkspace()
            val catalog = openCatalog(ready)
            ready.chatArtifacts.relatedWorkflowIds(CHAT_PERSONAL, setOf(WORKFLOW_RELEASE))
            catalog.first {
                it.workflows.confirmed?.items?.singleOrNull()?.title == workflows.releaseTitle
            }
            workflows.releaseTitle = "Revised checklist"
            val source = sources.single()
            source.invalidate(ChatChanges(workflowThreads = setOf(CHAT_IN_PROJECT)))
            runCurrent()
            assertFalse(catalog.value.workflows.checking)
            source.invalidate(ChatChanges(workflowThreads = setOf(CHAT_PERSONAL)))
            catalog.first {
                it.workflows.confirmed?.items?.singleOrNull()?.title == workflows.releaseTitle
            }
            assertEquals(
                2,
                workflows.requests.count { it.requestUrl?.encodedPath == "/api/workflows" },
            )
            assertEquals(1, fixture.catalogScopes.size)
        }

    @Test
    fun workflowDirectoryAndConnectionsFollowOnlyTheActiveWorkspace() =
        workspaceTest { session, api, _, _ ->
            val server = WorkflowApiFixture(chats = api)
            suspend fun openDirectory() =
                session.readyWorkspace().run {
                    startRealtime(this)
                    val model = checkNotNull(workflows)
                    jobs += model.viewModelScope.coroutineContext.job
                    model.foregroundChanged(true)
                    model.visibilityChanged(true)
                    model.state.first { it.catalog != null && it.connections != null }
                    model.state
                }

            val first = openDirectory()
            val previous = sources.single()
            server.gmailConnected.set(true)
            previous.invalidate(ChatChanges(connectorSlugs = setOf("gmail")))
            first.first { it.connections == setOf("gmail") }
            server.gmailConnected.set(false)
            previous.invalidate(ChatChanges(connectorAccountAccess = true))
            first.first { it.connections?.isEmpty() == true }

            session.chooseWorkspace("org-b", session.uiState.value.generation)
            runCurrent()
            val current = openDirectory()
            server.releaseInCatalog = false
            val created = ChatChanges(workflowThreads = setOf(CHAT_PERSONAL))
            previous.invalidate(created)
            runCurrent()
            assertFalse(current.value.catalogRefreshing)
            sources.last().invalidate(created)
            current.first { it.catalog?.none { item -> item.id == WORKFLOW_RELEASE } == true }
            server.releaseInCatalog = true
            sources.last().invalidate()
            current.first { it.catalog?.any { item -> item.id == WORKFLOW_RELEASE } == true }
            assertEquals(
                4,
                server.requests.count { it.requestUrl?.encodedPath == "/api/workflows" },
            )
        }

    @Test
    fun heldCatalogDoesNotBlockListHistoryOrRelatedChats() =
        workspaceTest { session, api, fixture, _ ->
            val ready = session.readyWorkspace()
            val catalog = openCatalog(ready)
            val source = sources.single()
            val chats = ready.chats
            withGate { gate ->
                fixture.beforeCatalog = { gate.hold() }
                source.invalidate(targeted)
                gate.awaitEntered()
                val id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
                api.rowEventTail() +=
                    41L to chatEventWire(id, 41, kind = "renamed", title = "Changed title")
                api.interceptCommandPath(
                    "/api/chat-threads/$CHAT_PERSONAL/relations/communications",
                ) {
                    jsonResponse(
                        """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Related","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}""",
                    )
                }
                source.invalidate(ChatChanges(list = true))
                chats.uiState.first { it.threads.any { row -> row.title == "Changed title" } }
                catalog.first {
                    it.relatedChats.confirmed?.rows()?.singleOrNull()?.title == "Related"
                }

                api.interceptCommandPath(
                    "/api/chat-threads/$CHAT_PERSONAL/relations/communications",
                ) {
                    jsonResponse("""{"items":[]}""")
                }
                api.setHistoryEvents(CHAT_PERSONAL, listOf(historyEventWire(id, 42)))
                source.invalidate(ChatChanges(messageThreads = setOf(CHAT_PERSONAL)))
                chats.history.uiState.first { it.confirmation?.cursor?.seqId == 42L }
                catalog.first { it.relatedChats.confirmed?.rows()?.isEmpty() == true }
                assertNotNull(catalog.value.reading)
            }
            catalog.first { it.reading == null }
            assertEquals(2, fixture.catalogScopes.size)
        }

    @Test
    fun onlyAConfirmedShareRefreshesTheOriginalCatalogOnce() =
        workspaceTest { session, _, fixture, sharing ->
            val ready = session.readyWorkspace()
            val catalog = openCatalog(ready)
            val owner = ready.sharing
            assertTrue(owner.open(CHAT_PERSONAL))
            val first = checkNotNull(owner.visit.value)
            assertFalse(owner.open(CHAT_PERSONAL, SHARE_ANSWER_ID))
            owner.close(first)
            assertTrue(owner.open(CHAT_PERSONAL, SHARE_ANSWER_ID))
            val visit = checkNotNull(owner.visit.value)
            owner.close(first)
            assertSame(visit, owner.visit.value)
            visit.state.first { it.canCreate }
            sharing.createStatus = 503
            sharing.linkAvailable = false
            visit.create()
            visit.state.first { it.outcomeUnconfirmed && it.progress == null }
            runCurrent()
            assertNull(catalog.value.reading)
            assertEquals(1, fixture.catalogScopes.size)

            fixture.removedCatalogIds = setOf(fixture.summary.id)
            sharing.linkAvailable = true
            visit.create()
            visit.state.first { it.link != null }
            catalog.first { it.page?.items?.none { item -> item.id == fixture.summary.id } == true }
            owner.close(visit)
            runCurrent()
            assertEquals(1, sharing.creates.size)
            assertEquals(
                listOf(CHAT_PERSONAL, CHAT_PERSONAL),
                fixture.catalogScopes.map { it.first },
            )
        }

    @Test
    fun replacingTheWorkspaceRetiresAnInFlightShare() = workspaceTest { session, api, _, _ ->
        val ready = session.readyWorkspace()
        openCatalog(ready)
        val owner = ready.sharing
        assertTrue(owner.open(CHAT_PERSONAL, SHARE_ANSWER_ID))
        val visit = checkNotNull(owner.visit.value)
        visit.state.first { it.canCreate }
        withGate { gate ->
            api.interceptCommandPath(
                "/api/chat-threads/$CHAT_PERSONAL/shared-threads/visibility",
                method = "POST",
            ) {
                gate.hold()
                null
            }
            visit.create()
            gate.awaitEntered()
            session.chooseWorkspace("org-b", session.uiState.value.generation)
            runCurrent()
            assertFalse(owner.available)
            assertNull(owner.visit.value)
            assertFalse(owner.open(CHAT_PERSONAL))
        }
        val next = session.readyWorkspace()
        assertEquals("org-b", next.identity.workspaceId)
        assertNull(next.sharing.visit.value)
        assertNull(visit.state.value.link)
    }

    private fun TestScope.startRealtime(ready: ReadyWorkspace) = ready.run {
        jobs += chats.viewModelScope.coroutineContext.job
        jobs += sharing.viewModelScope.coroutineContext.job
        jobs += chatArtifacts.viewModelScope.coroutineContext.job
        jobs += artifacts.viewModelScope.coroutineContext.job
        chats.activityForegroundChanged(true)
        updates.foreground(true)
        runCurrent()
    }

    private suspend fun TestScope.openCatalog(ready: ReadyWorkspace) = ready.run {
        startRealtime(ready)
        val list = chats.uiState.first { it.listPhase == ChatReadPhase.Ready }
        chats.history.open(list.threads.single { it.id == CHAT_PERSONAL })
        chats.history.uiState.first { it.phase == HistoryPhase.Ready }
        chatArtifacts.setActive(true, query)
        chatArtifacts.observeCatalog(query).also { catalog ->
            catalog.first {
                it.page != null && it.reading == null && it.relatedChats.confirmed != null
            }
        }
    }

    private fun workspaceTest(
        exercise:
            suspend TestScope.(
                SessionModel,
                ChatListApiFixture,
                ArtifactApiFixture,
                ConversationShareApiFixture,
            ) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val sharing = ConversationShareApiFixture(api)
            val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
            app.chatService = api.service
            app.workflows = api.service.workflowService
            val factory = WorkspaceSessionFactory { identity, tokens ->
                app.realtimeService = TestRealtimeService().also { sources += it }
                app.createWorkspaceSession(identity, tokens)
            }
            check(memberAuth(), extraScopes = { jobs }, workspaceFactory = factory) { session, _ ->
                runCurrent()
                exercise(session, api, fixture, sharing)
            }
        }
    }
}

package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceArtifactChangesTest : SessionModelTestFixture() {
    private val query = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
    private val targeted =
        ChatChanges(artifactDirectory = true, artifactThreads = setOf(CHAT_PERSONAL))
    private val sources = mutableListOf<TestRealtimeService>()
    private val jobs = mutableListOf<Job>()

    @Test
    fun filteringTheLoadedWorkspaceDirectoryDoesNotRequestAnotherSync() =
        workspaceTest { session, _, fixture, _ ->
            // Keep realtime stopped so its connection resync cannot overlap the filter.
            val model = session.readyWorkspace().artifacts
            jobs += model.viewModelScope.coroutineContext.job
            val all = ArtifactQuery()
            model.setActive(true, all)
            model.observeCatalog(all).first {
                it.page?.items?.any { item -> item.id == fixture.checklist.id } == true
            }
            val reads = fixture.syncReads.get()
            val images = ArtifactQuery(ArtifactFilter.Images)
            model.query(images)
            val filtered = model.observeCatalog(images).first { it.page != null }
            assertEquals(listOf(fixture.image.id), filtered.page?.items?.map { it.id })
            assertEquals(reads, fixture.syncReads.get())
        }

    @Test
    fun activeSearchFollowsTheSharedDirectoryAfterARealtimeChange() =
        workspaceTest { session, _, fixture, _ ->
            val ready = session.readyWorkspace()
            val search = ready.search
            jobs += search.viewModelScope.coroutineContext.job
            connectAndRemove(ready, fixture, ArtifactQuery(ArtifactFilter.Images), fixture.image.id)
            ready.artifacts.setActive(false)
            val reads = fixture.syncReads.get()
            search.update("summary", WorkspaceSearchType.All, artifactsAvailable = true)
            search.results.first {
                (it.artifacts as? SearchRead.Ready)?.rows?.singleOrNull()?.id == fixture.summary.id
            }

            fixture.removedCatalogIds += fixture.summary.id
            sources.single().invalidate(targeted)
            search.results.first { (it.artifacts as? SearchRead.Ready)?.rows?.isEmpty() == true }
            assertEquals(reads + 1, fixture.syncReads.get())
        }

    @Test
    fun workspaceDirectoryFollowsAnyChatAndReconnectOnlyInItsOwnWorkspace() =
        workspaceTest { session, _, fixture, _ ->
            val files = ArtifactQuery(ArtifactFilter.Files, keyword = "summary")
            suspend fun openDirectory(ready: ReadyWorkspace) =
                connectAndRemove(ready, fixture, files, fixture.summary.id)

            val directory = openDirectory(session.readyWorkspace())
            val source = sources.single()
            fixture.removedCatalogIds = emptySet()
            source.invalidate(ChatChanges(list = true, messageThreads = setOf(CHAT_PERSONAL)))
            expectCurrent { assertTrue(checkNotNull(directory.value.page).items.isEmpty()) }
            source.invalidate(
                ChatChanges(artifactDirectory = true, artifactThreads = setOf(CHAT_IN_PROJECT)),
            )
            directory.first { it.page?.items?.singleOrNull()?.id == fixture.summary.id }

            runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
            val workspace = session.readyWorkspace()
            assertEquals("org-b", workspace.identity.workspaceId)
            val next = openDirectory(workspace)
            fixture.removedCatalogIds = emptySet()
            runStep { source.invalidate(targeted) }
            assertTrue(checkNotNull(next.value.page).items.isEmpty())
            sources.last().invalidate()
            next.first { it.page?.items?.singleOrNull()?.id == fixture.summary.id }
        }

    @Test
    fun catalogFollowsItsThreadAndOnlyTheCurrentWorkspace() =
        workspaceTest { session, _, fixture, _ ->
            val first = openCatalog(session.readyWorkspace(), fixture)
            val initialReads = fixture.syncReads.get()
            val source = sources.single()
            fixture.removedCatalogIds = setOf(fixture.summary.id)
            source.invalidate(
                ChatChanges(
                    messageThreads = setOf(CHAT_IN_PROJECT),
                    artifactThreads = setOf(CHAT_IN_PROJECT),
                ),
            )
            expectCurrent { assertNull(first.value.reading) }
            assertFalse(first.value.relatedChats.checking)
            source.invalidate(targeted)
            first.first { it.page?.items?.none { item -> item.id == fixture.summary.id } == true }
            assertEquals(initialReads + 1, fixture.syncReads.get())

            runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
            val next = session.readyWorkspace()
            assertEquals("org-b", next.identity.workspaceId)
            val second = openCatalog(next, fixture)
            val reads = fixture.syncReads.get()
            fixture.removedCatalogIds = emptySet()
            runStep { source.invalidate() }
            assertNull(second.value.reading)
            sources.last().invalidate()
            second.first { it.page?.items?.any { item -> item.id == fixture.summary.id } == true }
            assertEquals(reads + 1, fixture.syncReads.get())
        }

    @Test
    fun workflowCreationRefreshesOnlyTheMatchingChatsExistingReferences() =
        workspaceTest { session, api, fixture, _ ->
            val workflows = WorkflowApiFixture(chats = api)
            val ready = session.readyWorkspace()
            val catalog = openCatalog(ready, fixture)
            val initialReads = fixture.syncReads.get()
            ready.chatArtifacts.relatedWorkflowIds(CHAT_PERSONAL, setOf(WORKFLOW_RELEASE))
            catalog.first {
                it.workflows.confirmed?.items?.singleOrNull()?.title == workflows.releaseTitle
            }
            workflows.releaseTitle = "Revised checklist"
            val source = sources.single()
            source.invalidate(ChatChanges(workflowThreads = setOf(CHAT_IN_PROJECT)))
            expectCurrent { assertFalse(catalog.value.workflows.checking) }
            source.invalidate(ChatChanges(workflowThreads = setOf(CHAT_PERSONAL)))
            catalog.first {
                it.workflows.confirmed?.items?.singleOrNull()?.title == workflows.releaseTitle
            }
            val actual = workflows.requests.count { it.requestUrl?.encodedPath == "/api/workflows" }
            assertEquals(2, actual)
            assertEquals(initialReads, fixture.syncReads.get())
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

            runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
            val current = openDirectory()
            server.releaseInCatalog = false
            val created = ChatChanges(workflowThreads = setOf(CHAT_PERSONAL))
            runStep { previous.invalidate(created) }
            assertFalse(current.value.catalogRefreshing)
            sources.last().invalidate(created)
            current.first { it.catalog?.none { item -> item.id == WORKFLOW_RELEASE } == true }
            server.releaseInCatalog = true
            sources.last().invalidate()
            current.first { it.catalog?.any { item -> item.id == WORKFLOW_RELEASE } == true }
            val actual = server.requests.count { it.requestUrl?.encodedPath == "/api/workflows" }
            assertEquals(4, actual)
        }

    @Test
    fun heldCatalogDoesNotBlockListHistoryOrRelatedChats() =
        workspaceTest { session, api, fixture, _ ->
            val ready = session.readyWorkspace()
            val catalog = openCatalog(ready, fixture)
            val initialReads = fixture.syncReads.get()
            val source = sources.single()
            val chats = ready.chats
            withGate { gate ->
                fixture.removedCatalogIds = setOf(fixture.summary.id)
                fixture.beforeSync = { gate.hold() }
                source.invalidate(targeted)
                gate.awaitEntered()
                val id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
                api.rowEventTail() += 41L to renamedChatWire(id, 41, "Changed title")
                val path = "/api/chat-threads/$CHAT_PERSONAL/relations/communications"
                api.interceptCommandPath(path) {
                    """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Related","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}"""
                        .toJsonResponse()
                }
                source.invalidate(ChatChanges(list = true))
                chats.uiState.first { it.threads.any { row -> row.title == "Changed title" } }
                catalog.first {
                    it.relatedChats.confirmed?.rows()?.singleOrNull()?.title == "Related"
                }

                api.interceptCommandPath(
                    "/api/chat-threads/$CHAT_PERSONAL/relations/communications",
                ) {
                    """{"items":[]}""".toJsonResponse()
                }
                api.setChatHistory(historyEventWire(id, 42))
                source.invalidate(ChatChanges(messageThreads = setOf(CHAT_PERSONAL)))
                ready.history.uiState.first { it.confirmation?.cursor?.seqId == 42L }
                catalog.first { it.relatedChats.confirmed?.rows()?.isEmpty() == true }
                assertTrue(
                    checkNotNull(catalog.value.page).items.any { it.id == fixture.summary.id },
                )
            }
            catalog.first { state ->
                state.page?.items?.none { it.id == fixture.summary.id } == true
            }
            assertEquals(initialReads + 1, fixture.syncReads.get())
        }

    @Test
    fun onlyAConfirmedShareRefreshesTheOriginalCatalogOnce() =
        workspaceTest { session, _, fixture, sharing ->
            val ready = session.readyWorkspace()
            val catalog = openCatalog(ready, fixture)
            val initialReads = fixture.syncReads.get()
            val owner = ready.sharing
            assertTrue(owner.open(CHAT_PERSONAL))
            val first = checkNotNull(owner.visit.value)
            assertFalse(owner.open(CHAT_PERSONAL, SHARE_ANSWER_ID))
            owner.close(first)
            assertTrue(owner.open(CHAT_PERSONAL, SHARE_ANSWER_ID))
            val visit = checkNotNull(owner.visit.value)
            owner.close(first)
            assertSame(visit, owner.visit.value)
            val preview = visit.state.first { it.canCreate }
            sharing.createStatus = 503
            sharing.linkAvailable = false
            visit.create(preview)
            val unconfirmed = visit.state.first { it.outcomeUnconfirmed && it.progress == null }
            expectCurrent { assertNull(catalog.value.reading) }
            assertEquals(initialReads, fixture.syncReads.get())

            fixture.removedCatalogIds = setOf(fixture.summary.id)
            sharing.linkAvailable = true
            visit.create(unconfirmed)
            visit.state.first { it.link != null }
            catalog.first { it.page?.items?.none { item -> item.id == fixture.summary.id } == true }
            runStep { owner.close(visit) }
            assertEquals(1, sharing.creates.size)
            assertEquals(initialReads + 1, fixture.syncReads.get())
        }

    @Test
    fun replacingTheWorkspaceRetiresAnInFlightShare() = workspaceTest { session, api, fixture, _ ->
        val ready = session.readyWorkspace()
        openCatalog(ready, fixture)
        val owner = ready.sharing
        assertTrue(owner.open(CHAT_PERSONAL, SHARE_ANSWER_ID))
        val visit = checkNotNull(owner.visit.value)
        val preview = visit.state.first { it.canCreate }
        withGate { gate ->
            val path = "/api/chat-threads/$CHAT_PERSONAL/shared-threads/visibility"
            api.interceptCommandPath(path, method = "POST") {
                gate.hold()
                null
            }
            visit.create(preview)
            gate.awaitEntered()
            runStep { session.chooseWorkspace("org-b", session.uiState.value.generation) }
            assertFalse(owner.available)
            assertNull(owner.visit.value)
            assertFalse(owner.open(CHAT_PERSONAL))
        }
        val next = session.readyWorkspace()
        assertEquals("org-b", next.identity.workspaceId)
        assertAllNull(next.sharing.visit.value, visit.state.value.link)
    }

    private fun TestScope.startRealtime(ready: ReadyWorkspace) = ready.run {
        jobs += chats.viewModelScope.coroutineContext.job
        jobs += history.viewModelScope.coroutineContext.job
        jobs += sharing.viewModelScope.coroutineContext.job
        jobs += chatArtifacts.viewModelScope.coroutineContext.job
        jobs += artifacts.viewModelScope.coroutineContext.job
        chats.activityForegroundChanged(true)
        runStep { updates.foreground(true) }
    }

    private suspend fun TestScope.connectAndRemove(
        ready: ReadyWorkspace,
        fixture: ArtifactApiFixture,
        filter: ArtifactQuery,
        id: String,
    ) = ready.run {
        artifacts.setActive(true, filter)
        val directory = artifacts.observeCatalog(filter)
        directory.first { it.page?.items?.singleOrNull()?.id == id }
        // Foreground can publish the directory before the connection resync arrives.
        fixture.removedCatalogIds += id
        startRealtime(ready)
        directory.first { it.page?.items?.isEmpty() == true }
        directory
    }

    private suspend fun TestScope.openCatalog(ready: ReadyWorkspace, fixture: ArtifactApiFixture) =
        ready.run {
            // The workspace image has no thread, so its removal leaves the chat rows intact.
            connectAndRemove(ready, fixture, ArtifactQuery(ArtifactFilter.Images), fixture.image.id)
            artifacts.setActive(false)
            fixture.removedCatalogIds -= fixture.image.id
            val list = chats.uiState.first { it.listPhase == ChatReadPhase.Ready }
            history.open(list.threads.single { it.id == CHAT_PERSONAL })
            history.uiState.first { it.phase == HistoryPhase.Ready }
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
    ): Unit =
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api).apply { install() }
            val sharing = ConversationShareApiFixture(api)
            val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
            app.workflows = api.service.workflowService
            val factory = WorkspaceSessionFactory { identity, tokens ->
                fixture.workspaceId = identity.workspaceId
                val session =
                    CanonicalWorkspaceSession(
                        api.identity.copy(workspaceId = identity.workspaceId),
                        WorkspaceTokenProvider { "fixture-token" },
                        ::testImageContext,
                        appVersion = TEST_APP_VERSION,
                    )
                app.chatService = session
                app.searchService = session.search
                app.realtimeService = TestRealtimeService().also { sources += it }
                val workspace = app.createWorkspaceSession(identity, tokens)
                object : WorkspaceSession by workspace {
                    override fun close() {
                        workspace.close()
                        session.close()
                    }
                }
            }
            check(memberAuth(), extraScopes = { jobs }, workspaceFactory = factory) { session, _ ->
                runStep { session.foregroundChanged(true) }
                exercise(session, api, fixture, sharing)
            }
        }
}

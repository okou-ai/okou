package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.artifacts.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.SearchMessageHit as MessageHit
import ai.okou.android.chat.WorkspaceSearchModel as SearchModel
import ai.okou.android.connectors.*
import ai.okou.android.connectors.ConnectorEntry as Entry
import ai.okou.android.connectors.ConnectorMatches as Matches
import ai.okou.android.connectors.ConnectorTarget as Target
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.state.ConnectorDirectoryScope as Scope
import ai.okou.android.workflows.*
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import java.io.File
import kotlin.coroutines.*
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceSearchModelTest {
    @get:Rule val temporary = TemporaryFolder()

    private val identity = WorkspaceIdentity("https://api.okou.ai/", "user", "session", "org")

    @Test
    fun sameQueryUsesTheCurrentPreviewSettingWithoutRestartingArtifacts() = runTest {
        val html = "<p id='Roadmap'>Roadmap</p>"
        val source = "```html-preview\n$html\n```"
        val matches = Regex("Roadmap").findAll(source).map { it.range }.toList()
        withModel(
            messages = { _, enabled ->
                val excerpt = workspaceSearchMessageExcerpt(source, matches, enabled)
                listOf(MessageHit("thread", 23, excerpt.text, excerpt.ranges, excerpt.sourceRange))
            },
        ) { model ->
            model.update("Roadmap", WorkspaceSearchType.All, artifactsAvailable = true)
            advanceAndRun(300)
            val artifacts = model.artifacts
            val code = (model.messages as SearchRead.Ready).rows.single()
            assertEquals(html, code.content)
            assertEquals(matches.first(), code.sourceRange)

            val type = WorkspaceSearchType.All
            model.update("Roadmap", type, artifactsAvailable = true, htmlPreviewEnabled = true)
            advanceAndRun(300)
            val preview = (model.messages as SearchRead.Ready).rows.single()
            assertEquals("Roadmap", preview.content)
            assertEquals(matches.last(), preview.sourceRange)
            assertSame(artifacts, model.artifacts)
        }
    }

    @Test
    fun obsoleteMessagesCannotPublishAndReturningToScopeRechecksOnlyTheCurrentKeyword() = runTest {
        val requests = mutableListOf<String>()
        val pending = mutableMapOf<String, Continuation<List<MessageHit>>>()
        val hit = messageHit("current")
        withModel(
            messages = { keyword, _ ->
                // Hold a response independently of cancellation to exercise the consumer's fence.
                suspendCoroutine {
                    requests.add(keyword)
                    pending[keyword] = it
                }
            },
        ) { model ->
            try {
                model.update("older", WorkspaceSearchType.All)
                advanceTimeBy(299)
                assertEquals(SearchRead.Scheduled, model.messages)
                assertNull(model.messagesStartedAt)
                assertTrue(requests.isEmpty())
                model.update("older", WorkspaceSearchType.Chats)
                expectAfter(1) { assertEquals(SearchRead.Scheduled, model.messages) }
                assertTrue(requests.isEmpty())

                runStep { model.update("older", WorkspaceSearchType.Messages) }
                assertEquals(SearchRead.Loading, model.messages)
                val earlierStart = checkNotNull(model.messagesStartedAt)
                model.update("older", WorkspaceSearchType.All)
                assertSame(earlierStart, model.messagesStartedAt)
                assertEquals(listOf("older"), requests)
                model.update("current", WorkspaceSearchType.Messages)
                assertNull(model.messagesStartedAt)
                advanceAndRun(300)
                assertNotSame(earlierStart, checkNotNull(model.messagesStartedAt))
                pending.remove("current")!!.resume(listOf(hit))
                pending.remove("older")!!.resume(listOf(hit.copy(content = "obsolete")))
                expectCurrent { assertEquals(SearchRead.Ready(listOf(hit)), model.messages) }
                assertNull(model.messagesStartedAt)
                model.update("current", WorkspaceSearchType.Chats)
                advanceTimeBy(300)
                assertEquals(listOf("older", "current"), requests)
                model.update("current", WorkspaceSearchType.Messages)
                advanceAndRun(300)
                runStep { pending.remove("current")!!.resume(listOf(hit)) }
                assertEquals(listOf("older", "current", "current"), requests)
                assertEquals(SearchRead.Ready(listOf(hit)), model.messages)
            } finally {
                pending.values.forEach { it.resume(emptyList()) }
            }
        }
    }

    @Test
    fun temporaryMessageReadRecoversForTheSameQueryWithServerBackoff() = runTest {
        val requests = mutableListOf<String>()
        val hit = messageHit()
        withModel(
            messages = { keyword, _ ->
                requests.add(keyword)
                when (requests.size) {
                    1 -> throw httpError(503, retryAfter = 1L)
                    2 -> throw httpError(429, retryAfter = 12L)
                    else -> listOf(hit)
                }
            },
        ) { model ->
            model.update("launch", WorkspaceSearchType.Messages)
            expectAfter(300) { assertEquals(listOf("launch"), requests) }
            assertEquals(SearchRead.Retrying, model.messages)
            val startedAt = checkNotNull(model.messagesStartedAt)
            expectAfter(999) { assertEquals(1, requests.size) }
            expectAfter(1) { assertEquals(2, requests.size) }
            assertEquals(SearchRead.Retrying, model.messages)
            assertSame(startedAt, model.messagesStartedAt)
            expectAfter(11_999) { assertEquals(2, requests.size) }

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            expectAfter(1) { assertEquals(2, requests.size) }
            assertEquals(SearchRead.Retrying, model.messages)

            runStep { model.update("launch", WorkspaceSearchType.Messages) }
            assertEquals(listOf("launch", "launch", "launch"), requests)
            assertEquals(SearchRead.Ready(listOf(hit)), model.messages)
        }
    }

    @Test
    fun refreshKeepsConfirmedMessagesThroughTwoRetriesAndDropsThemWhenAccessIsLost() = runTest {
        val hit = messageHit()
        var requests = 0
        withModel(
            messages = { _, _ ->
                when (++requests) {
                    1 -> listOf(hit)
                    in 2..4 -> throw httpError(503)
                    else -> throw httpError(403)
                }
            },
        ) { model ->
            model.update("launch", WorkspaceSearchType.Messages)
            advanceAndRun(300)
            val confirmed = SearchRead.Ready(listOf(hit))
            assertEquals(confirmed, model.messages)

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            assertEquals(confirmed, model.messages)
            model.update("launch", WorkspaceSearchType.Messages)
            assertEquals(confirmed.copy(refresh = SearchRefresh.Scheduled), model.messages)
            expectAfter(300) { assertEquals(2, requests) }
            assertEquals(confirmed.copy(refresh = SearchRefresh.Reading), model.messages)

            expectAfter(3_000) { assertEquals(3, requests) }
            assertEquals(confirmed.copy(refresh = SearchRefresh.Reading), model.messages)

            expectAfter(3_000) { assertEquals(4, requests) }
            assertEquals(confirmed.copy(refresh = SearchRefresh.Failed), model.messages)

            advanceTimeBy(60_000)
            assertEquals(4, requests)

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            model.update("launch", WorkspaceSearchType.Messages)
            expectAfter(300) { assertEquals(5, requests) }
            assertEquals(SearchRead.AccessLost, model.messages)
        }
    }

    @Test
    fun artifactsSearchRunsOnlyInAllScopeWithSinglePage() = runTest {
        val first = SearchArtifactHit("first", "Release plan", ArtifactKind.File)
        val calls = mutableListOf<String>()
        withModel(
            artifacts = { keyword ->
                calls.add(keyword)
                when (keyword) {
                    "release" -> SearchArtifactPage(listOf(first), "page-two")
                    else -> SearchArtifactPage(emptyList(), null)
                }
            },
        ) { model ->
            model.update("release", WorkspaceSearchType.Artifacts, artifactsAvailable = true)
            expectAfter(300) { assertTrue(calls.isEmpty()) }

            model.update("release", WorkspaceSearchType.All, artifactsAvailable = true)
            advanceAndRun(300)
            assertEquals(SearchRead.Ready(listOf(first), "page-two"), model.artifacts)
            assertEquals(listOf("release"), calls)

            model.update("release", WorkspaceSearchType.Chats, artifactsAvailable = true)
            model.update("release", WorkspaceSearchType.Artifacts, artifactsAvailable = true)
            model.catalogRefreshed(ArtifactQuery(ArtifactFilter.Images, "release"))
            model.catalogRefreshed(ArtifactQuery(keyword = "release", chatThreadId = "chat"))
            model.catalogRefreshed(ArtifactQuery(keyword = "other"))
            assertEquals(SearchRead.Ready(listOf(first), "page-two"), model.artifacts)

            model.catalogRefreshed(ArtifactQuery(keyword = "release"))
            assertEquals(SearchRead.Scheduled, model.artifacts)
            expectAfter(300) { assertEquals(listOf("release"), calls) }

            model.update("history", WorkspaceSearchType.All, artifactsAvailable = true)
            advanceAndRun(300)
            assertEquals(SearchRead.Ready(emptyList<SearchArtifactHit>()), model.artifacts)
            assertEquals(listOf("release", "history"), calls)
        }
    }

    @Test
    fun catalogDenialRejectsLateArtifactsAndKeepsMessagesUntilAuthorizedReentry() = runTest {
        val message = messageHit()
        val fresh = SearchArtifactHit("new", "Launch notes", ArtifactKind.File)
        var pending: Continuation<SearchArtifactPage>? = null
        withModel(
            messages = { _, _ -> listOf(message) },
            artifacts = { suspendCoroutine { pending = it } },
        ) { model ->
            try {
                model.update("launch", WorkspaceSearchType.All, artifactsAvailable = true)
                expectAfter(300) { assertEquals(SearchRead.Loading, model.artifacts) }
                model.update("launch", WorkspaceSearchType.Artifacts, artifactsAvailable = true)
                model.evictDeniedArtifacts()
                assertEquals(SearchRead.AccessLost, model.artifacts)
                assertNull(model.results.value.artifactsReadStartedAt)
                assertEquals(SearchRead.Ready(listOf(message)), model.messages)

                // The transport completes even though its owner cancelled the request.
                checkNotNull(pending)
                    .resume(SearchArtifactPage(listOf(fresh.copy(id = "old")), "more"))
                pending = null
                expectCurrent { assertEquals(SearchRead.AccessLost, model.artifacts) }

                model.update("launch", WorkspaceSearchType.All, artifactsAvailable = true)
                advanceAndRun(300)
                checkNotNull(pending).resume(SearchArtifactPage(listOf(fresh), null))
                pending = null
                expectCurrent { assertEquals(SearchRead.Ready(listOf(fresh)), model.artifacts) }
            } finally {
                pending?.resume(SearchArtifactPage(emptyList(), null))
            }
        }
    }

    @Test
    fun recentsAreBoundedAndStayInTheSameAccountAndWorkspaceAcrossSessions() = runTest {
        val file = temporary.root.resolve("recents.preferences_pb")
        withStore(file) { store ->
            repeat(10) { store.record(identity, "chat$it") }
            store.record(identity, "chat2")
            store.record(identity.copy(workspaceId = "other"), "other-chat")
        }
        withStore(file) { store ->
            val expected =
                listOf("chat2", "chat9", "chat8", "chat7", "chat6", "chat5", "chat4", "chat3")
            assertEquals(expected, store.observe(identity.copy(sessionId = "renewed")).first())
            val expectedList = listOf("other-chat")
            assertEquals(expectedList, store.observe(identity.copy(workspaceId = "other")).first())
            val expectedValue = emptyList<String>()
            assertEquals(expectedValue, store.observe(identity.copy(userId = "other")).first())
        }
    }

    @Test
    fun openingAnArchivedChatPreservesTheEightRecentVisits() = runTest {
        withStore(temporary.root.resolve("recents.preferences_pb")) { store ->
            repeat(RecentSearchChatLimit) { store.record(identity, "chat$it") }
            val expected = store.observe(identity).first()
            withModel(recents = store) { model ->
                val chat =
                    testConfirmedChat(id = "archived", title = "Archived chat", archived = true)
                runStep { model.opened(chat) }
                assertEquals(expected, store.observe(identity).first())

                model.opened(chat.copy(archived = false))
                assertEquals(
                    listOf(chat.id) + expected.dropLast(1),
                    store.observe(identity).first { it.firstOrNull() == chat.id },
                )
            }
        }
    }

    @Test
    fun connectorSearchCatalogDeduplicatesConnectedAndMatchesAccountIdentity() {
        val calendar =
            Entry("google-calendar", "Google Calendar", "Schedule events", "Meetings", 1L, null)
        val slack = Entry("slack", "Slack", "Team messaging", "Collaboration", 2L, null)
        val calendarAccount = connectorAccount("acct-1", "Work schedule", "team@example.com")
        val filter = checkNotNull(ConnectorBrowseFilter.of("team@example.com", null))
        val state = connectorState(filter, calendar to calendarAccount, listOf(calendar, slack))
        val result = state.searchConnectors("team@example.com") as SearchRead.Ready
        assertEquals(listOf("google-calendar", "slack"), result.rows.map { it.slug })
        assertEquals(listOf(calendarAccount), result.rows.first().accounts)
    }

    @Test
    fun connectorTotalsRequireOnlyTheReadsForTheCurrentScopeAndFilter() {
        val slack = Entry("slack", "Slack", "Team messaging", "chat", 1L, null)
        val account = connectorAccount("work", "Operations", "ops@example.com")
        val filter = checkNotNull(ConnectorBrowseFilter.of("slack", null))
        val state = connectorState(filter, slack to account, listOf(slack))
        val hit = SearchConnectorHit(slack, listOf(account))
        val pending = state.copy(customConnectors = ConnectorRead())
        val ready = SearchRead.Ready(listOf(hit))
        val reading = ready.copy(refresh = SearchRefresh.Reading)
        assertEquals(reading, pending.searchConnectors("slack", includePartial = true))
        val failed =
            state.copy(customConnectors = ConnectorRead(failure = ConnectorReadFailure.Network))
        assertEquals(ready.copy(refresh = SearchRefresh.Failed), failed.searchConnectors("slack"))
        val connected = failed.searchConnectors("ops@example.com", Scope.Connected, filter = null)
        assertEquals(ready, connected)
        val category = checkNotNull(ConnectorBrowseFilter.of("slack", "chat"))
        assertEquals(SearchRead.Loading, state.searchConnectors("slack", Scope.All, category))
        val byCategory = pending.copy(matches = checkNotNull(state.matches).copy(filter = category))
        assertEquals(ready, byCategory.searchConnectors("slack", Scope.All, category))
        val custom = state.copy(connected = ConnectorRead())
        val empty = SearchRead.Ready(emptyList<SearchConnectorHit>())
        assertEquals(empty, custom.searchConnectors("slack", Scope.Custom, filter = null))
    }

    @Test
    fun serverKeywordMatchedConnectedServiceStaysInConnectedHitsAndCatalogSection() {
        val slack =
            Entry(
                "slack",
                "Slack",
                "Team messaging and channel notifications",
                "communication",
                2L,
                null,
            )
        val discord =
            Entry(
                "discord",
                "Discord",
                "Community messaging and voice channels",
                "communication",
                1L,
                null,
            )
        val slackAccount = connectorAccount("acct-slack", "Okou HQ", "ops@okou.ai")
        val filter = checkNotNull(ConnectorBrowseFilter.of("messaging", null))
        val state = connectorState(filter, slack to slackAccount, listOf(discord, slack))

        val searchHits = state.searchConnectors("messaging") as SearchRead.Ready
        assertEquals(listOf("slack", "discord"), searchHits.rows.map { it.slug })
        assertEquals(listOf(slackAccount), searchHits.rows.first().accounts)

        val sections = checkNotNull(state.connectorCatalog(Scope.All, filter, "messaging").sections)
        assertEquals(listOf("slack"), sections.connected.map { it.slug })
        assertEquals(listOf("discord"), sections.discover.map { it.slug })
        assertEquals(ConnectorsR.string.connector_discover, sections.discoverHeading)
    }

    @Test
    fun connectedCategoryNeedsDiscoveryOnlyForConnectedBuiltins() {
        val category = checkNotNull(ConnectorBrowseFilter.of("", "chat"))
        val custom = Entry("billing", "Billing", "", null, null, null, Target.Custom("billing"))
        val builtin = Entry("slack", "Slack", "", "chat", 1L, null)
        val account = connectorAccount("work", "Work", "ops@example.com")
        fun search(entry: Entry) =
            connectorState(category, entry to account, emptyList())
                .copy(
                    matches =
                        Matches(category, ConnectorRead(failure = ConnectorReadFailure.Network)),
                )
                .searchConnectors("ops", Scope.Connected, category)

        assertEquals(SearchRead.Ready(emptyList<SearchConnectorHit>()), search(custom))
        assertEquals(SearchRead.Failed, search(builtin))
    }

    @Test
    fun customConnectorsAppearInSearchCatalogAndDirectoryScopesExcludingIntegrationManaged() {
        val visibleCustom =
            CustomConnectorDefinition(
                id = "custom-billing",
                slug = "billing-api",
                displayName = "Billing API",
                iconDataUrl = null,
                authMode = CustomConnectorAuthMode.Manual,
                fields = emptyList(),
                integrationManaged = false,
                managedStatus = null,
                updatedAt = Instant.parse("2026-12-14T00:00:00Z"),
                kind = CustomConnectorKind.Http,
                prefixTemplates = listOf("https://billing.internal/v1"),
            )
        val managedFeishu =
            CustomConnectorDefinition(
                id = "custom-feishu",
                slug = "feishu-managed",
                displayName = "Billing Feishu",
                iconDataUrl = null,
                authMode = CustomConnectorAuthMode.OAuth,
                fields = emptyList(),
                integrationManaged = true,
                managedStatus = null,
                updatedAt = Instant.parse("2026-12-14T00:00:00Z"),
                kind = CustomConnectorKind.Http,
                prefixTemplates = listOf("https://open.feishu.cn"),
            )
        val filter = checkNotNull(ConnectorBrowseFilter.of("billing", null))
        val state =
            ConnectorUiState(
                connected = ConnectorRead(emptyMap()),
                customConnectors = ConnectorRead(listOf(visibleCustom, managedFeishu)),
                matches = Matches(filter, ConnectorRead(ConnectorBrowse(emptyList(), emptySet()))),
            )

        val searchHits = state.searchConnectors("billing") as SearchRead.Ready
        assertEquals(listOf(Target.Custom("custom-billing")), searchHits.rows.map { it.target })

        val customScope = checkNotNull(state.connectorCatalog(Scope.Custom, null, "").sections)
        val expected = listOf(Target.Custom("custom-billing"))
        assertEquals(expected, customScope.discover.map { it.target })
        assertNull(customScope.discoverHeading)
    }

    @Test
    fun sessionFailureAndArtifactDenialStopBoundedRetryWithoutExtraAttempts() = runTest {
        val reported = mutableListOf<Exception>()
        var catalogDenied = 0
        var messageCalls = 0
        var artifactCalls = 0
        withModel(
            messages = { _, _ ->
                when (++messageCalls) {
                    1 -> throw httpError(401)
                    else -> throw ApiFailure.UpdateRequired(RequiredUpdate("2.0.0"))
                }
            },
            artifacts = {
                artifactCalls++
                throw httpError(403)
            },
            onFailure = { reported += it },
            onCatalogDenied = { catalogDenied++ },
        ) { model ->
            model.update("launch", WorkspaceSearchType.All, artifactsAvailable = true)
            expectAfter(300) { assertEachCount(1, messageCalls, artifactCalls, catalogDenied) }
            assertTrue(reported.single() is ApiFailure.Http)
            assertEquals(SearchRead.AccessLost, model.messages)
            assertNull(model.messagesStartedAt)

            expectAfter(60_000) { assertEachCount(1, messageCalls, artifactCalls) }

            model.update("upgrade", WorkspaceSearchType.Messages)
            expectAfter(300) { assertEachCount(2, messageCalls, reported.size) }
            assertTrue(reported.last() is ApiFailure.UpdateRequired)
            assertEquals(SearchRead.AccessLost, model.messages)
            assertNull(model.messagesStartedAt)
        }
    }

    @Test
    fun workflowSearchCatalogReflectsReadStateRefreshAndVisibilityOrdering() {
        val started = TimeSource.Monotonic.markNow()
        val shared =
            workflowSummary(
                id = "shared-wf",
                visibility = WorkflowVisibility.Public,
                name = "release-shared",
                displayName = "Shared release",
                description = "Shared release notes",
                canManage = false,
            )
        val sharedSecond =
            workflowSummary(
                id = "shared-b",
                visibility = WorkflowVisibility.Public,
                name = "release-shared-b",
                displayName = "Shared release B",
                description = "Secondary release notes",
                canManage = false,
            )
        val privateWorkflow =
            workflowSummary(
                id = "private-wf",
                visibility = WorkflowVisibility.Private,
                name = "release-private",
                displayName = "Private release",
                description = "Personal checklist",
            )
        val rows = listOf(shared, sharedSecond, privateWorkflow)

        assertEquals(SearchRead.Loading, WorkflowState().searchCatalog("release"))
        val actualWorkflowState = WorkflowState(catalogStartedAt = started).searchCatalog("release")
        assertEquals(SearchRead.Loading, actualWorkflowState)
        val actual =
            WorkflowState(catalogFailure = WorkflowReadFailure.Failed(1)).searchCatalog("release")
        assertEquals(SearchRead.Failed, actual)
        val actualValue =
            WorkflowState(catalogFailure = WorkflowReadFailure.Unavailable).searchCatalog("release")
        assertEquals(SearchRead.AccessLost, actualValue)

        val refreshing =
            WorkflowState(catalog = rows, catalogStartedAt = started).searchCatalog("release")
                as SearchRead.Ready
        assertEquals(SearchRefresh.Reading, refreshing.refresh)
        assertEquals(listOf("private-wf", "shared-wf", "shared-b"), refreshing.rows.map { it.id })

        val failedRefresh =
            WorkflowState(catalog = rows, catalogFailure = WorkflowReadFailure.Failed(2))
                .searchCatalog("checklist") as SearchRead.Ready
        assertEquals(SearchRefresh.Failed, failedRefresh.refresh)
        assertEquals(listOf("private-wf"), failedRefresh.rows.map { it.id })

        val idleUnmatched =
            WorkflowState(catalog = rows).searchCatalog("unmatched") as SearchRead.Ready
        assertEquals(SearchRefresh.Idle, idleUnmatched.refresh)
        assertEquals(emptyList<SearchWorkflowHit>(), idleUnmatched.rows)
    }

    private val SearchModel.messages
        get() = results.value.messages

    private val SearchModel.artifacts
        get() = results.value.artifacts

    private val SearchModel.messagesStartedAt
        get() = results.value.messagesReadStartedAt

    private suspend fun TestScope.withModel(
        messages: suspend (String, Boolean) -> List<MessageHit> =
            EmptyWorkspaceSearchService::searchMessages,
        artifacts: suspend (String) -> SearchArtifactPage = {
            EmptyWorkspaceSearchService.searchArtifacts(it)
        },
        recents: SearchRecentChatsStore? = null,
        onFailure: (Exception) -> Unit = { throw it },
        onCatalogDenied: (() -> Unit)? = null,
        block: suspend TestScope.(SearchModel) -> Unit,
    ) {
        val service =
            object : WorkspaceSearchService {
                override suspend fun searchMessages(keyword: String, htmlPreviewEnabled: Boolean) =
                    messages(keyword, htmlPreviewEnabled)

                override suspend fun searchArtifacts(keyword: String) = artifacts(keyword)
            }
        withTestMain(StandardTestDispatcher(testScheduler)) {
            val store = ViewModelStore()
            val searchModel =
                SearchModel(service, identity, recents, { true }, onFailure, onCatalogDenied)
            val model = store.own("search", searchModel)
            try {
                block(model)
            } finally {
                store.clear()
            }
        }
    }

    private fun messageHit(content: String = "launch") =
        MessageHit("thread", 23, content, listOf(0..content.lastIndex))

    private fun connectorAccount(id: String, displayName: String, identity: String) =
        ConnectorSavedAccount(
            id = id,
            authMethod = "oauth",
            displayName = displayName,
            identities = listOf(identity),
            status = ConnectorAccountStatus.Connected,
        )

    private fun ConnectorUiState.searchConnectors(
        keyword: String,
        scope: Scope = Scope.All,
        filter: ConnectorBrowseFilter? = ConnectorBrowseFilter.of(keyword, null),
        includePartial: Boolean = false,
    ) = searchCatalog(connectorCatalog(scope, filter, keyword, includePartial))

    private fun connectorState(
        filter: ConnectorBrowseFilter,
        connected: Pair<Entry, ConnectorSavedAccount>,
        matches: List<Entry>,
    ) =
        ConnectorUiState(
            connected =
                ConnectorRead(
                    mapOf(
                        connected.first.target to
                            ConnectedService(connected.first, listOf(connected.second)),
                    ),
                ),
            customConnectors = ConnectorRead(emptyList()),
            matches = Matches(filter, ConnectorRead(ConnectorBrowse(matches, emptySet()))),
        )

    private fun workflowSummary(
        id: String,
        visibility: WorkflowVisibility,
        name: String = id,
        displayName: String = "Daily $id",
        description: String = "Automate $id",
        canManage: Boolean = true,
    ) =
        WorkflowCatalogItem(
            command = ComposerWorkflow(id, name, displayName, description),
            visibility = visibility,
            canManage = canManage,
        )

    private suspend fun withStore(file: File, run: suspend (SearchRecentChatsStore) -> Unit) =
        coroutineScope {
            val job = Job(coroutineContext[Job])
            val scope = CoroutineScope(coroutineContext + job)
            val preferences = PreferenceDataStoreFactory.create(scope = scope) { file }
            val store = SearchRecentChatsStore(preferences)
            try {
                run(store)
            } finally {
                job.cancelAndJoin()
            }
        }
}

class WorkspaceSearchProjectionTest {
    private val confirmed = ChatListUiState(confirmedAt = 1)

    @Test
    fun blankSearchUsesOnlyAuthorizedRecentsAndFallsBackWhenTheyDisappear() {
        val chats =
            listOf(
                testConfirmedChat("hidden", hidden = true),
                testConfirmedChat("archived", archived = true),
            ) + (1..10).map { testConfirmedChat("chat-$it") }
        val search =
            WorkspaceSearchProjection(
                "",
                WorkspaceSearchType.All,
                remote = WorkspaceSearchResults(messages = SearchRead.Loading),
                workflowResults = SearchRead.Failed,
            )
        val saved = listOf("chat-7", "hidden", "archived", "missing", "chat-2")
        val recent = search.chats(chats, saved, "New chat")
        assertEquals(listOf("chat-7", "chat-2"), recent.map { it.id })
        val groups =
            search.groups(
                confirmed,
                recent,
                groupSearchMessages(chats, search.messageHits),
                search.topMatches(),
            )
        assertNull(groups.heading(WorkspaceSearchType.Chats).count)
        assertEquals(
            SearchOutcome.Results,
            SearchStatus(search, confirmed, emptySet(), emptySet(), groups).outcome,
        )
        val fallback = search.chats(chats, listOf("hidden", "missing"), "New chat")
        assertEquals((1..8).map { "chat-$it" }, fallback.map { it.id })
    }

    @Test
    fun chatTitlesUseTheLocalizedFallbackAndKeepArchivedMatches() {
        val chats =
            listOf(
                testConfirmedChat("hidden", "NEW", hidden = true),
                testConfirmedChat("archive", "News", archived = true),
                testConfirmedChat("blank", " "),
                testConfirmedChat("other", "Notes"),
            )
        val search =
            WorkspaceSearchProjection(
                "new",
                WorkspaceSearchType.Chats,
                workflowResults = SearchRead.Loading,
            )
        val result = search.chats(chats, emptyList(), "New chat")
        assertEquals(listOf("archive", "blank"), result.map { it.id })
        val messages = groupSearchMessages(chats, search.messageHits)
        val groups = search.groups(confirmed, result, messages, search.topMatches())
        assertEquals(SearchCount(2), groups.heading(WorkspaceSearchType.Chats).count)
        val retry =
            ChatListUiState(confirmedAt = 1, listReadFailure = ChatListReadFailure.NeedsRetry)
        val saved = search.groups(retry, result, messages, search.topMatches())
        assertNull(saved.heading(WorkspaceSearchType.Chats).count)
        val status = SearchStatus(search, retry, emptySet(), emptySet(), saved)
        assertEquals(SearchOutcome.Partial, status.outcome)
        assertTrue(status.localChatFailure)
    }

    @Test
    fun missingThreadsDelayTheTotalButHiddenThreadsNeverContribute() {
        val chats =
            listOf(
                testConfirmedChat("a"),
                testConfirmedChat("b"),
                testConfirmedChat("hidden", hidden = true),
            )
        val hits =
            listOf("b", "missing", "a", "hidden", "b", "missing").mapIndexed { i, id ->
                MessageHit(id, i.toLong(), "hit $i", listOf(0..2))
            }
        val search =
            WorkspaceSearchProjection(
                "hit",
                WorkspaceSearchType.Messages,
                remote = WorkspaceSearchResults("hit", SearchRead.Ready(hits)),
            )
        val early = groupSearchMessages(chats, search.messageHits)
        assertEquals(setOf("missing"), early.missingChatIds)
        assertEquals(listOf(hits[0], hits[2]), early.rows.map { it.message })
        assertEquals(listOf(2, 1), early.rows.map { it.matches })
        val incomplete = search.groups(confirmed, emptyList(), early, emptyList())
        assertNull(incomplete.heading(WorkspaceSearchType.Messages).count)
        val waiting = SearchStatus(search, confirmed, early.missingChatIds, emptySet(), incomplete)
        assertEquals(SearchOutcome.Pending, waiting.outcome)
        assertTrue(waiting.waitingForResult("message:missing"))
        assertEquals(SearchItem.Loading.Messages, waiting.loadingRow)
        val unavailable =
            SearchStatus(search, confirmed, early.missingChatIds, setOf("missing"), incomplete)
        assertEquals(SearchOutcome.Partial, unavailable.outcome)
        val late = groupSearchMessages(chats + testConfirmedChat("missing"), search.messageHits)
        val complete = search.groups(confirmed, emptyList(), late, emptyList())
        assertEquals(
            listOf("message:b", "message:missing", "message:a"),
            complete.filter { it.isResult }.map { it.key },
        )
        assertEquals(SearchCount(5), complete.heading(WorkspaceSearchType.Messages).count)
        assertEquals(
            SearchOutcome.Results,
            SearchStatus(search, confirmed, late.missingChatIds, emptySet(), complete).outcome,
        )
    }

    @Test
    fun topMatchesPreferExactThenPersonalThenStableKeysAcrossDirectories() {
        val workflows =
            listOf(
                workflow("prefix", "build more", personal = true),
                workflow("shared", "build"),
                workflow("mine", "Build", personal = true),
            )
        val computers =
            listOf(
                SearchComputerHit(RemoteDeviceItem("a", "Build", false, sharedWithMe = true)),
                SearchComputerHit(RemoteDeviceItem("z", "Build", false)),
            )
        val connector = SearchConnectorHit(Entry("tool", "BUILD", "", null, null, null))
        val search =
            WorkspaceSearchProjection(
                "build",
                WorkspaceSearchType.All,
                workflowResults = SearchRead.Ready(workflows),
                connectorResults = SearchRead.Ready(listOf(connector)),
                computerResults = SearchRead.Ready(computers),
            )
        val groups = search.directoryGroups()
        assertEquals(
            listOf(
                "group:All",
                "computer:z",
                "workflow:mine",
                "group:Workflows",
                "workflow:prefix",
                "workflow:shared",
                "group:Connectors",
                "connector:builtin:tool",
                "group:Computers",
                "computer:a",
            ),
            groups.map { it.key },
        )
        assertTrue(groups.heading(WorkspaceSearchType.Workflows).more)
        assertEquals(SearchCount(3), groups.heading(WorkspaceSearchType.Workflows).count)
        assertEquals(SearchCount(2), groups.heading(WorkspaceSearchType.Computers).count)
        assertFalse(groups.heading(WorkspaceSearchType.Connectors).more)
    }

    @Test
    fun exactConnectorOutranksAPersonalPrefixAndNeitherLeavesAnEmptyHeading() {
        val search =
            WorkspaceSearchProjection(
                "git",
                WorkspaceSearchType.All,
                workflowResults =
                    SearchRead.Ready(listOf(workflow("mine", "git-status", personal = true))),
                connectorResults =
                    SearchRead.Ready(
                        listOf(
                            SearchConnectorHit(Entry("git", "Git", "", null, null, null)),
                        ),
                    ),
            )
        assertEquals(
            listOf("group:All", "connector:builtin:git", "workflow:mine"),
            search.directoryGroups().map { it.key },
        )
    }

    @Test
    fun commandPromotionsAndPagedArtifactsKeepTheirFullCountsAndPreviewLimits() {
        val workflows = (1..5).map { workflow("w$it", "run$it") }
        val files = listOf(SearchArtifactHit("file", "Run", ArtifactKind.File))
        val search =
            WorkspaceSearchProjection(
                "/run",
                WorkspaceSearchType.All,
                remote =
                    WorkspaceSearchResults(
                        "/run",
                        SearchRead.Ready(emptyList()),
                        SearchRead.Ready(files, nextCursor = "next"),
                    ),
                workflowResults = SearchRead.Ready(workflows),
                artifactsAvailable = true,
            )
        val groups = search.directoryGroups()
        assertEquals(
            listOf("workflow:w1", "workflow:w2", "workflow:w3", "workflow:w4", "artifact:file"),
            groups.filter { it.isResult }.map { it.key },
        )
        assertEquals(SearchCount(5), groups.heading(WorkspaceSearchType.Workflows).count)
        val artifacts = groups.heading(WorkspaceSearchType.Artifacts)
        assertEquals(SearchCount(1, hasMore = true), artifacts.count)
        assertTrue(artifacts.more)
    }

    @Test
    fun staleMessagesStayScheduledAndAccessLossPreventsRetainingEmpty() {
        val stale =
            WorkspaceSearchResults(
                "old",
                SearchRead.Ready(listOf(MessageHit("a", 3, "old", emptyList()))),
            )
        val search = WorkspaceSearchProjection("new", WorkspaceSearchType.Messages, remote = stale)
        assertTrue(search.messageHits.isEmpty())
        val status = SearchStatus(search, confirmed, emptySet(), emptySet(), emptyList())
        assertEquals(SearchOutcome.Pending, status.outcome)
        assertFalse(status.reading)
        assertTrue(status.canRetainEmpty)
        val denied =
            WorkspaceSearchProjection(
                "new",
                WorkspaceSearchType.All,
                remote = stale,
                connectorResults = SearchRead.AccessLost,
            )
        val pending = SearchStatus(denied, confirmed, emptySet(), emptySet(), emptyList())
        assertEquals(SearchOutcome.Pending, pending.outcome)
        assertFalse(pending.canRetainEmpty)
        assertTrue(pending.waitingForResult("group:Messages"))
        assertFalse(pending.waitingForResult("group:Connectors"))
    }

    @Test
    fun incompleteReadsKeepRowsWithoutTotalsAndReportFailureOnlyWhenSettled() {
        val workflows = listOf(workflow("first", "One"), workflow("second", "Two"))
        fun projection(refresh: SearchRefresh, messages: SearchRead<MessageHit>) =
            WorkspaceSearchProjection(
                "one",
                WorkspaceSearchType.All,
                remote = WorkspaceSearchResults("one", messages),
                workflowResults = SearchRead.Ready(workflows, refresh = refresh),
            )
        val waiting = projection(SearchRefresh.Failed, SearchRead.Loading)
        val groups = waiting.directoryGroups()
        assertNull(groups.heading(WorkspaceSearchType.Workflows).count)
        val pending = SearchStatus(waiting, confirmed, emptySet(), emptySet(), groups)
        assertTrue(pending.reading)
        assertEquals(SearchOutcome.Pending, pending.outcome)
        assertEquals(
            listOf(
                "group:All",
                "workflow:first",
                "group:Messages",
                "search_loading",
                "group:Workflows",
                "workflow:second",
            ),
            groups.withLoading(pending.loadingRow).map { it.key },
        )
        val done = projection(SearchRefresh.Failed, SearchRead.Ready(emptyList()))
        assertEquals(
            SearchOutcome.Partial,
            SearchStatus(done, confirmed, emptySet(), emptySet(), done.directoryGroups()).outcome,
        )
        val refreshing = projection(SearchRefresh.Reading, SearchRead.Ready(emptyList()))
        assertNull(refreshing.directoryGroups().heading(WorkspaceSearchType.Workflows).count)
    }

    @Test
    fun onlySettledSuccessfulReadsConfirmAnEmptyResult() {
        fun outcome(
            messages: SearchRead<MessageHit>,
            preparation: SearchRead<Nothing>? = null,
        ): SearchOutcome {
            val search =
                WorkspaceSearchProjection(
                    "word",
                    WorkspaceSearchType.Messages,
                    remote = WorkspaceSearchResults("word", messages),
                    workspacePreparation = preparation,
                )
            return SearchStatus(search, confirmed, emptySet(), emptySet(), emptyList()).outcome
        }
        assertEquals(SearchOutcome.Empty, outcome(SearchRead.Ready(emptyList())))
        assertEquals(SearchOutcome.Pending, outcome(SearchRead.Retrying))
        assertEquals(SearchOutcome.Failed, outcome(SearchRead.AccessLost))
        assertEquals(SearchOutcome.Failed, outcome(SearchRead.Scheduled, SearchRead.Failed))
    }

    private fun workflow(id: String, name: String, personal: Boolean = false) =
        SearchWorkflowHit(id, name, null, null, canUse = true, personal = personal)

    private fun WorkspaceSearchProjection.directoryGroups() =
        groups(confirmed, emptyList(), groupSearchMessages(emptyList(), messageHits), topMatches())

    private fun List<SearchItem>.heading(type: WorkspaceSearchType) =
        filterIsInstance<SearchItem.Group>().single { it.type == type }
}

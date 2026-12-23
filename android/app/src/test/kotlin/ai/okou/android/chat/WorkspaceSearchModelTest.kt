package ai.okou.android.chat

import ai.okou.android.EmptyWorkspaceSearchService
import ai.okou.android.advanceAndRun
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.httpError
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.connectors.ConnectedService
import ai.okou.android.connectors.ConnectorAccountStatus
import ai.okou.android.connectors.ConnectorBrowse
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorMatches
import ai.okou.android.connectors.ConnectorRead
import ai.okou.android.connectors.ConnectorReadFailure
import ai.okou.android.connectors.ConnectorSavedAccount
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.CustomConnectorAuthMode
import ai.okou.android.connectors.CustomConnectorDefinition
import ai.okou.android.connectors.CustomConnectorKind
import ai.okou.android.connectors.connectorCatalog
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.own
import ai.okou.android.runStep
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.testConfirmedChat
import ai.okou.android.withTestMain
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.WorkflowCatalogItem
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowState
import ai.okou.android.workflows.WorkflowVisibility
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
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
                listOf(
                    SearchMessageHit(
                        "thread",
                        23,
                        excerpt.text,
                        excerpt.ranges,
                        excerpt.sourceRange,
                    ),
                )
            },
        ) { model ->
            model.update("Roadmap", WorkspaceSearchType.All, artifactsAvailable = true)
            advanceAndRun(300)
            val artifacts = model.artifacts
            val code = (model.messages as SearchRead.Ready).rows.single()
            assertEquals(html, code.content)
            assertEquals(matches.first(), code.sourceRange)

            model.update(
                "Roadmap",
                WorkspaceSearchType.All,
                artifactsAvailable = true,
                htmlPreviewEnabled = true,
            )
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
        val pending = mutableMapOf<String, Continuation<List<SearchMessageHit>>>()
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
                advanceAndRun(1)
                assertEquals(SearchRead.Scheduled, model.messages)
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
                runCurrent()
                assertEquals(SearchRead.Ready(listOf(hit)), model.messages)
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
            advanceAndRun(300)
            assertEquals(listOf("launch"), requests)
            assertEquals(SearchRead.Retrying, model.messages)
            val startedAt = checkNotNull(model.messagesStartedAt)
            advanceAndRun(999)
            assertEquals(1, requests.size)
            advanceAndRun(1)
            assertEquals(2, requests.size)
            assertEquals(SearchRead.Retrying, model.messages)
            assertSame(startedAt, model.messagesStartedAt)
            advanceAndRun(11_999)
            assertEquals(2, requests.size)

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            advanceAndRun(1)
            assertEquals(2, requests.size)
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
            advanceAndRun(300)
            assertEquals(2, requests)
            assertEquals(confirmed.copy(refresh = SearchRefresh.Reading), model.messages)

            advanceAndRun(3_000)
            assertEquals(3, requests)
            assertEquals(confirmed.copy(refresh = SearchRefresh.Reading), model.messages)

            advanceAndRun(3_000)
            assertEquals(4, requests)
            assertEquals(confirmed.copy(refresh = SearchRefresh.Failed), model.messages)

            advanceTimeBy(60_000)
            assertEquals(4, requests)

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            model.update("launch", WorkspaceSearchType.Messages)
            advanceAndRun(300)
            assertEquals(5, requests)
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
            advanceAndRun(300)
            assertTrue(calls.isEmpty())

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
            advanceAndRun(300)
            assertEquals(listOf("release"), calls)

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
                advanceAndRun(300)
                assertEquals(SearchRead.Loading, model.artifacts)
                model.update("launch", WorkspaceSearchType.Artifacts, artifactsAvailable = true)
                model.evictDeniedArtifacts()
                assertEquals(SearchRead.AccessLost, model.artifacts)
                assertNull(model.results.value.artifactsReadStartedAt)
                assertEquals(SearchRead.Ready(listOf(message)), model.messages)

                // The transport completes even though its owner cancelled the request.
                checkNotNull(pending)
                    .resume(SearchArtifactPage(listOf(fresh.copy(id = "old")), "more"))
                pending = null
                runCurrent()
                assertEquals(SearchRead.AccessLost, model.artifacts)

                model.update("launch", WorkspaceSearchType.All, artifactsAvailable = true)
                advanceAndRun(300)
                checkNotNull(pending).resume(SearchArtifactPage(listOf(fresh), null))
                pending = null
                runCurrent()
                assertEquals(SearchRead.Ready(listOf(fresh)), model.artifacts)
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
            assertEquals(
                listOf("chat2", "chat9", "chat8", "chat7", "chat6", "chat5", "chat4", "chat3"),
                store.observe(identity.copy(sessionId = "renewed")).first(),
            )
            assertEquals(
                listOf("other-chat"),
                store.observe(identity.copy(workspaceId = "other")).first(),
            )
            assertEquals(
                emptyList<String>(),
                store.observe(identity.copy(userId = "other")).first(),
            )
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
            ConnectorEntry(
                "google-calendar",
                "Google Calendar",
                "Schedule events",
                "Meetings",
                1L,
                null,
            )
        val slack = ConnectorEntry("slack", "Slack", "Team messaging", "Collaboration", 2L, null)
        val calendarAccount = connectorAccount("acct-1", "Work schedule", "team@example.com")
        val state =
            connectorState(
                checkNotNull(ConnectorBrowseFilter.of("team@example.com", null)),
                calendar to calendarAccount,
                listOf(calendar, slack),
            )
        val result = state.searchConnectors("team@example.com") as SearchRead.Ready
        assertEquals(listOf("google-calendar", "slack"), result.rows.map { it.slug })
        assertEquals(listOf(calendarAccount), result.rows.first().accounts)
    }

    @Test
    fun connectorTotalsRequireOnlyTheReadsForTheCurrentScopeAndFilter() {
        val slack = ConnectorEntry("slack", "Slack", "Team messaging", "chat", 1L, null)
        val account = connectorAccount("work", "Operations", "ops@example.com")
        val filter = checkNotNull(ConnectorBrowseFilter.of("slack", null))
        val state = connectorState(filter, slack to account, listOf(slack))
        val hit = SearchConnectorHit(slack, listOf(account))
        val pending = state.copy(customConnectors = ConnectorRead())
        assertEquals(
            SearchRead.Ready(listOf(hit), refresh = SearchRefresh.Reading),
            pending.searchConnectors("slack", includePartial = true),
        )
        val failed =
            state.copy(customConnectors = ConnectorRead(failure = ConnectorReadFailure.Network))
        assertEquals(
            SearchRead.Ready(listOf(hit), refresh = SearchRefresh.Failed),
            failed.searchConnectors("slack"),
        )
        assertEquals(
            SearchRead.Ready(listOf(hit)),
            failed.searchConnectors(
                "ops@example.com",
                ConnectorDirectoryScope.Connected,
                filter = null,
            ),
        )
        val category = checkNotNull(ConnectorBrowseFilter.of("slack", "chat"))
        assertEquals(
            SearchRead.Loading,
            state.searchConnectors("slack", ConnectorDirectoryScope.All, category),
        )
        val byCategory = pending.copy(matches = checkNotNull(state.matches).copy(filter = category))
        assertEquals(
            SearchRead.Ready(listOf(hit)),
            byCategory.searchConnectors("slack", ConnectorDirectoryScope.All, category),
        )
        assertEquals(
            SearchRead.Ready(emptyList<SearchConnectorHit>()),
            state
                .copy(connected = ConnectorRead())
                .searchConnectors("slack", ConnectorDirectoryScope.Custom, filter = null),
        )
    }

    @Test
    fun serverKeywordMatchedConnectedServiceStaysInConnectedHitsAndCatalogSection() {
        val slack =
            ConnectorEntry(
                "slack",
                "Slack",
                "Team messaging and channel notifications",
                "communication",
                2L,
                null,
            )
        val discord =
            ConnectorEntry(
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

        val sections =
            checkNotNull(
                state.connectorCatalog(ConnectorDirectoryScope.All, filter, "messaging").sections,
            )
        assertEquals(listOf("slack"), sections.connected.map { it.slug })
        assertEquals(listOf("discord"), sections.discover.map { it.slug })
        assertEquals(ConnectorsR.string.connector_discover, sections.discoverHeading)
    }

    @Test
    fun connectedCategoryNeedsDiscoveryOnlyForConnectedBuiltins() {
        val category = checkNotNull(ConnectorBrowseFilter.of("", "chat"))
        val custom =
            ConnectorEntry(
                "billing",
                "Billing",
                "",
                null,
                null,
                null,
                ConnectorTarget.Custom("billing"),
            )
        val builtin = ConnectorEntry("slack", "Slack", "", "chat", 1L, null)
        val account = connectorAccount("work", "Work", "ops@example.com")
        fun search(entry: ConnectorEntry) =
            connectorState(category, entry to account, emptyList())
                .copy(
                    matches =
                        ConnectorMatches(
                            category,
                            ConnectorRead(failure = ConnectorReadFailure.Network),
                        ),
                )
                .searchConnectors("ops", ConnectorDirectoryScope.Connected, category)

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
                kind = CustomConnectorKind.Http,
                prefixTemplates = listOf("https://open.feishu.cn"),
            )
        val filter = checkNotNull(ConnectorBrowseFilter.of("billing", null))
        val state =
            ConnectorUiState(
                connected = ConnectorRead(emptyMap()),
                customConnectors = ConnectorRead(listOf(visibleCustom, managedFeishu)),
                matches =
                    ConnectorMatches(
                        filter,
                        ConnectorRead(ConnectorBrowse(emptyList(), emptySet())),
                    ),
            )

        val searchHits = state.searchConnectors("billing") as SearchRead.Ready
        assertEquals(
            listOf(ConnectorTarget.Custom("custom-billing")),
            searchHits.rows.map { it.target },
        )

        val customScope =
            checkNotNull(
                state.connectorCatalog(ConnectorDirectoryScope.Custom, null, "").sections,
            )
        assertEquals(
            listOf(ConnectorTarget.Custom("custom-billing")),
            customScope.discover.map { it.target },
        )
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
            advanceAndRun(300)
            assertEquals(1, messageCalls)
            assertEquals(1, artifactCalls)
            assertEquals(1, catalogDenied)
            assertTrue(reported.single() is ApiFailure.Http)
            assertEquals(SearchRead.AccessLost, model.messages)
            assertNull(model.messagesStartedAt)

            advanceAndRun(60_000)
            assertEquals(1, messageCalls)
            assertEquals(1, artifactCalls)

            model.update("upgrade", WorkspaceSearchType.Messages)
            advanceAndRun(300)
            assertEquals(2, messageCalls)
            assertEquals(2, reported.size)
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
        assertEquals(
            SearchRead.Loading,
            WorkflowState(catalogStartedAt = started).searchCatalog("release"),
        )
        assertEquals(
            SearchRead.Failed,
            WorkflowState(catalogFailure = WorkflowReadFailure.Failed(1)).searchCatalog("release"),
        )
        assertEquals(
            SearchRead.AccessLost,
            WorkflowState(catalogFailure = WorkflowReadFailure.Unavailable)
                .searchCatalog("release"),
        )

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

    private val WorkspaceSearchModel.messages
        get() = results.value.messages

    private val WorkspaceSearchModel.artifacts
        get() = results.value.artifacts

    private val WorkspaceSearchModel.messagesStartedAt
        get() = results.value.messagesReadStartedAt

    private suspend fun TestScope.withModel(
        messages: suspend (String, Boolean) -> List<SearchMessageHit> =
            EmptyWorkspaceSearchService::searchMessages,
        artifacts: suspend (String) -> SearchArtifactPage = {
            EmptyWorkspaceSearchService.searchArtifacts(it)
        },
        recents: SearchRecentChatsStore? = null,
        onFailure: (Exception) -> Unit = { throw it },
        onCatalogDenied: (() -> Unit)? = null,
        block: suspend TestScope.(WorkspaceSearchModel) -> Unit,
    ) {
        val service =
            object : WorkspaceSearchService {
                override suspend fun searchMessages(keyword: String, htmlPreviewEnabled: Boolean) =
                    messages(keyword, htmlPreviewEnabled)

                override suspend fun searchArtifacts(keyword: String) = artifacts(keyword)
            }
        withTestMain(StandardTestDispatcher(testScheduler)) {
            val store = ViewModelStore()
            val model =
                store.own(
                    "search",
                    WorkspaceSearchModel(
                        service,
                        identity,
                        recents,
                        { true },
                        onFailure,
                        onCatalogDenied,
                    ),
                )
            try {
                block(model)
            } finally {
                store.clear()
            }
        }
    }

    private fun messageHit(content: String = "launch") =
        SearchMessageHit("thread", 23, content, listOf(0..content.lastIndex))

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
        scope: ConnectorDirectoryScope = ConnectorDirectoryScope.All,
        filter: ConnectorBrowseFilter? = ConnectorBrowseFilter.of(keyword, null),
        includePartial: Boolean = false,
    ) = searchCatalog(connectorCatalog(scope, filter, keyword, includePartial))

    private fun connectorState(
        filter: ConnectorBrowseFilter,
        connected: Pair<ConnectorEntry, ConnectorSavedAccount>,
        matches: List<ConnectorEntry>,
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
            matches = ConnectorMatches(filter, ConnectorRead(ConnectorBrowse(matches, emptySet()))),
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
            val store =
                SearchRecentChatsStore(
                    PreferenceDataStoreFactory.create(
                        scope = CoroutineScope(coroutineContext + job),
                    ) {
                        file
                    },
                )
            try {
                run(store)
            } finally {
                job.cancelAndJoin()
            }
        }
}

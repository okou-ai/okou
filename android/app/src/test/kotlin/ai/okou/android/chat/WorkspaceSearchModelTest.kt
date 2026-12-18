package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.EmptyWorkspaceSearchService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.generated.WorkflowSummary
import ai.okou.android.api.generated.WorkflowSummaryVisibility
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
import ai.okou.android.connectors.ConnectorSavedAccount
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.CustomConnectorAuthMode
import ai.okou.android.connectors.CustomConnectorDefinition
import ai.okou.android.connectors.CustomConnectorKind
import ai.okou.android.connectors.connectorDirectorySections
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.workflows.WorkflowReadFailure
import ai.okou.android.workflows.WorkflowState
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceSearchModelTest {
    @get:Rule val temporary = TemporaryFolder()

    private val identity = WorkspaceIdentity("https://api.okou.ai/", "user", "session", "org")

    @Test
    fun obsoleteMessagesCannotPublishAndReturningToScopeRechecksOnlyTheCurrentKeyword() = runTest {
        val requests = mutableListOf<String>()
        val pending = mutableMapOf<String, Continuation<List<SearchMessageHit>>>()
        val hit = messageHit("current")
        withModel(
            messages = { keyword ->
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
                advance(1)
                assertEquals(SearchRead.Scheduled, model.messages)
                assertTrue(requests.isEmpty())

                model.update("older", WorkspaceSearchType.Messages)
                runCurrent()
                assertEquals(SearchRead.Loading, model.messages)
                val earlierStart = checkNotNull(model.messagesStartedAt)
                model.update("older", WorkspaceSearchType.All)
                assertSame(earlierStart, model.messagesStartedAt)
                assertEquals(listOf("older"), requests)
                model.update("current", WorkspaceSearchType.Messages)
                assertNull(model.messagesStartedAt)
                advance(300)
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
                advance(300)
                pending.remove("current")!!.resume(listOf(hit))
                runCurrent()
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
            messages = { keyword ->
                requests.add(keyword)
                when (requests.size) {
                    1 -> throw httpFailure(503, 1L)
                    2 -> throw httpFailure(429, 12L)
                    else -> listOf(hit)
                }
            },
        ) { model ->
            model.update("launch", WorkspaceSearchType.Messages)
            advance(300)
            assertEquals(listOf("launch"), requests)
            assertEquals(SearchRead.Retrying, model.messages)
            val startedAt = checkNotNull(model.messagesStartedAt)
            advance(999)
            assertEquals(1, requests.size)
            advance(1)
            assertEquals(2, requests.size)
            assertEquals(SearchRead.Retrying, model.messages)
            assertSame(startedAt, model.messagesStartedAt)
            advance(11_999)
            assertEquals(2, requests.size)

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            advance(1)
            assertEquals(2, requests.size)
            assertEquals(SearchRead.Retrying, model.messages)

            model.update("launch", WorkspaceSearchType.Messages)
            runCurrent()
            assertEquals(listOf("launch", "launch", "launch"), requests)
            assertEquals(SearchRead.Ready(listOf(hit)), model.messages)
        }
    }

    @Test
    fun refreshKeepsConfirmedMessagesThroughTwoRetriesAndDropsThemWhenAccessIsLost() = runTest {
        val hit = messageHit()
        var requests = 0
        withModel(
            messages = {
                when (++requests) {
                    1 -> listOf(hit)
                    in 2..4 -> throw httpFailure(503)
                    else -> throw httpFailure(403)
                }
            },
        ) { model ->
            model.update("launch", WorkspaceSearchType.Messages)
            advance(300)
            val confirmed = SearchRead.Ready(listOf(hit))
            assertEquals(confirmed, model.messages)

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            assertEquals(confirmed, model.messages)
            model.update("launch", WorkspaceSearchType.Messages)
            assertEquals(confirmed.copy(refresh = SearchRefresh.Scheduled), model.messages)
            advance(300)
            assertEquals(2, requests)
            assertEquals(confirmed.copy(refresh = SearchRefresh.Reading), model.messages)

            advance(3_000)
            assertEquals(3, requests)
            assertEquals(confirmed.copy(refresh = SearchRefresh.Reading), model.messages)

            advance(3_000)
            assertEquals(4, requests)
            assertEquals(confirmed.copy(refresh = SearchRefresh.Failed), model.messages)

            advanceTimeBy(60_000)
            assertEquals(4, requests)

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            model.update("launch", WorkspaceSearchType.Messages)
            advance(300)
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
            advance(300)
            assertTrue(calls.isEmpty())

            model.update("release", WorkspaceSearchType.All, artifactsAvailable = true)
            advance(300)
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
            advance(300)
            assertEquals(listOf("release"), calls)

            model.update("history", WorkspaceSearchType.All, artifactsAvailable = true)
            advance(300)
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
            messages = { listOf(message) },
            artifacts = { suspendCoroutine { pending = it } },
        ) { model ->
            try {
                model.update("launch", WorkspaceSearchType.All, artifactsAvailable = true)
                advance(300)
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
                advance(300)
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
                    ConfirmedChat(
                        id = "archived",
                        title = "Archived chat",
                        sortAt = CHAT_DATE,
                        createdAt = CHAT_DATE,
                        updatedAt = CHAT_DATE,
                        pinnedAt = null,
                        archived = true,
                        renamedAt = null,
                    )
                model.opened(chat)
                runCurrent()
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
        val result = state.searchCatalog("team@example.com") as SearchRead.Ready
        assertEquals(listOf("google-calendar", "slack"), result.rows.map { it.slug })
        assertEquals(listOf(calendarAccount), result.rows.first().accounts)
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

        val searchHits = state.searchCatalog("messaging") as SearchRead.Ready
        assertEquals(listOf("slack", "discord"), searchHits.rows.map { it.slug })
        assertEquals(listOf(slackAccount), searchHits.rows.first().accounts)

        val sections =
            checkNotNull(
                connectorDirectorySections(
                    state = state,
                    scope = ConnectorDirectoryScope.All,
                    category = null,
                    filter = filter,
                    query = "messaging",
                ),
            )
        assertEquals(listOf("slack"), sections.connected.map { it.slug })
        assertEquals(listOf("discord"), sections.discover.map { it.slug })
        assertEquals(ConnectorsR.string.connector_discover, sections.discoverHeading)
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

        val searchHits = state.searchCatalog("billing") as SearchRead.Ready
        assertEquals(
            listOf(ConnectorTarget.Custom("custom-billing")),
            searchHits.rows.map { it.target },
        )

        val customScope =
            checkNotNull(
                connectorDirectorySections(
                    state = state,
                    scope = ConnectorDirectoryScope.Custom,
                    category = null,
                    filter = null,
                    query = "",
                ),
            )
        assertEquals(
            listOf(ConnectorTarget.Custom("custom-billing")),
            customScope.discover.map { it.target },
        )
        assertNull(customScope.discoverHeading)
    }

    @Test
    fun workflowSearchCatalogOrdersPrivateWorkflowsAheadOfSharedMatches() {
        val state =
            WorkflowState(
                catalog =
                    listOf(
                        workflowSummary("team-a", WorkflowSummaryVisibility.PUBLIC),
                        workflowSummary("team-b", WorkflowSummaryVisibility.PUBLIC),
                        workflowSummary("team-c", WorkflowSummaryVisibility.PUBLIC),
                        workflowSummary("mine", WorkflowSummaryVisibility.PRIVATE),
                    ),
            )
        val result = state.searchCatalog("daily") as SearchRead.Ready
        assertEquals(
            listOf("mine", "team-a", "team-b", "team-c"),
            result.rows.map { it.id },
        )
    }

    @Test
    fun sessionFailureAndArtifactDenialStopBoundedRetryWithoutExtraAttempts() = runTest {
        val reported = mutableListOf<Exception>()
        var catalogDenied = 0
        var messageCalls = 0
        var artifactCalls = 0
        withModel(
            messages = {
                when (++messageCalls) {
                    1 -> throw httpFailure(401)
                    else -> throw ApiFailure.UpdateRequired(RequiredUpdate("2.0.0"))
                }
            },
            artifacts = {
                artifactCalls++
                throw httpFailure(403)
            },
            onFailure = { reported += it },
            onCatalogDenied = { catalogDenied++ },
        ) { model ->
            model.update("launch", WorkspaceSearchType.All, artifactsAvailable = true)
            advance(300)
            assertEquals(1, messageCalls)
            assertEquals(1, artifactCalls)
            assertEquals(1, catalogDenied)
            assertEquals(1, reported.size)
            assertTrue(reported.single() is ApiFailure.Http)
            assertEquals(SearchRead.AccessLost, model.messages)
            assertNull(model.messagesStartedAt)

            advance(60_000)
            assertEquals(1, messageCalls)
            assertEquals(1, artifactCalls)

            model.update("upgrade", WorkspaceSearchType.Messages)
            advance(300)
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
                visibility = WorkflowSummaryVisibility.PUBLIC,
                name = "release-shared",
                displayName = "Shared release",
                description = "Shared release notes",
                ownerUserId = "user-b",
                canManage = false,
            )
        val privateWorkflow =
            workflowSummary(
                id = "private-wf",
                visibility = WorkflowSummaryVisibility.PRIVATE,
                name = "release-private",
                displayName = "Private release",
                description = "Personal checklist",
            )
        val rows = listOf(shared, privateWorkflow)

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
        assertEquals(listOf("private-wf", "shared-wf"), refreshing.rows.map { it.id })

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
        messages: suspend (String) -> List<SearchMessageHit> = {
            EmptyWorkspaceSearchService.searchMessages(it)
        },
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
                override suspend fun searchMessages(keyword: String) = messages(keyword)

                override suspend fun searchArtifacts(keyword: String) = artifacts(keyword)
            }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkspaceSearchModel(
                            service,
                            identity,
                            recents,
                            { true },
                            onFailure,
                            onCatalogDenied,
                        )
                    }
                },
            )[WorkspaceSearchModel::class.java]
        try {
            block(model)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun messageHit(content: String = "launch") =
        SearchMessageHit("thread", 23, content, listOf(0..content.lastIndex))

    private fun httpFailure(status: Int, retryAfterSeconds: Long? = null) =
        ApiFailure.Http(status, null, null, retryAfterSeconds)

    private fun connectorAccount(id: String, displayName: String, identity: String) =
        ConnectorSavedAccount(
            id = id,
            authMethod = "oauth",
            displayName = displayName,
            identities = listOf(identity),
            status = ConnectorAccountStatus.Connected,
        )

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
        visibility: WorkflowSummaryVisibility,
        name: String = id,
        displayName: String = "Daily $id",
        description: String = "Automate $id",
        ownerUserId: String = "user-a",
        canManage: Boolean = true,
    ) =
        WorkflowSummary(
            id = id,
            name = name,
            displayName = displayName,
            description = description,
            visibility = visibility,
            ownerUserId = ownerUserId,
            createdAt = CHAT_DATE,
            canManage = canManage,
            canPublish = canManage,
            official = null,
            importSource = null,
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

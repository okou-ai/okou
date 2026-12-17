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
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.connectorDirectorySections
import ai.okou.android.feature.connectors.R as ConnectorsR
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
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val requests = mutableListOf<String>()
        val pending = mutableMapOf<String, Continuation<List<SearchMessageHit>>>()
        val service =
            object : WorkspaceSearchService by EmptyWorkspaceSearchService {
                // Hold a response independently of cancellation to exercise the consumer's fence.
                override suspend fun searchMessages(keyword: String): List<SearchMessageHit> =
                    suspendCoroutine {
                        requests.add(keyword)
                        pending[keyword] = it
                    }
            }
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkspaceSearchModel(
                            service,
                            identity,
                            recents = null,
                            { true },
                            { throw it },
                        )
                    }
                },
            )[WorkspaceSearchModel::class.java]
        val hit = SearchMessageHit("thread", 23, "current", listOf(0..6))
        try {
            model.update("older", WorkspaceSearchType.All)
            advanceTimeBy(299)
            assertEquals(SearchRead.Scheduled, model.results.value.messages)
            assertNull(model.results.value.messagesReadStartedAt)
            assertTrue(requests.isEmpty())
            model.update("older", WorkspaceSearchType.Chats)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(SearchRead.Scheduled, model.results.value.messages)
            assertTrue(requests.isEmpty())

            model.update("older", WorkspaceSearchType.Messages)
            runCurrent()
            assertEquals(SearchRead.Loading, model.results.value.messages)
            val earlierStart = checkNotNull(model.results.value.messagesReadStartedAt)
            model.update("older", WorkspaceSearchType.All)
            assertSame(earlierStart, model.results.value.messagesReadStartedAt)
            assertEquals(listOf("older"), requests)
            model.update("current", WorkspaceSearchType.Messages)
            assertNull(model.results.value.messagesReadStartedAt)
            advanceTimeBy(300)
            runCurrent()
            assertNotSame(earlierStart, checkNotNull(model.results.value.messagesReadStartedAt))
            pending.remove("current")!!.resume(listOf(hit))
            pending.remove("older")!!.resume(listOf(hit.copy(content = "obsolete")))
            runCurrent()
            assertEquals(SearchRead.Ready(listOf(hit)), model.results.value.messages)
            assertNull(model.results.value.messagesReadStartedAt)
            model.update("current", WorkspaceSearchType.Chats)
            advanceTimeBy(300)
            assertEquals(listOf("older", "current"), requests)
            model.update("current", WorkspaceSearchType.Messages)
            advanceTimeBy(300)
            runCurrent()
            pending.remove("current")!!.resume(listOf(hit))
            runCurrent()
            assertEquals(listOf("older", "current", "current"), requests)
            assertEquals(SearchRead.Ready(listOf(hit)), model.results.value.messages)
        } finally {
            pending.values.forEach { it.resume(emptyList()) }
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun temporaryMessageReadRecoversForTheSameQueryWithServerBackoff() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val requests = mutableListOf<String>()
        val hit = SearchMessageHit("thread", 23, "launch", listOf(0..5))
        val service =
            object : WorkspaceSearchService by EmptyWorkspaceSearchService {
                override suspend fun searchMessages(keyword: String): List<SearchMessageHit> {
                    requests.add(keyword)
                    return when (requests.size) {
                        1 -> throw ApiFailure.Http(503, null, null, 1L)
                        2 -> throw ApiFailure.Http(429, null, null, 12L)
                        else -> listOf(hit)
                    }
                }
            }
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkspaceSearchModel(service, identity, null, { true }, { throw it })
                    }
                },
            )[WorkspaceSearchModel::class.java]
        try {
            model.update("launch", WorkspaceSearchType.Messages)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(listOf("launch"), requests)
            assertEquals(SearchRead.Retrying, model.results.value.messages)
            val startedAt = checkNotNull(model.results.value.messagesReadStartedAt)
            advanceTimeBy(999)
            runCurrent()
            assertEquals(1, requests.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, requests.size)
            assertEquals(SearchRead.Retrying, model.results.value.messages)
            assertSame(startedAt, model.results.value.messagesReadStartedAt)
            advanceTimeBy(11_999)
            runCurrent()
            assertEquals(2, requests.size)

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, requests.size)
            assertEquals(SearchRead.Retrying, model.results.value.messages)

            model.update("launch", WorkspaceSearchType.Messages)
            runCurrent()
            assertEquals(listOf("launch", "launch", "launch"), requests)
            assertEquals(SearchRead.Ready(listOf(hit)), model.results.value.messages)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun refreshKeepsConfirmedMessagesThroughTwoRetriesAndDropsThemWhenAccessIsLost() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val hit = SearchMessageHit("thread", 23, "launch", listOf(0..5))
        var requests = 0
        val service =
            object : WorkspaceSearchService by EmptyWorkspaceSearchService {
                override suspend fun searchMessages(keyword: String): List<SearchMessageHit> =
                    when (++requests) {
                        1 -> listOf(hit)
                        in 2..4 -> throw ApiFailure.Http(503, null, null, null)
                        else -> throw ApiFailure.Http(403, null, null, null)
                    }
            }
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkspaceSearchModel(service, identity, null, { true }, { throw it })
                    }
                },
            )[WorkspaceSearchModel::class.java]
        try {
            model.update("launch", WorkspaceSearchType.Messages)
            advanceTimeBy(300)
            runCurrent()
            val confirmed = SearchRead.Ready(listOf(hit))
            assertEquals(confirmed, model.results.value.messages)

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            assertEquals(confirmed, model.results.value.messages)
            model.update("launch", WorkspaceSearchType.Messages)
            assertEquals(
                confirmed.copy(refresh = SearchRefresh.Scheduled),
                model.results.value.messages,
            )
            advanceTimeBy(300)
            runCurrent()
            assertEquals(2, requests)
            assertEquals(
                confirmed.copy(refresh = SearchRefresh.Reading),
                model.results.value.messages,
            )

            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(3, requests)
            assertEquals(
                confirmed.copy(refresh = SearchRefresh.Reading),
                model.results.value.messages,
            )

            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(4, requests)
            assertEquals(
                confirmed.copy(refresh = SearchRefresh.Failed),
                model.results.value.messages,
            )

            advanceTimeBy(60_000)
            assertEquals(4, requests)

            model.update("launch", WorkspaceSearchType.Messages, visible = false)
            model.update("launch", WorkspaceSearchType.Messages)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(5, requests)
            assertEquals(SearchRead.AccessLost, model.results.value.messages)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun artifactsSearchRunsOnlyInAllScopeWithSinglePage() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val first = SearchArtifactHit("first", "Release plan", ArtifactKind.File)
        val calls = mutableListOf<String>()
        val service =
            object : WorkspaceSearchService by EmptyWorkspaceSearchService {
                override suspend fun searchArtifacts(keyword: String): SearchArtifactPage {
                    calls.add(keyword)
                    return when (keyword) {
                        "release" -> SearchArtifactPage(listOf(first), "page-two")
                        else -> SearchArtifactPage(emptyList(), null)
                    }
                }
            }
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkspaceSearchModel(service, identity, null, { true }, { throw it })
                    }
                },
            )[WorkspaceSearchModel::class.java]
        try {
            model.update("release", WorkspaceSearchType.Artifacts, artifactsAvailable = true)
            advanceTimeBy(300)
            runCurrent()
            assertTrue(calls.isEmpty())

            model.update("release", WorkspaceSearchType.All, artifactsAvailable = true)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(SearchRead.Ready(listOf(first), "page-two"), model.results.value.artifacts)
            assertEquals(listOf("release"), calls)

            model.update("release", WorkspaceSearchType.Chats, artifactsAvailable = true)
            model.update("release", WorkspaceSearchType.Artifacts, artifactsAvailable = true)
            model.catalogRefreshed(ArtifactQuery(ArtifactFilter.Images, "release"))
            model.catalogRefreshed(ArtifactQuery(keyword = "release", chatThreadId = "chat"))
            model.catalogRefreshed(ArtifactQuery(keyword = "other"))
            assertEquals(SearchRead.Ready(listOf(first), "page-two"), model.results.value.artifacts)

            model.catalogRefreshed(ArtifactQuery(keyword = "release"))
            assertEquals(SearchRead.Scheduled, model.results.value.artifacts)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(listOf("release"), calls)

            model.update("history", WorkspaceSearchType.All, artifactsAvailable = true)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(
                SearchRead.Ready(emptyList<SearchArtifactHit>()),
                model.results.value.artifacts,
            )
            assertEquals(listOf("release", "history"), calls)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun catalogDenialRejectsLateArtifactsAndKeepsMessagesUntilAuthorizedReentry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val message = SearchMessageHit("thread", 23, "launch", listOf(0..5))
        val fresh = SearchArtifactHit("new", "Launch notes", ArtifactKind.File)
        var pending: Continuation<SearchArtifactPage>? = null
        val service =
            object : WorkspaceSearchService {
                override suspend fun searchMessages(keyword: String) = listOf(message)

                override suspend fun searchArtifacts(keyword: String): SearchArtifactPage =
                    suspendCoroutine {
                        pending = it
                    }
            }
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkspaceSearchModel(service, identity, null, { true }, { throw it })
                    }
                },
            )[WorkspaceSearchModel::class.java]
        try {
            model.update("launch", WorkspaceSearchType.All, artifactsAvailable = true)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(SearchRead.Loading, model.results.value.artifacts)
            model.update("launch", WorkspaceSearchType.Artifacts, artifactsAvailable = true)
            model.evictDeniedArtifacts()
            assertEquals(SearchRead.AccessLost, model.results.value.artifacts)
            assertNull(model.results.value.artifactsReadStartedAt)
            assertEquals(SearchRead.Ready(listOf(message)), model.results.value.messages)

            // The transport completes even though its owner cancelled the request.
            checkNotNull(pending).resume(SearchArtifactPage(listOf(fresh.copy(id = "old")), "more"))
            pending = null
            runCurrent()
            assertEquals(SearchRead.AccessLost, model.results.value.artifacts)

            model.update("launch", WorkspaceSearchType.All, artifactsAvailable = true)
            advanceTimeBy(300)
            runCurrent()
            checkNotNull(pending).resume(SearchArtifactPage(listOf(fresh), null))
            pending = null
            runCurrent()
            assertEquals(SearchRead.Ready(listOf(fresh)), model.results.value.artifacts)
        } finally {
            pending?.resume(SearchArtifactPage(emptyList(), null))
            store.clear()
            Dispatchers.resetMain()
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
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val models = ViewModelStore()
        try {
            withStore(temporary.root.resolve("recents.preferences_pb")) { store ->
                repeat(RecentSearchChatLimit) { store.record(identity, "chat$it") }
                val expected = store.observe(identity).first()
                val model =
                    ViewModelProvider(
                        models,
                        viewModelFactory {
                            initializer {
                                WorkspaceSearchModel(
                                    EmptyWorkspaceSearchService,
                                    identity,
                                    store,
                                    { true },
                                    { throw it },
                                )
                            }
                        },
                    )[WorkspaceSearchModel::class.java]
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
        } finally {
            models.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun connectorSearchCatalogDeduplicatesConnectedAndMatchesAccountIdentity() {
        val calendar =
            ConnectorEntry(
                slug = "google-calendar",
                name = "Google Calendar",
                description = "Schedule events",
                category = "Meetings",
                rank = 1,
                icon = null,
            )
        val slack =
            ConnectorEntry(
                slug = "slack",
                name = "Slack",
                description = "Team messaging",
                category = "Collaboration",
                rank = 2,
                icon = null,
            )
        val calendarAccount =
            ConnectorSavedAccount(
                id = "acct-1",
                authMethod = "oauth",
                displayName = "Work schedule",
                identities = listOf("team@example.com"),
                status = ConnectorAccountStatus.Connected,
            )
        val state =
            ConnectorUiState(
                connected =
                    ConnectorRead(
                        data =
                            mapOf(
                                calendar.slug to
                                    ConnectedService(calendar, listOf(calendarAccount)),
                            ),
                    ),
                matches =
                    ConnectorMatches(
                        filter = ConnectorBrowseFilter.of("team@example.com", null)!!,
                        entries =
                            ConnectorRead(
                                data = ConnectorBrowse(listOf(calendar, slack), emptySet()),
                            ),
                    ),
            )
        val result = state.searchCatalog("team@example.com") as SearchRead.Ready
        assertEquals(listOf("google-calendar", "slack"), result.rows.map { it.slug })
        assertEquals(listOf(calendarAccount), result.rows.first().accounts)
    }

    @Test
    fun serverKeywordMatchedConnectedServiceStaysInConnectedHitsAndCatalogSection() {
        val slack =
            ConnectorEntry(
                slug = "slack",
                name = "Slack",
                description = "Team messaging and channel notifications",
                category = "communication",
                rank = 2,
                icon = null,
            )
        val discord =
            ConnectorEntry(
                slug = "discord",
                name = "Discord",
                description = "Community messaging and voice channels",
                category = "communication",
                rank = 1,
                icon = null,
            )
        val slackAccount =
            ConnectorSavedAccount(
                id = "acct-slack",
                authMethod = "oauth",
                displayName = "Okou HQ",
                identities = listOf("ops@okou.ai"),
                status = ConnectorAccountStatus.Connected,
            )
        val filter = checkNotNull(ConnectorBrowseFilter.of("messaging", null))
        val state =
            ConnectorUiState(
                connected =
                    ConnectorRead(
                        data = mapOf(slack.slug to ConnectedService(slack, listOf(slackAccount))),
                    ),
                matches =
                    ConnectorMatches(
                        filter = filter,
                        entries =
                            ConnectorRead(
                                data = ConnectorBrowse(listOf(discord, slack), emptySet()),
                            ),
                    ),
            )

        val searchHits = state.searchCatalog("messaging") as SearchRead.Ready
        assertEquals(listOf("slack", "discord"), searchHits.rows.map { it.slug })
        assertEquals(listOf(slackAccount), searchHits.rows.first().accounts)

        val sections =
            checkNotNull(
                connectorDirectorySections(
                    state = state,
                    connectedOnly = false,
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
    fun workflowSearchCatalogOrdersPrivateWorkflowsAheadOfSharedMatches() {
        fun workflow(id: String, visibility: WorkflowSummaryVisibility) =
            WorkflowSummary(
                id = id,
                name = id,
                displayName = "Daily $id",
                description = "Automate $id",
                visibility = visibility,
                ownerUserId = "user-a",
                createdAt = CHAT_DATE,
                canManage = true,
                canPublish = true,
                official = null,
                importSource = null,
            )

        val state =
            WorkflowState(
                catalog =
                    listOf(
                        workflow("team-a", WorkflowSummaryVisibility.PUBLIC),
                        workflow("team-b", WorkflowSummaryVisibility.PUBLIC),
                        workflow("team-c", WorkflowSummaryVisibility.PUBLIC),
                        workflow("mine", WorkflowSummaryVisibility.PRIVATE),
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
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val reported = mutableListOf<Exception>()
        var catalogDenied = 0
        var messageCalls = 0
        var artifactCalls = 0
        val service =
            object : WorkspaceSearchService {
                override suspend fun searchMessages(keyword: String): List<SearchMessageHit> {
                    return when (++messageCalls) {
                        1 -> throw ApiFailure.Http(401, null, null, null)
                        else -> throw ApiFailure.UpdateRequired(RequiredUpdate("2.0.0"))
                    }
                }

                override suspend fun searchArtifacts(keyword: String): SearchArtifactPage {
                    artifactCalls++
                    throw ApiFailure.Http(403, null, null, null)
                }
            }
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkspaceSearchModel(
                            service,
                            identity,
                            recents = null,
                            authorized = { true },
                            onFailure = { reported += it },
                            onCatalogDenied = { catalogDenied++ },
                        )
                    }
                },
            )[WorkspaceSearchModel::class.java]
        try {
            model.update("launch", WorkspaceSearchType.All, artifactsAvailable = true)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(1, messageCalls)
            assertEquals(1, artifactCalls)
            assertEquals(1, catalogDenied)
            assertEquals(1, reported.size)
            assertTrue(reported.single() is ApiFailure.Http)
            assertEquals(SearchRead.AccessLost, model.results.value.messages)
            assertNull(model.results.value.messagesReadStartedAt)

            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(1, messageCalls)
            assertEquals(1, artifactCalls)

            model.update("upgrade", WorkspaceSearchType.Messages)
            advanceTimeBy(300)
            runCurrent()
            assertEquals(2, messageCalls)
            assertEquals(2, reported.size)
            assertTrue(reported.last() is ApiFailure.UpdateRequired)
            assertEquals(SearchRead.AccessLost, model.results.value.messages)
            assertNull(model.results.value.messagesReadStartedAt)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun workflowSearchCatalogReflectsReadStateRefreshAndVisibilityOrdering() {
        val started = TimeSource.Monotonic.markNow()
        val shared =
            WorkflowSummary(
                id = "shared-wf",
                name = "release-shared",
                displayName = "Shared release",
                description = "Shared release notes",
                visibility = WorkflowSummaryVisibility.PUBLIC,
                ownerUserId = "user-b",
                createdAt = CHAT_DATE,
                canManage = false,
                canPublish = false,
                official = null,
                importSource = null,
            )
        val privateWorkflow =
            WorkflowSummary(
                id = "private-wf",
                name = "release-private",
                displayName = "Private release",
                description = "Personal checklist",
                visibility = WorkflowSummaryVisibility.PRIVATE,
                ownerUserId = "user-a",
                createdAt = CHAT_DATE,
                canManage = true,
                canPublish = true,
                official = null,
                importSource = null,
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
            WorkflowState(
                    catalog = rows,
                    catalogFailure = WorkflowReadFailure.Failed(2),
                )
                .searchCatalog("checklist") as SearchRead.Ready
        assertEquals(SearchRefresh.Failed, failedRefresh.refresh)
        assertEquals(listOf("private-wf"), failedRefresh.rows.map { it.id })

        val idleUnmatched =
            WorkflowState(catalog = rows).searchCatalog("unmatched") as SearchRead.Ready
        assertEquals(SearchRefresh.Idle, idleUnmatched.refresh)
        assertEquals(emptyList<SearchWorkflowHit>(), idleUnmatched.rows)
    }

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

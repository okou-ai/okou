package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.artifacts.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.SearchMessageHit as MessageHit
import ai.okou.android.chat.WorkspaceSearchModel as SearchModel
import ai.okou.android.connectors.*
import ai.okou.android.workflows.*
import androidx.lifecycle.ViewModelStore
import java.io.File
import kotlin.coroutines.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceSearchModelTest {
    @get:Rule val temporary = TemporaryFolder()

    private val identity = WorkspaceIdentity("https://api.okou.ai/", "user", "session", "org")

    @Test
    fun refreshKeepsConfirmedMessagesThroughTwoRetriesAndDropsThemWhenAccessIsLost() = runTest {
        val hit = messageHit()
        var requests = 0
        withModel(
            messages = { _ ->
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
    fun catalogDenialRejectsLateArtifactsAndKeepsMessagesUntilAuthorizedReentry() = runTest {
        val message = messageHit()
        val fresh = SearchArtifactHit("new", "Launch notes", ArtifactKind.File)
        var pending: Continuation<SearchArtifactPage>? = null
        withModel(
            messages = { _ -> listOf(message) },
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
    fun openAllSearchDropsTheDeniedPageAndReadsAgainOnDirectoryRecovery() = runTest {
        val message = messageHit()
        val old = SearchArtifactHit("old", "Launch plan", ArtifactKind.File)
        val fresh = SearchArtifactHit("new", "Launch notes", ArtifactKind.File)
        var page = SearchArtifactPage(listOf(old), "more")
        withModel(messages = { listOf(message) }, artifacts = { page }) { model ->
            fun artifactCount() =
                WorkspaceSearchProjection(
                        "launch",
                        WorkspaceSearchType.All,
                        remote = model.results.value,
                        artifactsAvailable = true,
                    )
                    .groups(
                        ChatListUiState(),
                        SearchMessageGroups(emptyList(), emptySet()),
                        emptyList(),
                    )
                    .filterIsInstance<SearchItem.Group>()
                    .singleOrNull { it.type == WorkspaceSearchType.Artifacts }
                    ?.count

            model.update("launch", WorkspaceSearchType.All, artifactsAvailable = true)
            advanceAndRun(300)
            assertEquals(SearchRead.Ready(listOf(old), "more"), model.artifacts)
            assertEquals(SearchCount(1, hasMore = true), artifactCount())
            model.evictDeniedArtifacts()
            assertEquals(SearchRead.AccessLost, model.artifacts)
            assertNull(artifactCount())
            assertEquals(SearchRead.Ready(listOf(message)), model.messages)

            page = SearchArtifactPage(listOf(fresh), null)
            model.directoryChanged()
            advanceAndRun(300)
            assertEquals(SearchRead.Ready(listOf(fresh)), model.artifacts)
            assertEquals(SearchCount(1), artifactCount())
        }
    }

    @Test
    fun sessionFailureAndArtifactDenialStopBoundedRetryWithoutExtraAttempts() = runTest {
        val reported = mutableListOf<Exception>()
        var catalogDenied = 0
        var messageCalls = 0
        var artifactCalls = 0
        withModel(
            messages = { _ ->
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

    private val SearchModel.messages
        get() = results.value.messages

    private val SearchModel.artifacts
        get() = results.value.artifacts

    private val SearchModel.messagesStartedAt
        get() = results.value.messagesReadStartedAt

    private suspend fun TestScope.withModel(
        messages: suspend (String) -> List<MessageHit> =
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
                override suspend fun searchMessages(keyword: String) = messages(keyword)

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
        val saved = listOf("chat-7", "hidden", "archived", "missing", "chat-2")
        val recent = recentSearchChats(chats, saved)
        val search =
            WorkspaceSearchProjection(
                "",
                WorkspaceSearchType.All,
                chatRead = SearchRead.Ready(recent),
                remote = WorkspaceSearchResults(messages = SearchRead.Loading),
                workflowResults = SearchRead.Failed,
            )
        assertEquals(listOf("chat-7", "chat-2"), recent.map { it.id })
        val groups =
            search.groups(
                confirmed,
                groupSearchMessages(chats, search.messageHits),
                search.topMatches(),
            )
        assertNull(groups.heading(WorkspaceSearchType.Chats).count)
        assertEquals(
            SearchOutcome.Results,
            SearchStatus(search, confirmed, emptySet(), emptySet(), groups).outcome,
        )
        val fallback = recentSearchChats(chats, listOf("hidden", "missing"))
        assertEquals((1..8).map { "chat-$it" }, fallback.map { it.id })
    }

    @Test
    fun titlePreviewCountsAllVisibleMatchesAndKeepsViewAllDuringRefresh() {
        val chats =
            listOf(
                testConfirmedChat("hidden", "News", hidden = true),
                testConfirmedChat("other", "Updates"),
                testConfirmedChat("archived", "Daily NEWS", archived = true),
                testConfirmedChat("untitled", null),
                testConfirmedChat("blank", "  "),
                testConfirmedChat("last", "Renewal"),
            )
        val matches = matchingChatTitles(chats, "new", "New chat")
        val search =
            WorkspaceSearchProjection("new", WorkspaceSearchType.All, SearchRead.Ready(matches))

        fun groups(list: ChatListUiState) =
            search.groups(list, groupSearchMessages(chats, search.messageHits), emptyList())

        val loading =
            groups(ChatListUiState(confirmedAt = 1, listPhase = ChatReadPhase.Loading))
                .heading(WorkspaceSearchType.Chats)
        assertNull(loading.count)
        assertTrue(loading.more)
        val settled = groups(confirmed)
        assertEquals(
            listOf("archived", "untitled"),
            settled.filterIsInstance<SearchItem.Chat>().map { it.key },
        )
        assertEquals(SearchCount(4), settled.heading(WorkspaceSearchType.Chats).count)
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
    fun visibleSearchChatsRemovesDeletedAndMasksHiddenWhileKeepingCommittedOrder() {
        val first = testConfirmedChat("chat-1", "Launch 1")
        val second = testConfirmedChat("chat-2", "Launch 2")
        val third = testConfirmedChat("chat-3", "Launch 3")
        val alreadyHidden = testConfirmedChat("chat-hidden", "Launch hidden", hidden = true)
        val added = testConfirmedChat("chat-4", "Launch 4")
        val committed = listOf(first, second, third, alreadyHidden)

        assertSame(committed, committed.visibleSearchChats(committed))
        val arrivalsOnly =
            listOf(
                first,
                second.copy(title = "Renamed 2"),
                third,
                alreadyHidden.copy(hidden = false),
                added,
            )
        assertSame(committed, committed.visibleSearchChats(arrivalsOnly))

        val liveAfterWithdrawal =
            listOf(
                second.copy(title = "Renamed 2"),
                third.copy(hidden = true),
                alreadyHidden.copy(hidden = false),
                added,
            )
        val filtered = committed.visibleSearchChats(liveAfterWithdrawal)
        assertEquals(
            listOf(second, third.copy(hidden = true), alreadyHidden),
            filtered,
        )

        assertEquals(listOf(second), matchingChatTitles(filtered, "launch", "New chat"))

        val hits =
            listOf(
                MessageHit(first.id, 1L, "Launch 1", listOf(0..5)),
                MessageHit(second.id, 2L, "Launch 2", listOf(0..5)),
                MessageHit(third.id, 3L, "Launch 3", listOf(0..5)),
                MessageHit("unseen", 4L, "Launch unseen", listOf(0..5)),
            )
        val grouped = groupSearchMessages(filtered, hits)
        assertEquals(listOf(second.id), grouped.rows.map { it.chat.id })
        assertEquals(setOf(first.id, "unseen"), grouped.missingChatIds)
        assertEquals(setOf(second.id, third.id), grouped.resolvedChatIds)
        assertEquals(
            setOf("unseen"),
            grouped.withoutResolvedMissing(setOf(first.id, second.id, third.id)).missingChatIds,
        )
        assertEquals(emptyList<ConfirmedChat>(), committed.visibleSearchChats(emptyList()))
        assertEquals(
            emptyList<ConfirmedChat>(),
            emptyList<ConfirmedChat>().visibleSearchChats(liveAfterWithdrawal),
        )
    }

    private fun List<SearchItem>.heading(type: WorkspaceSearchType) =
        filterIsInstance<SearchItem.Group>().single { it.type == type }
}

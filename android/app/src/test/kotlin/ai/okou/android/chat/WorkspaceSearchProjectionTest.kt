package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.testConfirmedChat
import org.junit.Assert.*
import org.junit.Test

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
                SearchMessageHit(id, i.toLong(), "hit $i", listOf(0..2))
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
        val connector = SearchConnectorHit(ConnectorEntry("tool", "BUILD", "", null, null, null))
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
                            SearchConnectorHit(ConnectorEntry("git", "Git", "", null, null, null)),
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
                SearchRead.Ready(listOf(SearchMessageHit("a", 3, "old", emptyList()))),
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
        fun projection(refresh: SearchRefresh, messages: SearchRead<SearchMessageHit>) =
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
            messages: SearchRead<SearchMessageHit>,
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

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ChatReplayFixture.edit
import ai.okou.android.ChatReplayFixture.event
import ai.okou.android.ChatReplayFixture.projection
import ai.okou.android.ChatReplayFixture.replay
import ai.okou.android.ChatReplayFixture.row
import ai.okou.android.ChatReplayFixture.time
import ai.okou.android.ChatReplayFixture.uuid as id
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import ai.okou.android.testConfirmedChat
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

class ChatReplayTest {
    @Test
    fun pendingOrderingKeepsMetadataFiltersAndProjectDetachmentCurrent() {
        val projection =
            projection(row(1, "a1"), row(2), row(3), row(4), row(5, "a2"), row(6, "a3"))
        projection.addEdits(listOf(edit(2, 1001, ChatRowAction.Pin, "a0")))
        projection.showOutgoing(id(2001), id(3))
        val expectedOrder = listOf(2, 1, 5, 6, 3, 4).map(::id)
        assertEquals(expectedOrder, projection.rows().threads.map { it.id })

        val rename = edit(1, 1002, ChatRowAction.Rename, "Saved title")
        projection.addEdits(listOf(rename), optimistic = false)
        projection.acknowledgeRename(rename)
        val projectId = id(20)
        projection.addEdits(
            listOf(
                edit(3, 1003, ChatRowAction.MoveProject, projectId),
                edit(4, 1004, ChatRowAction.Mute),
                edit(5, 1005, ChatRowAction.Archive),
                edit(6, 1006, ChatRowAction.Delete),
            ),
        )

        val rows = projection.rows()
        assertEquals(expectedOrder, rows.threads.map { it.id })
        assertEquals(listOf(3, 6, 5, 4, 2, 1).map(::id), rows.byRecency.map { it.id })
        val byId = rows.threads.associateBy { it.id }
        assertEquals("Saved title", byId.getValue(id(1)).title)
        assertEquals(time(1), byId.getValue(id(1)).renamedAt)
        assertEquals(projectId, byId.getValue(id(3)).projectId)
        assertEquals(true, byId.getValue(id(4)).muted)
        assertTrue(byId.getValue(id(5)).archived)
        assertEquals(true, byId.getValue(id(6)).hidden)
        val state = ChatListUiState(threads = rows.threads)
        assertEquals(listOf(3, 2, 1, 4).map(::id), visibleIds(state, ChatListFilter.Inbox))
        assertEquals(listOf(id(5)), visibleIds(state, ChatListFilter.Archived))
        assertEquals(listOf(id(4)), visibleIds(state, ChatListFilter.Muted))
        assertEquals(
            listOf(2, 1, 5, 6, 4).map(::id),
            chatListGroups(state).last().rankScope(state).map { it.id },
        )

        projection.setDetachedProjects(setOf(projectId))
        val detached = projection.rows()
        assertEquals(expectedOrder, detached.threads.map { it.id })
        assertNull(detached.threads.single { it.id == id(3) }.projectId)
        projection.setDetachedProjects(emptySet())
        assertEquals(projectId, projection.rows().threads.single { it.id == id(3) }.projectId)
    }

    private fun visibleIds(state: ChatListUiState, filter: ChatListFilter) =
        chatListGroups(state, filter).flatMap { it.threads }.map { it.id }

    @Test
    fun explicitPinRanksOverrideRecencyAndHiddenRowsRemainInConfirmedStateOnly() {
        val other = "99999999-9999-4999-8999-999999999999"
        val rows =
            replay(
                event(1, "created"),
                event(2, "created", thread = other),
                event(3, "pinned", extra = ",\"pinOrder\":\"a2\""),
                event(4, "pinned", extra = ",\"pinOrder\":\"a1\"", thread = other),
                event(8, "sort_touched", extra = ",\"hidden\":true", thread = other),
            )
        assertEquals(listOf(other, CHAT_PERSONAL), rows.map { it.id })
        val state = ChatListUiState(threads = rows)
        assertEquals(
            listOf(CHAT_PERSONAL),
            chatListGroups(state).flatMap { it.threads }.map { it.id },
        )
        assertEquals(true, rows.first().hidden)
    }

    @Test
    fun projectGroupsIncludeArchivedUnreadAndExcludeMutedChats() {
        val projectRow =
            replay(
                    event(1, "created", extra = ",\"projectId\":\"$CHAT_PROJECT\""),
                    event(2, "archived"),
                    event(3, "sort_touched", extra = ",\"muted\":false"),
                )
                .single()
        val outside = projectRow.copy(id = "99999999-9999-4999-8999-999999999999", projectId = null)
        val state =
            ChatListUiState(
                threads = listOf(projectRow, outside),
                projectList =
                    ProjectListUiState(
                        rows =
                            listOf(
                                ConfirmedProject(
                                    CHAT_PROJECT,
                                    "Research",
                                    "2026-11-13T00:00:00Z",
                                    "2026-11-13T00:00:00Z",
                                ),
                            ),
                    ),
                indicators =
                    Indicators(
                        mapOf(projectRow.id to IndicatorsThreadsValue.UNREAD),
                        mapOf(projectRow.id to "2026-11-13T00:00:00Z"),
                    ),
                filter = ChatListFilter.Unread,
            )
        assertEquals(projectRow.id, chatListGroups(state).first().threads.single().id)
        assertTrue(chatListGroups(state).last().threads.isEmpty())
        assertTrue(
            chatListGroups(state.copy(threads = listOf(projectRow.copy(muted = true)))).all {
                it.threads.isEmpty()
            },
        )
        val active =
            state.copy(
                indicators =
                    Indicators(mapOf(projectRow.id to IndicatorsThreadsValue.ACTIVE), emptyMap()),
                readIntents =
                    mapOf(projectRow.id to ChatReadIntent(ChatRowAction.MarkUnread, null)),
            )
        assertFalse(active.isUnread(projectRow.id))
        assertTrue(chatListGroups(active).all { it.threads.isEmpty() })
        assertTrue(ChatRowAction.MarkUnread in active.rowActions(projectRow))
    }

    @Test
    fun pinBoundaryDependsOnTheRowsVisibleWithinEachGroup() {
        val ordinary = "99999999-9999-4999-8999-999999999999"
        val project =
            ConfirmedProject(
                CHAT_PROJECT,
                "Research",
                "2026-11-13T00:00:00Z",
                "2026-11-13T00:00:00Z",
            )
        val projectMember = ",\"projectId\":\"$CHAT_PROJECT\""
        val state =
            ChatListUiState(
                threads =
                    replay(
                        event(1, "created", thread = CHAT_IN_PROJECT, extra = projectMember),
                        event(2, "created", thread = ordinary, extra = projectMember),
                        event(3, "created"),
                        event(
                            4,
                            "pinned",
                            thread = CHAT_IN_PROJECT,
                            extra = ",\"pinOrder\":\"a1\"",
                        ),
                    ),
                projectList = ProjectListUiState(rows = listOf(project)),
                indicators =
                    Indicators(
                        mapOf(CHAT_IN_PROJECT to IndicatorsThreadsValue.UNREAD),
                        mapOf(CHAT_IN_PROJECT to "2026-11-13T00:00:00Z"),
                    ),
            )
        val (projectGroup, outsideGroup) = chatListGroups(state)
        assertEquals(listOf(CHAT_IN_PROJECT, ordinary), projectGroup.threads.map { it.id })
        assertEquals(0, projectGroup.pinnedTailIndex())
        assertEquals(-1, outsideGroup.pinnedTailIndex())

        val unreadProject = chatListGroups(state.copy(filter = ChatListFilter.Unread)).first()
        assertEquals(listOf(CHAT_IN_PROJECT), unreadProject.threads.map { it.id })
        assertEquals(-1, unreadProject.pinnedTailIndex())
        assertEquals(0, unreadProject.pinnedTailIndex(hasProvisional = true))
    }

    @Test
    fun rankingIncludesHiddenAndArchivedPeersButDoesNotCrossListGroups() {
        val outside = replay(event(1, "created"), event(2, "pinned")).single()
        val otherOutside = outside.copy(id = "other-outside")
        val member = outside.copy(id = CHAT_IN_PROJECT, projectId = CHAT_PROJECT)
        val unresolved = member.copy(id = "unresolved", projectId = "missing")
        val hidden = member.copy(id = "hidden", hidden = true)
        val archived = member.copy(id = "archived", archived = true)
        val project =
            ConfirmedProject(CHAT_PROJECT, "Research", outside.createdAt, outside.createdAt)
        val state =
            ChatListUiState(
                threads = listOf(outside, otherOutside, member, hidden, archived, unresolved),
                listPhase = ChatReadPhase.Ready,
                source = ChatListSource.Network,
                projectList =
                    ProjectListUiState(rows = listOf(project), source = ChatListSource.Network),
            )
        val (projectGroup, unresolvedGroup, outsideGroup) = chatListGroups(state)
        assertEquals(listOf(member), projectGroup.threads)
        assertEquals(listOf(member, hidden, archived), projectGroup.rankScope(state))
        assertEquals(listOf(outside, otherOutside), outsideGroup.threads)
        assertEquals(listOf(outside, otherOutside), outsideGroup.rankScope(state))
        assertEquals(listOf(unresolved), unresolvedGroup.threads)
        assertTrue(ChatRowAction.Unpin in state.rowActions(unresolved, unresolvedGroup, 0))
        val unpinned = unresolved.copy(pinnedAt = null)
        assertFalse(ChatRowAction.Pin in state.rowActions(unpinned, unresolvedGroup, 0))
        val actions = state.rowActions(member, projectGroup, 0)
        assertTrue(ChatRowAction.Unpin in actions)
        assertFalse(ChatRowAction.MovePinUp in actions)
        assertFalse(ChatRowAction.MovePinDown in actions)

        val mutedMember = member.copy(muted = true)
        val mutedPeer = hidden.copy(id = "muted-peer", hidden = false, muted = true)
        val mutedState =
            state.copy(
                threads = listOf(mutedMember, hidden, archived, mutedPeer, outside),
                filter = ChatListFilter.Muted,
            )
        val mutedGroup = chatListGroups(mutedState).single { it.projectId == CHAT_PROJECT }
        assertEquals(listOf(mutedMember, mutedPeer), mutedGroup.threads)
        assertEquals(
            listOf(mutedMember, hidden, archived, mutedPeer),
            mutedGroup.rankScope(mutedState),
        )
        assertTrue(ChatRowAction.MovePinDown in mutedState.rowActions(mutedMember, mutedGroup, 0))
        assertTrue(ChatRowAction.MovePinUp in mutedState.rowActions(mutedPeer, mutedGroup, 1))
    }

    @Test
    fun mutedChatsSuppressActivityAndCollapsedProjectsPreferVisibleUnread() {
        val rows =
            replay(
                event(1, "created"),
                event(2, "created", thread = CHAT_IN_PROJECT),
                event(3, "sort_touched", extra = ",\"muted\":true"),
            )
        val running = rows.single { it.id == CHAT_PERSONAL }
        val unread = rows.single { it.id == CHAT_IN_PROJECT }
        val indicators =
            mapOf(
                running.id to IndicatorsThreadsValue.ACTIVE,
                unread.id to IndicatorsThreadsValue.UNREAD,
            )
        val unreadIds = setOf(running.id, unread.id)
        assertEquals(
            ChatRowStatus.Muted,
            chatRowStatus(indicators[running.id], running.muted == true, unread = false),
        )
        assertEquals(
            ChatRowStatus.Muted,
            chatRowStatus(indicators[unread.id], muted = true, unread = true),
        )
        assertEquals(
            ProjectActivity(unread = 1, running = 0),
            collapsedProjectActivity(listOf(running, unread), indicators, unreadIds),
        )
        assertEquals(
            ProjectActivity(unread = 0, running = 1),
            collapsedProjectActivity(
                listOf(running.copy(muted = false), unread.copy(muted = true)),
                indicators,
                unreadIds,
            ),
        )
        assertEquals(
            ProjectActivity(unread = 0, running = 0),
            collapsedProjectActivity(
                listOf(running, unread.copy(muted = true)),
                indicators,
                unreadIds,
            ),
        )
    }

    @Test
    fun waveCountsIdleRowsAndProjectHeadersButSkipsDividersAndFoldedChildren() {
        val member = ",\"projectId\":\"$CHAT_PROJECT\""
        val threads =
            replay(
                event(1, "created"),
                event(2, "created", extra = member, thread = CHAT_IN_PROJECT),
                event(
                    3,
                    "created",
                    extra = member,
                    thread = "99999999-9999-4999-8999-999999999999",
                ),
                event(4, "pinned", thread = CHAT_IN_PROJECT, extra = ",\"pinOrder\":\"a1\""),
            )
        val project =
            ConfirmedProject(
                CHAT_PROJECT,
                "Research",
                "2026-11-13T00:00:00Z",
                "2026-11-13T00:00:00Z",
            )
        val groups =
            chatListGroups(
                ChatListUiState(
                    threads = threads,
                    projectList = ProjectListUiState(rows = listOf(project)),
                ),
            )
        val provisional =
            mapOf<String?, List<ProvisionalChat>>(
                project.id to listOf(ProvisionalChat("pending", project.id)),
            )

        val (open, afterOpen) =
            chatListSections(groups, setOf(project.id), provisional, hasConfirmedChatList = true)
        assertFalse(open.collapsed)
        assertEquals(0, open.firstRow)
        assertEquals(1, open.firstChatRow)
        assertEquals(4, afterOpen.firstChatRow)

        val emptyProject = groups.first().copy(threads = emptyList())
        val (_, afterEmpty) =
            chatListSections(
                listOf(emptyProject, groups.last()),
                setOf(project.id),
                hasConfirmedChatList = true,
            )
        assertEquals(2, afterEmpty.firstChatRow)

        val (folded, afterFolded) =
            chatListSections(groups, emptySet(), provisional, hasConfirmedChatList = true)
        assertTrue(folded.collapsed)
        assertEquals(1, afterFolded.firstChatRow)
    }

    @Test
    fun waveRowsTrailByTwoHundredMillisecondsAndWrapEveryTwelveRows() {
        val time = 1_200_000_000L
        assertEquals(runningWavePhase(time, 0), runningWavePhase(time + 200_000_000L, 1), 0f)
        assertEquals(runningWavePhase(time, 0), runningWavePhase(time, 12), 0f)
        assertEquals(runningWavePhase(time, 0), runningWavePhase(time + 2_400_000_000L, 0), 0f)
        assertEquals(11f / 12f, runningWavePhase(0, 1), 0.00001f)
    }

    @Test
    fun archivedSnapshotAndRecallKeepTheRankAndUseTheStrictUnreadCutoff() = runTest {
        ChatListApiFixture().use { fixture ->
            val cutoff = "2026-11-14T00:00:00.000Z"
            fixture.projects = {
                jsonResponse(
                    """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","sortOrder":"a0","archived":true,"lastArchivedAt":"$cutoff","createdAt":"$CHAT_DATE","updatedAt":"$cutoff"}],"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                )
            }
            val sync = ProjectSync(fixture.service)
            val snapshot = sync.synchronize(null).checkpoint
            val archived = replayProjects(snapshot).single()
            assertEquals(true, archived.archived)
            assertEquals(cutoff, archived.lastArchivedAt)
            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[
                    {"id":"11111111-1111-4111-8111-111111111111","seqId":18,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"Research","archived":false,"lastArchivedAt":"$cutoff","createdAt":"2026-11-14T00:00:01.000Z"},
                    {"id":"22222222-2222-4222-8222-222222222222","seqId":19,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"Research plans","createdAt":"2026-11-14T00:00:02.000Z"}
                    ],"hasMore":false}""",
                )
            }
            val restored = replayProjects(sync.synchronize(snapshot).checkpoint).single()
            assertEquals(false, restored.archived)
            assertEquals(cutoff, restored.lastArchivedAt)
            assertEquals("a0", restored.sortOrder)
            val old =
                testConfirmedChat(
                    id = "old",
                    title = "Old unread",
                    projectId = CHAT_PROJECT,
                    pinnedAt = CHAT_DATE,
                )
            val boundary = old.copy(id = "boundary", archived = true)
            val fresh = old.copy(id = "new", pinnedAt = null)
            val muted = fresh.copy(id = "muted", muted = true)
            val empty = archived.copy(id = "empty")
            val unread =
                Indicators(
                    emptyMap(),
                    mapOf(
                        old.id to CHAT_DATE,
                        boundary.id to cutoff,
                        fresh.id to "2026-11-14T00:00:00.001Z",
                        muted.id to "2026-11-14T00:00:01Z",
                    ),
                )
            val threads = listOf(old, boundary, fresh, muted)
            val state =
                ChatListUiState(
                    threads = threads,
                    projectList = ProjectListUiState(rows = listOf(archived, empty)),
                    indicators = unread,
                )
            fun ChatListUiState.groups(filter: ChatListFilter) =
                chatListGroups(this, filter).filter { it.project != null }

            assertTrue(state.groups(ChatListFilter.Inbox).isEmpty())
            assertTrue(state.groups(ChatListFilter.Unread).isEmpty())
            assertFalse(state.canMarkAllRead())
            assertEquals(
                listOf(threads, emptyList<ConfirmedChat>()),
                state.groups(ChatListFilter.Archived).map { it.threads },
            )
            assertEquals(listOf(muted), state.groups(ChatListFilter.Muted).single().threads)
            val recalled =
                state.copy(projectList = ProjectListUiState(rows = listOf(restored, empty)))
            assertTrue(old.id in recalled.unreadChatIds())
            assertEquals(
                1,
                collapsedProjectActivity(threads, emptyMap(), recalled.projectUnreadChatIds())
                    .unread,
            )
            assertEquals(listOf(fresh), recalled.groups(ChatListFilter.Unread).single().threads)
            assertTrue(recalled.canMarkAllRead())
            assertEquals(
                listOf(old, fresh, muted),
                recalled.groups(ChatListFilter.Inbox).single().threads,
            )
            assertEquals(
                listOf(listOf(boundary), emptyList<ConfirmedChat>()),
                recalled.groups(ChatListFilter.Archived).map { it.threads },
            )
        }
    }

    @Test
    fun ranksReplayWithLegacyCacheAndPreserveNamesAndRenameRanks() = runTest {
        ChatListApiFixture().use { fixture ->
            val later = "99999999-9999-4999-8999-999999999999"
            val created = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            val cached =
                Json.decodeFromString<ProjectCheckpoint>(
                    """{"archive":{"projects":[
                    {"id":"$later","name":"Later","sortOrder":null,"createdAt":"2026-11-14T00:00:00Z","updatedAt":"$CHAT_DATE"},
                    {"id":"$CHAT_PROJECT","name":"Old","createdAt":"2026-11-13T00:00:00Z","updatedAt":"$CHAT_DATE"}
                    ],"latestEventId":"$CHAT_EVENT","latestSeqId":17}}""",
                )
            assertEquals(listOf("Old", "Later"), replayProjects(cached).map { it.name })
            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[
                    {"id":"11111111-1111-4111-8111-111111111111","seqId":18,"projectId":"$later","kind":"sort_updated","name":null,"sortOrder":"Zz","createdAt":"$CHAT_DATE"},
                    {"id":"22222222-2222-4222-8222-222222222222","seqId":19,"projectId":"$later","kind":"renamed","name":"Moved","createdAt":"$CHAT_DATE"},
                    {"id":"33333333-3333-4333-8333-333333333333","seqId":20,"projectId":"$created","kind":"created","name":"Tie","sortOrder":"Zz","createdAt":"$CHAT_DATE"}
                    ],"hasMore":false}""",
                )
            }
            val confirmed = ProjectSync(fixture.service).synchronize(cached).checkpoint
            val ranked = replayProjects(confirmed)
            assertEquals(listOf("Moved", "Tie", "Old"), ranked.map { it.name })
            assertEquals("Zz", ranked.first().sortOrder)
            assertEquals("2026-11-14T00:00:00Z", ranked.first().createdAt)
            assertEquals(
                ranked,
                replayProjects(
                    Json.decodeFromString<ProjectCheckpoint>(
                        Json.encodeToString(ProjectCheckpoint.serializer(), confirmed),
                    ),
                ),
            )
        }
    }

    @Test
    fun signedSnapshotAndTailPreserveCreatedOrderAndApplyRenamesAndDeletes() = runTest {
        ChatListApiFixture().use { fixture ->
            fixture.projects = {
                jsonResponse(
                    """{"url":"${fixture.server.url("/archive")}","latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                )
            }
            fixture.archive = {
                jsonResponse(
                    """{"projects":[{"id":"$CHAT_PROJECT","name":"Before","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                )
            }
            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[{"id":"77777777-7777-4777-8777-777777777777","seqId":23,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"After","createdAt":"2026-11-14T00:00:00Z"}],"hasMore":false}""",
                )
            }
            val confirmed = ProjectSync(fixture.service).synchronize(null).checkpoint
            assertEquals(23L, confirmed.cursor.seqId)
            val project = replayProjects(confirmed).single()
            assertEquals("After", project.name)
            assertEquals(CHAT_DATE, project.createdAt)
            assertEquals("2026-11-14T00:00:00Z", project.updatedAt)
            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[{"id":"88888888-8888-4888-8888-888888888888","seqId":29,"projectId":"$CHAT_PROJECT","kind":"deleted","name":null,"createdAt":"2026-11-15T00:00:00Z"}],"hasMore":false}""",
                )
            }
            assertTrue(
                replayProjects(ProjectSync(fixture.service).synchronize(confirmed).checkpoint)
                    .isEmpty(),
            )
        }
    }

    @Test
    fun validZeroCursorCatchesUpWithoutDependingOnAnotherSnapshot() = runTest {
        ChatListApiFixture().use { fixture ->
            val cached =
                ProjectCheckpoint(
                    ProjectArchive(
                        listOf(ConfirmedProject(CHAT_PROJECT, "Before", CHAT_DATE, CHAT_DATE)),
                        null,
                        0,
                    ),
                )
            fixture.projects = { MockResponse().setResponseCode(503) }
            fixture.projectEvents = {
                jsonResponse(
                    """{"events":[{"id":"$CHAT_EVENT","seqId":17,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"After","createdAt":"$CHAT_DATE"}],"hasMore":false}""",
                )
            }
            val confirmed = ProjectSync(fixture.service).synchronize(cached).checkpoint
            assertEquals("After", replayProjects(confirmed).single().name)
            assertEquals("/api/projects/events?sinceSeqId=0", fixture.server.requireRequest().path)
        }
    }

    @Test
    fun compactedZeroCursorRebuildsFromTheServerInsteadOfMissingProjects() = runTest {
        ChatListApiFixture().use { fixture ->
            val cached = ProjectCheckpoint(ProjectArchive(emptyList(), null, 0))
            fixture.projects = {
                jsonResponse(
                    """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                )
            }
            fixture.projectEvents = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") == "0")
                    MockResponse().setResponseCode(410)
                else jsonResponse("""{"events":[],"hasMore":false}""")
            }
            val confirmed = ProjectSync(fixture.service).synchronize(cached).checkpoint
            assertEquals("Research", replayProjects(confirmed).single().name)
            assertEquals("/api/projects/events?sinceSeqId=0", fixture.server.requireRequest().path)
            assertEquals("/api/projects/snapshot", fixture.server.requireRequest().path)
            assertEquals("/api/projects/events?sinceSeqId=17", fixture.server.requireRequest().path)
        }
    }

    @Test
    fun expiredProjectsRebuildAfterProgressAndReplayTheCanonicalEventNameWithoutExtraLimits() =
        runTest {
            ChatListApiFixture().use { fixture ->
                var snapshotSeq = 20
                val name = "x".repeat(200)
                fixture.projects = {
                    snapshotSeq += 20
                    jsonResponse(
                        """{"projects":[{"id":"$CHAT_PROJECT","name":"Before","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":"00000000-0000-4000-8000-${snapshotSeq.toString().padStart(12, '0')}","latestSeqId":$snapshotSeq}""",
                    )
                }
                fixture.projectEvents = { request ->
                    val seq = checkNotNull(request.requestUrl?.queryParameter("sinceSeqId")).toInt()
                    if (seq == 17 || seq == 41) MockResponse().setResponseCode(410)
                    else {
                        val next = seq + 1
                        jsonResponse(
                            """{"events":[{"id":"00000000-0000-4000-8000-${next.toString().padStart(12, '0')}","seqId":$next,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"$name","createdAt":"$CHAT_DATE"}],"hasMore":${next == 41}}""",
                        )
                    }
                }
                val cached = ProjectCheckpoint(ProjectArchive(emptyList(), CHAT_EVENT, 17))
                val confirmed = ProjectSync(fixture.service).synchronize(cached).checkpoint
                assertEquals(61L, confirmed.cursor.seqId)
                assertEquals(name, replayProjects(confirmed).single().name)
                fixture.projectEvents = { MockResponse().setResponseCode(410) }
                val error = runCatching {
                    ProjectSync(fixture.service).synchronize(null)
                }
                    .exceptionOrNull()
                assertTrue(error is ApiFailure.Http && error.status == 410)
            }
        }
}

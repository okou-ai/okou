@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.edit
import ai.okou.android.ChatReplayFixture.event
import ai.okou.android.ChatReplayFixture.projection
import ai.okou.android.ChatReplayFixture.replay
import ai.okou.android.ChatReplayFixture.row
import ai.okou.android.ChatReplayFixture.time
import ai.okou.android.ChatReplayFixture.uuid as id
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ChatListFilter as Filter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Test

internal class ChatListPresentationTest : ChatListTestFixture() {
    private fun researchProject(): ConfirmedProject {
        val created = "2026-11-13T00:00:00Z"
        return ConfirmedProject(CHAT_PROJECT, "Research", created, created)
    }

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
        assertEquals(listOf(3, 2, 1, 4).map(::id), visibleIds(state, Filter.Inbox))
        assertEquals(listOf(id(5)), visibleIds(state, Filter.Archived))
        assertEquals(listOf(id(4)), visibleIds(state, Filter.Muted))
        val expected = listOf(2, 1, 5, 6, 4).map(::id)
        assertEquals(expected, chatListGroups(state).last().rankScope(state).map { it.id })

        projection.setDetachedProjects(setOf(projectId))
        val detached = projection.rows()
        assertEquals(expectedOrder, detached.threads.map { it.id })
        assertNull(detached.threads.single { it.id == id(3) }.projectId)
        projection.setDetachedProjects(emptySet())
        assertEquals(projectId, projection.rows().threads.single { it.id == id(3) }.projectId)
    }

    private fun visibleIds(state: ChatListUiState, filter: Filter) =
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
        val expectedList = listOf(CHAT_PERSONAL)
        assertEquals(expectedList, chatListGroups(state).flatMap { it.threads }.map { it.id })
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
                projectList = ProjectListUiState(listOf(researchProject())),
                indicators =
                    Indicators(
                        mapOf(projectRow.id to IndicatorsThreadsValue.UNREAD),
                        mapOf(projectRow.id to "2026-11-13T00:00:00Z"),
                    ),
                filter = Filter.Unread,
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
        val project = researchProject()
        val projectMember = ",\"projectId\":\"$CHAT_PROJECT\""
        val state =
            ChatListUiState(
                threads =
                    replay(
                        event(1, "created", thread = CHAT_IN_PROJECT, extra = projectMember),
                        event(2, "created", thread = ordinary, extra = projectMember),
                        event(3, "created"),
                        event(4, "pinned", CHAT_IN_PROJECT, extra = ",\"pinOrder\":\"a1\""),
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

        val unreadProject = chatListGroups(state.copy(filter = Filter.Unread)).first()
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
        assertAllFalse(ChatRowAction.MovePinUp in actions, ChatRowAction.MovePinDown in actions)

        val mutedMember = member.copy(muted = true)
        val mutedPeer = hidden.copy(id = "muted-peer", hidden = false, muted = true)
        val newThreads = listOf(mutedMember, hidden, archived, mutedPeer, outside)
        val mutedState = state.copy(threads = newThreads, filter = Filter.Muted)
        val mutedGroup = chatListGroups(mutedState).single { it.projectId == CHAT_PROJECT }
        assertEquals(listOf(mutedMember, mutedPeer), mutedGroup.threads)
        val expected = listOf(mutedMember, hidden, archived, mutedPeer)
        assertEquals(expected, mutedGroup.rankScope(mutedState))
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
        val actual = chatRowStatus(indicators[running.id], running.muted == true, unread = false)
        assertEquals(ChatRowStatus.Muted, actual)
        val expected = ChatRowStatus.Muted
        assertEquals(expected, chatRowStatus(indicators[unread.id], muted = true, unread = true))
        fun activity(first: ConfirmedChat, second: ConfirmedChat) =
            collapsedProjectActivity(listOf(first, second), indicators, unreadIds)

        val mutedUnread = unread.copy(muted = true)
        assertEquals(ProjectActivity(unread = 1, running = 0), activity(running, unread))
        val expectedProjectActivity = ProjectActivity(unread = 0, running = 1)
        assertEquals(expectedProjectActivity, activity(running.copy(muted = false), mutedUnread))
        assertEquals(ProjectActivity(unread = 0, running = 0), activity(running, mutedUnread))
    }

    @Test
    fun activeChatIdsAndEmptyCollapsedActivitySkipChildScans() {
        val unreadOnly = mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.UNREAD)
        assertSame(emptySet<String>(), emptyMap<String, IndicatorsThreadsValue>().activeChatIds())
        assertSame(emptySet<String>(), unreadOnly.activeChatIds())
        val mixed =
            mapOf(
                CHAT_PERSONAL to IndicatorsThreadsValue.ACTIVE,
                CHAT_IN_PROJECT to IndicatorsThreadsValue.UNREAD,
            )
        assertEquals(setOf(CHAT_PERSONAL), mixed.activeChatIds())

        val rows =
            listOf(
                testConfirmedChat(id = CHAT_PERSONAL, projectId = CHAT_PROJECT),
                testConfirmedChat(id = CHAT_IN_PROJECT, projectId = CHAT_PROJECT, muted = true),
            )
        var reads = 0
        val counting =
            object : AbstractList<ConfirmedChat>() {
                override val size = rows.size

                override fun get(index: Int): ConfirmedChat {
                    reads++
                    return rows[index]
                }
            }
        val empty = collapsedProjectActivity(counting, emptySet(), emptySet())
        assertSame(EmptyProjectActivity, empty)
        assertEquals(0, reads)

        val running = collapsedProjectActivity(counting, setOf(CHAT_PERSONAL), setOf(CHAT_PERSONAL))
        assertEquals(ProjectActivity(unread = 0, running = 1), running)
        assertEquals(ChatRowStatus.Running, running.status)
        assertEquals(rows.size, reads)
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
        val project = researchProject()
        val chatListUiState =
            ChatListUiState(threads, projectList = ProjectListUiState(rows = listOf(project)))
        val groups = chatListGroups(chatListUiState)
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
        assertEquals(1, afterEmpty.firstChatRow)

        val (folded, afterFolded) =
            chatListSections(groups, emptySet(), provisional, hasConfirmedChatList = true)
        assertTrue(folded.collapsed)
        assertEquals(1, afterFolded.firstChatRow)
    }

    @Test
    fun effortOnlyKeepsFastModeUntilAnExplicitClear() {
        val chat =
            testConfirmedChat(
                CHAT_PERSONAL,
                title = null,
                selectedModel = "gpt-model",
                serviceTier = ChatArchiveChatThreadsItemServiceTier.PRIORITY,
            )
        val request = SetThreadModelRequest("gpt-model", SetThreadModelRequestReasoningEffort.HIGH)
        val effort = ConversationModelEdit(request, expectedModel = "gpt-model")
        val codexServiceTier = CanonicalOptional.Present(null)
        val setThreadModelRequest =
            SetThreadModelRequest("gpt-model", codexServiceTier = codexServiceTier)
        val clear = ConversationModelEdit(setThreadModelRequest, expectedModel = "gpt-model")
        val adjusted = chat.withModelEdits(ConversationModelEdits(listOf(effort)))
        assertEquals("HIGH", adjusted.modelSettings?.get("gpt-model")?.effort?.name)
        assertEquals(chat.serviceTier, adjusted.serviceTier)

        val standard = chat.withModelEdits(ConversationModelEdits(listOf(effort, clear)))
        assertEquals(adjusted.modelSettings, standard.modelSettings)
        assertNull(standard.serviceTier)
    }

    @Test
    fun skillWorkspaceProjectHidesInFlightMovesDeletingProjectsAndArchivedNewChatTargets() {
        val project = confirmedProject("Research", CHAT_PROJECT)
        val archived = project.copy(archived = true)
        val chat = testConfirmedChat(id = CHAT_IN_PROJECT, projectId = CHAT_PROJECT)
        val state =
            ChatListUiState(
                threads = listOf(chat),
                confirmedThreads = listOf(chat),
                projectList = ProjectListUiState(rows = listOf(project)),
            )
        assertEquals(project, state.skillWorkspaceProject(CHAT_IN_PROJECT, null))
        assertEquals(project, state.skillWorkspaceProject(null, CHAT_PROJECT))
        val actual =
            state
                .copy(inFlightProjectMoves = mapOf(CHAT_IN_PROJECT to setOf(CHAT_PROJECT)))
                .skillWorkspaceProject(CHAT_IN_PROJECT, null)
        assertNull(actual)
        val result =
            state
                .copy(
                    projectList =
                        state.projectList.copy(pendingDeletes = mapOf(CHAT_PROJECT to "op-1")),
                )
                .skillWorkspaceProject(CHAT_IN_PROJECT, null)
        assertNull(result)
        val archivedState = state.copy(projectList = ProjectListUiState(rows = listOf(archived)))
        assertEquals(archived, archivedState.skillWorkspaceProject(CHAT_IN_PROJECT, null))
        assertNull(archivedState.skillWorkspaceProject(null, CHAT_PROJECT))
    }

    @Test
    fun projectListIsDeletedForDraftRespectsDeletingAndUnconfirmedCreation() {
        val project = confirmedProject("Research", CHAT_PROJECT)
        val networkReady =
            ProjectListUiState(
                rows = listOf(project),
                phase = ChatReadPhase.Ready,
                source = ChatListSource.Network,
            )
        assertFalse(networkReady.isDeletedForDraft(CHAT_PROJECT))
        assertTrue(networkReady.isDeletedForDraft("missing-project"))
        val deleted =
            networkReady
                .copy(pendingDeletes = mapOf(CHAT_PROJECT to "op-1"))
                .isDeletedForDraft(CHAT_PROJECT)
        assertTrue(deleted)
        fun deletedWhile(phase: ProjectCreatePhase): Boolean {
            val creation = ProjectCreation("new-project", "Draft", phase, fromThreadId = null)
            return networkReady
                .copy(rows = emptyList(), creation = creation)
                .isDeletedForDraft("new-project")
        }
        assertFalse(deletedWhile(ProjectCreatePhase.Creating))
        assertFalse(deletedWhile(ProjectCreatePhase.Unconfirmed))
        assertTrue(deletedWhile(ProjectCreatePhase.Rejected))
        assertFalse(ProjectListUiState(source = ChatListSource.Cache).isDeletedForDraft("missing"))
    }

    @Test
    fun withoutHiddenProjectEntriesFiltersMatchingRowsAndProjects() {
        val project = confirmedProject("Research", CHAT_PROJECT)
        val visible = testConfirmedChat()
        val hidden = testConfirmedChat(id = CHAT_IN_PROJECT, projectId = CHAT_PROJECT)
        val state =
            ChatListUiState(
                threads = listOf(visible, hidden),
                projectList = ProjectListUiState(rows = listOf(project)),
            )
        assertEquals(state, state.withoutHiddenProjectEntries(emptySet(), emptySet()))
        val filtered =
            state.withoutHiddenProjectEntries(setOf(CHAT_PROJECT), setOf(CHAT_IN_PROJECT))
        assertEquals(listOf(visible), filtered.threads)
        assertTrue(filtered.projects.isEmpty())
    }

    @Test
    fun hasPendingModelSwitchTracksPendingModelReplacementOnly() {
        val request = SetThreadModelRequest("gpt-model", SetThreadModelRequestReasoningEffort.HIGH)
        val effortOnly = ConversationModelEdit(request, expectedModel = "gpt-model")
        val modelSwitch =
            ConversationModelEdit(SetThreadModelRequest("next-model"), expectedModel = null)
        val rows =
            mapOf(
                CHAT_PERSONAL to ConversationModelEdits(listOf(effortOnly)),
                CHAT_IN_PROJECT to ConversationModelEdits(listOf(modelSwitch)),
            )
        val state = ChatListUiState(conversationModelEdits = rows)
        assertFalse(state.hasPendingModelSwitch(CHAT_PERSONAL))
        assertTrue(state.hasPendingModelSwitch(CHAT_IN_PROJECT))
        assertFalse(state.hasPendingModelSwitch("unknown"))
    }

    @Test
    fun narrowReadCoordinationTracksPrecedingWriteAndAutomaticReadProjection() {
        val writeGate = gate()
        val newerUnread = "2026-11-14T00:00:00.000Z"
        var unreadAt = CHAT_DATE
        settledModelTest({
            statusRead = { Indicators(emptyMap(), mapOf(CHAT_PERSONAL to unreadAt)) }
            readWrite = { _, through ->
                if (through == null) {
                    writeGate.await()
                    ReadState(CHAT_DATE)
                } else ReadState(newerUnread)
            }
        }) { _, model ->
            assertTrue(model.isUnread(CHAT_PERSONAL))
            val boundary = HistoryReadBoundary(CHAT_EVENT, 1L, CHAT_DATE)
            val clearProjection =
                checkNotNull(
                    model.projectAutomaticRead(CHAT_PERSONAL, boundary),
                )
            assertFalse(model.isUnread(CHAT_PERSONAL))
            clearProjection()
            assertTrue(model.isUnread(CHAT_PERSONAL))

            runRowAction(model, ChatRowAction.MarkRead)
            assertTrue(model.precedingReadWrite(CHAT_PERSONAL) != null)
            release(writeGate, settle = true)
            assertNull(model.precedingReadWrite(CHAT_PERSONAL))

            unreadAt = newerUnread
            refreshIndicators(model, settle = true)
            assertTrue(model.isUnread(CHAT_PERSONAL))
            val acknowledged =
                model.acknowledgeDisplayedRead(
                    CHAT_PERSONAL,
                    HistoryReadBoundary(CHAT_EVENT, 1L, CHAT_DATE),
                )
            assertFalse(acknowledged)
            assertTrue(model.isUnread(CHAT_PERSONAL))
            assertTrue(
                model.acknowledgeDisplayedRead(
                    CHAT_PERSONAL,
                    HistoryReadBoundary(AltEventId, 2L, newerUnread),
                ),
            )
            assertFalse(model.isUnread(CHAT_PERSONAL))
        }
    }

    @Test
    fun groupsByProjectIdIndexesOnceAndMatchesFirstGroupAcrossReorderedAndOmittedProjects() {
        val projects = List(100) { confirmedProject(name = "Project $it", id = "project-$it") }
        val unresolvedA1 = testConfirmedChat(id = "u-a1", projectId = "unresolved-a")
        val unresolvedB1 = testConfirmedChat(id = "u-b1", projectId = "unresolved-b")
        val unresolvedA2 = testConfirmedChat(id = "u-a2", projectId = "unresolved-a")
        val ungrouped = testConfirmedChat(id = "ungrouped")
        val displayedState =
            ChatListUiState(
                threads = listOf(unresolvedA1, unresolvedB1, unresolvedA2, ungrouped),
                projectList = ProjectListUiState(rows = projects),
            )
        val currentState =
            displayedState.copy(
                threads =
                    listOf(
                        unresolvedA1.copy(archived = true),
                        unresolvedB1,
                        unresolvedA2,
                        ungrouped,
                    ),
            )
        val displayedGroups = chatListGroups(displayedState)
        val currentGroups = chatListGroups(currentState)
        // Removing unresolved-a's first row reverses unresolved-a and unresolved-b.
        assertEquals(
            listOf("unresolved-a", "unresolved-b"),
            displayedGroups
                .filter { it.project == null && it.projectId != null }
                .map { it.projectId },
        )
        assertEquals(
            listOf("unresolved-b", "unresolved-a"),
            currentGroups
                .filter { it.project == null && it.projectId != null }
                .map { it.projectId },
        )

        var groupReads = 0
        val countingCurrent =
            object : AbstractList<ChatListGroup>() {
                override val size = currentGroups.size

                override fun get(index: Int): ChatListGroup {
                    groupReads++
                    return currentGroups[index]
                }
            }
        val byProjectId = countingCurrent.groupsByProjectId()
        assertEquals(currentGroups.size, groupReads)
        for (group in displayedGroups) {
            assertEquals(
                currentGroups.firstOrNull { it.projectId == group.projectId },
                byProjectId[group.projectId],
            )
        }

        // Omitted last-child projects in Archived and Unread resolve to null.
        val lastChild =
            testConfirmedChat(id = "last-child", projectId = "project-0", archived = true)
        val archivedDisplayed =
            chatListGroups(
                ChatListUiState(
                    threads = listOf(lastChild),
                    projectList = ProjectListUiState(rows = projects),
                    filter = Filter.Archived,
                ),
            )
        val archivedCurrent =
            chatListGroups(
                ChatListUiState(
                    threads = listOf(lastChild.copy(archived = false)),
                    projectList = ProjectListUiState(rows = projects),
                    filter = Filter.Archived,
                ),
            )
        assertNull(archivedCurrent.groupsByProjectId()[archivedDisplayed.first().projectId])

        val unreadDisplayed =
            chatListGroups(
                ChatListUiState(
                    threads = listOf(lastChild.copy(archived = false)),
                    projectList = ProjectListUiState(rows = projects),
                    indicators =
                        Indicators(
                            mapOf(lastChild.id to IndicatorsThreadsValue.UNREAD),
                            mapOf(lastChild.id to CHAT_DATE),
                        ),
                    filter = Filter.Unread,
                ),
            )
        val unreadCurrent =
            chatListGroups(
                ChatListUiState(
                    threads = listOf(lastChild.copy(archived = false)),
                    projectList = ProjectListUiState(rows = projects),
                    indicators = Indicators(emptyMap(), emptyMap()),
                    filter = Filter.Unread,
                ),
            )
        assertNull(unreadCurrent.groupsByProjectId()[unreadDisplayed.first().projectId])

        // Duplicate keys keep the first matching group, matching firstOrNull.
        val first = ChatListGroup(projects[0], emptyList())
        val duplicate = ChatListGroup(projects[0], listOf(lastChild))
        assertSame(first, listOf(first, duplicate).groupsByProjectId()[projects[0].id])
    }

    @Test
    fun actionRowIndexSkipsOrdinaryScansAndPreservesPinnedNeighborsAtLargeScale() {
        val total = 18_000
        val allThreads =
            List(total) { i ->
                testConfirmedChat(
                    id = "chat-$i",
                    title = "Chat $i",
                    pinnedAt = if (i < 3) CHAT_DATE else null,
                    pinOrder = if (i < 3) "a$i" else null,
                )
            }
        val displayedGroup = ChatListGroup(null, allThreads)
        val afterOrdinaryExit = allThreads.dropLast(1)
        var rowReads = 0
        val countingAfterOrdinary =
            object : AbstractList<ConfirmedChat>() {
                override val size = afterOrdinaryExit.size

                override fun get(index: Int): ConfirmedChat {
                    rowReads++
                    return afterOrdinaryExit[index]
                }
            }
        val actionGroup = ChatListGroup(null, countingAfterOrdinary)
        val state =
            ChatListUiState(
                threads = afterOrdinaryExit,
                confirmedAt = 100L,
                source = ChatListSource.Network,
                projectList = ProjectListUiState(source = ChatListSource.Network),
            )

        // Evaluating ordinary rows near the bottom reads zero entries from actionGroup.threads.
        for (i in (total - 11) until (total - 1)) {
            val thread = allThreads[i]
            val index = actionGroup.actionRowIndex(displayedGroup, thread, i)
            assertEquals(-1, index)
            val actions = state.rowActions(thread, actionGroup, index)
            assertEquals(state.rowActions(thread, actionGroup, i), actions)
            assertTrue(ChatRowAction.Pin in actions)
        }
        assertEquals(0, rowReads)

        // Pinned rows hit their unchanged index in one read each during an ordinary exit.
        for (i in 0 until 3) {
            val index = actionGroup.actionRowIndex(displayedGroup, allThreads[i], i)
            assertEquals(i, index)
        }
        assertEquals(3, rowReads)
        assertFalse(ChatRowAction.MovePinUp in state.rowActions(allThreads[0], actionGroup, 0))
        assertTrue(ChatRowAction.MovePinDown in state.rowActions(allThreads[0], actionGroup, 0))
        assertTrue(ChatRowAction.MovePinUp in state.rowActions(allThreads[1], actionGroup, 1))
        assertTrue(ChatRowAction.MovePinDown in state.rowActions(allThreads[1], actionGroup, 1))
        assertTrue(ChatRowAction.MovePinUp in state.rowActions(allThreads[2], actionGroup, 2))
        assertFalse(ChatRowAction.MovePinDown in state.rowActions(allThreads[2], actionGroup, 2))

        // Steady state (same group reference) performs zero reads for pinned and ordinary rows.
        var steadyReads = 0
        val steadyGroup =
            ChatListGroup(
                null,
                object : AbstractList<ConfirmedChat>() {
                    override val size = allThreads.size

                    override fun get(index: Int): ConfirmedChat {
                        steadyReads++
                        return allThreads[index]
                    }
                },
            )
        assertEquals(1, steadyGroup.actionRowIndex(steadyGroup, allThreads[1], 1))
        assertEquals(-1, steadyGroup.actionRowIndex(steadyGroup, allThreads[total - 1], total - 1))
        assertEquals(0, steadyReads)

        // Single and overlapping pinned exits resolve surviving pins with bounded backward checks.
        val afterFirstPinExit = allThreads.drop(1)
        var pinExitReads = 0
        val afterFirstPinGroup =
            ChatListGroup(
                null,
                object : AbstractList<ConfirmedChat>() {
                    override val size = afterFirstPinExit.size

                    override fun get(index: Int): ConfirmedChat {
                        pinExitReads++
                        return afterFirstPinExit[index]
                    }
                },
            )
        val pin1Index = afterFirstPinGroup.actionRowIndex(displayedGroup, allThreads[1], 1)
        val pin2Index = afterFirstPinGroup.actionRowIndex(displayedGroup, allThreads[2], 2)
        assertEquals(0, pin1Index)
        assertEquals(1, pin2Index)
        assertEquals(4, pinExitReads)
        val pin1Actions = state.rowActions(allThreads[1], afterFirstPinGroup, pin1Index)
        assertFalse(ChatRowAction.MovePinUp in pin1Actions)
        assertTrue(ChatRowAction.MovePinDown in pin1Actions)
        val pin2Actions = state.rowActions(allThreads[2], afterFirstPinGroup, pin2Index)
        assertTrue(ChatRowAction.MovePinUp in pin2Actions)
        assertFalse(ChatRowAction.MovePinDown in pin2Actions)

        val afterTwoPinsExit = allThreads.drop(2)
        var overlapReads = 0
        val afterTwoPinsGroup =
            ChatListGroup(
                null,
                object : AbstractList<ConfirmedChat>() {
                    override val size = afterTwoPinsExit.size

                    override fun get(index: Int): ConfirmedChat {
                        overlapReads++
                        return afterTwoPinsExit[index]
                    }
                },
            )
        val pin2AfterOverlap = afterTwoPinsGroup.actionRowIndex(displayedGroup, allThreads[2], 2)
        assertEquals(0, pin2AfterOverlap)
        assertEquals(3, overlapReads)
        val soloPinActions = state.rowActions(allThreads[2], afterTwoPinsGroup, pin2AfterOverlap)
        assertTrue(ChatRowAction.Unpin in soloPinActions)
        assertAllFalse(
            ChatRowAction.MovePinUp in soloPinActions,
            ChatRowAction.MovePinDown in soloPinActions,
        )

        val missingGroup: ChatListGroup? = null
        assertEquals(-1, missingGroup.actionRowIndex(displayedGroup, allThreads[0], 0))
    }

    @Test
    fun archivedAndRecalledProjectsFilterGroupsAndApplyStrictUnreadCutoff() {
        val cutoff = "2026-11-14T00:00:00.000Z"
        val archived =
            ConfirmedProject(
                id = CHAT_PROJECT,
                name = "Research",
                createdAt = CHAT_DATE,
                updatedAt = cutoff,
                sortOrder = "a0",
                archived = true,
                lastArchivedAt = cutoff,
                connectionId = CHAT_PERSONAL,
                path = "/project",
            )
        val restored = archived.copy(name = "Research plans", archived = false)
        val empty = archived.copy(id = "empty")
        val old = testConfirmedChat("old", "Old unread", CHAT_PROJECT, pinnedAt = CHAT_DATE)
        val boundary = old.copy(id = "boundary", archived = true)
        val fresh = old.copy(id = "new", pinnedAt = null)
        val muted = fresh.copy(id = "muted", muted = true)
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
                threads,
                projectList = ProjectListUiState(rows = listOf(archived, empty)),
                indicators = unread,
            )
        fun ChatListUiState.groups(filter: Filter) =
            chatListGroups(this, filter).filter { it.project != null }

        assertTrue(state.groups(Filter.Inbox).isEmpty())
        assertTrue(state.groups(Filter.Unread).isEmpty())
        assertFalse(state.canMarkAllRead())
        val expectedArchived = listOf(threads, emptyList<ConfirmedChat>())
        assertEquals(expectedArchived, state.groups(Filter.Archived).map { it.threads })
        assertEquals(listOf(muted), state.groups(Filter.Muted).single().threads)

        val recalled =
            state.withUpdates(projectList = ProjectListUiState(rows = listOf(restored, empty)))
        assertTrue(old.id in recalled.unreadChatIds())
        assertEquals(setOf(fresh.id, muted.id), recalled.projectUnreadChatIds())
        assertEquals(listOf(fresh), recalled.groups(Filter.Unread).single().threads)
        assertTrue(recalled.canMarkAllRead())
        assertEquals(listOf(old, fresh, muted), recalled.groups(Filter.Inbox).single().threads)
        val expectedRecalledArchived = listOf(listOf(boundary), emptyList<ConfirmedChat>())
        assertEquals(expectedRecalledArchived, recalled.groups(Filter.Archived).map { it.threads })
    }

    @Test
    fun replayedProjectRecallPreservesRankAndUnreadCutoffInListGroups() {
        val cutoff = "2026-11-14T00:00:00.000Z"
        val otherId = "99999999-9999-4999-8999-999999999999"
        val archivedProject =
            ConfirmedProject(
                id = CHAT_PROJECT,
                name = "Research",
                createdAt = CHAT_DATE,
                updatedAt = cutoff,
                sortOrder = "a0",
                archived = true,
                lastArchivedAt = cutoff,
                connectionId = CHAT_PERSONAL,
                path = "/project",
            )
        val otherProject = confirmedProject("Later", otherId, sortOrder = "a1")
        val snapshot =
            ProjectCheckpoint(ProjectArchive(listOf(otherProject, archivedProject), CHAT_EVENT, 17))
        val recalledCheckpoint =
            snapshot.copy(
                events =
                    listOf(
                        projectEvent(
                            kind = ProjectEventsEventsItemKind.RENAMED,
                            name = "Research",
                            id = "11111111-1111-4111-8111-111111111111",
                            seqId = 18,
                            archived = false,
                            lastArchivedAt = cutoff,
                        ),
                        projectEvent(
                            kind = ProjectEventsEventsItemKind.RENAMED,
                            name = "Research plans",
                            id = "22222222-2222-4222-8222-222222222222",
                            seqId = 19,
                        ),
                    ),
            )
        val old = testConfirmedChat("old", "Old unread", CHAT_PROJECT)
        val boundary = old.copy(id = "boundary")
        val fresh = old.copy(id = "fresh")
        val indicators =
            Indicators(
                emptyMap(),
                mapOf(
                    old.id to CHAT_DATE,
                    boundary.id to cutoff,
                    fresh.id to "2026-11-14T00:00:00.001Z",
                ),
            )
        val archivedState =
            ChatListUiState(
                threads = listOf(old, boundary, fresh),
                projectList = ProjectListUiState(rows = replayProjects(snapshot)),
                indicators = indicators,
            )
        val archivedInbox = chatListGroups(archivedState, Filter.Inbox).mapNotNull { it.project }
        assertEquals(listOf("Later"), archivedInbox.map { it.name })
        assertTrue(chatListGroups(archivedState, Filter.Unread).all { it.threads.isEmpty() })

        val recalledState =
            archivedState.withUpdates(
                projectList = ProjectListUiState(rows = replayProjects(recalledCheckpoint)),
            )
        val inboxProjects = chatListGroups(recalledState, Filter.Inbox).mapNotNull { it.project }
        assertEquals(listOf("Research plans", "Later"), inboxProjects.map { it.name })
        assertEquals("a0", inboxProjects.first().sortOrder)
        assertEquals(setOf(fresh.id), recalledState.projectUnreadChatIds())
        val unreadGroup = chatListGroups(recalledState, Filter.Unread).single { it.project != null }
        assertEquals("Research plans", unreadGroup.project?.name)
        assertEquals(listOf(fresh), unreadGroup.threads)
    }
}

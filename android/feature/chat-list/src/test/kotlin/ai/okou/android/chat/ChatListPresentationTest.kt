@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatReplayFixture.edit
import ai.okou.android.ChatReplayFixture.event
import ai.okou.android.ChatReplayFixture.projection
import ai.okou.android.ChatReplayFixture.replay
import ai.okou.android.ChatReplayFixture.row
import ai.okou.android.ChatReplayFixture.time
import ai.okou.android.ChatReplayFixture.uuid as id
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort
import ai.okou.android.testConfirmedChat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChatListPresentationTest : ChatListTestFixture() {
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
        assertEquals(1, afterEmpty.firstChatRow)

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
    fun effortOnlyKeepsFastModeUntilAnExplicitClear() {
        val chat =
            testConfirmedChat(
                CHAT_PERSONAL,
                title = null,
                selectedModel = "gpt-model",
                serviceTier = ChatArchiveChatThreadsItemServiceTier.PRIORITY,
            )
        val effort =
            ConversationModelEdit(
                SetThreadModelRequest("gpt-model", SetThreadModelRequestReasoningEffort.HIGH),
                expectedModel = "gpt-model",
            )
        val clear =
            ConversationModelEdit(
                SetThreadModelRequest(
                    "gpt-model",
                    codexServiceTier = CanonicalOptional.Present(null),
                ),
                expectedModel = "gpt-model",
            )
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
        assertNull(
            state
                .copy(inFlightProjectMoves = mapOf(CHAT_IN_PROJECT to setOf(CHAT_PROJECT)))
                .skillWorkspaceProject(CHAT_IN_PROJECT, null),
        )
        assertNull(
            state
                .copy(
                    projectList =
                        state.projectList.copy(pendingDeletes = mapOf(CHAT_PROJECT to "op-1")),
                )
                .skillWorkspaceProject(CHAT_IN_PROJECT, null),
        )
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
        assertTrue(
            networkReady
                .copy(pendingDeletes = mapOf(CHAT_PROJECT to "op-1"))
                .isDeletedForDraft(CHAT_PROJECT),
        )
        val creating =
            networkReady.copy(
                rows = emptyList(),
                creation =
                    ProjectCreation(
                        id = "new-project",
                        name = "Draft",
                        phase = ProjectCreatePhase.Creating,
                        fromThreadId = null,
                    ),
            )
        assertFalse(creating.isDeletedForDraft("new-project"))
        val unconfirmed =
            creating.copy(
                creation =
                    ProjectCreation(
                        id = "new-project",
                        name = "Draft",
                        phase = ProjectCreatePhase.Unconfirmed,
                        fromThreadId = null,
                    ),
            )
        assertFalse(unconfirmed.isDeletedForDraft("new-project"))
        val rejected =
            creating.copy(
                creation =
                    ProjectCreation(
                        id = "new-project",
                        name = "Draft",
                        phase = ProjectCreatePhase.Rejected,
                        fromThreadId = null,
                    ),
            )
        assertTrue(rejected.isDeletedForDraft("new-project"))
        assertFalse(ProjectListUiState(source = ChatListSource.Cache).isDeletedForDraft("missing"))
    }

    @Test
    fun withoutHiddenProjectEntriesFiltersMatchingRowsAndProjects() {
        val project = confirmedProject("Research", CHAT_PROJECT)
        val visible = testConfirmedChat(id = CHAT_PERSONAL)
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
        val effortOnly =
            ConversationModelEdit(
                SetThreadModelRequest("gpt-model", SetThreadModelRequestReasoningEffort.HIGH),
                expectedModel = "gpt-model",
            )
        val modelSwitch =
            ConversationModelEdit(
                SetThreadModelRequest("next-model"),
                selectingModel = true,
            )
        val state =
            ChatListUiState(
                conversationModelEdits =
                    mapOf(
                        CHAT_PERSONAL to ConversationModelEdits(listOf(effortOnly)),
                        CHAT_IN_PROJECT to ConversationModelEdits(listOf(modelSwitch)),
                    ),
            )
        assertFalse(state.hasPendingModelSwitch(CHAT_PERSONAL))
        assertTrue(state.hasPendingModelSwitch(CHAT_IN_PROJECT))
        assertFalse(state.hasPendingModelSwitch("unknown"))
    }

    @Test
    fun narrowReadCoordinationTracksPrecedingWriteAndAutomaticReadProjection() {
        val writeGate = gate()
        val newerUnread = "2026-11-14T00:00:00.000Z"
        var unreadAt = CHAT_DATE
        refreshedModelTest(
            settle = true,
            setup = {
                statusRead = { Indicators(emptyMap(), mapOf(CHAT_PERSONAL to unreadAt)) }
                readWrite = { _, through ->
                    if (through == null) {
                        writeGate.await()
                        ReadState(CHAT_DATE)
                    } else ReadState(newerUnread)
                }
            },
        ) { _, model ->
            assertTrue(model.isUnread(CHAT_PERSONAL))
            val clearProjection =
                checkNotNull(
                    model.projectAutomaticRead(
                        CHAT_PERSONAL,
                        HistoryReadBoundary(CHAT_EVENT, 1L, CHAT_DATE),
                    ),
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
            assertFalse(
                model.acknowledgeDisplayedRead(
                    CHAT_PERSONAL,
                    HistoryReadBoundary(CHAT_EVENT, 1L, CHAT_DATE),
                ),
            )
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
}

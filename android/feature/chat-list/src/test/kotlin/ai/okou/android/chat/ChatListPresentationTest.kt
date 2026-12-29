@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.event
import ai.okou.android.ChatReplayFixture.replay
import ai.okou.android.ChatReplayFixture.uuid as id
import ai.okou.android.api.generated.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
import org.junit.Test

internal class ChatListPresentationTest : ChatListTestFixture() {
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
            val request = CreateProjectRequest("new-project", "new-project", "Draft")
            val creation = ProjectCreation(request, phase)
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
        val effortOnly =
            ConversationModelEdit(
                "gpt-model",
                "gpt-model",
                effort = SetThreadModelRequestReasoningEffort.HIGH,
            )
        val modelSwitch = ConversationModelEdit("next-model", expectedModel = null, fast = false)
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
}

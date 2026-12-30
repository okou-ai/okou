package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.Indicators
import org.junit.Assert.*
import org.junit.Test

internal class ProjectUnreadTest {
    private val newer = "2026-11-13T00:00:00.001Z"
    private val rows =
        CountingThreads(
            listOf(
                testConfirmedChat("equal", projectId = CHAT_PROJECT),
                testConfirmedChat("muted", muted = true),
                testConfirmedChat("hidden", hidden = true),
                testConfirmedChat("new", projectId = CHAT_PROJECT),
            ) + List(96) { testConfirmedChat("other-$it") },
        )
    private val restored =
        ProjectListUiState(rows = listOf(confirmedProject().copy(lastArchivedAt = CHAT_DATE)))

    private fun state(vararg ids: String) =
        ChatListUiState(
            threads = rows,
            projectList = restored,
            indicators =
                Indicators(emptyMap(), ids.associateWith { if (it == "new") newer else CHAT_DATE }),
        )

    private fun ChatListUiState.assertUnread(
        expected: Set<String>,
        canMarkAll: Boolean,
        maxReads: Int,
        menuMaxReads: Int = maxReads,
    ) {
        rows.reset()
        assertEquals(expected, projectUnreadChatIds())
        assertTrue("Projection reads: ${rows.reads}", rows.reads <= maxReads)
        rows.reset()
        assertEquals(canMarkAll, canMarkAllRead())
        assertTrue("Menu reads: ${rows.reads}", rows.reads <= menuMaxReads)
    }

    @Test
    fun restoredProjectCountsOnlyNewerActivityAndStopsAtTheLastCandidate() {
        val initial = state("equal", "muted", "hidden", "new")
        initial.assertUnread(setOf("muted", "hidden", "new"), canMarkAll = true, maxReads = 4)
        val read = ChatReadIntent(ChatRowAction.MarkRead, through = newer)
        val updated = initial.copy(automaticReadIntents = mapOf("new" to read))
        updated.assertUnread(setOf("muted", "hidden"), canMarkAll = false, maxReads = 3)
        assertTrue(chatListGroups(updated, ChatListFilter.Unread).all { it.threads.isEmpty() })
    }

    @Test
    fun pendingArchiveSuppressesTheProjectEvenBeforeItGetsACutoff() {
        val pending = ProjectListUiState(archivingProjectId = CHAT_PROJECT)
        state("new", "muted")
            .copy(projectList = pending)
            .assertUnread(setOf("muted"), canMarkAll = false, maxReads = 4)
    }

    @Test
    fun missingAndLastRowCandidatesNeedAtMostOnePass() {
        state("missing", "equal")
            .assertUnread(setOf("missing"), canMarkAll = true, maxReads = rows.size)
        val last = rows.last().id
        state(last, "equal").assertUnread(setOf(last), canMarkAll = true, maxReads = rows.size)
    }

    @Test
    fun localOnlyUnreadDoesNotEnableBulkReadOrExtendItsLookup() {
        val local = ChatReadIntent(ChatRowAction.MarkUnread, through = null)
        state("equal")
            .copy(readIntents = mapOf("other-95" to local))
            .assertUnread(
                setOf("other-95"),
                canMarkAll = false,
                maxReads = rows.size,
                menuMaxReads = 1,
            )
    }

    @Test
    fun emptyAndUnconstrainedProjectionsSkipTheList() {
        state().assertUnread(emptySet(), canMarkAll = false, maxReads = 0)
        state("equal")
            .copy(projectList = ProjectListUiState())
            .assertUnread(setOf("equal"), canMarkAll = true, maxReads = 0, menuMaxReads = 1)
    }
}

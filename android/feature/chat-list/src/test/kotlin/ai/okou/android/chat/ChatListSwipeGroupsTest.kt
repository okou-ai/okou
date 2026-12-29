package ai.okou.android.chat

import ai.okou.android.testConfirmedChat
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.*
import org.junit.Test

internal class ChatListSwipeGroupsTest {
    private fun exit(row: ConfirmedChat, action: ChatRowAction = ChatRowAction.Archive) =
        ChatSwipeTransition(
            row,
            action,
            leavesFilter = true,
            initialOffset = 0f,
            size = IntSize(300, 56),
            wasLastProjectChild = false,
        )

    @Test
    fun restoreAndMarkReadKeepClosingHeadersInMetadataOrder() {
        val projects = listOf(confirmedProject(id = "a"), confirmedProject(id = "b"))
        val remaining = testConfirmedChat("remaining", projectId = "b", archived = true)
        val leaving = testConfirmedChat("leaving", projectId = "a", archived = true)
        for (action in listOf(ChatRowAction.Unarchive, ChatRowAction.MarkRead)) {
            val restore = action == ChatRowAction.Unarchive
            val filter = if (restore) ChatListFilter.Archived else ChatListFilter.Unread
            val threads = listOf(remaining, leaving.copy(archived = !restore))
            val current =
                chatListGroups(threads, projects, filter, setOf(remaining.id), emptySet())
                    .groupsByProjectId()
            val swipes = mapOf(leaving.id to exit(leaving, action))
            val found = findSwipingChats(threads, swipes, current)
            val displayed = groupsWithSwipeExits(current, projects, found, swipes)
            assertNull(current["a"])
            assertEquals(projects, displayed.mapNotNull { it.project })
            assertEquals(listOf(leaving), displayed.first().threads)
            assertSame(current["b"], displayed[1])
        }
    }
}

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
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
    fun middleExitKeepsItsSlotWithoutRescanningTheWorkspace() {
        val projects = List(100) { confirmedProject(id = "project-$it") }
        val rows =
            List(18_000) { i ->
                testConfirmedChat("chat-$i", projectId = projects[i % projects.size].id)
            }
        val middle = rows.size / 2
        val leaving = rows[middle]
        val archived = leaving.copy(archived = true)
        var reads = 0
        val threads =
            object : AbstractList<ConfirmedChat>() {
                override val size = rows.size

                override fun get(index: Int): ConfirmedChat {
                    reads++
                    return if (index == middle) archived else rows[index]
                }
            }
        val swipes = mapOf(leaving.id to exit(leaving))
        val current =
            chatListGroups(threads, projects, ChatListFilter.Inbox, emptySet(), emptySet())
                .groupsByProjectId()
        val found = findSwipingChats(threads, swipes, current)
        val displayed = groupsWithSwipeExits(current, projects, found, swipes)
        assertTrue("Grouping and lookup read $reads rows", reads <= rows.size + middle + 1)
        val projectRows = rows.filter { it.projectId == leaving.projectId }
        assertEquals(projectRows, displayed.first().threads)
        assertEquals(projectRows - leaving, current.getValue(leaving.projectId).threads)
        for (group in displayed.drop(1)) assertSame(current[group.projectId], group)
    }

    @Test
    fun overlappingArchivesKeepSyncedOrderAndContentButOnlyLivePinsCanMove() {
        val project = confirmedProject()
        val pin = testConfirmedChat("pin", projectId = project.id, pinnedAt = CHAT_DATE)
        val first = pin.copy(id = "first")
        val second = pin.copy(id = "second")
        val ordinary = pin.copy(id = "ordinary", pinnedAt = null)
        val updated = first.copy(title = "Renamed during the swipe")
        val state =
            ChatListUiState(
                threads =
                    listOf(
                        updated.copy(archived = true),
                        second.copy(archived = true),
                        pin,
                        ordinary,
                        testConfirmedChat("outside"),
                    ),
                source = ChatListSource.Network,
                projectList = ProjectListUiState(listOf(project), source = ChatListSource.Network),
            )
        val current = chatListGroups(state).groupsByProjectId()
        val swipes = mapOf(second.id to exit(second), first.id to exit(first))
        val found = findSwipingChats(state.threads, swipes, current)
        val displayed = groupsWithSwipeExits(current, state.projects, found, swipes)
        val live = current.getValue(project.id)
        assertEquals(listOf(pin, ordinary), live.threads)
        assertEquals(listOf(updated, second, pin, ordinary), displayed.first().threads)
        assertEquals(2, displayed.first().pinnedTailIndex())
        assertSame(current[null], displayed.last())
        val index = live.actionRowIndex(displayed.first(), pin, 2)
        assertEquals(0, index)
        val actions = state.rowActions(pin, live, index)
        assertTrue(ChatRowAction.Unpin in actions)
        assertFalse(ChatRowAction.MovePinUp in actions)
        assertFalse(ChatRowAction.MovePinDown in actions)

        val remaining = groupsWithSwipeExits(current, state.projects, found, swipes - first.id)
        assertEquals(listOf(second, pin, ordinary), remaining.first().threads)
    }

    @Test
    fun firstExitingMatchReordersUnresolvedProjectsAheadOfProvisionalAndOutsideRows() {
        val preceding = testConfirmedChat("preceding", projectId = "before", pinnedAt = CHAT_DATE)
        val early = testConfirmedChat("early", projectId = "a")
        val other = testConfirmedChat("other", projectId = "b")
        val later = early.copy(id = "later")
        val last = testConfirmedChat("last", projectId = "c", pinnedAt = CHAT_DATE)
        val outside = testConfirmedChat("outside")
        val threads =
            listOf(
                preceding,
                last.copy(archived = true),
                early.copy(archived = true),
                other,
                later,
                outside.copy(archived = true),
            )
        val provisional = setOf("pending", "c")
        val current =
            chatListGroups(threads, emptyList(), ChatListFilter.Inbox, emptySet(), provisional)
                .groupsByProjectId()
        val swipes = listOf(outside, early, last).associate { it.id to exit(it) }
        val found = findSwipingChats(threads, swipes, current)
        val displayed = groupsWithSwipeExits(current, emptyList(), found, swipes)
        assertEquals(listOf("before", "b", "a", "pending", "c", null), current.keys.toList())
        assertEquals(
            listOf("before", "c", "a", "b", "pending", null),
            displayed.map { it.projectId },
        )
        assertEquals(
            listOf(preceding, last, early, later, other, outside),
            displayed.flatMap { it.threads },
        )
        assertEquals(0, displayed[1].pinnedTailIndex(hasProvisional = true))
        assertTrue(current.getValue("c").threads.isEmpty())
    }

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

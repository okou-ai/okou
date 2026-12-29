package ai.okou.android

import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal class ChatListReadSwipeTest : ChatListInteractionFixture() {
    @Test
    fun unreadMarkReadRollbackReversesRowAndProjectHeaderSmoothly() {
        val uiState = showUnreadProject()
        val originalNextTop = boundsOf(MENU_CHAT_B).top
        val positions =
            swipeAndTrackNextRow(swipeRight = true, interruptAt = 6) {
                onIdle { uiState.setUnread(MENU_CHAT_A, true) }
            }
        assertTrue("Expected exit before rollback: $positions", positions.min() < originalNextTop)
        assertMonotonicReturn(positions) { returning ->
            assertTrue("Expected smooth return: $positions", returning.last() == originalNextTop)
        }
        text("Research").assertIsDisplayed()
        chatNode(MENU_CHAT_A).assertIsDisplayed()
        assertEquals(FontWeight.Medium, titleWeight("Unread child"))
    }

    @Test
    fun unreadMarkReadOnLastUnreadChatWaitsBeforeShowingEmptyState() {
        val uiState = mutableStateOf(unreadList(chat(MENU_CHAT_A, "Only unread")))
        setChatListContent(uiState, performRowAction = markReadOnSwipe(uiState))
        val empty = text("No unread chats")
        empty.assertDoesNotExist()
        compose.runWithManualClock {
            chatNode(MENU_CHAT_A).swipeRight()
            advanceAndExpect(64) { empty.assertDoesNotExist() }
            // The row leaves over the inbox's 250 ms; the empty state follows it.
            advanceAndExpect(300) { assertMissingThenDisplayed(chatNode(MENU_CHAT_A), empty) }
        }
    }

    private fun titleWeight(title: String) =
        unmergedText(title).textLayoutResult().layoutInput.style.fontWeight

    private fun List<ConfirmedChat>.unreadIndicators() =
        Indicators(
            threads = associate { it.id to IndicatorsThreadsValue.UNREAD },
            unreadAt = associate { it.id to MENU_TEST_DATE },
        )

    private fun MutableState<ChatListUiState>.setUnread(id: String, unread: Boolean) {
        val current = value.indicators ?: Indicators(emptyMap(), emptyMap())
        val nextThreads =
            if (unread) current.threads + (id to IndicatorsThreadsValue.UNREAD)
            else current.threads - id
        val nextUnreadAt =
            if (unread) current.unreadAt + (id to MENU_TEST_DATE) else current.unreadAt - id
        val updatedCurrent = current.copy(threads = nextThreads, unreadAt = nextUnreadAt)
        value = value.withUpdates(indicators = updatedCurrent)
    }

    private fun showUnreadProject(newChat: (String?) -> Unit = {}): MutableState<ChatListUiState> {
        val uiState =
            mutableStateOf(
                unreadList(
                    chat(MENU_CHAT_A, "Unread child", projectId = MENU_PROJECT),
                    chat(MENU_CHAT_B, "Next"),
                    includeProject = true,
                ),
            )
        setChatListContent(
            uiState,
            expandProjects = setOf(MENU_PROJECT),
            newChat = newChat,
            performRowAction = markReadOnSwipe(uiState),
        )
        return uiState
    }

    private fun markReadOnSwipe(
        state: MutableState<ChatListUiState>,
    ): (String, ChatRowAction) -> Boolean = { id, action ->
        assertEquals(ChatRowAction.MarkRead, action)
        state.setUnread(id, false)
        true
    }

    private fun unreadList(vararg threads: ConfirmedChat, includeProject: Boolean = false) =
        (if (includeProject) projectList(*threads) else networkList(*threads)).withUpdates(
            filter = ChatListFilter.Unread,
            indicators = threads.toList().unreadIndicators(),
        )
}

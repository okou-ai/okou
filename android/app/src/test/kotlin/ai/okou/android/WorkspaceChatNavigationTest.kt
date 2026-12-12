package ai.okou.android

import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatMarkAllReadFailure
import ai.okou.android.chat.ChatReadIntent
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.chat.isUnread
import ai.okou.android.chat.rememberConversationRow
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class WorkspaceChatNavigationTest {
    @get:Rule val compose = createComposeRule()

    private val chat =
        ConfirmedChat(
            id = CHAT_PERSONAL,
            title = "Created chat",
            sortAt = CHAT_DATE,
            createdAt = CHAT_DATE,
            updatedAt = CHAT_DATE,
            pinnedAt = null,
            archived = false,
            renamedAt = null,
        )

    @Test
    fun indicatorChangesDoNotRescanAnUnchangedChatList() {
        val rows = List(18_000) { chat.copy(id = "chat-$it", title = "Chat ${it + 1}") }
        val selected = mutableStateOf(rows.last().id)
        var reads = 0
        val threads =
            object : AbstractList<ConfirmedChat>() {
                override val size = rows.size

                override fun get(index: Int): ConfirmedChat {
                    reads++
                    return rows[index]
                }
            }
        val list =
            mutableStateOf(ChatListUiState(threads = threads, listPhase = ChatReadPhase.Ready))
        compose.setContent {
            val navigation = rememberWorkspaceChatNavigation(list, selected.value).value
            val row = rememberConversationRow(list, selected.value).value
            Column {
                Text(navigation.thread?.title.orEmpty())
                Text("${row.chat?.title} is ${if (row.unread) "unread" else "read"}")
            }
        }
        compose.onNodeWithText("Chat 18000 is read").assertIsDisplayed()
        compose.runOnIdle {
            reads = 0
            list.value =
                list.value.copy(
                    indicators =
                        Indicators(
                            mapOf(selected.value to IndicatorsThreadsValue.UNREAD),
                            mapOf(selected.value to CHAT_DATE),
                        ),
                )
        }
        compose.onNodeWithText("Chat 18000 is unread").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, reads)
            selected.value = rows.first().id
        }
        compose.onNodeWithText("Chat 1").assertIsDisplayed()
        compose.onNodeWithText("Chat 1 is read").assertIsDisplayed()
        compose.runOnIdle {
            list.value = list.value.copy(threads = listOf(rows.first().copy(title = "Renamed")))
        }
        compose.onNodeWithText("Renamed").assertIsDisplayed()
        compose.onNodeWithText("Renamed is read").assertIsDisplayed()
    }

    @Test
    fun listOnlyUpdatesReachTheirConsumerWithoutInvalidatingNavigation() {
        val thread = chat.id
        val list = mutableStateOf(ChatListUiState(listPhase = ChatReadPhase.Loading))
        var navigationRenders = 0
        compose.setContent {
            val navigation = rememberWorkspaceChatNavigation(list, thread).value
            Column {
                Text(
                    when {
                        navigation.thread != null -> navigation.thread.title.orEmpty()
                        navigation.awaitingCreatedChat -> "Awaiting creation"
                        navigation.missingFromReadyList -> "Missing"
                        else -> "Loading"
                    },
                )
                ListFeedback(list, thread)
            }
            SideEffect { navigationRenders++ }
        }
        compose.onNodeWithText("Loading").assertIsDisplayed()
        val baseline = compose.runOnIdle { navigationRenders }
        compose.runOnIdle {
            list.value =
                list.value.copy(
                    indicators =
                        Indicators(
                            mapOf(thread to IndicatorsThreadsValue.UNREAD),
                            mapOf(thread to "2026-11-22T00:00:00Z"),
                        ),
                    pendingRowActions = mapOf(thread to ChatRowAction.MarkRead),
                    readIntents =
                        mapOf(
                            thread to
                                ChatReadIntent(ChatRowAction.MarkRead, "2026-11-22T00:00:00Z"),
                        ),
                    markAllReadFailures = listOf(ChatMarkAllReadFailure()),
                )
        }
        compose.onNodeWithText("false 1 1").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(baseline, navigationRenders)
            list.value =
                list.value.copy(
                    listPhase = ChatReadPhase.Ready,
                    acceptedNewChats = listOf(ProvisionalChat(thread, null)),
                )
        }
        compose.onNodeWithText("Awaiting creation").assertIsDisplayed()
        compose.runOnIdle {
            list.value = list.value.copy(threads = listOf(chat), acceptedNewChats = emptyList())
        }
        compose.onNodeWithText("Created chat").assertIsDisplayed()
        compose.runOnIdle {
            list.value = list.value.copy(threads = listOf(chat.copy(title = "New name")))
        }
        compose.onNodeWithText("New name").assertIsDisplayed()
        compose.runOnIdle {
            list.value = list.value.copy(threads = listOf(chat.copy(hidden = true)))
        }
        compose.onNodeWithText("Missing").assertIsDisplayed()
    }
}

@Composable
private fun ListFeedback(list: State<ChatListUiState>, thread: String) {
    val state = list.value
    Text(
        "${state.isUnread(thread)} ${state.pendingRowActions.size} ${state.markAllReadFailures.size}",
    )
}

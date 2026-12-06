package ai.okou.android

import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatPinOrderLock
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ProjectListUiState
import ai.okou.android.updates.UpdateToolbarAction
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val MENU_TEST_DATE = "2026-12-06T00:00:00.000Z"
private const val MENU_CHAT_A = "11111111-1111-4111-8111-111111111111"
private const val MENU_CHAT_B = "22222222-2222-4222-8222-222222222222"
private const val MENU_PROJECT = "33333333-3333-4333-8333-333333333333"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class ChatListMenuStabilityTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun chatRowMenuShowsPinDuringSiblingReadbackAndStaysOpenWhenActionsUpdate() {
        val chatA = chat(MENU_CHAT_A, "Chat A", pinnedAt = MENU_TEST_DATE, pinOrder = "Zz")
        val chatB = chat(MENU_CHAT_B, "Chat B")
        val uiState =
            mutableStateOf(
                ChatListUiState(
                    threads = listOf(chatA, chatB),
                    listPhase = ChatReadPhase.Loading,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                    indicators = Indicators(emptyMap(), emptyMap()),
                    pendingRowActions = mapOf(MENU_CHAT_A to ChatRowAction.Pin),
                ),
            )
        setChatListContent(uiState)

        compose
            .onNodeWithTag("chat_$MENU_CHAT_B")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Pin chat").assertIsDisplayed()
        compose.onNodeWithText("Mark as unread").assertIsDisplayed()

        // Background updates change chat B's actions without dismissing its open menu.
        compose.runOnIdle {
            val project = ConfirmedProject(MENU_PROJECT, "Research", MENU_TEST_DATE, MENU_TEST_DATE)
            uiState.value =
                uiState.value.copy(
                    listPhase = ChatReadPhase.Ready,
                    pendingRowActions = emptyMap(),
                    indicators =
                        Indicators(
                            mapOf(MENU_CHAT_B to IndicatorsThreadsValue.UNREAD),
                            mapOf(MENU_CHAT_B to MENU_TEST_DATE),
                        ),
                    projectList =
                        ProjectListUiState(rows = listOf(project), source = ChatListSource.Network),
                )
        }
        compose.onNodeWithText("Pin chat").assertIsDisplayed()
        compose.onNodeWithText("Mark as read").assertIsDisplayed()
        compose.onNodeWithText("Move to Research").assertIsDisplayed()

        // Same-group reorder finishing adds Pin into an already-open menu without closing it.
        compose.runOnIdle {
            uiState.value =
                uiState.value.copy(
                    activePinOrderLocks =
                        mapOf(
                            MENU_CHAT_A to ChatPinOrderLock(projectId = null, blocksUnpin = true),
                        ),
                )
        }
        compose.onNodeWithText("Pin chat").assertDoesNotExist()
        compose.onNodeWithText("Rename chat").assertIsDisplayed()

        compose.runOnIdle {
            uiState.value = uiState.value.copy(activePinOrderLocks = emptyMap())
        }
        compose.onNodeWithText("Pin chat").assertIsDisplayed()
        compose.onNodeWithText("Rename chat").assertIsDisplayed()
    }

    @Test
    fun chatRowMenuClosesWithoutReopeningWhenRowBecomesPendingOrIneligible() {
        val chatA = chat(MENU_CHAT_A, "Chat A")
        val uiState =
            mutableStateOf(
                ChatListUiState(
                    threads = listOf(chatA),
                    listPhase = ChatReadPhase.Ready,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                    indicators = Indicators(emptyMap(), emptyMap()),
                ),
            )
        val chatActionsEnabled = mutableStateOf(true)
        setChatListContent(uiState, chatActionsEnabled = chatActionsEnabled)

        compose
            .onNodeWithTag("chat_$MENU_CHAT_A")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Pin chat").assertIsDisplayed()

        compose.runOnIdle {
            uiState.value =
                uiState.value.copy(pendingRowActions = mapOf(MENU_CHAT_A to ChatRowAction.Mute))
        }
        compose.onNodeWithText("Pin chat").assertDoesNotExist()

        compose.runOnIdle {
            uiState.value = uiState.value.copy(pendingRowActions = emptyMap())
        }
        compose.onNodeWithText("Pin chat").assertDoesNotExist()

        compose
            .onNodeWithTag("chat_$MENU_CHAT_A")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Pin chat").assertIsDisplayed()

        compose.runOnIdle { chatActionsEnabled.value = false }
        compose.onNodeWithText("Pin chat").assertDoesNotExist()

        compose.runOnIdle { chatActionsEnabled.value = true }
        compose.onNodeWithText("Pin chat").assertDoesNotExist()
    }

    @Test
    fun projectRowMenuClosesWithoutReopeningWhenActionsBecomeUnavailable() {
        val project = ConfirmedProject(MENU_PROJECT, "Research", MENU_TEST_DATE, MENU_TEST_DATE)
        val uiState =
            mutableStateOf(
                ChatListUiState(
                    threads = emptyList(),
                    listPhase = ChatReadPhase.Ready,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList =
                        ProjectListUiState(
                            rows = listOf(project),
                            phase = ChatReadPhase.Ready,
                            source = ChatListSource.Network,
                            hasArchiveMetadata = true,
                        ),
                ),
            )
        val chatActionsEnabled = mutableStateOf(true)
        val newChatEnabled = mutableStateOf(true)
        setChatListContent(
            uiState,
            chatActionsEnabled = chatActionsEnabled,
            newChatEnabled = newChatEnabled,
        )

        compose.onNodeWithText("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Rename").assertIsDisplayed()

        compose.runOnIdle {
            chatActionsEnabled.value = false
            newChatEnabled.value = false
        }
        compose.onNodeWithText("Rename").assertDoesNotExist()

        compose.runOnIdle {
            chatActionsEnabled.value = true
            newChatEnabled.value = true
        }
        compose.onNodeWithText("Rename").assertDoesNotExist()
    }

    @Test
    fun workspaceToolbarMenusStayOpenAcrossBackgroundUpdateChangesAndCloseWhenInvalid() {
        val showFilter = mutableStateOf(true)
        val update = mutableStateOf<UpdateToolbarAction?>(null)
        val list =
            ChatListUiState(
                filter = ChatListFilter.Inbox,
                indicators = Indicators(emptyMap(), emptyMap()),
            )
        compose.setContent {
            OkouTheme {
                val settingsFocus = remember { FocusRequester() }
                Row {
                    WorkspaceToolbarActions(
                        showFilter = showFilter.value,
                        list = list,
                        selectFilter = {},
                        markAllRead = {},
                        update = update.value,
                        settingsFocus = settingsFocus,
                        openSettings = {},
                        openProjectCreation = {},
                    )
                }
            }
        }

        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Settings").assertIsDisplayed()

        // Background update discovery adds Filter to Overflow without dismissing Overflow.
        compose.runOnIdle { update.value = UpdateToolbarAction("Update available", activate = {}) }
        compose.onNodeWithText("Settings").assertIsDisplayed()
        compose.onNodeWithText("Filter").assertIsDisplayed()

        // Opening Filter inside Overflow stays open if update clears and returns.
        compose.onNodeWithText("Filter").performClick()
        compose.onNodeWithText("Mark all as read").assertIsDisplayed()

        compose.runOnIdle { update.value = null }
        compose.onNodeWithText("Mark all as read").assertIsDisplayed()

        compose.runOnIdle { update.value = UpdateToolbarAction("Update available", activate = {}) }
        compose.onNodeWithText("Mark all as read").assertIsDisplayed()

        // Leaving a filter-capable screen closes Filter and does not reopen it upon return.
        compose.runOnIdle { showFilter.value = false }
        compose.onNodeWithText("Mark all as read").assertDoesNotExist()

        compose.runOnIdle { showFilter.value = true }
        compose.onNodeWithText("Mark all as read").assertDoesNotExist()
    }

    @Test
    fun workspaceMenuPreservesUserKeyboardFocusWhenEnabledItemsUpdate() = keyboard {
        val firstEnabled = mutableStateOf(true)
        val mode =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) =
                    inputMode == InputMode.Keyboard
            }
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides mode) {
                OkouTheme {
                    WorkspaceMenu(
                        items =
                            listOf(
                                WorkspaceMenuItem("Item 0", enabled = firstEnabled.value) {},
                                WorkspaceMenuItem("Item 1") {},
                                WorkspaceMenuItem("Item 2", selected = true) {},
                                WorkspaceMenuItem("Item 3") {},
                            ),
                        close = {},
                        showSelectedOnOpen = true,
                    )
                }
            }
        }

        compose.onNodeWithText("Item 2").assertIsFocused()
        compose.onNodeWithText("Item 2").performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithText("Item 3").assertIsFocused()

        compose.runOnIdle { firstEnabled.value = false }
        compose.onNodeWithText("Item 3").assertIsFocused()
    }

    private fun setChatListContent(
        uiState: androidx.compose.runtime.State<ChatListUiState>,
        chatActionsEnabled: androidx.compose.runtime.State<Boolean> = mutableStateOf(true),
        newChatEnabled: androidx.compose.runtime.State<Boolean> = mutableStateOf(true),
    ) {
        compose.setContent {
            OkouTheme {
                val listState = rememberLazyListState()
                val undoReturnFocus = remember { DirectoryReturnFocus() }
                ChatListScreen(
                    state = uiState.value,
                    composer = null,
                    open = {},
                    provisionalChats = emptyList(),
                    openProvisional = {},
                    performRowAction = { _, _ -> },
                    requestMove = {},
                    moveFocus = null,
                    onMoveFocusFinished = {},
                    renameThread = { _, _ -> },
                    renameProject = { _, _ -> },
                    setProjectArchived = { _, _ -> false },
                    stepProject = { _, _ -> false },
                    renamingProjectId = null,
                    renameFocus = null,
                    onRenameFocusFinished = {},
                    requestDeleteProject = {},
                    confirmingProjectDelete = null,
                    projectExpansion = null,
                    listState = listState,
                    undoReturnFocus = undoReturnFocus,
                    newChat = {},
                    showInbox = {},
                    selectedChatId = null,
                    wide = false,
                    newChatEnabled = newChatEnabled.value,
                    chatActionsEnabled = chatActionsEnabled.value,
                    cachedRowsOpen = false,
                    startupSyncPending = false,
                    startupPending = false,
                    startupRecovery = null,
                    dismissProjectRenameRejection = {},
                    feedback = {},
                )
            }
        }
    }

    private fun chat(
        id: String,
        title: String,
        pinnedAt: String? = null,
        pinOrder: String? = null,
    ) =
        ConfirmedChat(
            id = id,
            projectId = null,
            title = title,
            createdAt = MENU_TEST_DATE,
            updatedAt = MENU_TEST_DATE,
            sortAt = MENU_TEST_DATE,
            pinnedAt = pinnedAt,
            archived = false,
            renamedAt = null,
            pinOrder = pinOrder,
        )

    private fun keyboard(block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            block()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}

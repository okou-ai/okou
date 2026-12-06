package ai.okou.android

import ai.okou.android.api.generated.CreateWorkflowAutomationRequest
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.UpdateWorkflowAutomationRequest
import ai.okou.android.api.generated.UpdateWorkflowRequest
import ai.okou.android.api.generated.WorkflowAutomation
import ai.okou.android.api.generated.WorkflowDetail
import ai.okou.android.api.generated.WorkflowDetailVisibility
import ai.okou.android.api.generated.Workflows
import ai.okou.android.api.generated.WorkspaceWorkflowAutomations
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
import ai.okou.android.workflows.RuleFields
import ai.okou.android.workflows.WorkflowEdit
import ai.okou.android.workflows.WorkflowEditSession
import ai.okou.android.workflows.WorkflowEditor
import ai.okou.android.workflows.WorkflowModel
import ai.okou.android.workflows.WorkflowService
import ai.okou.android.workflows.WorkflowState
import android.app.TimePickerDialog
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
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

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
        val filterEnabled = mutableStateOf(true)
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
                        selectFilter = if (filterEnabled.value) ({}) else null,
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

        // Losing selectFilter closes Filter and does not reopen it when selectFilter returns.
        compose.runOnIdle { filterEnabled.value = false }
        compose.onNodeWithText("Mark all as read").assertDoesNotExist()

        compose.runOnIdle { filterEnabled.value = true }
        compose.onNodeWithText("Mark all as read").assertDoesNotExist()

        // Reopen Filter and verify leaving a filter-capable screen closes without reopening.
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Filter").performClick()
        compose.onNodeWithText("Mark all as read").assertIsDisplayed()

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

    @Test
    fun workflowTimePickerClosesWithoutReopeningWhenEditorBecomesDisabled() {
        val store = ViewModelStore()
        try {
            val detail =
                WorkflowDetail(
                    id = MENU_PROJECT,
                    name = "daily-check",
                    displayName = "Daily check",
                    description = null,
                    visibility = WorkflowDetailVisibility.PRIVATE,
                    ownerUserId = "user-a",
                    createdAt = MENU_TEST_DATE,
                    canManage = true,
                    canPublish = true,
                    official = null,
                    importSource = null,
                    createdByUserId = "user-a",
                    updatedByUserId = "user-a",
                    updatedAt = MENU_TEST_DATE,
                    instruction = null,
                    files = null,
                    fileContents = null,
                    automations = emptyList(),
                )
            val service =
                object : WorkflowService {
                    override suspend fun workflows(): Workflows = error("unused")

                    override suspend fun workflow(id: String): WorkflowDetail = error("unused")

                    override suspend fun workflowAutomations(): WorkspaceWorkflowAutomations =
                        error("unused")

                    override suspend fun workflowConnections(): Set<String> = error("unused")

                    override suspend fun updateWorkflow(
                        id: String,
                        request: UpdateWorkflowRequest,
                    ): WorkflowDetail = error("unused")

                    override suspend fun createAutomation(
                        workflowId: String,
                        request: CreateWorkflowAutomationRequest,
                    ): WorkflowAutomation = error("unused")

                    override suspend fun updateAutomation(
                        id: String,
                        request: UpdateWorkflowAutomationRequest,
                    ): WorkflowAutomation = error("unused")

                    override suspend fun setAutomationEnabled(
                        id: String,
                        enabled: Boolean,
                    ): WorkflowAutomation = error("unused")
                }
            val model =
                ViewModelProvider(
                    store,
                    viewModelFactory { initializer { WorkflowModel(service, { true }, {}) } },
                )[WorkflowModel::class.java]
            val editing =
                WorkflowEditSession.Rule(
                    WorkflowEdit.Rule(id = null, original = RuleFields(timezone = "UTC")),
                )
            val writing = mutableStateOf(false)
            compose.setContent {
                OkouTheme {
                    WorkflowEditor(
                        detail = detail,
                        editing = editing,
                        state = WorkflowState(writing = writing.value),
                        model = model,
                        wide = false,
                        feedback = {},
                        discarding = false,
                        onCancel = {},
                        onViewConnection = null,
                        restoreConnectionFocus = false,
                        onConnectionFocusRestored = {},
                    )
                }
            }

            compose.onNodeWithText("09:00").performClick()
            var dialog: TimePickerDialog? = null
            compose.runOnIdle {
                dialog = ShadowDialog.getLatestDialog() as TimePickerDialog
                assertTrue(checkNotNull(dialog).isShowing)
            }

            compose.runOnIdle { writing.value = true }
            compose.runOnIdle { assertFalse(checkNotNull(dialog).isShowing) }

            compose.runOnIdle { writing.value = false }
            compose.runOnIdle {
                assertSame(dialog, ShadowDialog.getLatestDialog())
                assertFalse(checkNotNull(dialog).isShowing)
            }
        } finally {
            store.clear()
        }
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

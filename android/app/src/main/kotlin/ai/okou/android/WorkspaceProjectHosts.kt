package ai.okou.android

import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.CreateProjectSheet
import ai.okou.android.chat.ForYouEntry
import ai.okou.android.chat.NewProjectChild
import ai.okou.android.chat.ProjectChildStatus
import ai.okou.android.chat.ProjectCreatePhase
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.projectChildStatus
import ai.okou.android.chat.unconfirmedProjectChildren
import ai.okou.android.foryou.ForYouState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag

@Composable
internal fun WorkspaceProjectCreationHost(
    chats: ChatListModel?,
    names: WorkspaceNamePresentation?,
    expansion: ProjectExpansionModel?,
    listState: State<ChatListUiState>,
    workspaceReady: Boolean,
) {
    val creation =
        remember(listState) { derivedStateOf { listState.value.projectList.creation } }.value
    val editor = names?.projectCreation
    val keyboard = LocalSoftwareKeyboardController.current
    if (editor != null) {
        CreateProjectSheet(
            editor,
            creation?.phase,
            canSubmit = workspaceReady && chats != null,
            create = { name -> chats?.createProject(name) },
            dismiss = {
                val phase = chats?.uiState?.value?.projectList?.creation?.phase
                if (phase?.inProgress != true && phase != ProjectCreatePhase.Confirmed) {
                    val retain = phase == ProjectCreatePhase.Unconfirmed
                    names.closeProjectCreation(editor, retain)
                    if (!retain) chats?.dismissProjectCreation()
                }
            },
        )
    }
    LaunchedEffect(chats, names, creation) {
        if (chats == null || creation?.phase != ProjectCreatePhase.Confirmed) return@LaunchedEffect
        if (names == null) chats.settleProjectCreation(creation, expand = false, expansion)
        else if (names.settleProjectCreation(chats, creation, expansion)) keyboard?.hide()
    }
}

@Composable
internal fun WorkspaceProjectDraftRecovery(
    composer: ChatComposerModel?,
    list: ChatListModel?,
    target: ComposerTarget?,
    paused: Boolean,
    isActive: (ComposerTarget) -> Boolean,
    onRecovered: (ComposerTarget) -> Unit,
) {
    val recovered by rememberUpdatedState(onRecovered)
    val active by rememberUpdatedState(isActive)
    DisposableEffect(composer, list, target, paused) {
        val observing =
            if (composer != null && list != null && target != null && !paused)
                composer.observeProjectDraftRecovery(target, list, { active(target) }) {
                    recovered(target)
                }
            else null
        onDispose { observing?.cancel() }
    }
}

@Composable
internal fun WorkspaceChatListPane(
    listState: State<ChatListUiState>,
    listOwner: ChatListModel?,
    chats: ChatListModel?,
    cachedStartupChats: ChatListModel?,
    composer: ChatComposerModel?,
    composerInput: State<ComposerState>?,
    projectExpansion: ProjectExpansionModel?,
    namePresentation: WorkspaceNamePresentation?,
    forYouState: State<ForYouState>?,
    awaitingProjectChildren: Map<String, NewProjectChild>,
    provisionalChats: List<ProvisionalChat>,
    listPositions: List<LazyListState>,
    listUndoFocus: DirectoryReturnFocus,
    moveFocus: ProjectMoveFocus?,
    confirmingProjectDelete: String?,
    selectedChatId: String?,
    wide: Boolean,
    forYouVisible: Boolean,
    shareEpoch: Int,
    startupRecovery: (@Composable () -> Unit)?,
    snackbar: SnackbarHostState,
    listToolbar: @Composable () -> Unit,
    onOpenChat: (ConfirmedChat) -> Unit,
    onOpenProvisionalChat: (ProvisionalChat) -> Unit,
    onRowAction: (String, ChatRowAction) -> Boolean,
    onRequestMove: (String) -> Unit,
    onMoveFocusFinished: (ProjectMoveFocus) -> Unit,
    onRenameFocusFinished: (WorkspaceRenameTarget) -> Unit,
    onConfirmProjectDelete: (String) -> Unit,
    onNewChat: (String?) -> Unit,
    onOpenForYou: () -> Unit,
) {
    if (wide) listToolbar()
    val observed = listState.value
    val pendingProjectChildren by
        remember(composerInput) {
            derivedStateOf(structuralEqualityPolicy()) {
                composerInput?.value?.journal?.unconfirmedProjectChildren().orEmpty()
            }
        }
    val childStatus = awaitingProjectChildren.mapValues { (id, child) ->
        observed.projectChildStatus(id, child)
    }
    val expandProjects = childStatus.filterValues { it == ProjectChildStatus.Expand }.keys
    val hiddenGroups =
        awaitingProjectChildren.filterKeys {
            childStatus[it] != ProjectChildStatus.Expand &&
                childStatus[it] != ProjectChildStatus.Retire
        } + pendingProjectChildren
    val list =
        if (hiddenGroups.isEmpty()) observed
        else
            observed.copy(
                threads =
                    observed.threads.filterNot {
                        hiddenGroups.values.any { child -> child.threadId == it.id }
                    },
                projectList =
                    observed.projectList.copy(
                        rows = observed.projects.filterNot { it.id in hiddenGroups },
                    ),
            )
    val forYouUnreadCount by
        remember(forYouState) {
            derivedStateOf(structuralEqualityPolicy()) { forYouState?.value?.unreadCount }
        }
    key(shareEpoch) {
        ChatListScreen(
            list,
            composerInput,
            onOpenChat,
            provisionalChats,
            onOpenProvisionalChat,
            onRowAction,
            onRequestMove,
            moveFocus = moveFocus,
            onMoveFocusFinished = onMoveFocusFinished,
            renameThread = { id, restore ->
                namePresentation?.openChat(
                    id,
                    fromConversation = false,
                    restoreFocus = restore,
                    list = listState.value,
                )
            },
            renameProject = { id, restore ->
                namePresentation?.openProject(id, restore, listState.value)
            },
            setProjectArchived = { id, archived ->
                chats?.setProjectArchived(id, archived) == true
            },
            stepProject = { id, up -> chats?.stepProject(id, up) == true },
            renamingProjectId =
                (namePresentation?.editor?.target as? WorkspaceRenameTarget.Project)?.id,
            renameFocus = namePresentation?.focusReturn,
            onRenameFocusFinished = onRenameFocusFinished,
            requestDeleteProject = onConfirmProjectDelete,
            confirmingProjectDelete = confirmingProjectDelete,
            projectExpansion = projectExpansion,
            listState = listPositions[list.filter.ordinal],
            expandProjects = expandProjects,
            undoReturnFocus = listUndoFocus,
            newChat = onNewChat,
            showInbox = { listOwner?.selectFilter(ChatListFilter.Inbox) },
            selectedChatId = selectedChatId,
            wide = wide,
            newChatEnabled = composer != null,
            chatActionsEnabled = chats != null,
            cachedRowsOpen = cachedStartupChats != null,
            startupSyncPending = cachedStartupChats != null && startupRecovery == null,
            startupPending = chats == null && startupRecovery == null,
            startupRecovery = startupRecovery,
            dismissProjectRenameRejection = { chats?.dismissProjectRenameRejection(it) },
            forYou =
                forYouUnreadCount?.let { unreadCount ->
                    ForYouEntry(unreadCount, wide && forYouVisible, onOpenForYou)
                },
            feedback = {
                WorkspaceFeedbackHost(
                    snackbar,
                    Modifier.testTag("chat_list_feedback"),
                    restorePaneFocus = { threadId ->
                        listUndoFocus.returningFrom(threadId.orEmpty(), InputMode.Keyboard)
                    },
                )
            },
        )
    }
}

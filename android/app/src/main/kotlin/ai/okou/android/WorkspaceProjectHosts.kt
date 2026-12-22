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
import ai.okou.android.chat.confirmedDraftIds
import ai.okou.android.chat.draftThreadIdsFromFlags
import ai.okou.android.chat.listDraftFlags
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
            creation?.takeIf { it.fromThreadId == editor.fromThreadId }?.phase,
            canSubmit = workspaceReady && chats != null,
            create = { name -> chats?.createProject(name, editor.fromThreadId) },
            dismiss = { names.dismissProjectCreation(editor, chats) },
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
internal fun rememberChatDraftIds(
    threads: List<ConfirmedChat>,
    composer: State<ComposerState>?,
    selectedChatId: String?,
): State<Set<String>> {
    val confirmed = remember(threads) { threads.confirmedDraftIds() }
    val flags =
        remember(composer, selectedChatId) {
            derivedStateOf(structuralEqualityPolicy()) {
                composer?.value?.listDraftFlags(selectedChatId).orEmpty()
            }
        }
    return remember(confirmed, flags) {
        derivedStateOf(structuralEqualityPolicy()) {
            draftThreadIdsFromFlags(confirmed, flags.value)
        }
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
    val startupSyncStale =
        remember(cachedStartupChats, startupRecovery == null, list.confirmedAt) {
            cachedStartupChats != null &&
                startupRecovery == null &&
                list.confirmedAt?.let(cachedStartupChats::isCacheStale) == true
        }
    key(shareEpoch) {
        ChatListScreen(
            list,
            rememberChatDraftIds(list.threads, composerInput, selectedChatId),
            onOpenChat,
            list.acceptedNewChats,
            onOpenProvisionalChat,
            onRowAction,
            onRequestMove,
            moveFocus = moveFocus,
            onMoveFocusFinished = onMoveFocusFinished,
            renameThread = { target, restore ->
                namePresentation?.openChat(target, restore, listState.value)
            },
            renameProject = { id, restore ->
                namePresentation?.openProject(id, restore, listState.value)
            },
            setProjectArchived = { id, archived ->
                chats?.setProjectArchived(id, archived) == true
            },
            stepProject = { id, up -> chats?.stepProject(id, up) == true },
            renameFocus = namePresentation?.focusReturn,
            onRenameFocusFinished = onRenameFocusFinished,
            requestDeleteProject = onConfirmProjectDelete,
            confirmingProjectDelete = confirmingProjectDelete,
            projectExpansion = projectExpansion,
            listState = listPositions[list.filter.ordinal],
            expandProjects = expandProjects,
            undoReturnFocus = listUndoFocus,
            newChat = onNewChat,
            openProjectCreation =
                namePresentation?.let { names ->
                    { names.openProjectCreation(restoreFocus = false) }
                },
            showInbox = { listOwner?.selectFilter(ChatListFilter.Inbox) },
            selectedChatId = selectedChatId,
            wide = wide,
            newChatEnabled = composer != null,
            chatActionsEnabled = chats != null,
            cachedRowsOpen = cachedStartupChats != null,
            startupSyncStale = startupSyncStale,
            startupPending = chats == null && startupRecovery == null,
            startupRecovery = startupRecovery,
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

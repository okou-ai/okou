package ai.okou.android

import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListPresentation
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ForYouEntry
import ai.okou.android.chat.NewProjectChild
import ai.okou.android.chat.ProjectChildStatus
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.confirmedDraftIds
import ai.okou.android.chat.draftThreadIdsFromFlags
import ai.okou.android.chat.listDraftFlags
import ai.okou.android.chat.observeProjectDraftRecovery
import ai.okou.android.chat.projectChildStatus
import ai.okou.android.chat.unconfirmedProjectChildren
import ai.okou.android.foryou.ForYouState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag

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
    listReadOrder: Long,
): State<Set<String>> {
    val confirmed = remember(threads) { threads.confirmedDraftIds() }
    val flags =
        remember(composer) {
            derivedStateOf(structuralEqualityPolicy()) {
                composer?.value?.listDraftFlags()
            }
        }
    return remember(confirmed, flags, listReadOrder) {
        derivedStateOf(structuralEqualityPolicy()) {
            flags.value?.let { draftThreadIdsFromFlags(confirmed, it, listReadOrder) } ?: confirmed
        }
    }
}

@Composable
internal fun rememberChatListPresentation(
    listState: State<ChatListUiState>,
    composerInput: State<ComposerState>?,
    awaitingProjectChildren: State<Map<String, NewProjectChild>>,
    startupFailed: Boolean,
): State<ChatListPresentation> {
    val pendingProjectChildren =
        remember(composerInput) {
            derivedStateOf(structuralEqualityPolicy()) {
                composerInput?.value?.journal?.unconfirmedProjectChildren().orEmpty()
            }
        }
    return remember(listState, awaitingProjectChildren, pendingProjectChildren, startupFailed) {
        derivedStateOf(structuralEqualityPolicy()) {
            val observed = listState.value
            val awaiting = awaitingProjectChildren.value
            val pending = pendingProjectChildren.value
            if (awaiting.isEmpty() && pending.isEmpty()) {
                return@derivedStateOf ChatListPresentation(observed, startupFailed = startupFailed)
            }
            val childStatus = awaiting.mapValues { (id, child) ->
                observed.projectChildStatus(id, child)
            }
            val expandProjects = childStatus.filterValues { it == ProjectChildStatus.Expand }.keys
            val hiddenGroups =
                awaiting.filterKeys {
                    childStatus[it] != ProjectChildStatus.Expand &&
                        childStatus[it] != ProjectChildStatus.Retire
                } + pending
            val list =
                observed.withoutHiddenProjectEntries(
                    hiddenProjectIds = hiddenGroups.keys,
                    hiddenThreadIds = hiddenGroups.values.mapTo(hashSetOf()) { it.threadId },
                )
            ChatListPresentation(list, expandProjects, startupFailed)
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
    chatList: State<ChatListPresentation>,
    listPositions: List<LazyListState>,
    listUndoFocus: DirectoryReturnFocus,
    moveFocus: ProjectMoveFocus?,
    confirmingProjectDelete: String?,
    selectedChatId: String?,
    wide: Boolean,
    forYouVisible: Boolean,
    shareEpoch: Int,
    retryStartup: () -> Unit = {},
    ground: () -> Color,
    snackbar: SnackbarHostState,
    onOpenChat: (ConfirmedChat) -> Unit,
    onOpenProvisionalChat: (ProvisionalChat) -> Unit,
    onRowAction: (String, ChatRowAction) -> Boolean,
    onMoveFocusFinished: (ProjectMoveFocus) -> Unit,
    onRenameFocusFinished: (WorkspaceRenameTarget) -> Unit,
    onConfirmProjectDelete: (String) -> Unit,
    onNewChat: (String?) -> Unit,
    onOpenForYou: () -> Unit,
    barLeading: (@Composable () -> Unit)? = null,
    barTrailing: (@Composable () -> Unit)? = null,
) {
    val presentation = chatList.value
    val list = presentation.state
    val forYouUnreadCount by
        remember(forYouState) {
            derivedStateOf(structuralEqualityPolicy()) { forYouState?.value?.unreadCount }
        }
    key(shareEpoch) {
        ChatListScreen(
            ai.okou.android.chat.InboxProbe.show(presentation),
            rememberChatDraftIds(list.threads, composerInput, list.draftListReadOrder),
            onOpenChat,
            onOpenProvisionalChat,
            onRowAction,
            moveFocus = moveFocus,
            onMoveFocusFinished = onMoveFocusFinished,
            manageChat = { target, restore -> namePresentation?.manageChat(target, restore) },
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
            undoReturnFocus = listUndoFocus,
            newChat = onNewChat,
            openProjectCreation =
                namePresentation?.let { names ->
                    { names.openProjectCreation(restoreFocus = false) }
                },
            selectFilter = { listOwner?.selectFilter(it) },
            selectedChatId = selectedChatId,
            wide = wide,
            newChatEnabled = composer != null,
            chatActionsEnabled = chats != null,
            cachedRowsOpen = cachedStartupChats != null,
            startupPending = chats == null && !presentation.startupFailed,
            ground = ground,
            retryLoad = { resource ->
                if (chats != null) chats.retryFirstLoad(resource)
                else if (presentation.startupFailed) retryStartup()
            },
            forYou = ForYouEntry(forYouUnreadCount ?: 0, wide && forYouVisible, onOpenForYou),
            barLeading = barLeading,
            barTrailing = barTrailing,
            feedback = {
                WorkspaceFeedbackHost(
                    snackbar,
                    Modifier.testTag("chat_list_feedback"),
                    restorePaneFocus = { threadId ->
                        listUndoFocus.returningFrom(threadId.orEmpty())
                    },
                )
            },
        )
    }
}

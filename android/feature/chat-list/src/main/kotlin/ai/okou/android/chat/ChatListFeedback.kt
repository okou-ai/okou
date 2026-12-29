package ai.okou.android.chat

import ai.okou.android.ChatFeedbackContent
import ai.okou.android.ChatFeedbackSnackbar
import ai.okou.android.FeedbackReceipt
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneFeedbackRetry
import ai.okou.android.UndoSnackbarTime
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackVisuals
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource

/** Presents project creation modal state and settles confirmed creation into list expansion. */
@Composable
fun ProjectCreationHost(
    chats: ChatListModel?,
    names: WorkspaceNamePresentation?,
    expansion: ProjectExpansionModel?,
    listState: State<ChatListUiState>,
    workspaceReady: () -> Boolean,
    computers: @Composable () -> ProjectComputers?,
) {
    val creation =
        remember(listState) { derivedStateOf { listState.value.projectList.creation } }.value
    val editor = names?.projectCreation
    val keyboard = LocalSoftwareKeyboardController.current
    if (editor != null) {
        val source = if (editor.needsComputers) computers() else null
        val threadId = editor.fromThreadId
        val thread = threadId?.let { listState.value.moveSource(it) }
        CreateProjectDialog(
            editor,
            creation?.takeIf { it.fromThreadId == threadId }?.phase,
            canSubmit = workspaceReady() && chats != null && (threadId == null || thread != null),
            isActive = {
                names.projectCreation === editor &&
                    workspaceReady() &&
                    chats != null &&
                    (threadId == null || chats.uiState.value.moveSource(threadId) != null)
            },
            computers = source,
            sourceTitle = thread?.title,
            create = { name, folder ->
                chats?.createProject(name, threadId, folder, source?.retry)
            },
            dismiss = { names.dismissProjectCreation(editor, chats) },
        )
    }
    LaunchedEffect(chats, names, creation) {
        if (chats == null || creation?.phase != ProjectCreatePhase.Confirmed) return@LaunchedEffect
        if (names == null) chats.settleProjectCreation(creation, expand = false, expansion)
        else if (names.settleProjectCreation(chats, creation, expansion)) keyboard?.hide()
    }
}

private fun ChatListUiState.moveSource(id: String): ConfirmedChat? =
    threads
        .firstOrNull { it.id == id && it.hidden != true }
        ?.takeIf {
            id !in pendingRowActions && ChatRowAction.MoveProject in rowActions(it)
        }

/** Presents the project rename dialog and clears any pending rejection on dismissal. */
@Composable
fun ProjectRenameDialogHost(
    chats: ChatListModel,
    list: ChatListUiState,
    editor: ProjectRename,
    names: WorkspaceNamePresentation,
) {
    val dismiss = { names.dismiss(editor) }
    val id = editor.target.id
    val project = list.projects.firstOrNull { it.id == id }
    if (project == null) {
        if (list.projectsPhase == ChatReadPhase.Ready) LaunchedEffect(Unit) { dismiss() }
        return
    }
    val rejection = list.projectRenameRejection?.takeIf { it.projectId == id }
    val status =
        when {
            list.renamingProjectId == id -> RenameStatus.Saving
            rejection != null -> RenameStatus.Rejected
            else -> RenameStatus.Editing
        }
    val close = {
        rejection?.let(chats::dismissProjectRenameRejection)
        dismiss()
    }
    RenameProjectDialog(
        editor = editor.editor,
        confirmedName = project.name,
        confirmedEventId = list.projectList.confirmedRenameIds[id],
        enabled = list.canRenameProject(id),
        status = status,
        dismiss = close,
        saved = dismiss,
        save = { names.submitRename(editor.editor, it, chats) },
    )
}

/** Presents project deletion confirmation while the chat list is visible, dismissing otherwise. */
@Composable
fun ProjectDeleteDialogHost(
    list: ChatListUiState,
    showChatList: Boolean,
    confirmingProjectDelete: String?,
    dismissProjectDelete: () -> Unit,
    confirmProjectDelete: (String) -> Unit,
) {
    val deleteProject = list.projects.firstOrNull { it.id == confirmingProjectDelete }
    if (deleteProject != null && showChatList) {
        DeleteProjectDialog(
            enabled = list.canDeleteProject(deleteProject.id),
            dismiss = dismissProjectDelete,
            confirm = { confirmProjectDelete(deleteProject.id) },
        )
    } else if (confirmingProjectDelete != null) {
        LaunchedEffect(confirmingProjectDelete) { dismissProjectDelete() }
    }
}

private fun ChatListUiState.paneRowFailures(openRenameId: String?): List<ChatRowActionFailure> =
    if (openRenameId == null) rowActionFailures
    else rowActionFailures.filterNot { it.renameThreadId == openRenameId }

private fun ChatRowActionFailure.isVisibleInPane(
    showChatList: Boolean,
    visibleConversationId: String?,
    visibleWorkflowId: String?,
): Boolean =
    when {
        feedbackWorkflowId != null -> feedbackWorkflowId == visibleWorkflowId
        feedbackConversationId != null -> feedbackConversationId == visibleConversationId
        else -> showChatList && !feedbackInSearch
    }

/**
 * Retires list/project failures and undo offers whose target pane is no longer visible. Call
 * alongside [ChatListPaneFeedback] and conversation feedback presentation.
 */
@Composable
fun ChatListFeedbackEffects(
    chats: ChatListModel,
    list: ChatListUiState,
    showChatList: Boolean,
    visibleConversationId: String?,
    visibleWorkflowId: String?,
    openRenameId: String?,
) {
    val conversationUndo = list.conversationUndo?.takeIf { it.threadId == visibleConversationId }
    LaunchedEffect(chats, showChatList) { if (!showChatList) chats.clearListRowUndo() }
    val hiddenConversationUndo = list.conversationUndo?.takeUnless { it === conversationUndo }
    LaunchedEffect(chats, hiddenConversationUndo) {
        hiddenConversationUndo?.let(chats::dismissRowUndo)
    }
    // The open editor owns its failure even if a resize hides the pane that opened it.
    val paneFailures = list.paneRowFailures(openRenameId)
    LaunchedEffect(chats, paneFailures, showChatList, visibleConversationId, visibleWorkflowId) {
        paneFailures.forEach {
            // The destination visit owns list-bound deletes, including handoff from a conversation.
            val returnsToList = it.action == ChatRowAction.Delete && it.feedbackWorkflowId == null
            if (
                !it.isVisibleInPane(showChatList, visibleConversationId, visibleWorkflowId) &&
                    !returnsToList
            ) {
                chats.dismissRowActionFailure(it)
            }
        }
    }
    val hiddenModelErrors =
        list.conversationModelEdits.filter { (id, edits) ->
            id != visibleConversationId && edits.failures.isNotEmpty()
        }
    LaunchedEffect(chats, hiddenModelErrors) {
        hiddenModelErrors.forEach { (id, edits) ->
            edits.failures.forEach { chats.dismissConversationModelFailure(id, it) }
        }
    }
    val batchFailures = list.markAllReadFailures
    LaunchedEffect(chats, showChatList, batchFailures) {
        if (!showChatList) batchFailures.forEach(chats::dismissMarkAllReadFailure)
    }
}

fun chatConversationRowFailureError(
    chats: ChatListModel,
    list: ChatListUiState,
    visibleConversationId: String?,
    openRenameId: String?,
    snackbar: SnackbarHostState,
): PaneFeedbackError? {
    val failure =
        list.paneRowFailures(openRenameId).firstOrNull {
            visibleConversationId != null && it.feedbackConversationId == visibleConversationId
        }
    return chatRowFailureError(chats, failure, snackbar)
}

fun chatConversationModelFailureError(
    chats: ChatListModel,
    list: ChatListUiState,
    visibleConversationId: String?,
    snackbar: SnackbarHostState,
): PaneFeedbackError? {
    val modelError = visibleConversationId?.let { id ->
        list.conversationModelEdits[id]?.failures?.firstOrNull()?.let { id to it }
    }
    return modelError?.let { (id, receipt) ->
        PaneFeedbackError(receipt.order) {
            PaneFeedbackFailure(snackbar, receipt, stringResource(receipt.value)) {
                chats.dismissConversationModelFailure(id, receipt)
            }
        }
    }
}

@Composable
fun rememberChatConversationUndoFeedback(
    chats: ChatListModel,
    list: ChatListUiState,
    visibleConversationId: String?,
    snackbar: SnackbarHostState,
    onFocusedUndo: () -> Unit,
): (@Composable () -> Unit)? =
    rememberChatUndoFeedback(
        chats = chats,
        undo = list.conversationUndo?.takeIf { it.threadId == visibleConversationId },
        list = list,
        snackbar = snackbar,
        onFocusedUndo = { onFocusedUndo() },
    )

fun chatSearchRowFailureError(
    chats: ChatListModel,
    list: ChatListUiState,
    snackbar: SnackbarHostState,
): PaneFeedbackError? =
    chatRowFailureError(
        chats,
        list.rowActionFailures.firstOrNull { it.feedbackInSearch },
        snackbar,
    )

fun chatWorkflowRowFailureError(
    chats: ChatListModel,
    list: ChatListUiState,
    workflowId: String,
    snackbar: SnackbarHostState,
): PaneFeedbackError? =
    chatRowFailureError(
        chats,
        list.rowActionFailures.firstOrNull { it.feedbackWorkflowId == workflowId },
        snackbar,
    )

@Composable
fun ChatListPaneFeedback(
    chats: ChatListModel,
    list: ChatListUiState,
    listSnackbar: SnackbarHostState,
    showChatList: Boolean,
    visibleConversationId: String?,
    visibleWorkflowId: String?,
    openRenameId: String?,
    listNavigationError: FeedbackReceipt<String>?,
    dismissListNavigationError: (FeedbackReceipt<String>) -> Unit,
    onFocusedListUndo: (String) -> Unit,
) {
    val deleteFeedback = if (showChatList) list.projectList.deleteFeedback else emptyList()
    val paneFailures = list.paneRowFailures(openRenameId)
    val rowError = paneFailures.firstOrNull {
        it.feedbackConversationId == null &&
            it.feedbackWorkflowId == null &&
            it.isVisibleInPane(showChatList, visibleConversationId, visibleWorkflowId)
    }
    val projectError = deleteFeedback.firstOrNull()
    val batchError = list.markAllReadFailures.firstOrNull()?.takeIf { showChatList }
    val refreshError =
        if (showChatList) {
            val hasUsableContent =
                list.hasUsableList && !list.needsProjectsToConfirmEmptyInbox(list.acceptedNewChats)
            listOfNotNull(
                    list.listRefreshFailureOrder
                        ?.takeIf { hasUsableContent }
                        ?.let { it to UiR.string.chat_sync_failed },
                    list.indicatorsRefreshFailureOrder
                        ?.takeIf { hasUsableContent }
                        ?.let { it to R.string.chat_refresh_failed },
                    list.projectList.refreshFailureOrder
                        ?.takeIf { hasUsableContent || list.projectsSource != null }
                        ?.let { it to R.string.chat_metadata_unavailable },
                )
                .minByOrNull { it.first }
        } else null
    val listUndo = list.rowUndo?.takeIf { showChatList }
    PaneFeedback(
        snackbar = listSnackbar.takeIf { showChatList },
        errors =
            listOf(
                listNavigationError?.let { error ->
                    PaneFeedbackError(error.order) {
                        PaneFeedbackFailure(listSnackbar, error, error.value) {
                            dismissListNavigationError(error)
                        }
                    }
                },
                chatRowFailureError(chats, rowError, listSnackbar),
                projectError?.let { error ->
                    PaneFeedbackError(error.feedbackOrder) {
                        ProjectDeleteSnackbar(chats, error, listSnackbar)
                    }
                },
                batchError?.let { error ->
                    PaneFeedbackError(error.feedbackOrder) {
                        PaneFeedbackFailure(
                            listSnackbar,
                            error,
                            stringResource(R.string.chat_mark_all_read_failed),
                        ) {
                            chats.dismissMarkAllReadFailure(error)
                        }
                    }
                },
                refreshError?.let { (order, messageId) ->
                    PaneFeedbackError(order) {
                        PaneFeedbackRetry(
                            listSnackbar,
                            order,
                            stringResource(messageId),
                            retry = chats::retryListReads,
                        ) {
                            chats.dismissListRefreshFailure(order)
                        }
                    }
                },
                list.projectList.organizationFailure
                    ?.takeIf { showChatList }
                    ?.let { order ->
                        PaneFeedbackError(order) {
                            val message = stringResource(R.string.chat_project_organization_failed)
                            LaunchedEffect(chats, listSnackbar, order, message) {
                                try {
                                    listSnackbar.showFeedbackFailure(message)
                                } finally {
                                    chats.dismissListRefreshFailure(order)
                                }
                            }
                        }
                    },
            ),
        undo =
            rememberChatUndoFeedback(
                chats,
                listUndo,
                list,
                listSnackbar,
                onFocusedUndo = onFocusedListUndo,
            ),
    )
}

@Composable
private fun rememberChatUndoFeedback(
    chats: ChatListModel,
    undo: ChatRowUndo?,
    list: ChatListUiState,
    snackbar: SnackbarHostState,
    onFocusedUndo: (String) -> Unit,
): (@Composable () -> Unit)? {
    if (undo?.phase != ChatUndoPhase.Offered) return null
    val enabled = !list.isUndoBlocked(undo)
    // The pane retains the time while a higher-priority error presents in its place.
    val undoTime = retain(chats, undo.sequence) { UndoSnackbarTime() }
    return {
        key(chats, undo.sequence) {
            val message =
                stringResource(
                    when (undo.action) {
                        ChatRowAction.Archive -> R.string.chat_undo_archived
                        ChatRowAction.Unarchive -> R.string.chat_undo_unarchived
                        else -> R.string.chat_undo_marked_read
                    },
                )
            val action = stringResource(R.string.chat_undo)
            val currentUndo = rememberUpdatedState(undo)
            val returnFocus = rememberUpdatedState(onFocusedUndo)
            val content =
                rememberUpdatedState(
                    ChatFeedbackContent(
                        message,
                        action,
                        enabled,
                        showDismiss = true,
                    ),
                )
            LaunchedEffect(snackbar) {
                snackbar.showFeedbackVisuals(
                    ChatFeedbackSnackbar(content, undoTime, undoThreadId = undo.threadId) {
                        keyboardFocused ->
                        val current = currentUndo.value
                        if (chats.undoRowAction(current) && keyboardFocused) {
                            returnFocus.value(current.threadId)
                            true
                        } else false
                    },
                )
                chats.dismissRowUndo(undo)
            }
        }
    }
}

@Composable
private fun ProjectDeleteSnackbar(
    chats: ChatListModel,
    feedback: ProjectDeleteFeedback,
    snackbar: SnackbarHostState,
) {
    val message = stringResource(R.string.chat_project_delete_rejected)
    LaunchedEffect(chats, snackbar, feedback, message) {
        try {
            snackbar.showFeedbackFailure(message)
        } finally {
            chats.dismissProjectDeleteFeedback(feedback)
        }
    }
}

private fun chatRowFailureError(
    chats: ChatListModel,
    failure: ChatRowActionFailure?,
    snackbar: SnackbarHostState,
): PaneFeedbackError? = failure?.let {
    PaneFeedbackError(it.feedbackOrder) { ChatRowFailureFeedback(chats, it, snackbar) }
}

@Composable
private fun ChatRowFailureFeedback(
    chats: ChatListModel,
    failure: ChatRowActionFailure,
    snackbar: SnackbarHostState,
) {
    val action = failure.action
    val message =
        when {
            failure.fromUndo -> stringResource(R.string.chat_undo_failed)
            !action.updatesChat && !failure.connectionFailed ->
                stringResource(R.string.chat_read_action_failed)
            action == ChatRowAction.Delete && failure.feedbackWorkflowId == null ->
                stringResource(R.string.chat_delete_rejected)
            action != ChatRowAction.Delete && action.recoversInBackground ->
                stringResource(
                    if (failure.connectionFailed) R.string.chat_row_action_offline_named
                    else R.string.chat_row_action_rejected_named,
                    stringResource(action.label()),
                )
            failure.connectionFailed -> stringResource(R.string.chat_action_connection_failed)
            else -> stringResource(R.string.chat_row_action_rejected)
        }
    LaunchedEffect(chats, snackbar, failure, message) {
        try {
            snackbar.showFeedbackFailure(message)
        } finally {
            chats.dismissRowActionFailure(failure)
        }
    }
}

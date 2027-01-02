package ai.okou.android

import ai.okou.android.chat.ChatListFeedbackEffects
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListPaneFeedback
import ai.okou.android.chat.ChatListPresentation
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ProjectDeleteDialogHost
import ai.okou.android.chat.RunControlIntent
import ai.okou.android.chat.RunControlKind
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.chatConversationModelFailureError
import ai.okou.android.chat.chatConversationRowFailureError
import ai.okou.android.chat.chatWorkflowRowFailureError
import ai.okou.android.chat.rememberChatConversationUndoFeedback
import ai.okou.android.chat.visibleQueueIds
import ai.okou.android.feature.conversation.R as ConversationR
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal class ConversationNavigationError(val threadId: String, val message: String) {
    val feedbackOrder = nextPaneFeedbackOrder()
}

@Composable
private fun conversationControlErrors(
    controls: RunControlsModel?,
    history: ConversationHistoryModel,
    threadId: String?,
): List<Pair<FeedbackReceipt<RunControlIntent>, Int?>> {
    if (controls == null || threadId == null) return emptyList()
    val state = controls.uiState.collectAsStateWithLifecycle()
    val failures by
        remember(state, threadId) {
            derivedStateOf(structuralEqualityPolicy()) {
                state.value.actionFailures.filter { it.value.threadId == threadId }
            }
        }
    if (failures.isEmpty()) return emptyList()
    val read =
        remember(history, threadId) { history.observe(threadId) }.collectAsStateWithLifecycle()
    val errors by
        remember(state, read, failures, threadId) {
            derivedStateOf(structuralEqualityPolicy()) {
                val controlsState = state.value
                val historyState = read.value
                val queue =
                    if (failures.any { it.value.kind == RunControlKind.Revoke })
                        controlsState.visibleQueueIds(historyState, threadId)
                    else emptySet()
                failures.map { receipt ->
                    val intent = receipt.value
                    receipt to
                        when (intent.kind) {
                            // ConversationStopNotice keeps a failed stop in view instead.
                            RunControlKind.Interrupt -> null
                            RunControlKind.Revoke ->
                                ConversationR.string.conversation_skip_failed.takeIf {
                                    intent.targetId in queue
                                }
                        }
                }
            }
        }
    return errors
}

@Composable
internal fun WorkspaceChatFeedback(
    chats: ChatListModel,
    history: ConversationHistoryModel,
    listState: State<ChatListUiState>,
    chatList: State<ChatListPresentation>,
    listSnackbar: SnackbarHostState,
    conversationSnackbar: SnackbarHostState,
    showChatList: Boolean,
    listNavigationError: FeedbackReceipt<String>?,
    dismissListNavigationError: (FeedbackReceipt<String>) -> Unit,
    onFocusedListUndo: (String) -> Unit,
    onFocusedConversationUndo: () -> Unit,
    visibleConversationId: String?,
    firstSendFailure: FeedbackReceipt<Int>?,
    dismissFirstSendFailure: (FeedbackReceipt<Int>) -> Unit,
    navigationError: ConversationNavigationError?,
    dismissNavigationError: (ConversationNavigationError) -> Unit,
    runControls: RunControlsModel?,
    copyFeedback: List<FeedbackReceipt<CopyFeedbackNotice>>,
    dismissCopyFeedback: (FeedbackReceipt<CopyFeedbackNotice>) -> Unit,
    visibleWorkflowId: String?,
    confirmingProjectDelete: String?,
    dismissProjectDelete: () -> Unit,
    confirmProjectDelete: (String) -> Unit,
    openRenameId: String?,
) {
    val list = listState.value
    ProjectDeleteDialogHost(
        list = list,
        showChatList = showChatList,
        confirmingProjectDelete = confirmingProjectDelete,
        dismissProjectDelete = dismissProjectDelete,
        confirmProjectDelete = confirmProjectDelete,
    )
    ChatListFeedbackEffects(
        chats = chats,
        list = list,
        showChatList = showChatList,
        visibleConversationId = visibleConversationId,
        visibleWorkflowId = visibleWorkflowId,
        openRenameId = openRenameId,
    )
    val controlErrors = conversationControlErrors(runControls, history, visibleConversationId)
    val obsoleteControls = controlErrors.filter { it.second == null }
    LaunchedEffect(runControls, obsoleteControls) {
        if (runControls != null)
            obsoleteControls.forEach { (receipt, _) ->
                runControls.consumeActionFailure(receipt)
            }
    }
    val controlError = controlErrors.firstNotNullOfOrNull { (receipt, message) ->
        message?.let { receipt to it }
    }
    val feedbackModel = history.responseFeedback
    val ratingState = feedbackModel?.state?.collectAsStateWithLifecycle()?.value
    val ratingFailure = ratingState?.failure
    val ratingVisible = ratingState?.threadId == visibleConversationId
    if (ratingFailure != null && !ratingVisible) {
        LaunchedEffect(feedbackModel, ratingFailure) { feedbackModel.dismissFailure(ratingFailure) }
    }
    val copyError = copyFeedback.firstOrNull { it.value.isError }
    val copyResult = copyFeedback.firstOrNull { !it.value.isError }
    PaneFeedback(
        snackbar = conversationSnackbar,
        errors =
            listOf(
                firstSendFailure?.let { error ->
                    PaneFeedbackError(error.order) {
                        PaneFeedbackFailure(
                            conversationSnackbar,
                            error,
                            stringResource(error.value),
                        ) {
                            dismissFirstSendFailure(error)
                        }
                    }
                },
                chatConversationRowFailureError(
                    chats,
                    list,
                    visibleConversationId,
                    openRenameId,
                    conversationSnackbar,
                ),
                navigationError?.let { error ->
                    PaneFeedbackError(error.feedbackOrder) {
                        PaneFeedbackFailure(conversationSnackbar, error, error.message) {
                            dismissNavigationError(error)
                        }
                    }
                },
                controlError?.let { (receipt, messageId) ->
                    PaneFeedbackError(receipt.order) {
                        PaneFeedbackFailure(
                            conversationSnackbar,
                            receipt,
                            stringResource(messageId),
                        ) {
                            checkNotNull(runControls).consumeActionFailure(receipt)
                        }
                    }
                },
                chatConversationModelFailureError(
                    chats,
                    list,
                    visibleConversationId,
                    conversationSnackbar,
                ),
                ratingFailure
                    ?.takeIf { ratingVisible }
                    ?.let { error ->
                        PaneFeedbackError(error.order) {
                            PaneFeedbackFailure(
                                conversationSnackbar,
                                error,
                                stringResource(error.value),
                            ) {
                                feedbackModel.dismissFailure(error)
                            }
                        }
                    },
                copyError?.let { error ->
                    PaneFeedbackError(error.order) {
                        PaneFeedbackFailure(
                            conversationSnackbar,
                            error,
                            stringResource(error.value.message),
                        ) {
                            dismissCopyFeedback(error)
                        }
                    }
                },
            ),
        undo =
            rememberChatConversationUndoFeedback(
                chats = chats,
                list = list,
                visibleConversationId = visibleConversationId,
                snackbar = conversationSnackbar,
                onFocusedUndo = onFocusedConversationUndo,
            ),
        result = {
            if (copyResult != null) {
                PaneFeedbackResult(
                    conversationSnackbar,
                    copyResult,
                    stringResource(copyResult.value.message),
                ) {
                    dismissCopyFeedback(copyResult)
                }
            }
        },
    )
    if (showChatList) {
        ChatListPaneFeedback(
            chats = chats,
            presentation = chatList.value,
            listSnackbar = listSnackbar,
            openRenameId = openRenameId,
            listNavigationError = listNavigationError,
            dismissListNavigationError = dismissListNavigationError,
            onFocusedListUndo = onFocusedListUndo,
        )
    }
}

@Composable
internal fun WorkspaceWorkflowFeedback(
    chats: ChatListModel?,
    listState: State<ChatListUiState>,
    workflowId: String?,
    readErrors: List<PaneFeedbackError>,
    snackbar: SnackbarHostState,
) {
    val errors =
        if (chats == null || workflowId == null) readErrors
        else readErrors + chatWorkflowRowFailureError(chats, listState.value, workflowId, snackbar)
    PaneFeedback(errors, snackbar)
}

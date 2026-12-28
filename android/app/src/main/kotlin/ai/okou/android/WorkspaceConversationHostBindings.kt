package ai.okou.android

import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ComposerConversationHost
import ai.okou.android.chat.ComposerFeedbackRange
import ai.okou.android.chat.ComposerFeedbackSelection
import ai.okou.android.chat.ComposerMessagePreview
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationLocalMessage
import ai.okou.android.chat.ConversationLocalMessageDisposition
import ai.okou.android.chat.ConversationRunControlBridge
import ai.okou.android.chat.ConversationRunControlHost
import ai.okou.android.chat.ConversationRunControls
import ai.okou.android.chat.ConversationSelectionQuote
import ai.okou.android.chat.ConversationThreadState
import ai.okou.android.chat.ConversationToolbarActionState
import ai.okou.android.chat.HistoryReadBoundary
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.canConfirmCachedRead
import ai.okou.android.chat.isUnread
import ai.okou.android.chat.rowActions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy

@Composable
internal fun rememberListedChat(
    list: State<ChatListUiState>,
    threadId: String?,
): State<ConfirmedChat?> =
    remember(list, threadId) {
        // Indicator and pending-action updates reuse the same immutable list.
        val threads by derivedStateOf(referentialEqualityPolicy()) { list.value.threads }
        derivedStateOf(structuralEqualityPolicy()) {
            threadId?.let { id -> threads.firstOrNull { it.id == id } }
        }
    }

@Composable
internal fun rememberWorkspaceConversationThreadState(
    listState: State<ChatListUiState>,
    threadId: String,
): ConversationThreadState {
    val unreadState =
        remember(listState, threadId) {
            derivedStateOf(structuralEqualityPolicy()) { listState.value.isUnread(threadId) }
        }
    return remember(listState, threadId, unreadState) {
        object : ConversationThreadState {
            override val unread: Boolean
                get() = unreadState.value

            override fun canConfirmCachedRead(boundary: HistoryReadBoundary?): Boolean =
                listState.value.canConfirmCachedRead(threadId, boundary)
        }
    }
}

@Composable
internal fun rememberWorkspaceConversationToolbarActions(
    listState: State<ChatListUiState>,
    thread: ConfirmedChat?,
): State<ConversationToolbarActionState> =
    remember(listState, thread) {
        derivedStateOf(structuralEqualityPolicy()) {
            val state = listState.value
            ConversationToolbarActionState(
                canManage = thread != null && state.rowActions(thread).isNotEmpty(),
                busy = thread != null && thread.id in state.pendingRowActions,
            )
        }
    }

internal fun TextDisposition.toConversationLocalMessageDisposition():
    ConversationLocalMessageDisposition =
    when (this) {
        TextDisposition.Accepted,
        TextDisposition.Queued,
        TextDisposition.Consumed -> ConversationLocalMessageDisposition.Pending
        TextDisposition.Rejected -> ConversationLocalMessageDisposition.Rejected
        TextDisposition.Revoked -> ConversationLocalMessageDisposition.Revoked
        TextDisposition.Completed,
        TextDisposition.Failed,
        TextDisposition.Cancelled -> ConversationLocalMessageDisposition.Settled
    }

internal fun ComposerMessagePreview.toConversationLocalMessage(): ConversationLocalMessage =
    ConversationLocalMessage(
        eventId = eventId,
        text = text,
        disposition = disposition?.toConversationLocalMessageDisposition(),
        sending = sending,
        canRetry = rejectedSend != null,
        attachments = attachments,
        attachmentFiles = attachmentFiles,
        structuredUserMessage = structuredUserMessage,
        visualization = visualization,
    )

internal fun ConversationSelectionQuote.toComposerFeedbackSelection(): ComposerFeedbackSelection =
    ComposerFeedbackSelection(
        quote = quote,
        eventId = eventId,
        range = range?.let { ComposerFeedbackRange(it.start, it.end) },
    )

@Stable
internal interface WorkspaceConversationEditorActions {
    fun recover(target: ComposerTarget, failureId: String)

    fun checkRecoveryReset(target: ComposerTarget, failureId: String, key: String)

    fun canOpenPanel(): Boolean

    fun openModel()
}

/**
 * Workspace host bridge connecting the mounted [ChatComposerField] with [ConversationRoute].
 * Streaming updates stay isolated behind [ConversationRunControlBridge], while transcript and
 * recovery actions execute only against the currently mounted, uncovered editor for the active
 * workspace.
 */
@Stable
internal class WorkspaceConversationComposerHost(
    private val expectedComposer: ChatComposerModel? = null,
) : ComposerConversationHost, ConversationRunControlHost, WorkspaceConversationEditorActions {
    private val bridge = ConversationRunControlBridge()

    override val canStop: Boolean
        get() = bridge.canStop

    override val stopping: Boolean
        get() = bridge.stopping

    override val followup: String?
        get() = bridge.followup

    override fun publish(controls: ConversationRunControls?, followup: String?) {
        bridge.publish(controls, followup)
    }

    override fun stop() {
        bridge.stop()
    }

    private var activeEditor: (() -> ChatComposerModel?)? = null
    private var changeModel: (() -> Unit)? = null

    override fun bindEditor(activeEditor: (() -> ChatComposerModel?)?, changeModel: (() -> Unit)?) {
        this.activeEditor = activeEditor
        this.changeModel = changeModel
    }

    private fun mountedEditor(): ChatComposerModel? {
        val editor = activeEditor?.invoke() ?: return null
        if (expectedComposer != null && editor !== expectedComposer) return null
        return editor
    }

    fun canActOnEditor(): Boolean = mountedEditor() != null

    fun retryRejectedSend(threadId: String, eventId: String) {
        mountedEditor()?.retryRejectedSend(threadId, eventId)
    }

    fun quoteSelection(target: ComposerTarget, selection: ConversationSelectionQuote): Boolean =
        mountedEditor()?.addFeedback(target, selection.toComposerFeedbackSelection()) == true

    override fun recover(target: ComposerTarget, failureId: String) {
        mountedEditor()?.recover(target, failureId)
    }

    override fun checkRecoveryReset(target: ComposerTarget, failureId: String, key: String) {
        mountedEditor()?.checkRecoveryReset(target, failureId, key)
    }

    override fun canOpenPanel(): Boolean = mountedEditor() != null

    override fun openModel() {
        if (canOpenPanel()) changeModel?.invoke()
    }
}

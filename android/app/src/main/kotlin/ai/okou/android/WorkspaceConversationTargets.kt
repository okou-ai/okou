package ai.okou.android

import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.state.WorkspaceTarget

/** The draft keeps its editor while the transcript already has a thread ID. */
internal data class WorkspaceFirstSend(
    val draft: ComposerTarget,
    val threadId: String,
    val accepted: Boolean,
)

internal fun ComposerState.firstSendFor(destination: WorkspaceTarget.NewChat): WorkspaceFirstSend? {
    val draft = destination.draftTarget
    val entry = entry(draft)
    val pending = entry.pending
    return if (pending != null) WorkspaceFirstSend(draft, pending.threadId, accepted = false)
    else entry.createdThreadId?.let { WorkspaceFirstSend(draft, it, accepted = true) }
}

// Verification needs a thread before history can report that the conversation is missing.
internal fun resolveControlThreadId(
    destination: WorkspaceTarget,
    selection: WorkspaceChatNavigation,
    firstSend: WorkspaceFirstSend?,
): String? =
    when (destination) {
        is WorkspaceTarget.Chat ->
            destination.id.takeIf { selection.thread != null || selection.awaitingCreatedChat }
        is WorkspaceTarget.NewChat -> firstSend?.takeIf { it.accepted }?.threadId
        else -> null
    }

internal data class WorkspaceConversationTargets(
    val destination: WorkspaceTarget,
    private val wide: Boolean,
    private val hasComposer: Boolean,
    private val selection: WorkspaceChatNavigation,
    val pendingNewChat: ComposerTarget?,
    val firstSend: WorkspaceFirstSend?,
    val provisionalChat: ConfirmedChat?,
    val controlThreadId: String?,
    val conversationMissing: Boolean,
    val detailPaneVisible: Boolean,
) {
    val draft = resolveDraftTarget(destination, wide, hasComposer)
    val wideWelcome = destination == WorkspaceTarget.List && draft != null
    val activeComposerKey = resolveActiveComposerKey(destination, draft)
    val transcriptId = (destination as? WorkspaceTarget.Chat)?.id ?: firstSend?.threadId
    val actionableThread = selection.thread.takeUnless { conversationMissing }

    // A covered pane suspends card overlays without ending the conversation's inline approvals.
    val cardThreadId = transcriptId.takeUnless { conversationMissing }
    private val visibleFirstSend =
        firstSend?.threadId?.takeIf { detailPaneVisible && !conversationMissing }
    val visibleConversationId =
        actionableThread?.id?.takeIf { detailPaneVisible }
            ?: visibleFirstSend?.takeIf { it == controlThreadId }
    // A pending transcript supports copying before it can receive conversation actions.
    val copyFeedbackThreadId = visibleConversationId ?: visibleFirstSend
    val firstSendFeedbackTarget =
        draft?.key?.takeIf { detailPaneVisible && firstSend?.accepted != true }
    val modelVisible = visibleConversationId != null || (detailPaneVisible && draft != null)

    fun liveFirstSend(target: WorkspaceTarget, composer: ComposerState): WorkspaceFirstSend? {
        if (target !is WorkspaceTarget.NewChat) return null
        return firstSend?.takeIf { composer.firstSendFor(target) == it }
    }

    fun page(
        target: WorkspaceTarget,
        visibleChat: (String) -> ConfirmedChat?,
    ): WorkspaceConversationPage {
        val current = target == destination
        val chat = target as? WorkspaceTarget.Chat
        val thread = if (current) actionableThread else chat?.id?.let(visibleChat)
        val pageDraft = if (current) draft else resolveDraftTarget(target, wide, hasComposer)
        val confirmed = thread?.let { ComposerTarget(threadId = it.id, projectId = it.projectId) }
        val awaiting = current && selection.awaitingCreatedChat
        val editor =
            when {
                !hasComposer -> null
                pageDraft != null -> pageDraft
                current && pendingNewChat != null -> null
                confirmed != null -> confirmed
                awaiting && !conversationMissing && chat != null ->
                    ComposerTarget(threadId = chat.id)
                else -> null
            }
        return WorkspaceConversationPage(
            current = current,
            chatTarget = chat,
            thread = thread,
            draft = pageDraft,
            transcriptId = if (current) transcriptId else chat?.id,
            confirmedTarget = confirmed,
            composerTarget = editor,
            historyAvailable =
                when {
                    !current -> thread != null
                    chat != null -> !awaiting
                    else -> provisionalChat != null
                },
        )
    }
}

internal data class WorkspaceConversationPage(
    val current: Boolean,
    val chatTarget: WorkspaceTarget.Chat?,
    val thread: ConfirmedChat?,
    val draft: ComposerTarget?,
    val transcriptId: String?,
    val confirmedTarget: ComposerTarget?,
    val composerTarget: ComposerTarget?,
    val historyAvailable: Boolean,
)

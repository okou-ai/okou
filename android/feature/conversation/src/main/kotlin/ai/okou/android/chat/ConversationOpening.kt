package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.PaneFeedbackRetry
import ai.okou.android.feature.conversation.R
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface OpenTarget {
    data object History : OpenTarget

    data class Search(val anchor: SearchMessageAnchor) : OpenTarget

    data class Notification(val run: ConversationFindTarget) : OpenTarget
}

private enum class OpenPhase {
    Waiting,
    Retry,
    Ready,
    Positioned,
    Unavailable,
}

internal class ConversationOpening(
    val position: ConversationFindTarget?,
    val messageId: String?,
    val waitingForTarget: Boolean,
)

/** Resolve the requested content independently of which cached or local rows can be drawn. */
@Composable
internal fun rememberConversationOpening(
    model: ConversationHistoryModel,
    thread: ConfirmedChat?,
    state: ConversationUiState,
    inlineImages: Boolean,
    messages: List<ConversationMessage>,
    findTarget: ConversationFindTarget?,
    linkTarget: ConversationFindTarget?,
    searchAnchor: SearchMessageAnchor?,
    onSearchResolved: (SearchMessageAnchor, Boolean) -> Unit,
    onNotificationUnavailable: (() -> Unit)?,
    feedback: SnackbarHostState?,
    retry: () -> Unit,
): ConversationOpening {
    val threadId = thread?.id
    val transcript =
        state.transcript.takeIf { thread != null && state.phase != HistoryPhase.Missing }
    val target =
        when {
            linkTarget != null && onNotificationUnavailable != null ->
                OpenTarget.Notification(linkTarget)
            searchAnchor != null -> OpenTarget.Search(searchAnchor)
            else -> OpenTarget.History
        }
    val anchor = (target as? OpenTarget.Search)?.anchor
    val searchMessage =
        remember(transcript, anchor) {
            anchor?.let { transcript?.searchMessage(it.sequence) }
        }
    val requested =
        if (anchor != null && searchMessage != null)
            rememberSearchPosition(anchor, searchMessage, inlineImages)
        else null
    var revealed by remember(model, threadId) { mutableStateOf<ConversationFindTarget?>(null) }
    val position = linkTarget ?: if (anchor == null) revealed else requested
    val messageId = remember(position, messages) { position?.messageIdIn(messages) }
    val needsHistory =
        when (target) {
            OpenTarget.History -> transcript == null
            is OpenTarget.Search -> searchMessage == null
            is OpenTarget.Notification -> !target.run.positioned && messageId == null
        }
    return key(model, threadId, state.generation, target) {
        // The model can be ahead of the displayed history. Only the corresponding network
        // snapshot can prove a message or run absent, even during deferred layout or sharing.
        var checked by remember { mutableStateOf<HistoryConfirmation?>(null) }
        if (threadId != null && target != OpenTarget.History && findTarget == null) {
            LaunchedWhenInteractive(enabled = needsHistory && state.phase != HistoryPhase.Missing) {
                if (target is OpenTarget.Search)
                    model.catchUpToSearchMessage(threadId, target.anchor.sequence)
                checked = model.awaitConfirmedHistory(threadId)
            }
        }
        val phase =
            when {
                state.phase == HistoryPhase.Missing -> OpenPhase.Unavailable
                !needsHistory ->
                    when {
                        position?.positioned == true -> OpenPhase.Positioned
                        target is OpenTarget.Search && requested == null -> OpenPhase.Waiting
                        else -> OpenPhase.Ready
                    }
                checked?.let { state.covers(it) } == true -> OpenPhase.Unavailable
                state.phase == HistoryPhase.Failed || state.consecutiveReadFailures >= 3 ->
                    OpenPhase.Retry
                else -> OpenPhase.Waiting
            }
        if (
            threadId != null &&
                findTarget == null &&
                (phase == OpenPhase.Positioned || phase == OpenPhase.Unavailable)
        ) {
            LaunchedWhenInteractive(phase) {
                when (target) {
                    OpenTarget.History -> Unit
                    is OpenTarget.Search -> {
                        revealed = requested
                        onSearchResolved(target.anchor, phase == OpenPhase.Positioned)
                    }
                    is OpenTarget.Notification ->
                        if (phase == OpenPhase.Unavailable && state.phase != HistoryPhase.Missing) {
                            onNotificationUnavailable?.invoke()
                        }
                }
            }
        }

        if (
            phase == OpenPhase.Retry && threadId != null && feedback != null && findTarget == null
        ) {
            val message =
                if (target is OpenTarget.Search && transcript != null)
                    R.string.conversation_find_unavailable
                else R.string.history_failed
            var notice by remember { mutableStateOf<Any?>(Any()) }
            notice?.let { shown ->
                PaneFeedbackRetry(
                    feedback,
                    shown,
                    stringResource(message),
                    retry = {
                        // The next read can fail before Compose draws a loading frame.
                        notice = Any()
                        retry()
                    },
                    onDismissed = { if (notice === shown) notice = null },
                )
            }
        }

        // Do not hand an unresolved jump to the viewport. It can still restore cached rows.
        ConversationOpening(
            position =
                position.takeIf {
                    target == OpenTarget.History ||
                        phase == OpenPhase.Ready ||
                        phase == OpenPhase.Positioned
                },
            messageId =
                if (findTarget != null)
                    remember(findTarget, messages) { findTarget.messageIdIn(messages) }
                else messageId,
            waitingForTarget =
                findTarget == null && target != OpenTarget.History && phase == OpenPhase.Waiting,
        )
    }
}

private fun ConversationFindTarget.messageIdIn(messages: List<ConversationMessage>): String? =
    if (isRun) messages.firstOrNull { it.message.runId == id }?.firstMessageId else id

@Composable
private fun rememberSearchPosition(
    anchor: SearchMessageAnchor,
    message: HistoryMessage,
    inlineImages: Boolean,
): ConversationFindTarget? =
    key(anchor, message, inlineImages) {
        val position by
            produceState<ConversationFindTarget?>(null) {
                value =
                    withContext(Dispatchers.Default) {
                        message.workspaceSearchTarget(anchor.range, inlineImages)
                    }
            }
        position
    }

private fun ConversationUiState.covers(checked: HistoryConfirmation): Boolean =
    generation == checked.generation &&
        (confirmation?.revision ?: 0L) >= checked.revision &&
        phase == HistoryPhase.Ready &&
        source == ChatListSource.Network

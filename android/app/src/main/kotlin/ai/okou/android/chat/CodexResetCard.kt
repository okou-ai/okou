package ai.okou.android.chat

import ai.okou.android.settings.CodexResetApprovalCard
import ai.okou.android.settings.CodexResetModel.Phase
import ai.okou.android.settings.CodexResetRequest
import ai.okou.android.settings.activeEntry
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
internal fun CodexResetCard(
    request: CodexResetRequest,
    modifier: Modifier = Modifier,
) {
    val cards = LocalConversationActionCards.current
    val model = cards?.codexResets
    if (cards == null || model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val entry = model.activeEntry(request)
    val focus =
        rememberCardOverlayFocus(
            cards,
            request,
            busy = entry.busy,
            enabled = entry.phase == Phase.Ready,
        )
    CodexResetApprovalCard(
        entry = entry,
        focusRequester = focus.requester,
        modifier = modifier.then(focus.focusTracker),
        onReview = { review -> focus.open(ConversationCardOverlay.Reset(request, review)) },
        onRetry = { model.retryReset(request) },
    )
}

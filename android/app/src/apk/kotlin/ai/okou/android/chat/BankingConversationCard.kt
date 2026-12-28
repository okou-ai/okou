package ai.okou.android.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.first

@Composable
internal fun BankingConversationCard(
    block: BankingAction,
    messageKey: String,
    modifier: Modifier = Modifier,
) {
    val cards = LocalConversationActionCards.current
    val model = cards?.apkFinancialCards?.bankingActions
    if (cards == null || model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val key =
        remember(block, messageKey) {
            BankingCardKey.forCard(block.request, messageKey, block.originalUrl)
        }
    val card = model.activeCard(key, block.request)
    val state = card.workspace
    val focus =
        rememberCardOverlayFocus(
            cards,
            key,
            busy = state.busy,
            enabled = !state.disabled && state.hasManageableAccounts,
        )
    BankingActionCard(
        key = key,
        request = block.request,
        card = card,
        model = model,
        modifier = modifier.then(focus.focusTracker),
        reviewFocusRequester = focus.requester,
        onReview = { focus.open(BankingReview(model, key, block.request)) },
    )
}

private class BankingReview(
    private val model: BankingActionModel,
    private val key: BankingCardKey,
    private val request: BankingAccessRequest,
) : FinancialReview() {
    override fun open() = model.openEditor(key, request)

    override suspend fun awaitFinancialInvalidation() {
        model.observe(key, request).first { it.workspace.disabled || it.workspace.editor == null }
        close()
    }

    override fun close() {
        model.closeEditor(key)
    }

    @Composable
    override fun Content(onBrowserUnavailable: ((String) -> Unit)?, onDismiss: () -> Unit) {
        val unavailable =
            onBrowserUnavailable?.let { report ->
                { report(request.threadId) }
            } ?: LocalConversationBrowserUnavailable.current
        CompositionLocalProvider(
            LocalConversationBrowserUnavailable provides unavailable,
        ) {
            val card = model.activeCard(key, request)
            val editor = card.workspace.editor
            if (!card.workspace.disabled && editor != null) {
                BankingAccessSheet(
                    model,
                    key,
                    request,
                    card.workspace,
                    editor,
                    card.followup,
                ) {
                    if (model.dismissEditor(key)) onDismiss()
                }
            }
        }
    }
}

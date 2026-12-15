package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConversationCardOverlay.Banking
import ai.okou.android.chat.ConversationCardOverlay.Browser
import ai.okou.android.chat.ConversationCardOverlay.Form
import ai.okou.android.chat.ConversationCardOverlay.Permissions
import ai.okou.android.chat.ConversationCardOverlay.Reset
import ai.okou.android.chat.ConversationCardOverlay.Review
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ConversationCardOverlayHost(
    cards: ConversationActionCards,
    onBrowserUnavailable: ((String) -> Unit)? = null,
) {
    // Hidden verification still needs the authorization hosts' resume/stop callbacks.
    cards.connectors?.authorization?.let { ConnectorConversationAuthorizationHost(it) }
    cards.mailDrafts?.let { MailReconnectAuthorizationHost(it) }

    val active by cards.overlay.collectAsStateWithLifecycle()
    val target = active as? Review ?: return
    key(target) {
        when (target) {
            is Browser -> {
                val model = checkNotNull(cards.browserUserActions)
                val entry = model.activeEntry(target.request)
                if (entry?.editor != null) BrowserUserActionSheet(entry, entry.editor, model)
                else LaunchedEffect(target) { cards.closeOverlay(target) }
            }
            is Form -> {
                val model = checkNotNull(cards.elicitationActions)
                val state = model.activeCard(target.request)
                if (state.editor != null) ElicitationActionSheet(state.entry, state.editor, model)
                else LaunchedEffect(target) { cards.closeOverlay(target) }
            }
            is Banking -> {
                val model = checkNotNull(cards.bankingActions)
                val unavailable =
                    onBrowserUnavailable?.let { report -> { report(target.request.threadId) } }
                        ?: LocalConversationBrowserUnavailable.current
                CompositionLocalProvider(LocalConversationBrowserUnavailable provides unavailable) {
                    val card = model.activeCard(target.key, target.request)
                    if (card.workspace.disabled)
                        LaunchedEffect(target) { cards.closeOverlay(target) }
                    else
                        BankingAccessSheet(
                            model,
                            target.key,
                            target.request,
                            card.workspace,
                            card.followup,
                        ) {
                            cards.closeOverlay(target)
                        }
                }
            }
            is Permissions -> PermissionReview(cards, target)
            is Reset -> ResetConfirmation(cards, target)
        }
    }
}

@Composable
private fun PermissionReview(cards: ConversationActionCards, target: Permissions) {
    val model = checkNotNull(cards.connectors).policy
    val action = target.request.action
    val entry =
        if (action is ConnectorConversationAction.Permissions)
            model.activeEntry(target.id, target.request)
        else null
    if (
        action !is ConnectorConversationAction.Permissions ||
            entry == null ||
            entry.request != target.request ||
            entry.followup != FollowupState.Idle ||
            entry.phase == Phase.Applied ||
            entry.phase == Phase.ReadFailed ||
            entry.phase == Phase.Unavailable
    ) {
        LaunchedEffect(target) { cards.closeOverlay(target) }
        return
    }
    PermissionReviewSheet(
        action,
        entry,
        onDismiss = { cards.closeOverlay(target) },
        onConfirm = { duration ->
            if (cards.overlay.value === target) model.confirmPolicy(target.id, entry, duration)
        },
    )
}

@Composable
private fun ResetConfirmation(cards: ConversationActionCards, target: Reset) {
    val model = checkNotNull(cards.codexResets)
    val entry = model.activeEntry(target.request)
    if (entry.phase == CodexResetModel.Phase.Unavailable) {
        LaunchedEffect(target) { cards.closeOverlay(target) }
        return
    }
    val account = entry.account
    val label = target.account.label()
    OkouConfirmationDialog(
        title = stringResource(R.string.recovery_reset_title),
        confirm = stringResource(R.string.recovery_reset_title),
        onDismiss = { cards.closeOverlay(target) },
        onConfirm = {
            if (cards.closeOverlay(target)) model.reset(target.request, target.account)
        },
        confirmEnabled =
            entry.phase == CodexResetModel.Phase.Ready &&
                account?.canReset() == true &&
                account.label() == label,
    ) {
        Text(stringResource(R.string.recovery_reset_confirmation, label))
    }
}

internal class CardOverlayFocus(val requester: FocusRequester, val open: (Review) -> Unit)

/** Keep the requester local to the initiating button, never in workspace state. */
@Composable
internal fun rememberCardOverlayFocus(
    cards: ConversationActionCards,
    key: Any,
    busy: Boolean,
    enabled: Boolean,
): CardOverlayFocus {
    val requester = remember(cards, key) { FocusRequester() }
    val input = LocalInputModeManager.current
    var pending by remember(requester) { mutableStateOf<Review?>(null) }
    pending?.let { target ->
        val active by cards.overlay.collectAsStateWithLifecycle()
        LaunchedWhenInteractive(active, busy, enabled) {
            if (active === target || busy) return@LaunchedWhenInteractive
            pending = null
            if (
                active == null &&
                    target.returnFocus &&
                    enabled &&
                    input.inputMode == InputMode.Keyboard
            ) {
                requester.requestFocus()
            }
        }
    }
    return CardOverlayFocus(requester) { target ->
        if (cards.showOverlay(target) && input.inputMode == InputMode.Keyboard) pending = target
    }
}

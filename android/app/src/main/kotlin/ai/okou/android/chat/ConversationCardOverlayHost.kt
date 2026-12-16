package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.chat.ConversationCardOverlay.Banking
import ai.okou.android.chat.ConversationCardOverlay.Browser
import ai.okou.android.chat.ConversationCardOverlay.Form
import ai.okou.android.chat.ConversationCardOverlay.Permissions
import ai.okou.android.chat.ConversationCardOverlay.RecoveryReset
import ai.okou.android.chat.ConversationCardOverlay.Reset
import ai.okou.android.chat.ConversationCardOverlay.Review
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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

    val overlayState by cards.overlayState.collectAsStateWithLifecycle()
    val target = overlayState.active as? Review ?: return
    key(target) {
        when (target) {
            is Browser -> {
                val model = checkNotNull(cards.browserUserActions)
                val entry = model.activeEntry(target.request)
                val editor = entry?.editor ?: return
                BrowserUserActionSheet(entry, editor, model) {
                    if (model.dismiss(target.request)) cards.closeOverlay(target)
                }
            }
            is Form -> {
                val model = checkNotNull(cards.elicitationActions)
                val state = model.activeCard(target.request)
                val editor = state.editor ?: return
                ElicitationActionSheet(state.entry, editor, model) {
                    if (model.dismiss(target.request)) cards.closeOverlay(target)
                }
            }
            is Banking -> {
                val model = checkNotNull(cards.bankingActions)
                val unavailable =
                    onBrowserUnavailable?.let { report ->
                        { report(target.request.threadId) }
                    } ?: LocalConversationBrowserUnavailable.current
                CompositionLocalProvider(
                    LocalConversationBrowserUnavailable provides unavailable,
                ) {
                    val card = model.activeCard(target.key, target.request)
                    val editor = card.workspace.editor
                    if (!card.workspace.disabled && editor != null) {
                        BankingAccessSheet(
                            model,
                            target.key,
                            target.request,
                            card.workspace,
                            editor,
                            card.followup,
                        ) {
                            if (model.dismissEditor(target.key)) cards.closeOverlay(target)
                        }
                    }
                }
            }
            is Permissions -> PermissionReview(cards, target)
            is Reset -> ResetConfirmation(cards, target)
            is RecoveryReset -> Unit
        }
    }
}

@Composable
private fun PermissionReview(cards: ConversationActionCards, target: Permissions) {
    val model = checkNotNull(cards.connectors).policy
    val action = target.request.action as? ConnectorConversationAction.Permissions ?: return
    val entry = model.activeEntry(target.id, target.request)
    if (entry == null || !entry.isValidPermissionOverlay(target.request)) return
    PermissionReviewSheet(
        action,
        entry,
        onDismiss = { cards.closeOverlay(target) },
        onConfirm = { duration ->
            if (cards.activeOverlay === target) model.confirmPolicy(target.id, entry, duration)
        },
    )
}

@Composable
private fun ResetConfirmation(cards: ConversationActionCards, target: Reset) {
    val model = checkNotNull(cards.codexResets)
    val entry = model.activeEntry(target.request)
    if (entry.phase == CodexResetModel.Phase.Unavailable) return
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

internal class CardOverlayFocus(
    val requester: FocusRequester,
    private val openReview: (Review) -> Unit,
    private val trackOverlay: (ConversationCardOverlay, () -> Boolean) -> Unit,
) {
    fun open(target: Review) = openReview(target)

    fun track(target: ConversationCardOverlay, open: () -> Boolean) = trackOverlay(target, open)
}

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
    val keyboard = input.inputMode == InputMode.Keyboard
    var pending by remember(requester) { mutableStateOf<ConversationCardOverlay?>(null) }
    pending?.let { target ->
        val overlayState by cards.overlayState.collectAsStateWithLifecycle()
        LaunchedWhenInteractive(target, overlayState, busy, enabled, keyboard) {
            if (overlayState.active === target) return@LaunchedWhenInteractive
            if (
                overlayState.active != null ||
                    overlayState.focusReturnTarget !== target ||
                    !keyboard
            ) {
                pending = null
                return@LaunchedWhenInteractive
            }
            if (busy) return@LaunchedWhenInteractive
            pending = null
            if (enabled) {
                requester.requestFocus()
            }
        }
    }
    return CardOverlayFocus(
        requester = requester,
        openReview = { target ->
            if (cards.showOverlay(target) && input.inputMode == InputMode.Keyboard) pending = target
        },
        trackOverlay = { target, open ->
            if (open() && input.inputMode == InputMode.Keyboard) pending = target
        },
    )
}

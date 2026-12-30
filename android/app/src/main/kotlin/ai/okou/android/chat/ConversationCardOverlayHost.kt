package ai.okou.android.chat

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.chat.ConversationCardOverlay.ExternalReview
import ai.okou.android.chat.ConversationCardOverlay.RecoveryReset
import ai.okou.android.chat.ConversationCardOverlay.Reset
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.settings.CodexResetModel
import ai.okou.android.settings.activeEntry
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ConversationCardOverlayHost(
    cards: ConversationActionCards,
    onBrowserUnavailable: ((String) -> Unit)? = null,
) {
    WorkspaceCardAuthorizations(cards)

    val overlayState by cards.overlayState.collectAsStateWithLifecycle()
    val target = overlayState.active as? ConversationReviewOverlay ?: return
    key(target) {
        when (target) {
            is ExternalReview -> ExternalCardReview(cards, target, onBrowserUnavailable)
            is Reset -> ResetConfirmation(cards, target)
            is RecoveryReset -> RecoveryResetConfirmation(cards, target)
            else -> target.Content(onBrowserUnavailable) { cards.closeOverlay(target) }
        }
    }
}

@Composable
private fun ResetConfirmation(cards: ConversationActionCards, target: Reset) {
    val model = checkNotNull(cards.codexResets)
    val entry = model.activeEntry(target.request)
    if (entry.phase == CodexResetModel.Phase.Unavailable) return
    val displayLabel =
        target.account.visibleName ?: stringResource(SettingsR.string.recovery_account)
    OkouConfirmationDialog(
        title = stringResource(SettingsR.string.recovery_reset_title),
        confirm = stringResource(SettingsR.string.recovery_reset_title),
        onDismiss = { cards.closeOverlay(target) },
        onConfirm = {
            if (cards.closeOverlay(target)) model.reset(target.request, target.account)
        },
        confirmEnabled = entry.canConfirm(target.account),
        destructive = true,
    ) {
        Text(stringResource(R.string.recovery_reset_confirmation, displayLabel))
    }
}

@Composable
private fun RecoveryResetConfirmation(cards: ConversationActionCards, target: RecoveryReset) {
    val recovery = cards.recovery ?: return
    val composer = cards.composer ?: return
    val composerTarget = target.target ?: return
    val selection = target.selection ?: return
    val failureId = target.failureId ?: return
    val account = target.account ?: return
    val read by recovery.uiState.collectAsStateWithLifecycle()
    val input by composer.uiState.collectAsStateWithLifecycle()
    if (!recoveryResetEligible(read, input, composerTarget, selection, account)) return
    val chatState = cards.chats?.uiState?.collectAsStateWithLifecycle()?.value
    val savingModel =
        composerTarget.threadId?.let { id -> chatState?.hasPendingModelSwitch(id) } == true
    val entry = input.entry(composerTarget)
    val busy = input.journal == null || composerTarget.key in input.busy
    OkouConfirmationDialog(
        title = stringResource(SettingsR.string.recovery_reset_title),
        confirm = stringResource(R.string.recovery_reset),
        onDismiss = { cards.closeOverlay(target) },
        onConfirm = {
            if (cards.closeOverlay(target)) {
                composer.confirmRecoveryReset(composerTarget, failureId, account)
            }
        },
        confirmEnabled = !busy && !savingModel && entry.pending == null,
        destructive = true,
    ) {
        Text(
            stringResource(
                R.string.recovery_reset_confirmation,
                account.visibleName ?: stringResource(SettingsR.string.recovery_account),
            ),
        )
    }
}

@Composable
internal fun rememberCardOverlayFocus(
    cards: ConversationActionCards,
    key: Any,
    busy: Boolean,
    enabled: Boolean,
    hasFocus: (() -> Boolean)? = null,
): CardOverlayFocus = rememberCardOverlayFocus(cards.overlays, key, busy, enabled, hasFocus)

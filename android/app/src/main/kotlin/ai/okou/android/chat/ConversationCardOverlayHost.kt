package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.chat.ConversationCardOverlay.Form
import ai.okou.android.chat.ConversationCardOverlay.Options
import ai.okou.android.chat.ConversationCardOverlay.RecoveryReset
import ai.okou.android.chat.ConversationCardOverlay.Reset
import ai.okou.android.chat.ConversationCardOverlay.Review
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
    WorkspaceCardAuthorizations(cards)

    val overlayState by cards.overlayState.collectAsStateWithLifecycle()
    val target = overlayState.active as? Review ?: return
    key(target) {
        when (target) {
            is ConversationCardOverlay.ExternalReview ->
                ExternalCardReview(cards, target, onBrowserUnavailable)
            is Form -> {
                val model = checkNotNull(cards.elicitationActions)
                val state = model.activeCard(target.request)
                val editor = state.editor ?: return
                ElicitationActionSheet(state.entry, editor, model) {
                    if (model.dismiss(target.request)) cards.closeOverlay(target)
                }
            }
            is Options -> {
                val model = checkNotNull(cards.optionsActions)
                val state = model.activeCard(target.request)
                if (!state.controlsDisabled && target.request.payload.options.size > 1) {
                    OptionsPickerSheet(
                        request = target.request,
                        selectedOptionId = state.selectedOption.id,
                        onSelect = { optionId ->
                            model.selectOption(target.request, optionId)
                            cards.closeOverlay(target)
                        },
                        onDismiss = { cards.closeOverlay(target) },
                    )
                }
            }
            is Reset -> ResetConfirmation(cards, target)
            is RecoveryReset -> RecoveryResetConfirmation(cards, target)
        }
    }
}

@Composable
private fun ResetConfirmation(cards: ConversationActionCards, target: Reset) {
    val model = checkNotNull(cards.codexResets)
    val entry = model.activeEntry(target.request)
    if (entry.phase == CodexResetModel.Phase.Unavailable) return
    val account = entry.account
    val label = target.account.label()
    val displayLabel = target.account.visibleLabel() ?: stringResource(R.string.recovery_account)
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
    val accountId = target.accountId ?: return
    val read by recovery.uiState.collectAsStateWithLifecycle()
    val input by composer.uiState.collectAsStateWithLifecycle()
    if (!recoveryResetEligible(read, input, composerTarget, selection, accountId)) return
    val chatState = cards.chats?.uiState?.collectAsStateWithLifecycle()?.value
    val savingModel =
        composerTarget.threadId?.let { id ->
            chatState?.conversationModelEdits?.get(id)?.pending?.any { it.isModelSwitch }
        } == true
    val entry = input.entry(composerTarget)
    val busy = input.journal == null || composerTarget.key in input.busy
    OkouConfirmationDialog(
        title = stringResource(R.string.recovery_reset_title),
        confirm = stringResource(R.string.recovery_reset),
        onDismiss = { cards.closeOverlay(target) },
        onConfirm = {
            if (cards.closeOverlay(target)) {
                composer.confirmRecoveryReset(composerTarget, failureId, accountId)
            }
        },
        confirmEnabled = !busy && !savingModel && entry.pending == null,
    ) {
        Text(
            stringResource(
                R.string.recovery_reset_confirmation,
                target.accountLabel ?: stringResource(R.string.recovery_account),
            ),
        )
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

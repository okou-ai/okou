package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.SettingsDetailRow
import ai.okou.android.WorkspaceConversationEditorActions
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.settings.ModelAccountType
import ai.okou.android.settings.rememberSubscriptionResetTime
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat

@Composable
internal fun AssistantRecoveryPanel(
    model: AssistantRecoveryModel,
    inputState: State<ComposerState>,
    composer: WorkspaceConversationEditorActions,
    target: ComposerTarget,
    failure: HistoryMessage,
    restoreOpenModelAccountsFocus: (() -> Unit)? = null,
    onOpenModelAccounts: (() -> Unit)? = null,
    onOpenClaude: (() -> Unit)? = null,
    onOpenCredits: (() -> Unit)? = null,
    onNewChat: (() -> Unit)? = null,
    savingModelState: State<Boolean>? = null,
) {
    val savingModel = savingModelState?.value == true
    val outputError =
        if (failure.status == "output.error") {
            failure.blocks
                .firstOrNull { it.kind == HistoryBlockKind.Error }
                ?.text
                ?.takeIf { it.isNotEmpty() }
        } else null
    val initialClassification =
        if (outputError != null) classifyOutputFailure(outputError, null)
        else classifyRunFailure(failure.failureReason)
    val read by model.uiState.collectAsStateWithLifecycle()
    val resetNewerNotice by
        remember(inputState, target, failure.id) {
            derivedStateOf(structuralEqualityPolicy()) {
                val matched = inputState.value.recoveryResetNewerMessage[target.key]
                matched?.threadId == target.threadId && matched?.failureId == failure.id
            }
        }
    if (read.selection?.threadId != target.threadId || read.selection?.failureId != failure.id) {
        if (resetNewerNotice) {
            ConversationFailureCard(
                failure,
                information = {
                    RecoveryNote(
                        stringResource(R.string.recovery_reset_newer_message),
                        announced = true,
                    )
                },
            )
        } else {
            ConversationFailureCard(failure)
        }
        return
    }
    fun isCurrentFailure() =
        model.selection()?.let { it.threadId == target.threadId && it.failureId == failure.id } ==
            true

    val destination =
        when (initialClassification.kind) {
            FailureKind.Terms -> onOpenClaude?.let { R.string.recovery_open_claude to it }
            FailureKind.Billing -> onOpenCredits?.let { R.string.recovery_open_credits to it }
            FailureKind.NewChat -> onNewChat?.let { UiR.string.composer_new to it }
            else -> null
        }
    if (destination != null) {
        ConversationFailureCard(
            failure,
            information = {
                if (initialClassification.kind == FailureKind.Billing) {
                    RecoveryFirstReadState(read)
                    read.data?.let { RecoveryInformation(it) }
                }
            },
        ) {
            ConversationActionButtons {
                OkouActionButton(
                    label = stringResource(destination.first),
                    treatment = OkouActionTreatment.Outline,
                    onClick = {
                        if (isCurrentFailure()) destination.second()
                    },
                )
            }
        }
        return
    }
    val canClassifyFromModel =
        outputError != null && initialClassification.kind == FailureKind.Unknown
    val openModelAccounts = onOpenModelAccounts.takeIf {
        initialClassification.kind == FailureKind.Settings
    }
    if (
        !canClassifyFromModel &&
            !initialClassification.canContinue &&
            initialClassification.kind != FailureKind.Billing &&
            openModelAccounts == null
    ) {
        ConversationFailureCard(failure)
        return
    }
    if (canClassifyFromModel && read.selection?.model == null) {
        ConversationFailureCard(failure)
        return
    }
    if (openModelAccounts != null) {
        val openFocus = remember { FocusRequester() }
        val inputMode = LocalInputModeManager.current
        val restoreFocus = restoreOpenModelAccountsFocus != null
        val onFocusRestored by rememberUpdatedState(restoreOpenModelAccountsFocus)
        LaunchedWhileInteractive(restoreFocus) {
            if (restoreFocus) {
                withFrameNanos {}
                if (openFocus.restoreFocusIfKeyboard(inputMode)) onFocusRestored?.invoke()
            }
        }
        ConversationFailureCard(failure) {
            ConversationActionButtons {
                OkouActionButton(
                    label = stringResource(R.string.recovery_open_model_accounts),
                    onClick = { if (isCurrentFailure()) openModelAccounts() },
                    treatment = OkouActionTreatment.Outline,
                    modifier = Modifier.focusRequester(openFocus),
                )
            }
        }
        return
    }
    val data = read.data
    if (
        data != null &&
            !data.classification.canContinue &&
            data.classification.kind != FailureKind.Billing
    ) {
        ConversationFailureCard(failure)
        return
    }
    val input = inputState.value
    val entry = input.entry(target)
    val busy = input.journal == null || target.key in input.busy
    val attempt = entry.recovery?.takeIf { it.selection == read.selection }
    val unresolvedOther =
        entry.recovery?.let {
            it.selection != read.selection && it.reset != null && it.outcome == null
        } == true
    val attemptReset = attempt?.reset
    val unknownReset = attemptReset != null && attempt.outcome == null
    val confirmedReset =
        data != null &&
            attemptReset?.accountId == data.usage.account?.id &&
            attemptReset != null &&
            attempt.outcome != null &&
            attempt.outcome != RecoveryResetOutcome.NOCREDIT
    val pending = entry.pending
    val hasNewerLocalPending = pending != null && pending.eventId != attempt?.send?.clientEventId
    val resetWithNewerMessage =
        resetNewerNotice || (confirmedReset && (data.hasQueuedMessage || hasNewerLocalPending))
    val showActions =
        pending == null &&
            !input.hasRejectedContinuation(attempt) &&
            attempt?.submitted != true &&
            !resetWithNewerMessage
    val recoveryEnabled = !busy && !savingModel && !unknownReset && !unresolvedOther
    val recoveryProgress = read.selection?.let(input.recovering::get)
    val account = data?.usage?.resetAccount
    val cards = LocalConversationActionCards.current
    val resetOverlayKey = RecoveryResetKey(target, failure.id, account?.id.orEmpty())
    val resetButtonVisible =
        data != null &&
            data.classification.canContinue &&
            showActions &&
            (account != null && !confirmedReset || unknownReset)
    val resetEnabled =
        !busy &&
            !savingModel &&
            !unresolvedOther &&
            (!unknownReset ||
                (data?.usage?.canResetAccount == true &&
                    attemptReset.accountId == data.usage.account?.id))
    val resetFocus =
        if (cards != null && cards.recovery != null && cards.composer != null) {
            rememberCardOverlayFocus(
                cards,
                resetOverlayKey,
                busy = busy || savingModel,
                enabled = resetEnabled && resetButtonVisible,
            )
        } else null
    fun changeModel() {
        if (isCurrentFailure()) composer.openModel()
    }
    val showInlineActions = data?.classification?.canContinue == true && showActions
    ConversationFailureCard(
        failure,
        information = {
            if (data == null && resetWithNewerMessage) {
                RecoveryNote(
                    stringResource(R.string.recovery_reset_newer_message),
                    announced = true,
                )
            } else {
                RecoveryFirstReadState(read)
            }
            if (data != null) {
                val inlineProgressButtonShown =
                    showInlineActions &&
                        when (recoveryProgress) {
                            RecoveryOperationPhase.Preparing -> data.canSend
                            RecoveryOperationPhase.Resetting,
                            RecoveryOperationPhase.CheckingReset -> resetButtonVisible
                            null -> false
                        }
                when {
                    recoveryProgress != null ->
                        if (!inlineProgressButtonShown) {
                            RecoveryNote(
                                stringResource(
                                    if (recoveryProgress == RecoveryOperationPhase.CheckingReset)
                                        SettingsR.string.recovery_checking_reset
                                    else R.string.recovery_working,
                                ),
                                announced = true,
                            )
                        }
                    unknownReset || unresolvedOther ->
                        RecoveryNote(
                            stringResource(SettingsR.string.recovery_reset_unknown),
                            announced = true,
                        )
                    attempt?.submitted == true ->
                        RecoveryNote(stringResource(R.string.recovery_submitted), announced = true)
                    resetWithNewerMessage ->
                        RecoveryNote(
                            stringResource(R.string.recovery_reset_newer_message),
                            announced = true,
                        )
                    input.recoveryFailures[target.key] == read.selection ->
                        RecoveryNote(stringResource(R.string.recovery_failed), error = true)
                    attempt?.outcome == RecoveryResetOutcome.NOCREDIT ->
                        RecoveryNote(
                            stringResource(SettingsR.string.recovery_no_credit),
                            error = true,
                        )
                }
                RecoveryInformation(data)
            }
        },
    ) {
        if (data == null && showActions && initialClassification.canChangeModel) {
            ConversationActionButtons {
                OkouActionButton(
                    label = stringResource(R.string.recovery_change_model),
                    onClick = ::changeModel,
                    enabled = recoveryEnabled,
                    treatment = OkouActionTreatment.Outline,
                )
            }
        }
        if (data != null && showInlineActions) {
            ConversationActionButtons {
                val workingLabel = stringResource(R.string.recovery_working)
                if (data.classification.canChangeModel) {
                    OkouActionButton(
                        label = stringResource(R.string.recovery_change_model),
                        onClick = ::changeModel,
                        enabled = recoveryEnabled,
                        treatment = OkouActionTreatment.Outline,
                    )
                }
                if (data.canSend) {
                    val retryLabel =
                        stringResource(
                            when (data.classification.kind) {
                                FailureKind.Timeout,
                                FailureKind.Autonomy,
                                FailureKind.OutputLimit ->
                                    CardsR.string.conversation_action_continue
                                else -> UiR.string.okou_retry
                            },
                        )
                    val preparing = recoveryProgress == RecoveryOperationPhase.Preparing
                    OkouActionButton(
                        label = if (preparing) workingLabel else retryLabel,
                        onClick = { composer.recover(target, data.selection.failureId) },
                        enabled = recoveryEnabled,
                        treatment = OkouActionTreatment.Outline,
                        layoutLabels = listOf(retryLabel, workingLabel),
                        pending = preparing,
                    )
                }
                if (resetFocus != null && resetButtonVisible) {
                    val isCheckRetry =
                        unknownReset && recoveryProgress != RecoveryOperationPhase.Resetting
                    val resetIdleLabel =
                        stringResource(
                            if (isCheckRetry) SettingsR.string.recovery_reset_retry
                            else R.string.recovery_reset,
                        )
                    val resetPendingLabel =
                        if (isCheckRetry) stringResource(SettingsR.string.recovery_checking_reset)
                        else workingLabel
                    val pendingReset =
                        recoveryProgress == RecoveryOperationPhase.Resetting ||
                            recoveryProgress == RecoveryOperationPhase.CheckingReset
                    OkouActionButton(
                        label = if (pendingReset) resetPendingLabel else resetIdleLabel,
                        onClick = {
                            if (unknownReset)
                                composer.checkRecoveryReset(
                                    target,
                                    failure.id,
                                    attemptReset.idempotencyKey,
                                )
                            else if (account != null && composer.canOpenPanel())
                                resetFocus.open(
                                    ConversationCardOverlay.RecoveryReset(
                                        key = resetOverlayKey,
                                        target = target,
                                        selection = read.selection,
                                        failureId = failure.id,
                                        account = account.reviewedRecoveryAccount(),
                                    ),
                                )
                        },
                        modifier = resetFocus.modifier,
                        enabled = resetEnabled,
                        treatment = OkouActionTreatment.Outline,
                        layoutLabels = listOf(resetIdleLabel, resetPendingLabel),
                        pending = pendingReset,
                    )
                }
            }
        }
    }
}

internal fun recoveryResetEligible(
    read: FailureRecoveryState,
    input: ComposerState,
    target: ComposerTarget,
    selection: RecoverySelection,
    account: ReviewedRecoveryAccount,
): Boolean {
    if (read.selection != selection) return false
    val data = read.data ?: return false
    if (!data.classification.canContinue) return false
    if (data.usage.resetAccount?.reviewedRecoveryAccount() != account) return false
    val entry = input.entry(target)
    val attempt = entry.recovery?.takeIf { it.selection == read.selection }
    val unknownReset = attempt?.reset != null && attempt.outcome == null
    val confirmedReset =
        attempt?.reset?.accountId == data.usage.account?.id &&
            attempt?.reset != null &&
            attempt.outcome != null &&
            attempt.outcome != RecoveryResetOutcome.NOCREDIT
    return !unknownReset && !confirmedReset
}

internal data class RecoveryFact(val label: String, val value: String)

@Composable
internal fun RecoveryInformation(data: FailureRecoveryData) {
    val locale = LocalConfiguration.current.locales[0]
    val integer = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val balance =
        remember(locale) {
            NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }
        }
    val facts = buildList {
        data.usage.account?.visibleName?.let {
            add(RecoveryFact(stringResource(SettingsR.string.recovery_account), it))
        }
        for (value in data.usage.resetTimes) {
            rememberSubscriptionResetTime(value)?.let {
                add(RecoveryFact(stringResource(SettingsR.string.recovery_reset_time), it))
            }
        }
        data.usage.account
            ?.takeIf { it.type == ModelAccountType.CODEX_OAUTH_TOKEN }
            ?.subscriptionResetCredits
            ?.let {
                add(
                    RecoveryFact(
                        stringResource(SettingsR.string.settings_account_reset_available),
                        integer.format(it),
                    ),
                )
            }
        data.billing?.let {
            add(RecoveryFact(stringResource(R.string.recovery_billing), balance.format(it.credits)))
        }
    }
    RecoveryFacts(facts)
}

@Composable
private fun RecoveryFacts(facts: List<RecoveryFact>) {
    if (facts.isEmpty()) return
    Column(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (fact in facts) {
            SettingsDetailRow(fact.label, fact.value)
        }
    }
}

@Composable
private fun RecoveryFirstReadState(read: FailureRecoveryState) {
    if (read.phase == ChatReadPhase.Loading && read.data == null) {
        ConversationActionSkeleton(
            read.selection,
            "assistant_recovery_skeleton",
            R.string.recovery_loading,
            topPadding = 8.dp,
            lineStyle = MaterialTheme.typography.bodyLarge,
        )
    }
    if (read.phase == ChatReadPhase.Failed && read.data == null) {
        RecoveryNote(stringResource(R.string.recovery_read_failed), announced = true)
    }
}

@Composable
private fun RecoveryNote(text: String, error: Boolean = false, announced: Boolean = error) {
    ConversationActionNote(text, error = error, announced = announced)
}

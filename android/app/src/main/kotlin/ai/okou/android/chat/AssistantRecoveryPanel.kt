package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.settings.modelAccountQuotaLabel
import ai.okou.android.settings.quotas
import ai.okou.android.settingsDetailsStacked
import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
fun AssistantRecoveryPanel(
    model: AssistantRecoveryModel,
    composer: ChatComposerModel,
    target: ComposerTarget,
    failure: HistoryMessage,
    restoreOpenModelAccountsFocus: (() -> Unit)? = null,
    onOpenModelAccounts: ((restoreFocus: Boolean) -> Unit)? = null,
    onOpenClaude: (() -> Unit)? = null,
    onOpenCredits: (() -> Unit)? = null,
    onNewChat: (() -> Unit)? = null,
    onChangeModel: (() -> Unit)? = null,
    listState: State<ChatListUiState>? = null,
) {
    val savingModel by
        remember(listState, target.threadId) {
            derivedStateOf(structuralEqualityPolicy()) {
                target.threadId?.let { id ->
                    listState?.value?.conversationModelEdits?.get(id)?.pending?.any {
                        it.isModelSwitch
                    }
                } == true
            }
        }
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
        remember(composer, target.key, target.threadId, failure.id) {
                composer.uiState
                    .map { state ->
                        val matched = state.recoveryResetNewerMessage[target.key]
                        matched != null &&
                            matched.threadId == target.threadId &&
                            matched.failureId == failure.id
                    }
                    .distinctUntilChanged()
            }
            .collectAsStateWithLifecycle(
                remember(composer, target.key, target.threadId, failure.id) {
                    val matched = composer.uiState.value.recoveryResetNewerMessage[target.key]
                    matched != null &&
                        matched.threadId == target.threadId &&
                        matched.failureId == failure.id
                },
            )
    if (read.selection?.threadId != target.threadId || read.selection?.failureId != failure.id) {
        if (resetNewerNotice) {
            ConversationFailureCard(failure) {
                RecoveryNote(
                    stringResource(R.string.recovery_reset_newer_message),
                    announced = true,
                )
            }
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
        ConversationFailureCard(failure) {
            if (initialClassification.kind == FailureKind.Billing) {
                RecoveryFirstReadState(read)
                read.data?.let { RecoveryInformation(it) }
            }
            ConversationActionButtons {
                Button(
                    onClick = {
                        if (isCurrentFailure()) destination.second()
                    },
                ) {
                    Text(stringResource(destination.first))
                }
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
        var openFocused by remember { mutableStateOf(false) }
        val restoreFocus = restoreOpenModelAccountsFocus != null
        val onFocusRestored by rememberUpdatedState(restoreOpenModelAccountsFocus)
        LaunchedWhileInteractive(restoreFocus) {
            if (restoreFocus) {
                withFrameNanos {}
                if (openFocus.requestFocus()) onFocusRestored?.invoke()
            }
        }
        ConversationFailureCard(failure) {
            ConversationActionButtons {
                Button(
                    onClick = { if (isCurrentFailure()) openModelAccounts(openFocused) },
                    modifier =
                        Modifier.focusRequester(openFocus).onFocusChanged {
                            openFocused = it.isFocused
                        },
                ) {
                    Text(stringResource(R.string.recovery_open_model_accounts))
                }
            }
        }
        return
    }
    val resolvedData = read.data
    if (
        resolvedData != null &&
            !resolvedData.classification.canContinue &&
            resolvedData.classification.kind != FailureKind.Billing
    ) {
        ConversationFailureCard(failure)
        return
    }
    val input by composer.uiState.collectAsStateWithLifecycle()
    val entry = input.entry(target)
    val busy = input.journal == null || target.key in input.busy
    val attempt = entry.recovery?.takeIf { it.selection == read.selection }
    val unresolvedOther =
        entry.recovery?.let {
            it.selection != read.selection && it.reset != null && it.outcome == null
        } == true
    val unknownReset = attempt?.reset != null && attempt.outcome == null
    val confirmedReset =
        resolvedData != null &&
            attempt?.reset?.accountId == resolvedData.account?.id &&
            attempt?.reset != null &&
            attempt.outcome != null &&
            attempt.outcome != ResetSubscriptionResultOutcome.NOCREDIT
    val hasNewerLocalPending =
        entry.pending != null && entry.pending.eventId != attempt?.send?.clientEventId
    val resetWithNewerMessage =
        resetNewerNotice ||
            (confirmedReset && (resolvedData.hasQueuedMessage || hasNewerLocalPending))
    val showActions =
        entry.pending == null &&
            !input.hasRejectedContinuation(attempt) &&
            attempt?.submitted != true &&
            !resetWithNewerMessage
    val recoveryEnabled = !busy && !savingModel && !unknownReset && !unresolvedOther
    val recoveryProgress = read.selection?.let(input.recovering::get)
    val account = read.data?.resetAccount
    val cards = LocalConversationActionCards.current
    val canHostResetOverlay = cards != null && cards.recovery != null && cards.composer != null
    val resetOverlayKey = RecoveryResetKey(target, failure.id, account?.id.orEmpty())
    var localConfirmReset by
        remember(read.selection, account?.id, unknownReset, confirmedReset) {
            mutableStateOf(false)
        }
    val canShowResetDialog =
        account != null &&
            !unknownReset &&
            !confirmedReset &&
            resolvedData?.classification?.canContinue == true
    val resetButtonVisible =
        resolvedData != null &&
            resolvedData.classification.canContinue &&
            showActions &&
            (resolvedData.resetAccount != null && !confirmedReset || unknownReset)
    val resetEnabled =
        !busy &&
            !savingModel &&
            !unresolvedOther &&
            (!unknownReset || attempt.reset.accountId == read.data?.account?.id)
    val resetFocus =
        if (canHostResetOverlay) {
            rememberCardOverlayFocus(
                cards,
                resetOverlayKey,
                busy = busy || savingModel,
                enabled = resetEnabled && resetButtonVisible,
            )
        } else null
    if (canShowResetDialog && !canHostResetOverlay && localConfirmReset) {
        OkouConfirmationDialog(
            title = stringResource(R.string.recovery_reset_title),
            confirm = stringResource(R.string.recovery_reset),
            onDismiss = { localConfirmReset = false },
            onConfirm = {
                localConfirmReset = false
                composer.confirmRecoveryReset(target, failure.id, account.id)
            },
            confirmEnabled = !busy && !savingModel && entry.pending == null,
        ) {
            Text(
                stringResource(
                    R.string.recovery_reset_confirmation,
                    account.visibleLabel() ?: stringResource(R.string.recovery_account),
                ),
            )
        }
    }
    val changeModel = onChangeModel?.let { open -> { if (isCurrentFailure()) open() } }
    ConversationFailureCard(failure) {
        if (read.data == null && resetWithNewerMessage) {
            RecoveryNote(stringResource(R.string.recovery_reset_newer_message), announced = true)
        } else {
            RecoveryFirstReadState(read)
        }
        val data = read.data
        if (
            data == null &&
                showActions &&
                initialClassification.canChangeModel &&
                changeModel != null
        ) {
            ConversationActionButtons {
                Button(onClick = changeModel, enabled = recoveryEnabled) {
                    Text(stringResource(R.string.recovery_change_model))
                }
            }
        }
        if (data != null) {
            RecoveryInformation(data)
            val showInlineActions = data.classification.canContinue && showActions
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
                                    R.string.recovery_checking_reset
                                else R.string.recovery_working,
                            ),
                            announced = true,
                        )
                    }
                unknownReset || unresolvedOther ->
                    RecoveryNote(
                        stringResource(R.string.recovery_reset_unknown),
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
                attempt?.outcome == ResetSubscriptionResultOutcome.NOCREDIT ->
                    RecoveryNote(stringResource(R.string.recovery_no_credit), error = true)
            }
            if (showInlineActions)
                ConversationActionButtons {
                    val workingLabel = stringResource(R.string.recovery_working)
                    if (data.canSend) {
                        val primaryLabel =
                            stringResource(
                                when (data.classification.kind) {
                                    FailureKind.Retryable,
                                    FailureKind.Capacity,
                                    FailureKind.Unavailable -> R.string.recovery_retry
                                    else -> R.string.recovery_continue
                                },
                            )
                        val preparing = recoveryProgress == RecoveryOperationPhase.Preparing
                        OkouActionButton(
                            label = if (preparing) workingLabel else primaryLabel,
                            onClick = { composer.recover(target, data.selection.failureId) },
                            enabled = recoveryEnabled,
                            layoutLabels = listOf(primaryLabel, workingLabel),
                            retainDisabledFocus = preparing,
                        )
                    }
                    if (data.classification.canChangeModel && changeModel != null) {
                        val label = stringResource(R.string.recovery_change_model)
                        if (data.canSend)
                            OutlinedButton(onClick = changeModel, enabled = recoveryEnabled) {
                                Text(label)
                            }
                        else
                            Button(onClick = changeModel, enabled = recoveryEnabled) { Text(label) }
                    }
                    if (data.resetAccount != null && !confirmedReset || unknownReset) {
                        val isCheckRetry =
                            unknownReset && recoveryProgress != RecoveryOperationPhase.Resetting
                        val resetIdleLabel =
                            stringResource(
                                if (isCheckRetry) R.string.recovery_reset_retry
                                else R.string.recovery_reset,
                            )
                        val resetPendingLabel =
                            if (isCheckRetry) stringResource(R.string.recovery_checking_reset)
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
                                        attempt.reset.idempotencyKey,
                                    )
                                else if (resetFocus != null && account != null)
                                    resetFocus.open(
                                        ConversationCardOverlay.RecoveryReset(
                                            key = resetOverlayKey,
                                            target = target,
                                            selection = read.selection,
                                            failureId = failure.id,
                                            accountId = account.id,
                                            accountLabel = account.visibleLabel(),
                                        ),
                                    )
                                else localConfirmReset = true
                            },
                            modifier =
                                resetFocus?.let { Modifier.focusRequester(it.requester) }
                                    ?: Modifier,
                            enabled = resetEnabled,
                            treatment = OkouActionTreatment.Outline,
                            layoutLabels = listOf(resetIdleLabel, resetPendingLabel),
                            retainDisabledFocus = pendingReset,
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
    accountId: String,
): Boolean {
    if (read.selection != selection) return false
    val data = read.data ?: return false
    if (!data.classification.canContinue) return false
    val account = data.resetAccount ?: return false
    if (account.id != accountId) return false
    val entry = input.entry(target)
    val attempt = entry.recovery?.takeIf { it.selection == read.selection }
    val unknownReset = attempt?.reset != null && attempt.outcome == null
    val confirmedReset =
        attempt?.reset?.accountId == data.account?.id &&
            attempt?.reset != null &&
            attempt.outcome != null &&
            attempt.outcome != ResetSubscriptionResultOutcome.NOCREDIT
    return !unknownReset && !confirmedReset
}

private data class RecoveryFact(val label: String, val value: String)

@Composable
internal fun RecoveryInformation(data: FailureRecoveryData) {
    val locale = LocalConfiguration.current.locales[0]
    val integer = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val balance =
        remember(locale) {
            NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }
        }
    val facts = buildList {
        data.account?.visibleLabel()?.let {
            add(RecoveryFact(stringResource(R.string.recovery_account), it))
        }
        for (value in data.resetTimes) {
            recoveryDate(value)?.let {
                add(RecoveryFact(stringResource(R.string.recovery_reset_time), it))
            }
        }
        data.account?.subscriptionResetCredits?.let {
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
internal fun CodexResetInformation(account: RecoverySubscriptionsSubscriptionsItem) {
    val locale = LocalConfiguration.current.locales[0]
    val percent =
        remember(locale) {
            NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }
        }
    val integer = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val quotas = remember(account) { account.quotas() }
    val facts = buildList {
        account.visibleLabel()?.let {
            add(RecoveryFact(stringResource(R.string.recovery_account), it))
        }
        for (quota in quotas) {
            quota.remaining?.let {
                add(RecoveryFact(modelAccountQuotaLabel(quota), percent.format(it / 100)))
            }
        }
        recoveryDate(account.subscriptionNextResetAt)?.let {
            add(RecoveryFact(stringResource(R.string.recovery_reset_time), it))
        }
        account.subscriptionResetCredits?.let {
            add(
                RecoveryFact(
                    stringResource(SettingsR.string.settings_account_reset_available),
                    integer.format(it),
                ),
            )
        }
    }
    RecoveryFacts(facts)
}

@Composable
private fun recoveryDate(value: String?): String? {
    val context = LocalContext.current
    val time = remember(value) { value?.let { runCatching { chatTime(it) }.getOrNull() } }
    return time?.let {
        DateUtils.formatDateTime(
            context,
            it,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
        )
    }
}

@Composable
private fun RecoveryFacts(facts: List<RecoveryFact>) {
    if (facts.isEmpty()) return
    val style = MaterialTheme.typography.bodyMedium
    val valueStyle = style.copy(fontFeatureSettings = "tnum")
    val stacked = settingsDetailsStacked()
    Column(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(if (stacked) 8.dp else 4.dp),
    ) {
        for (fact in facts) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                maxItemsInEachRow = if (stacked) 1 else 2,
            ) {
                Text(
                    fact.label,
                    style = style,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    fact.value,
                    style = valueStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
internal fun AssistantFailureCard(reason: String?, content: @Composable () -> Unit = {}) {
    val copy = assistantRunFailureCopy(reason)
    FailureFeedbackCard(copy.title, description = copy.description, content = content)
}

@Composable
internal fun FailureFeedbackCard(
    @StringRes title: Int?,
    modifier: Modifier = Modifier,
    @StringRes description: Int? = null,
    testTag: String = "conversation_failure_card",
    titleText: String? = null,
    content: @Composable () -> Unit = {},
) {
    ConversationActionCard(
        title = title,
        modifier = modifier,
        description = description,
        testTag = testTag,
        titleText = titleText,
        content = content,
    )
}

@Composable
private fun RecoveryFirstReadState(read: FailureRecoveryState) {
    if (read.phase == ChatReadPhase.Loading && read.data == null) {
        ConversationActionSkeleton(
            read.selection,
            "assistant_recovery_skeleton",
            R.string.recovery_loading,
            topPadding = 8.dp,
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

package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import ai.okou.android.connectors.ConnectorPolicyMenuRow
import ai.okou.android.core.ui.R as UiR
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource

@Composable
internal fun BankingAccessSheet(
    model: BankingActionModel,
    key: BankingCardKey,
    request: BankingAccessRequest,
    state: BankingState,
    editor: BankingEditor,
    followup: FollowupState,
    dismiss: () -> Unit,
) {
    val matches = state.matches(request)
    val draft = editor.selectedAccountIds
    val duration = editor.duration
    val activeGrant = state.activeGrant
    val confirmingRevoke = editor.confirmingRevoke?.takeIf { it == activeGrant }
    val showEditor = draft != null || !matches
    val healthy = state.healthyAccounts
    val healthyIds = state.healthyAccountIds
    val ids = draft.orEmpty().filterTo(linkedSetOf()) { it in healthyIds }
    val enabled = !state.busy && !state.disabled
    val showsSheetConnectButton = showEditor && healthy.isEmpty()
    val matchesActiveCard =
        state.activeWriteCardId == null || state.activeWriteCardId == key.clientEventId
    val connectingGeneral =
        state.activeWrite == BankingWrite.Connect &&
            state.activeConnectInstitutionId == null &&
            matchesActiveCard
    val revoking = state.activeWrite == BankingWrite.Revoke && matchesActiveCard
    SettingsSheet(
        title = stringResource(R.string.banking_title),
        onDismiss = dismiss,
        contentKey = key,
        dismissible = !state.busy,
        pinActions = true,
        fullScreenInShortWindow = true,
        animateSize = true,
        actionStatusHeight = conversationFormFooterAllowance(),
        actions = {
            ConversationFormFooter(
                statusLabels = bankingFormStatusLabels,
                status = {
                    BankingStatusNote(
                        state,
                        followup,
                        request,
                        includeGrantSummary = false,
                        showConnectProgress = !(showsSheetConnectButton && connectingGeneral),
                        showRevokeProgress = activeGrant == null || !revoking,
                        showRepairNotice = false,
                    )
                },
            ) {
                val confirmLabel =
                    when {
                        followup == FollowupState.Sending ->
                            stringResource(UiR.string.composer_sending)
                        state.activeWrite == BankingWrite.Save ->
                            stringResource(UiR.string.settings_saving)
                        showEditor -> stringResource(R.string.banking_allow)
                        followup.isReceipt -> null
                        else -> stringResource(UiR.string.conversation_action_continue)
                    }
                OkouFormActions(
                    cancelLabel =
                        stringResource(
                            if (confirmLabel != null) UiR.string.settings_cancel
                            else UiR.string.updates_close,
                        ),
                    confirmLabel = confirmLabel,
                    cancel = dismiss,
                    confirm = {
                        if (showEditor) model.saveEditorGrant(key)
                        else model.continueRequest(key, request)
                    },
                    confirmEnabled =
                        enabled && (if (showEditor) ids.isNotEmpty() else !followup.isReceipt),
                    cancelEnabled = !state.busy,
                    confirmLayoutLabels =
                        listOf(
                            stringResource(R.string.banking_allow),
                            stringResource(UiR.string.settings_saving),
                            stringResource(UiR.string.composer_sending),
                            stringResource(UiR.string.conversation_action_continue),
                        ),
                    keepConfirmFocusWhilePending =
                        state.activeWrite == BankingWrite.Save || followup == FollowupState.Sending,
                )
            }
        },
    ) {
        ConversationActionText(request.reason)
        ConversationActionText(stringResource(R.string.banking_scope))
        BankingGrantSummary(state, request)
        for (institution in state.status?.connection?.repairInstitutions.orEmpty()) key(
            institution.institutionLoginId,
        ) {
            ListItem(
                modifier = Modifier.fillMaxWidth(),
                colors =
                    ListItemDefaults.colors(
                        containerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                    ),
                supportingContent = {
                    Text(
                        stringResource(R.string.banking_repair_needed),
                        color =
                            if (enabled) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                    )
                },
                trailingContent = {
                    val repairing =
                        state.activeWrite == BankingWrite.Connect &&
                            state.activeConnectInstitutionId == institution.institutionLoginId &&
                            matchesActiveCard
                    OkouActionButton(
                        label = stringResource(R.string.banking_repair),
                        onClick = { model.startConnect(key, institution.institutionLoginId) },
                        enabled = enabled,
                        treatment = OkouActionTreatment.Text,
                        retainDisabledFocus = repairing,
                    )
                },
            ) {
                Text(
                    institution.institutionName?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.banking_institution),
                )
            }
        }
        if (showEditor) {
            if (healthy.isEmpty()) {
                val connectLabel = stringResource(R.string.banking_connect)
                val connectingLabel = stringResource(R.string.banking_connecting)
                ConversationActionText(stringResource(R.string.banking_no_accounts))
                OkouActionButton(
                    label = if (connectingGeneral) connectingLabel else connectLabel,
                    onClick = { model.startConnect(key) },
                    enabled = enabled,
                    treatment = OkouActionTreatment.Text,
                    layoutLabels = listOf(connectLabel, connectingLabel),
                    retainDisabledFocus = connectingGeneral,
                )
            }
            for (account in healthy) key(account.id) {
                val details =
                    listOfNotNull(
                            account.institutionName?.takeIf { it.isNotBlank() },
                            account.type?.takeIf { it.isNotBlank() },
                            account.last4
                                ?.takeIf { it.isNotBlank() }
                                ?.let {
                                    stringResource(R.string.banking_last_four, it)
                                },
                        )
                        .joinToString(" · ")
                ConversationFieldCheckbox(
                    label =
                        account.name?.takeIf { it.isNotBlank() }
                            ?: account.institutionName?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.settings_account),
                    checked = account.id in ids,
                    enabled = enabled,
                    supportingText = details.takeIf { it.isNotEmpty() },
                ) { next ->
                    model.toggleAccount(key, account.id, next)
                }
            }
            ConnectorPolicyMenuRow(
                enabled = enabled,
                supportingContent = { Text(stringResource(duration.label)) },
                items = { close ->
                    SaveBankingGrantRequestDuration.entries.map { choice ->
                        WorkspaceMenuItem(
                            stringResource(choice.label),
                            selected = choice == duration,
                            key = choice,
                        ) {
                            close()
                            model.selectDuration(key, choice)
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.banking_duration))
            }
        }
        if (activeGrant != null) {
            val revokeLabel = stringResource(R.string.banking_revoke)
            val revokingLabel = stringResource(R.string.banking_revoking)
            ConversationActionButtons {
                if (!showEditor)
                    TextButton(
                        onClick = { model.beginChange(key, activeGrant) },
                        enabled = enabled,
                    ) {
                        Text(stringResource(R.string.banking_change))
                    }
                OkouActionButton(
                    label = if (revoking) revokingLabel else revokeLabel,
                    onClick = { model.beginRevoke(key, activeGrant) },
                    enabled = enabled,
                    treatment = OkouActionTreatment.Text,
                    layoutLabels = listOf(revokeLabel, revokingLabel),
                    retainDisabledFocus = revoking,
                )
            }
        }
    }
    if (confirmingRevoke != null) {
        OkouConfirmationDialog(
            title = stringResource(R.string.banking_revoke_title),
            confirm = stringResource(R.string.banking_revoke),
            onDismiss = { model.dismissRevoke(key) },
            onConfirm = { model.confirmRevoke(key, confirmingRevoke) },
            confirmEnabled = enabled,
            destructive = true,
        ) {
            Text(stringResource(R.string.banking_revoke_body))
        }
    }
}

private val bankingFormStatusLabels =
    listOf(
        R.string.banking_connecting,
        R.string.banking_revoking,
        R.string.chat_connector_followup_failed,
        R.string.banking_write_failed,
        R.string.banking_connect_start_failed,
        R.string.banking_revoke_failed,
        R.string.banking_read_failed,
        UiR.string.conversation_action_followup_sent,
        UiR.string.chat_followup_rejected,
        UiR.string.chat_followup_revoked,
        R.string.banking_pending,
        R.string.banking_connect_failed,
        UiR.string.access_expired,
    )

private val SaveBankingGrantRequestDuration.label
    get() =
        when (this) {
            SaveBankingGrantRequestDuration.VALUE_1H -> R.string.banking_hour
            SaveBankingGrantRequestDuration.VALUE_24H -> R.string.banking_day
            SaveBankingGrantRequestDuration.VALUE_7D -> R.string.banking_week
            SaveBankingGrantRequestDuration.VALUE_30D -> R.string.banking_month
        }

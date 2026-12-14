package ai.okou.android.chat

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import ai.okou.android.connectors.ConnectorPolicyMenuRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

@Composable
internal fun BankingAccessSheet(
    model: BankingActionModel,
    key: BankingCardKey,
    request: BankingAccessRequest,
    state: BankingState,
    followup: FollowupState,
    dismiss: () -> Unit,
) {
    val matches = state.matches(request)
    // A null draft shows the summary. Only Change may prefill a selection.
    var draft by
        remember(model, key, state.saveRevision) {
            mutableStateOf<Set<BankingAccountChoice>?>(if (matches) null else emptySet())
        }
    var duration by
        remember(model, key) { mutableStateOf(SaveBankingGrantRequestDuration.VALUE_7D) }
    val activeGrant = state.activeGrant
    var confirmingRevoke by remember(model, key, activeGrant) { mutableStateOf(false) }
    val showEditor = draft != null || !matches
    val healthy = state.healthyAccounts
    // Two actions can arrive before the next frame. Read the draft again on each action.
    fun selectedAccounts() = draft.orEmpty().filterTo(linkedSetOf()) { state.choices[it.id] === it }
    val ids = selectedAccounts()
    val enabled = !state.busy && state.unconfirmed == null && !state.disabled
    val needsCheck =
        state.unconfirmed != null || (!showEditor && followup == FollowupState.Unconfirmed)
    LaunchedEffect(matches) {
        if (!matches && draft == null) draft = emptySet()
    }
    SettingsSheet(
        title = stringResource(R.string.banking_title),
        onDismiss = dismiss,
        contentKey = key,
        dismissible = !state.busy,
        pinActions = true,
        fullScreenInShortWindow = true,
        actionStatusHeight = conversationFormFooterAllowance(),
        actions = {
            ConversationFormFooter(
                statusLabels = bankingFormStatusLabels,
                status = {
                    BankingStatusNote(state, followup, request, includeGrantSummary = false)
                },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(R.string.settings_cancel),
                    confirmLabel =
                        when {
                            followup == FollowupState.Sending ->
                                stringResource(R.string.composer_sending)
                            state.busy -> stringResource(R.string.settings_saving)
                            needsCheck ->
                                stringResource(R.string.conversation_action_check_status)
                            showEditor -> stringResource(R.string.banking_allow)
                            followup.isSettled -> null
                            else -> stringResource(R.string.conversation_action_continue)
                        },
                    cancel = dismiss,
                    confirm = {
                        when {
                            needsCheck -> model.refresh()
                            showEditor ->
                                model.saveGrant(key, request, selectedAccounts(), duration)
                            else -> model.continueRequest(key, request)
                        }
                    },
                    confirmEnabled =
                        !state.busy &&
                            !state.disabled &&
                            (if (needsCheck) !state.reading
                            else if (showEditor) ids.isNotEmpty()
                            else state.matches(request) && !followup.isSettled),
                    cancelEnabled = !state.busy,
                    confirmLayoutLabels =
                        listOf(
                            stringResource(R.string.banking_allow),
                            stringResource(R.string.settings_saving),
                            stringResource(R.string.composer_sending),
                            stringResource(R.string.conversation_action_check_status),
                            stringResource(R.string.conversation_action_continue),
                        ),
                    keepConfirmFocusWhilePending = state.busy,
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
                supportingContent = { Text(stringResource(R.string.banking_repair_needed)) },
                trailingContent = {
                    TextButton(
                        onClick = { model.startConnect(key, institution.institutionLoginId) },
                        enabled = enabled,
                    ) {
                        Text(stringResource(R.string.banking_repair))
                    }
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
                ConversationActionText(stringResource(R.string.banking_no_accounts))
                TextButton(
                    onClick = { model.startConnect(key) },
                    enabled = enabled,
                ) {
                    Text(stringResource(R.string.banking_connect))
                }
            }
            for (account in healthy) key(account.id) {
                val choice = state.choices.getValue(account.id)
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
                    checked = choice in ids,
                    enabled = enabled,
                    supportingText = details.takeIf { it.isNotEmpty() },
                ) { next ->
                    val current = selectedAccounts()
                    draft = if (next) current + choice else current - choice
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
                            duration = choice
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.banking_duration))
            }
        }
        if (activeGrant != null) {
            ConversationActionButtons {
                if (!showEditor)
                    TextButton(
                        onClick = {
                            if (!model.recheckGrant(activeGrant)) return@TextButton
                            draft =
                                state.activeGrantAccountIds.mapTo(linkedSetOf()) {
                                    state.choices.getValue(it)
                                }
                        },
                        enabled = enabled,
                    ) {
                        Text(stringResource(R.string.banking_change))
                    }
                TextButton(
                    onClick = { confirmingRevoke = true },
                    enabled = enabled,
                ) {
                    Text(stringResource(R.string.banking_revoke))
                }
            }
        }
    }
    if (confirmingRevoke && activeGrant != null)
        OkouConfirmationDialog(
            title = stringResource(R.string.banking_revoke_title),
            confirm = stringResource(R.string.banking_revoke),
            onDismiss = { confirmingRevoke = false },
            onConfirm = {
                confirmingRevoke = false
                model.revokeGrant(key, activeGrant)
            },
            confirmEnabled = enabled,
            destructive = true,
        ) {
            Text(stringResource(R.string.banking_revoke_body))
        }
}

private val bankingFormStatusLabels =
    listOf(
        R.string.banking_unconfirmed,
        R.string.banking_followup_unconfirmed,
        R.string.banking_write_failed,
        R.string.banking_read_failed,
        R.string.conversation_action_followup_sent,
        R.string.chat_followup_rejected,
        R.string.chat_followup_revoked,
        R.string.banking_pending,
        R.string.banking_connect_failed,
        R.string.access_expired,
        R.string.banking_repair_needed,
    )

private val SaveBankingGrantRequestDuration.label
    get() =
        when (this) {
            SaveBankingGrantRequestDuration.VALUE_1H -> R.string.banking_hour
            SaveBankingGrantRequestDuration.VALUE_24H -> R.string.banking_day
            SaveBankingGrantRequestDuration.VALUE_7D -> R.string.banking_week
            SaveBankingGrantRequestDuration.VALUE_30D -> R.string.banking_month
        }

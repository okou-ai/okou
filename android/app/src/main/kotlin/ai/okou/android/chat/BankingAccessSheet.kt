package ai.okou.android.chat

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import ai.okou.android.connectors.ConnectorPolicyMenuRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun BankingAccessSheet(
    model: BankingActionModel,
    key: BankingCardKey,
    request: BankingAccessRequest,
    state: BankingState,
    dismiss: () -> Unit,
) {
    var selected by remember(model, key) { mutableStateOf<Set<String>?>(null) }
    var duration by
        remember(model, key) { mutableStateOf(SaveBankingGrantRequestDuration.VALUE_7D) }
    var editing by remember(model, key) { mutableStateOf(!state.matches(request)) }
    var submitting by remember(model, key) { mutableStateOf(false) }
    var confirmingRevoke by remember(model, key) { mutableStateOf(false) }
    val showEditor = editing || !state.matches(request)
    val healthy = state.healthyAccounts
    val ids =
        (selected ?: state.activeGrant?.accountIds?.toSet() ?: healthy.map { it.id }.toSet())
            .intersect(healthy.map { it.id }.toSet())
    val enabled = !state.busy && state.unconfirmed == null && !state.disabled
    LaunchedEffect(state.busy, state.unconfirmed, state.writeFailed, submitting) {
        if (submitting && !state.busy) {
            if (state.unconfirmed == null && !state.writeFailed && state.matches(request))
                editing = false
            submitting = false
        }
    }
    SettingsSheet(
        title = stringResource(R.string.banking_title),
        onDismiss = dismiss,
        contentKey = key,
        pinActions = true,
        fullScreenInShortWindow = true,
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(R.string.settings_cancel),
                confirmLabel =
                    stringResource(
                        when {
                            state.continuations[key.clientEventId] == BankingContinuation.Sending ->
                                R.string.composer_sending
                            state.busy -> R.string.settings_saving
                            state.unconfirmed != null -> R.string.banking_check
                            showEditor -> R.string.banking_allow
                            else -> R.string.banking_continue
                        },
                    ),
                cancel = dismiss,
                confirm = {
                    when {
                        state.unconfirmed != null -> model.refresh()
                        showEditor -> {
                            submitting = true
                            model.saveGrant(key, request, ids, duration)
                        }
                        else -> model.continueRequest(key, request)
                    }
                },
                confirmEnabled =
                    !state.busy &&
                        !state.disabled &&
                        (if (state.unconfirmed != null) !state.reading
                        else if (showEditor) ids.isNotEmpty()
                        else
                            state.matches(request) &&
                                state.continuations[key.clientEventId] != BankingContinuation.Sent),
                confirmLayoutLabels =
                    listOf(
                        stringResource(R.string.banking_allow),
                        stringResource(R.string.settings_saving),
                        stringResource(R.string.composer_sending),
                        stringResource(R.string.banking_check),
                        stringResource(R.string.banking_continue),
                    ),
                keepConfirmFocusWhilePending = state.busy,
            )
        },
    ) {
        androidx.compose.foundation.layout.Column(Modifier.padding(horizontal = 16.dp)) {
            ConversationActionText(request.reason)
            ConversationActionText(stringResource(R.string.banking_scope))
            BankingStatusNote(state, key)
        }
        for (institution in state.status?.connection?.repairInstitutions.orEmpty()) key(
            institution.institutionLoginId,
        ) {
            ListItem(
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
                Text(institution.institutionName ?: stringResource(R.string.banking_institution))
            }
        }
        if (showEditor) {
            if (healthy.isEmpty()) {
                androidx.compose.foundation.layout.Column(Modifier.padding(horizontal = 16.dp)) {
                    ConversationActionText(stringResource(R.string.banking_no_accounts))
                    TextButton(
                        onClick = { model.startConnect(key) },
                        enabled = enabled,
                    ) {
                        Text(stringResource(R.string.banking_connect))
                    }
                }
            }
            for (account in healthy) key(account.id) {
                val checked = account.id in ids
                ListItem(
                    modifier =
                        Modifier.toggleable(checked, enabled = enabled, role = Role.Checkbox) {
                            selected = if (checked) ids - account.id else ids + account.id
                        },
                    supportingContent = {
                        Text(
                            listOfNotNull(
                                    account.institutionName,
                                    account.type,
                                    account.last4?.let {
                                        stringResource(R.string.banking_last_four, it)
                                    },
                                )
                                .joinToString(" · "),
                        )
                    },
                    trailingContent = {
                        Checkbox(checked, onCheckedChange = null, enabled = enabled)
                    },
                ) {
                    Text(account.name ?: stringResource(R.string.settings_account))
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
        if (state.activeGrant != null) {
            ConversationActionButtons {
                if (!showEditor)
                    TextButton(onClick = { editing = true }, enabled = enabled) {
                        Text(stringResource(R.string.banking_change))
                    }
                TextButton(
                    onClick = { confirmingRevoke = true },
                    enabled = enabled && state.activeGrant != null,
                ) {
                    Text(stringResource(R.string.banking_revoke))
                }
            }
        }
    }
    if (confirmingRevoke)
        OkouConfirmationDialog(
            title = stringResource(R.string.banking_revoke_title),
            confirm = stringResource(R.string.banking_revoke),
            onDismiss = { confirmingRevoke = false },
            onConfirm = {
                confirmingRevoke = false
                model.revokeGrant(key)
                editing = true
            },
            confirmEnabled = enabled,
            destructive = true,
        ) {
            Text(stringResource(R.string.banking_revoke_body))
        }
}

private val SaveBankingGrantRequestDuration.label
    get() =
        when (this) {
            SaveBankingGrantRequestDuration.VALUE_1H -> R.string.banking_hour
            SaveBankingGrantRequestDuration.VALUE_24H -> R.string.banking_day
            SaveBankingGrantRequestDuration.VALUE_7D -> R.string.banking_week
            SaveBankingGrantRequestDuration.VALUE_30D -> R.string.banking_month
        }

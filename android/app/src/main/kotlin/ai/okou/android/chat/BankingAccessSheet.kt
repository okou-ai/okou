package ai.okou.android.chat

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import ai.okou.android.connectors.ConnectorPolicyMenuRow
import ai.okou.android.updateFocusOutline
import ai.okou.android.workspaceToolListItemShapes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics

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
    var editing by remember(model, key) { mutableStateOf(false) }
    var submitting by remember(model, key) { mutableStateOf(false) }
    var confirmingRevoke by remember(model, key) { mutableStateOf(false) }
    val showEditor = editing || !state.matches(request)
    val healthy = state.healthyAccounts
    val ids =
        (selected ?: state.activeGrant?.accountIds?.toSet() ?: healthy.map { it.id }.toSet())
            .intersect(healthy.map { it.id }.toSet())
    val enabled = !state.busy && state.unconfirmed == null && !state.disabled
    val continuation = state.continuations[key.clientEventId]
    val needsCheck =
        state.unconfirmed != null ||
            (!showEditor && continuation == BankingContinuation.Unconfirmed)
    LaunchedEffect(state.activeGrant == null) {
        if (state.activeGrant == null) {
            confirmingRevoke = false
            editing = false
        }
    }
    LaunchedEffect(state.busy, state.unconfirmed, state.writeFailed, submitting) {
        if (submitting && !state.busy && state.unconfirmed != BankingWrite.Save) {
            if (state.unconfirmed == null && !state.writeFailed && state.matches(request)) {
                editing = false
                selected = null
            }
            submitting = false
        }
    }
    SettingsSheet(
        title = stringResource(R.string.banking_title),
        onDismiss = dismiss,
        contentKey = key,
        dismissible = !state.busy,
        pinActions = true,
        fullScreenInShortWindow = true,
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(R.string.settings_cancel),
                confirmLabel =
                    when {
                        continuation == BankingContinuation.Sending ->
                            stringResource(R.string.composer_sending)
                        state.busy -> stringResource(R.string.settings_saving)
                        needsCheck -> stringResource(R.string.banking_check)
                        showEditor -> stringResource(R.string.banking_allow)
                        continuation == BankingContinuation.Sent -> null
                        else -> stringResource(R.string.banking_continue)
                    },
                cancel = dismiss,
                confirm = {
                    when {
                        needsCheck -> model.refresh()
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
                        (if (needsCheck) !state.reading
                        else if (showEditor) ids.isNotEmpty()
                        else state.matches(request) && continuation != BankingContinuation.Sent),
                cancelEnabled = !state.busy,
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
        val rowColors =
            ListItemDefaults.colors(
                containerColor = Color.Transparent,
                disabledContainerColor = Color.Transparent,
                selectedContainerColor = Color.Transparent,
                selectedContentColor = MaterialTheme.colorScheme.onSurface,
                selectedSupportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                selectedTrailingContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        val rowShapes = workspaceToolListItemShapes()
        val focusColor = MaterialTheme.colorScheme.onSurface
        ConversationActionText(request.reason)
        ConversationActionText(stringResource(R.string.banking_scope))
        BankingStatusNote(state, key)
        for (institution in state.status?.connection?.repairInstitutions.orEmpty()) key(
            institution.institutionLoginId,
        ) {
            ListItem(
                modifier = Modifier.fillMaxWidth(),
                colors = rowColors,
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
                val checked = account.id in ids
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
                ListItem(
                    checked = checked,
                    onCheckedChange = { next ->
                        selected = if (next) ids + account.id else ids - account.id
                    },
                    modifier =
                        Modifier.fillMaxWidth()
                            .semantics { role = Role.Checkbox }
                            .updateFocusOutline(
                                rowShapes.focusedShape,
                                focusColor,
                                keyboardOnly = true,
                            ),
                    enabled = enabled,
                    shapes = rowShapes,
                    colors = rowColors,
                    supportingContent = details.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
                    trailingContent = {
                        Checkbox(checked, onCheckedChange = null, enabled = enabled)
                    },
                ) {
                    Text(
                        account.name?.takeIf { it.isNotBlank() }
                            ?: account.institutionName?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.settings_account),
                    )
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
                    TextButton(
                        onClick = {
                            selected = null
                            editing = true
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
    if (confirmingRevoke && state.activeGrant != null)
        OkouConfirmationDialog(
            title = stringResource(R.string.banking_revoke_title),
            confirm = stringResource(R.string.banking_revoke),
            onDismiss = { confirmingRevoke = false },
            onConfirm = {
                confirmingRevoke = false
                selected = null
                model.revokeGrant(key)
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

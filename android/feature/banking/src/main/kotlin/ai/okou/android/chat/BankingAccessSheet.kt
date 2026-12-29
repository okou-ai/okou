package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouListItem
import ai.okou.android.designsystem.components.listsandrows.OkouSectionNote
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceIndicator
import ai.okou.android.feature.banking.R as BankingR
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

@Composable
fun BankingAccessSheet(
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
    val matchesActiveCard =
        state.activeWriteCardId == null || state.activeWriteCardId == key.clientEventId
    val connectingGeneral =
        state.activeWrite == BankingWrite.Connect &&
            state.activeConnectInstitutionId == null &&
            matchesActiveCard
    val revoking = state.activeWrite == BankingWrite.Revoke && matchesActiveCard
    ConversationApprovalSheet(
        title = stringResource(BankingR.string.banking_title),
        onDismiss = dismiss,
        dismissible = !state.busy,
        footer = {
            if (activeGrant != null) {
                val revokeLabel = stringResource(BankingR.string.banking_revoke)
                val revokingLabel = stringResource(BankingR.string.banking_revoking)
                ConversationApprovalActions {
                    if (!showEditor)
                        OkouActionButton(
                            label = stringResource(BankingR.string.banking_change),
                            onClick = { model.beginChange(key, activeGrant) },
                            enabled = enabled,
                            treatment = OkouActionTreatment.Outline,
                        )
                    // A destructive verb keeps the outline with a red label, as on iOS.
                    OkouActionButton(
                        label = if (revoking) revokingLabel else revokeLabel,
                        onClick = { model.beginRevoke(key, activeGrant) },
                        enabled = state.canRevoke(activeGrant),
                        treatment = OkouActionTreatment.Outline,
                        destructive = true,
                        layoutLabels = listOf(revokeLabel, revokingLabel),
                        pending = revoking,
                    )
                }
            }
            if (showEditor && healthy.isEmpty()) {
                BankingConnectButton(connectingGeneral, enabled) { model.startConnect(key) }
            } else if (showEditor || !followup.isReceipt) {
                val allowLabel = stringResource(BankingR.string.banking_allow)
                val savingLabel = stringResource(UiR.string.settings_saving)
                val sendingLabel = stringResource(UiR.string.composer_sending)
                val continueLabel = stringResource(CardsR.string.conversation_action_continue)
                ConversationApprovalActions {
                    OkouActionButton(
                        label =
                            when {
                                followup == FollowupState.Sending -> sendingLabel
                                state.activeWrite == BankingWrite.Save -> savingLabel
                                showEditor -> allowLabel
                                else -> continueLabel
                            },
                        onClick = {
                            if (showEditor) model.saveEditorGrant(key)
                            else model.continueRequest(key, request)
                        },
                        enabled =
                            enabled &&
                                (if (showEditor) ids.isNotEmpty() else !state.grantInvalidated),
                        layoutLabels = listOf(allowLabel, savingLabel, sendingLabel, continueLabel),
                        pending =
                            state.activeWrite == BankingWrite.Save ||
                                followup == FollowupState.Sending,
                    )
                }
            } else if (activeGrant == null) {
                ConversationApprovalDone(dismiss)
            }
        },
    ) {
        // A button that is working shows its own progress; the note is for everything else.
        bankingNote(state, followup, request, showRepairNotice = false)
            ?.takeUnless {
                revoking && it.labelRes == BankingR.string.banking_revoking ||
                    connectingGeneral && it.labelRes == BankingR.string.banking_connecting
            }
            ?.let { ConversationApprovalStatus(it) }
        BankingPurpose(state, request)
        val repairs = state.status?.connection?.repairInstitutions.orEmpty()
        if (repairs.isNotEmpty()) {
            OkouApprovalSection {
                for (institution in repairs) key(institution.institutionLoginId) {
                    OkouListItem(
                        modifier = Modifier.fillMaxWidth(),
                        supportingContent = {
                            Text(stringResource(BankingR.string.banking_repair_needed))
                        },
                        supportingColor =
                            if (enabled) MaterialTheme.colorScheme.error
                            else OkouListDefaults.disabledContentColor(),
                        trailingContent = {
                            // iOS draws a repair row's Repair in destructive red.
                            OkouActionButton(
                                label = stringResource(BankingR.string.banking_repair),
                                onClick = {
                                    model.startConnect(key, institution.institutionLoginId)
                                },
                                enabled = enabled,
                                treatment = OkouActionTreatment.Text,
                                pending =
                                    state.activeWrite == BankingWrite.Connect &&
                                        state.activeConnectInstitutionId ==
                                            institution.institutionLoginId &&
                                        matchesActiveCard,
                                destructive = true,
                            )
                        },
                    ) {
                        Text(
                            institution.institutionName?.takeIf { it.isNotBlank() }
                                ?: stringResource(BankingR.string.banking_institution),
                        )
                    }
                }
            }
        }
        if (showEditor) {
            if (healthy.isEmpty()) {
                OkouSectionNote(stringResource(BankingR.string.banking_no_accounts))
            } else {
                OkouApprovalSection {
                    for (account in healthy) key(account.id) {
                        val details =
                            listOfNotNull(
                                    account.institutionName?.takeIf { it.isNotBlank() },
                                    account.type?.takeIf { it.isNotBlank() },
                                    account.last4
                                        ?.takeIf { it.isNotBlank() }
                                        ?.let {
                                            stringResource(BankingR.string.banking_last_four, it)
                                        },
                                )
                                .joinToString(" · ")
                        ConversationFieldCheckbox(
                            label =
                                account.name?.takeIf { it.isNotBlank() }
                                    ?: account.institutionName?.takeIf { it.isNotBlank() }
                                    ?: stringResource(UiR.string.settings_account),
                            checked = account.id in ids,
                            enabled = enabled,
                            supportingText = details.takeIf { it.isNotEmpty() },
                            indicator = OkouChoiceIndicator.Checkmark,
                        ) { next ->
                            model.toggleAccount(key, account.id, next)
                        }
                    }
                }
                OkouApprovalSection {
                    AccessDurationRow(
                        options = BankingGrantDuration.entries,
                        value = duration,
                        enabled = enabled,
                        label = { it.label },
                        onSelect = { model.selectDuration(key, it) },
                    )
                }
            }
        }
    }
    if (confirmingRevoke != null) {
        OkouConfirmationDialog(
            title = stringResource(BankingR.string.banking_revoke_title),
            confirm = stringResource(BankingR.string.banking_revoke),
            onDismiss = { model.dismissRevoke(key) },
            onConfirm = { model.confirmRevoke(key, confirmingRevoke) },
            confirmEnabled = state.canRevoke(confirmingRevoke),
            destructive = true,
        ) {
            Text(stringResource(BankingR.string.banking_revoke_body))
        }
    }
}

private val BankingGrantDuration.label
    get() =
        when (this) {
            BankingGrantDuration.VALUE_1H -> UiR.string.access_duration_hour
            BankingGrantDuration.VALUE_24H -> UiR.string.access_duration_day
            BankingGrantDuration.VALUE_7D -> UiR.string.access_duration_week
            BankingGrantDuration.VALUE_30D -> UiR.string.access_duration_month
        }

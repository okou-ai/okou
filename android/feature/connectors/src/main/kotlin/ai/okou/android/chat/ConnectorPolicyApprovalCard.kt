package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.MemberApproval
import ai.okou.android.chat.ConnectorConversationAction.Permissions
import ai.okou.android.chat.ConnectorConversationAction.Policy
import ai.okou.android.connectors.PermissionDuration
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.rememberShortDateTime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ConnectorPolicyApprovalCard(
    id: String,
    request: ConnectorConversationRequest,
    action: Policy,
    stores: ConnectorCardStores,
    modifier: Modifier,
    rememberFocus: @Composable (busy: Boolean, enabled: Boolean) -> ConnectorCardFocus,
) {
    val model = stores.policy
    val entry = model.activeEntry(id, request)
    val memberDuration = entry?.chosenDuration ?: PermissionDuration.Hour
    if (entry?.phase == Phase.Unavailable || entry != null && entry.request != request) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val phase = entry?.phase ?: Phase.Initial
    val followup = entry?.followup ?: FollowupState.Idle
    if (
        action is MemberApproval && entry?.member?.reconnectRequired == true && !followup.isReceipt
    ) {
        // Keep the member review active. Only the original approval can continue the chat.
        val repair =
            if (action.custom)
                ConnectorConversationAction.CustomReconnect(action.connector, action.connectionId)
            else ConnectorConversationAction.Authorize(action.connector, action.connectionId)
        ConnectorAuthorizationCard(
            "repair:$id",
            request.copy(action = repair, prompt = null),
            repair,
            stores.authorization,
            modifier,
            rememberFocus,
        )
        return
    }
    val hasDetails = entry?.member != null || !entry?.permissions.isNullOrEmpty()
    val status =
        connectorCardStatus(
            phase,
            followup,
            hasDetails,
            applied = ConnectorsR.string.chat_connector_saved,
            button =
                when (action) {
                    is MemberApproval ->
                        if (entry?.needsPolicyChange == true) UiR.string.access_allow
                        else CardsR.string.conversation_action_continue
                    is Permissions -> ConnectorsR.string.chat_connector_review
                },
        )
    val focus =
        rememberFocus(
            phase == Phase.Reading || phase == Phase.Applying || followup == FollowupState.Sending,
            followup == FollowupState.Idle && (phase == Phase.Ready || phase == Phase.ApplyFailed),
        )
    val note = status.note ?: settledPolicyNote(action, request, entry)
    val summary =
        when {
            note != null -> stringResource(note.labelRes)
            status.loading || status.pending -> status.label()
            else -> stringResource(CardsR.string.conversation_approval_waiting)
        }
    // A permission is reviewed in the conversation's own sheet, which forgets the chosen duration
    // when it closes. Retrying the follow-up needs no review.
    val reviews = action is Permissions && status.enabled && followup == FollowupState.Idle
    ConversationApprovalCard(
        title =
            when (action) {
                is MemberApproval ->
                    stringResource(ConnectorsR.string.chat_connector_member_approval)
                is Permissions ->
                    if (action.batch)
                        stringResource(ConnectorsR.string.approval_permissions_requested)
                    else
                        stringResource(
                            ConnectorsR.string.approval_connector_permissions,
                            entry?.permissions?.singleOrNull()?.connectorLabel
                                ?: action.items.single().slug,
                        )
            },
        icon = UiR.drawable.okou_ic_shield_check,
        subtitle =
            when (action) {
                is MemberApproval -> entry?.member?.label
                is Permissions ->
                    if (action.batch)
                        stringResource(
                            ConnectorsR.string.chat_connector_permission_count,
                            action.items.size,
                        )
                    else permissionName(action.items.single().name)
            },
        status = summary,
        testTag = "connector-conversation-card",
        modifier = modifier,
        focusRequester = focus.requester,
        enabled = !status.loading,
        onOpen = if (reviews) focus.openPermissions else null,
    ) { close ->
        ConversationApprovalSheet(
            title =
                stringResource(
                    if (action is MemberApproval) ConnectorsR.string.chat_connector_member_approval
                    else ConnectorsR.string.approval_permission_request,
                ),
            onDismiss = close,
            footer = {
                val label = status.action
                if (label == null || action is Permissions && followup == FollowupState.Idle) {
                    ConversationApprovalDone(close)
                    return@ConversationApprovalSheet
                }
                val idleLabel = stringResource(label)
                val savingLabel = stringResource(ConnectorsR.string.chat_connector_saving)
                val sendingLabel = stringResource(UiR.string.composer_sending)
                val applying = phase == Phase.Applying
                ConversationApprovalActions {
                    OkouActionButton(
                        label =
                            when {
                                status.pending -> sendingLabel
                                applying -> savingLabel
                                else -> idleLabel
                            },
                        onClick = {
                            if (entry?.canRetryFollowup == true) {
                                model.retryFollowup(id)
                            } else if (action is MemberApproval) {
                                entry?.let { model.confirmPolicy(id, it, memberDuration) }
                            }
                        },
                        enabled = status.enabled,
                        layoutLabels = listOf(idleLabel, savingLabel, sendingLabel),
                        pending = applying || status.pending,
                    )
                }
            },
        ) {
            // While it saves, the button in the footer already says so.
            note?.takeUnless { phase == Phase.Applying }?.let { ConversationApprovalStatus(it) }
            when (action) {
                is MemberApproval ->
                    MemberApprovalFacts(action, entry, followup) { model.selectDuration(id, it) }
                is Permissions -> entry?.let { PermissionFacts(action, it) }
            }
        }
    }
}

/** A policy that already says what was asked, with no chat waiting for the answer. */
private fun settledPolicyNote(
    action: ConnectorConversationAction.Policy,
    request: ConnectorConversationRequest,
    entry: ConnectorPolicyApprovalStore.Entry?,
): ActionStatusNote? {
    if (
        action !is Permissions ||
            entry?.phase != Phase.Ready ||
            entry.followup != FollowupState.Idle ||
            request.prompt != null ||
            entry.needsPolicyChange
    )
        return null
    return ActionStatusNote(
        if (action.allow) ConnectorsR.string.chat_connector_already_allowed
        else ConnectorsR.string.chat_connector_already_denied,
    )
}

@Composable
private fun MemberApprovalFacts(
    action: MemberApproval,
    entry: ConnectorPolicyApprovalStore.Entry?,
    followup: FollowupState,
    onSelectDuration: (PermissionDuration) -> Unit,
) {
    val member = entry?.member
    if (member?.reconnectRequired == true) {
        ConversationApprovalStatus(
            stringResource(ConnectorsR.string.connector_needs_auth),
            ConversationNoteTone.Error,
        )
    }
    OkouApprovalSection {
        val name = entry?.branding?.label ?: action.connector.takeUnless { action.custom }
        name?.let { OkouApprovalDetailRow(stringResource(CardsR.string.approval_service), it) }
        member?.let {
            OkouApprovalDetailRow(
                stringResource(ConnectorsR.string.approval_member),
                listOfNotNull(it.label, it.identity).joinToString("\n"),
            )
        }
    }
    if (member != null && !member.reconnectRequired && !member.enabled && !followup.isReceipt) {
        OkouApprovalSection(
            footer = stringResource(ConnectorsR.string.chat_connector_member_scope),
        ) {
            ConnectorPermissionDurationRow(
                entry.chosenDuration ?: PermissionDuration.Hour,
                entry.phase == Phase.Ready || entry.phase == Phase.ApplyFailed,
                onSelectDuration = onSelectDuration,
            )
        }
    }
}

/** Every permission of a request under its connector, then the call it is for and the reason. */
@Composable
private fun PermissionFacts(action: Permissions, entry: ConnectorPolicyApprovalStore.Entry) {
    for (rows in entry.permissions.groupBy { it.permission.slug }.values) {
        OkouApprovalSection {
            OkouApprovalDetailRow(
                stringResource(CardsR.string.approval_service),
                rows.first().connectorLabel,
            )
            for (row in rows) {
                OkouApprovalDetailRow(
                    stringResource(ConnectorsR.string.approval_permission),
                    permissionName(row.permission.name),
                    monospaced = true,
                )
                row.description?.let { ConversationApprovalText(it) }
                row.allowed?.let { allowed ->
                    val current =
                        stringResource(
                            if (allowed) ConnectorsR.string.chat_connector_currently_allowed
                            else ConnectorsR.string.chat_connector_currently_denied,
                        )
                    val expiry =
                        row.grant?.expiresAt?.let {
                            stringResource(
                                ConnectorsR.string.chat_connector_grant_expires,
                                rememberShortDateTime(it.toEpochMilliseconds()),
                            )
                        }
                    ConversationApprovalText(listOfNotNull(current, expiry).joinToString("\n"))
                }
            }
        }
    }
    val endpoint = listOfNotNull(action.method, action.path).joinToString(" ")
    if (endpoint.isNotEmpty() || action.reason != null) {
        OkouApprovalSection {
            if (endpoint.isNotEmpty())
                OkouApprovalDetailRow(
                    stringResource(ConnectorsR.string.approval_endpoint),
                    endpoint,
                    monospaced = true,
                )
            action.reason?.let { ConversationApprovalText(it) }
        }
    }
}

@Composable
internal fun ConnectorPolicyApprovalStore.activeEntry(
    id: String,
    request: ConnectorConversationRequest,
): ConnectorPolicyApprovalStore.Entry? {
    LifecycleResumeEffect(id, this, request) {
        activate(id, request)
        onPauseOrDispose { deactivate(id) }
    }
    val entry by
        remember(this, id, request) { observeEntry(id, request) }
            .collectAsStateWithLifecycle(remember(this, id) { currentEntry(id) })
    return entry
}

@Composable
fun ConnectorPermissionReview(
    model: ConnectorPolicyApprovalStore,
    id: String,
    request: ConnectorConversationRequest,
    isActive: () -> Boolean,
    onDismiss: () -> Unit,
) {
    val action = request.action as? Permissions ?: return
    val entry = model.activeEntry(id, request) ?: return
    if (!entry.isValidPermissionOverlay(request)) return
    PermissionReviewSheet(
        action,
        entry,
        onDismiss = onDismiss,
        onConfirm = { duration ->
            if (isActive()) model.confirmPolicy(id, entry, duration)
        },
        onSelectDuration = { duration -> if (isActive()) model.selectDuration(id, duration) },
    )
}

@Composable
private fun PermissionReviewSheet(
    action: Permissions,
    entry: ConnectorPolicyApprovalStore.Entry,
    onDismiss: () -> Unit,
    onConfirm: (PermissionDuration?) -> Unit,
    onSelectDuration: (PermissionDuration) -> Unit,
) {
    val duration = entry.selectedDuration ?: entry.chosenDuration ?: action.duration
    val busy = entry.phase == Phase.Applying
    val reading = entry.phase == Phase.Reading
    val readFailed = entry.phase == Phase.ReadFailed
    val needed = entry.needsPolicyChange
    val canConfirm = needed || entry.request.prompt != null
    val continueLabel = stringResource(CardsR.string.conversation_action_continue)
    val changeLabel =
        stringResource(
            if (action.allow) UiR.string.access_allow else UiR.string.access_deny,
        )
    val savingLabel = stringResource(UiR.string.settings_saving)
    val status =
        when {
            busy -> null
            reading -> ActionStatusNote(CardsR.string.conversation_action_checking)
            readFailed -> ActionStatusNote(CardsR.string.conversation_action_check_failed)
            entry.phase == Phase.ApplyFailed ->
                ActionStatusNote(ConnectorsR.string.chat_connector_apply_failed, error = true)
            !needed && !canConfirm ->
                ActionStatusNote(
                    if (action.allow) ConnectorsR.string.chat_connector_already_allowed
                    else ConnectorsR.string.chat_connector_already_denied,
                )
            else -> null
        }
    ConversationApprovalSheet(
        title = stringResource(ConnectorsR.string.approval_permission_request),
        onDismiss = onDismiss,
        dismissible = !busy,
        footer = {
            if (!canConfirm) {
                ConversationApprovalDone(onDismiss)
                return@ConversationApprovalSheet
            }
            if (entry.request.prompt != null) {
                ConversationApprovalNote(
                    stringResource(CardsR.string.conversation_approval_continues),
                )
            }
            ConversationApprovalActions {
                OkouActionButton(
                    label =
                        when {
                            busy -> savingLabel
                            needed -> changeLabel
                            else -> continueLabel
                        },
                    onClick = { onConfirm(duration.takeIf { needed && action.allow }) },
                    enabled = !busy && !reading && !readFailed,
                    layoutLabels = listOf(continueLabel, changeLabel, savingLabel),
                    pending = busy,
                )
            }
        },
    ) {
        status?.let { ConversationApprovalStatus(it) }
        PermissionFacts(action, entry)
        if (action.allow && needed) {
            OkouApprovalSection {
                ConnectorPermissionDurationRow(
                    duration,
                    !busy && !reading && !readFailed && entry.selectedDuration == null,
                    onSelectDuration = onSelectDuration,
                )
            }
        }
    }
}

private fun PermissionDuration.label(): Int =
    when (this) {
        PermissionDuration.Hour -> UiR.string.access_duration_hour
        PermissionDuration.Day -> UiR.string.access_duration_day
        PermissionDuration.Week -> UiR.string.access_duration_week
        PermissionDuration.Always -> UiR.string.access_duration_always
    }

@Composable
private fun permissionName(name: String): String =
    if (name == "__unknown__") {
        stringResource(ConnectorsR.string.connector_permissions_other_endpoints)
    } else name

@Composable
fun ConnectorPermissionDurationRow(
    duration: PermissionDuration,
    enabled: Boolean,
    onSelectDuration: (PermissionDuration) -> Unit,
) {
    AccessDurationRow(
        options = PermissionDuration.entries,
        value = duration,
        enabled = enabled,
        label = PermissionDuration::label,
        onSelect = onSelectDuration,
    )
}

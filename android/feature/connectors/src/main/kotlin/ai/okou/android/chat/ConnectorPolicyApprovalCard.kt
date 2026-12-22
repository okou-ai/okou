package ai.okou.android.chat

import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.SettingsSheet
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.MemberApproval
import ai.okou.android.chat.ConnectorConversationAction.Permissions
import ai.okou.android.chat.ConnectorConversationAction.Policy
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.connectors.CustomConnectorMark
import ai.okou.android.connectors.PermissionDuration
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.rememberShortDateTime
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ConnectorPolicyApprovalCard(
    id: String,
    request: ConnectorConversationRequest,
    action: Policy,
    model: ConnectorPolicyApprovalStore,
    modifier: Modifier,
    rememberFocus: @Composable (busy: Boolean, enabled: Boolean) -> ConnectorCardFocus,
) {
    val entry = model.activeEntry(id, request)
    val memberDuration = entry?.chosenDuration ?: PermissionDuration.Hour
    if (entry?.phase == Phase.Unavailable || entry != null && entry.request != request) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val title =
        when (action) {
            is MemberApproval -> ConnectorsR.string.chat_connector_member_approval
            is Permissions -> ConnectorsR.string.chat_connector_review_permissions
        }
    val phase = entry?.phase ?: Phase.Initial
    val followup = entry?.followup ?: FollowupState.Idle
    val hasDetails = entry?.member != null || !entry?.permissions.isNullOrEmpty()
    ConversationActionCard(title, modifier, testTag = "connector-conversation-card") {
        when (action) {
            is MemberApproval -> {
                val name = entry?.branding?.label ?: action.connector.takeUnless { action.custom }
                if (name != null) {
                    Row(
                        Modifier.padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (action.custom) {
                            CustomConnectorMark(
                                id = action.connector,
                                displayName = name,
                                iconDataUrl = entry?.branding?.customIconDataUrl,
                                size = 24.dp,
                            )
                        } else {
                            ConnectorMark(entry?.branding?.icon, 24.dp)
                        }
                        Text(name, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                entry?.member?.let { member ->
                    ConversationActionText(member.label)
                    member.identity?.let { ConversationActionText(it) }
                    if (!member.enabled && !followup.isReceipt) {
                        ConversationActionText(
                            stringResource(ConnectorsR.string.chat_connector_member_scope),
                        )
                        ConnectorPermissionDurationRow(
                            memberDuration,
                            phase == Phase.Ready || phase == Phase.ApplyFailed,
                            inline = true,
                        ) {
                            model.selectDuration(id, it)
                        }
                    }
                    if (member.reconnectRequired) {
                        ConversationActionNote(
                            stringResource(ConnectorsR.string.connector_needs_auth),
                            error = true,
                            announced = true,
                        )
                    }
                }
            }
            is Permissions -> {
                if (action.batch) {
                    ConversationActionText(
                        stringResource(
                            ConnectorsR.string.chat_connector_permission_count,
                            action.items.size,
                        ),
                    )
                } else {
                    val item = action.items.single()
                    ConversationActionText(
                        entry?.permissions?.singleOrNull()?.connectorLabel ?: item.slug,
                    )
                    ConversationActionText(permissionName(item.name))
                    listOfNotNull(action.method, action.path)
                        .joinToString(" ")
                        .takeIf { it.isNotEmpty() }
                        ?.let { ConversationActionText(it) }
                    action.reason?.let { ConversationActionText(it) }
                }
                if (
                    phase == Phase.Ready &&
                        followup == FollowupState.Idle &&
                        request.prompt == null &&
                        entry?.needsPolicyChange == false
                ) {
                    ConversationActionNote(
                        stringResource(
                            if (action.allow) ConnectorsR.string.chat_connector_already_allowed
                            else ConnectorsR.string.chat_connector_already_denied,
                        ),
                        announced = true,
                    )
                }
            }
        }
        val button =
            when (action) {
                is MemberApproval ->
                    if (entry?.needsPolicyChange == true) UiR.string.access_allow
                    else UiR.string.conversation_action_continue
                is Permissions -> ConnectorsR.string.chat_connector_review
            }
        val permissionsFocus =
            if (action is Permissions) {
                rememberFocus(
                    phase == Phase.Reading ||
                        phase == Phase.Applying ||
                        followup == FollowupState.Sending,
                    followup == FollowupState.Idle &&
                        (phase == Phase.Ready || phase == Phase.ApplyFailed),
                )
            } else {
                null
            }
        ConnectorCardFooter(
            id,
            phase,
            followup,
            hasDetails,
            applied = ConnectorsR.string.chat_connector_saved,
            button = button,
            focusRequester = permissionsFocus?.requester,
            appliesInline = action is MemberApproval,
        ) {
            if (phase == Phase.Applied && followup == FollowupState.Failed) {
                model.retryFollowup(id)
            } else {
                when (action) {
                    is MemberApproval -> entry?.let { model.confirmPolicy(id, it, memberDuration) }
                    is Permissions -> permissionsFocus?.openPermissions?.invoke()
                }
            }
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
    val continueLabel = stringResource(UiR.string.conversation_action_continue)
    val changeLabel =
        stringResource(
            if (action.allow) UiR.string.access_allow else UiR.string.access_deny,
        )
    val savingLabel = stringResource(UiR.string.settings_saving)
    val status =
        when {
            busy -> null
            reading -> ActionStatusNote(UiR.string.conversation_action_checking)
            readFailed -> ActionStatusNote(UiR.string.conversation_action_check_failed)
            entry.phase == Phase.ApplyFailed ->
                ActionStatusNote(ConnectorsR.string.chat_connector_apply_failed, error = true)
            !needed && !canConfirm ->
                ActionStatusNote(
                    if (action.allow) ConnectorsR.string.chat_connector_already_allowed
                    else ConnectorsR.string.chat_connector_already_denied,
                )
            else -> null
        }
    SettingsSheet(
        title = stringResource(ConnectorsR.string.chat_connector_review_permissions),
        onDismiss = onDismiss,
        fullScreenInShortWindow = true,
        dismissible = !busy,
        pinActions = true,
        animateSize = true,
        actionStatusHeight = okouFormFooterAllowance(),
        actions = {
            OkouFormFooter(
                statusLabels = permissionFormStatusLabels,
                status = { status?.let { ConversationActionNote(it) } },
            ) {
                OkouFormActions(
                    cancelLabel =
                        stringResource(
                            if (canConfirm) UiR.string.settings_cancel
                            else UiR.string.updates_close,
                        ),
                    confirmLabel =
                        when {
                            busy -> savingLabel
                            needed -> changeLabel
                            else -> continueLabel.takeIf { canConfirm }
                        },
                    cancel = onDismiss,
                    confirm = { onConfirm(duration.takeIf { needed && action.allow }) },
                    confirmEnabled = !busy && !reading && !readFailed,
                    cancelEnabled = !busy,
                    confirmLayoutLabels = listOf(continueLabel, changeLabel, savingLabel),
                    confirmPending = busy,
                )
            }
        },
    ) {
        for (rows in entry.permissions.groupBy { it.permission.slug }.values) {
            val group = rows.first()
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 12.dp),
            ) {
                ConnectorMark(group.icon, 24.dp)
                Text(group.connectorLabel, style = MaterialTheme.typography.titleMedium)
            }
            for (row in rows) {
                Text(
                    permissionName(row.permission.name),
                    Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.titleSmall,
                )
                row.description?.let { ConversationActionText(it) }
                row.allowed?.let {
                    ConversationActionText(
                        stringResource(
                            if (it) ConnectorsR.string.chat_connector_currently_allowed
                            else ConnectorsR.string.chat_connector_currently_denied,
                        ),
                    )
                }
                row.grant?.expiresAt?.let { expiry ->
                    val formatted = rememberShortDateTime(expiry.toEpochMilliseconds())
                    ConversationActionText(
                        stringResource(ConnectorsR.string.chat_connector_grant_expires, formatted),
                    )
                }
            }
        }
        action.reason?.let { ConversationActionText(it) }
        listOfNotNull(action.method, action.path)
            .joinToString(" ")
            .takeIf { it.isNotEmpty() }
            ?.let { ConversationActionText(it) }
        if (action.allow && needed) {
            ConnectorPermissionDurationRow(
                duration,
                !busy && !reading && !readFailed && entry.selectedDuration == null,
                onSelectDuration = onSelectDuration,
            )
        }
    }
}

private val permissionFormStatusLabels =
    listOf(
        UiR.string.conversation_action_checking,
        UiR.string.conversation_action_check_failed,
        ConnectorsR.string.chat_connector_apply_failed,
        ConnectorsR.string.chat_connector_already_allowed,
        ConnectorsR.string.chat_connector_already_denied,
    )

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
    inline: Boolean = false,
    onSelectDuration: (PermissionDuration) -> Unit,
) {
    AccessDurationRow(
        options = PermissionDuration.entries,
        value = duration,
        enabled = enabled,
        label = PermissionDuration::label,
        contentPadding =
            if (inline) PaddingValues(vertical = 10.dp) else ListItemDefaults.ContentPadding,
        onSelect = onSelectDuration,
    )
}

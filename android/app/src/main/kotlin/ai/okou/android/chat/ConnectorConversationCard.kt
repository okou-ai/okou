package ai.okou.android.chat

import ai.okou.android.OkouFormActions
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.chat.ConnectorConversationAction.Authorize
import ai.okou.android.chat.ConnectorConversationAction.CustomConnect
import ai.okou.android.chat.ConnectorConversationAction.CustomReconnect
import ai.okou.android.chat.ConnectorConversationAction.MemberApproval
import ai.okou.android.chat.ConnectorConversationAction.Permissions
import ai.okou.android.chat.ConnectorConversationModel.Phase
import ai.okou.android.connectors.ConnectorAuthorizationSheet
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPolicyMenuRow
import ai.okou.android.connectors.CustomConnectorAuthorizationHost
import ai.okou.android.connectors.CustomConnectorMark
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal val LocalConnectorConversation =
    staticCompositionLocalOf<ConnectorConversationModel?> { null }

@Composable
internal fun ConnectorConversationCard(
    block: ConversationActionBlock.Connector,
    messageKey: String,
    modifier: Modifier,
) {
    val request = block.request
    val action = request.action
    val model = LocalConnectorConversation.current
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    val id = remember(block, messageKey) { connectorConversationId(block, messageKey) }
    val card by
        remember(model, id) { model.observe(id) }
            .collectAsStateWithLifecycle(remember(model, id) { model.currentCard(id) })
    val entry = card.entry
    LifecycleResumeEffect(id, model) {
        model.activate(id, request)
        onPauseOrDispose { model.deactivate(id) }
    }
    if (entry?.phase == Phase.Unavailable || entry != null && entry.request != request) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val account = entry?.account
    val isAuthorization =
        action is Authorize || action is CustomConnect || action is CustomReconnect
    val reuseAccount =
        when (action) {
            is Authorize -> action.connectionId == null && account?.connected == true
            is CustomConnect ->
                if (entry?.customConnector?.integrationManaged == true)
                    entry.customConnector.managedStatus?.connected == true
                else entry?.customAccount?.connected == true
            else -> false
        }
    val title =
        when (action) {
            is Authorize ->
                if (action.connectionId != null || account?.connected == false)
                    R.string.connector_reauthorize
                else R.string.connector_connect
            is CustomConnect ->
                if (
                    entry?.customConnector?.integrationManaged != true &&
                        entry?.customAccount?.connected == false
                )
                    R.string.connector_reauthorize
                else R.string.connector_connect
            is CustomReconnect -> R.string.connector_reauthorize
            is MemberApproval -> R.string.chat_connector_member_approval
            is Permissions -> R.string.chat_connector_review_permissions
        }
    val phase = entry?.phase ?: Phase.Initial
    val followup = entry?.followup ?: FollowupState.Idle
    val hasDetails =
        entry != null &&
            (entry.label != null || entry.member != null || entry.permissions.isNotEmpty())
    var review by remember(id, LocalConversationOverlayEpoch.current) { mutableStateOf(false) }
    FailureFeedbackCard(title, modifier, testTag = "connector-conversation-card") {
        when (action) {
            is Authorize -> {
                Row(
                    Modifier.padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ConnectorMark(entry?.icon, 24.dp)
                    Text(
                        entry?.label ?: action.slug,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                account?.label?.let { ConversationActionText(it) }
                if (
                    reuseAccount &&
                        followup == FollowupState.Idle &&
                        (phase == Phase.Ready || phase == Phase.Reading)
                ) {
                    ConversationActionText(stringResource(R.string.connector_connected))
                }
                if (entry?.defaultAccountMismatch == true) {
                    RecoveryNote(
                        stringResource(R.string.chat_connector_default_account_changed),
                        error = true,
                        announced = true,
                    )
                }
            }
            is CustomConnect,
            is CustomReconnect -> {
                val connector = entry?.customConnector
                val displayName =
                    entry?.label
                        ?: when (action) {
                            is CustomConnect -> action.slug
                            is CustomReconnect -> action.customConnectorId
                        }
                val iconId =
                    connector?.id
                        ?: when (action) {
                            is CustomConnect -> action.slug
                            is CustomReconnect -> action.customConnectorId
                        }
                Row(
                    Modifier.padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CustomConnectorMark(
                        id = iconId,
                        displayName = displayName,
                        iconDataUrl = entry?.customIconDataUrl,
                        size = 24.dp,
                    )
                    Text(displayName, style = MaterialTheme.typography.bodyMedium)
                }
                entry?.customAccount?.label?.let { ConversationActionText(it) }
                if (
                    reuseAccount &&
                        followup == FollowupState.Idle &&
                        (phase == Phase.Ready || phase == Phase.Reading)
                ) {
                    ConversationActionText(stringResource(R.string.connector_connected))
                }
                if (entry?.defaultAccountMismatch == true) {
                    RecoveryNote(
                        stringResource(R.string.chat_connector_default_account_changed),
                        error = true,
                        announced = true,
                    )
                }
            }
            is MemberApproval -> {
                val name = entry?.label ?: action.connector.takeUnless { action.custom }
                if (name != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (action.custom) {
                            CustomConnectorMark(
                                id = action.connector,
                                displayName = name,
                                iconDataUrl = entry?.customIconDataUrl,
                                size = 24.dp,
                            )
                        } else {
                            entry?.icon?.let { ConnectorMark(it, 24.dp) }
                        }
                        Text(name, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                entry?.member?.let { member ->
                    ConversationActionText(member.label)
                    member.identity?.let { ConversationActionText(it) }
                    if (!member.enabled && !followup.isSettled) {
                        ConversationActionText(stringResource(R.string.chat_connector_member_scope))
                    }
                    if (member.reconnectRequired) {
                        RecoveryNote(
                            stringResource(R.string.connector_needs_auth),
                            error = true,
                            announced = true,
                        )
                    }
                }
            }
            is Permissions -> {
                if (action.batch) {
                    ConversationActionText(
                        stringResource(R.string.chat_connector_permission_count, action.items.size),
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
                    ConversationActionText(
                        stringResource(
                            if (action.allow) R.string.chat_connector_already_allowed
                            else R.string.chat_connector_already_denied,
                        ),
                    )
                }
            }
        }
        val status =
            when {
                followup == FollowupState.Sending -> R.string.chat_connector_sending
                followup == FollowupState.Unconfirmed -> R.string.chat_connector_followup_failed
                followup == FollowupState.Sent -> R.string.chat_remote_followup_sent
                followup == FollowupState.Refused || followup == FollowupState.Rejected ->
                    R.string.chat_followup_rejected
                followup == FollowupState.Revoked -> R.string.chat_followup_revoked
                else ->
                    when (phase) {
                        Phase.Reading -> R.string.chat_remote_checking.takeIf { hasDetails }
                        Phase.ReadFailed -> R.string.chat_remote_check_failed
                        Phase.ApplyFailed -> R.string.chat_connector_apply_failed
                        Phase.Applied ->
                            if (isAuthorization) R.string.connector_connected
                            else R.string.chat_connector_saved
                        Phase.CheckingPolicy -> R.string.chat_remote_checking
                        Phase.Applying -> R.string.chat_connector_saving
                        else -> null
                    }
            }
        status?.let {
            RecoveryNote(
                stringResource(it),
                error =
                    phase == Phase.ApplyFailed ||
                        followup == FollowupState.Refused ||
                        followup.isFinalReceipt,
                announced = true,
            )
        }
        if (
            followup == FollowupState.Idle &&
                (phase == Phase.Initial || phase == Phase.Reading && !hasDetails)
        ) {
            ConversationActionSkeleton(id, "connector-conversation-skeleton")
        }
        val button =
            when {
                followup == FollowupState.Idle &&
                    (phase == Phase.Ready ||
                        phase == Phase.ApplyFailed ||
                        phase == Phase.Reading && hasDetails) ->
                    when (action) {
                        is Authorize,
                        is CustomConnect,
                        is CustomReconnect ->
                            if (reuseAccount)
                                R.string.chat_connector_continue.takeIf { request.prompt != null }
                            else title
                        is MemberApproval ->
                            if (entry?.needsPolicyChange == true) R.string.chat_remote_allow
                            else R.string.chat_connector_continue
                        is Permissions -> R.string.chat_connector_review
                    }
                else -> null
            }
        if (button != null) {
            ConversationActionButtons {
                Button(
                    onClick = {
                        when (action) {
                            is Authorize -> model.openAuthorization(id, account)
                            is CustomConnect,
                            is CustomReconnect ->
                                model.openCustomAuthorization(
                                    id,
                                    entry?.customConnector,
                                    entry?.customAccount,
                                )
                            is MemberApproval -> entry?.let { model.confirmPolicy(id, it) }
                            is Permissions -> review = true
                        }
                    },
                    enabled =
                        phase != Phase.Reading && (!isAuthorization || card.canOpenAuthorization),
                ) {
                    Text(stringResource(button))
                }
            }
        }
    }
    if (
        review &&
            action is Permissions &&
            entry != null &&
            followup == FollowupState.Idle &&
            phase in
                setOf(
                    Phase.Reading,
                    Phase.Ready,
                    Phase.ApplyFailed,
                    Phase.CheckingPolicy,
                    Phase.Applying,
                )
    ) {
        PermissionReviewSheet(
            action,
            entry,
            onDismiss = { review = false },
            onConfirm = { duration -> model.confirmPolicy(id, entry, duration) },
        )
    } else if (
        review &&
            (followup != FollowupState.Idle ||
                phase in setOf(Phase.Applied, Phase.ReadFailed, Phase.Unavailable))
    ) {
        LaunchedEffect(phase, followup) { review = false }
    }
}

@Composable
internal fun ConnectorConversationAuthorizationHost(model: ConnectorConversationModel) {
    val snapshot by model.state.collectAsStateWithLifecycle()
    val panel = snapshot.authorizing ?: return
    val key = panel.entryId
    when (val request = snapshot.entries[key]?.request?.action) {
        is Authorize ->
            ConnectorAccountAuthorizationHost(
                model.authorization,
                request.slug,
                panel.connectionId,
                model::closeAuthorization,
                presented = panel.presented,
            )
        is CustomConnect,
        is CustomReconnect ->
            CustomConnectorAuthorizationHost(
                model.customAuthorization,
                model::closeAuthorization,
                presented = panel.presented,
            )
        else -> Unit
    }
}

@Composable
internal fun ConnectorAccountAuthorizationHost(
    authorization: ConnectorModel,
    slug: String,
    connectionId: String?,
    close: () -> Unit,
    presented: Boolean = true,
) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { authorization.resume() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { authorization.pause() }
    if (!presented) return
    val state by authorization.uiState.collectAsStateWithLifecycle()
    val dismissible = state.action?.canDismissConversationPanel != false
    val verifyingReceipt = state.action?.reconciling == true
    val account = connectionId?.let { id -> state.accountsFor(slug).find { it.id == id } }
    val feedback = remember(slug, connectionId) { SnackbarHostState() }
    if (
        !verifyingReceipt && (state.detail.data == null || connectionId != null && account == null)
    ) {
        SettingsSheet(
            title =
                stringResource(
                    if (connectionId == null) R.string.connector_connect
                    else R.string.connector_reauthorize,
                ),
            onDismiss = close,
            fullScreenInShortWindow = true,
            dismissible = dismissible,
        ) {
            val failed =
                state.detail.failure != null ||
                    state.accounts.failure != null ||
                    connectionId != null && state.accounts.data != null
            if (failed) {
                RecoveryNote(
                    stringResource(R.string.chat_remote_check_failed),
                    announced = true,
                )
            } else {
                ConversationActionSkeleton(slug to connectionId, "connector-authorization-skeleton")
            }
        }
    } else {
        ConnectorAuthorizationSheet(
            authorization,
            state.detail.data?.entry?.name ?: slug,
            state.detail,
            account,
            addingAccount = state.accountsFor(slug).isNotEmpty(),
            canModify = state.canChangeAccounts,
            action = state.action,
            cancel = close,
            readFeedback = feedback,
            allowDismiss = dismissible,
        )
    }
}

@Composable
private fun PermissionReviewSheet(
    action: Permissions,
    entry: ConnectorConversationModel.Entry,
    onDismiss: () -> Unit,
    onConfirm: (PermissionDuration?) -> Unit,
) {
    var chosenDuration by remember { mutableStateOf(entry.selectedDuration ?: action.duration) }
    val duration = entry.selectedDuration ?: chosenDuration
    val busy = entry.phase == Phase.CheckingPolicy || entry.phase == Phase.Applying
    val reading = entry.phase == Phase.Reading
    val needed = entry.needsPolicyChange
    val canConfirm = needed || entry.request.prompt != null
    val continueLabel = stringResource(R.string.chat_connector_continue)
    val changeLabel =
        stringResource(
            if (action.allow) R.string.chat_connector_allow else R.string.chat_connector_deny,
        )
    SettingsSheet(
        title = stringResource(R.string.chat_connector_review_permissions),
        onDismiss = onDismiss,
        fullScreenInShortWindow = true,
        dismissible = !busy,
        pinActions = true,
        actions = {
            OkouFormActions(
                cancelLabel =
                    stringResource(
                        if (canConfirm) R.string.settings_cancel else R.string.updates_close,
                    ),
                confirmLabel = if (needed) changeLabel else continueLabel.takeIf { canConfirm },
                cancel = onDismiss,
                confirm = { onConfirm(duration.takeIf { needed && action.allow }) },
                confirmEnabled = !busy && !reading,
                cancelEnabled = !busy,
                confirmLayoutLabels = listOf(continueLabel, changeLabel),
            )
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
                Text(permissionName(row.permission.name))
                row.description?.let { ConversationActionText(it) }
                row.allowed?.let {
                    ConversationActionText(
                        stringResource(
                            if (it) R.string.chat_connector_currently_allowed
                            else R.string.chat_connector_currently_denied,
                        ),
                    )
                }
                row.grant?.expiresAt?.let { expiry ->
                    val formatted =
                        DateUtils.formatDateTime(
                            LocalContext.current,
                            expiry.toEpochMilliseconds(),
                            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
                        )
                    ConversationActionText(
                        stringResource(R.string.chat_connector_grant_expires, formatted),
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
            ConnectorPolicyMenuRow(
                enabled = !busy && !reading && entry.selectedDuration == null,
                supportingContent = { Text(stringResource(duration.label())) },
                items = { close ->
                    PermissionDuration.entries.map { option ->
                        WorkspaceMenuItem(
                            stringResource(option.label()),
                            selected = option == duration,
                            key = option,
                        ) {
                            close()
                            chosenDuration = option
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.chat_connector_access_duration))
            }
        }
        when (entry.phase) {
            Phase.Reading,
            Phase.CheckingPolicy ->
                RecoveryNote(stringResource(R.string.chat_remote_checking), announced = true)
            Phase.ApplyFailed ->
                RecoveryNote(stringResource(R.string.chat_connector_apply_failed), error = true)
            else -> Unit
        }
    }
}

private fun PermissionDuration.label(): Int =
    when (this) {
        PermissionDuration.Hour -> R.string.chat_connector_duration_hour
        PermissionDuration.Day -> R.string.chat_connector_duration_day
        PermissionDuration.Week -> R.string.chat_connector_duration_week
        PermissionDuration.Always -> R.string.chat_connector_duration_always
    }

@Composable
private fun permissionName(name: String): String =
    if (name == "__unknown__") stringResource(R.string.chat_connector_other_endpoints) else name

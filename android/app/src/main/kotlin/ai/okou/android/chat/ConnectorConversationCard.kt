package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.chat.ConnectorConversationAction.Authorize
import ai.okou.android.chat.ConnectorConversationAction.MemberApproval
import ai.okou.android.chat.ConnectorConversationAction.Permissions
import ai.okou.android.chat.ConnectorConversationModel.Phase
import ai.okou.android.connectors.ConnectorAuthorizationSheet
import ai.okou.android.connectors.ConnectorMark
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    focusKey: String,
    links: ConversationLinkActions?,
    modifier: Modifier,
) {
    val request = block.request
    if (request.action == ConnectorConversationAction.Browser) {
        val target = conversationLink(block.originalUrl) as? ConversationLink.Web
        FailureFeedbackCard(R.string.connector_connect, modifier) {
            Text(
                stringResource(
                    R.string.chat_remote_browser_handoff,
                    stringResource(R.string.chat_connector_service),
                ),
            )
            if (target != null && links != null) {
                OutlinedButton(onClick = { links.open(target, focusKey) }) {
                    Text(stringResource(R.string.chat_remote_open_in_browser))
                }
            }
        }
        return
    }
    val model = LocalConnectorConversation.current
    if (model == null) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val id = remember(block, messageKey) { connectorConversationId(block, messageKey) }
    val snapshot by model.state.collectAsStateWithLifecycle()
    val entry = snapshot.entries[id]
    LifecycleResumeEffect(id, model) {
        model.prepare(id, request)
        onPauseOrDispose {}
    }
    if (entry?.phase == Phase.Unavailable || entry != null && entry.request != request) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val action = request.action
    val account = entry?.account
    val reuseAccount =
        action is Authorize && action.connectionId == null && account?.connected == true
    val title =
        when (action) {
            is Authorize ->
                if (action.connectionId != null || account?.connected == false)
                    R.string.connector_reauthorize
                else R.string.connector_connect
            is MemberApproval -> R.string.chat_connector_member_approval
            else -> R.string.chat_connector_review_permissions
        }
    val phase = entry?.phase ?: Phase.Initial
    var review by remember(id) { mutableStateOf(false) }
    FailureFeedbackCard(title, modifier, testTag = "connector-conversation-card") {
        when (action) {
            is Authorize -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ConnectorMark(entry?.icon, 24.dp)
                    Text(entry?.label ?: action.slug)
                }
                account?.label?.let { CardText(it) }
                if (reuseAccount && phase == Phase.Ready) {
                    CardText(stringResource(R.string.connector_connected))
                }
            }
            is MemberApproval -> {
                entry?.member?.let { CardText(it.label) }
                CardText(stringResource(R.string.chat_connector_member_scope))
            }
            is Permissions -> {
                if (action.batch) {
                    CardText(
                        stringResource(R.string.chat_connector_permission_count, action.items.size),
                    )
                } else {
                    val item = action.items.single()
                    CardText(entry?.permissions?.singleOrNull()?.connectorLabel ?: item.slug)
                    CardText(permissionName(item.name))
                    listOfNotNull(action.method, action.path)
                        .joinToString(" ")
                        .takeIf { it.isNotEmpty() }
                        ?.let { CardText(it) }
                    action.reason?.let { CardText(it) }
                }
            }
            ConnectorConversationAction.Browser -> Unit
        }
        val status =
            when (phase) {
                Phase.Initial,
                Phase.Reading -> null
                Phase.ReadFailed -> R.string.chat_remote_check_failed
                Phase.ApplyFailed -> R.string.chat_connector_apply_failed
                Phase.Applied ->
                    if (action is Authorize) R.string.connector_connected
                    else R.string.chat_connector_saved
                Phase.CheckingPolicy -> R.string.chat_remote_checking
                Phase.Applying -> R.string.chat_connector_saving
                Phase.Continuing -> R.string.chat_connector_sending
                Phase.RetryFollowup -> R.string.chat_connector_followup_failed
                Phase.Sent -> R.string.chat_remote_followup_sent
                else -> null
            }
        status?.let { CardText(stringResource(it)) }
        if (phase == Phase.Initial || phase == Phase.Reading) {
            ConversationActionSkeleton(id, "connector-conversation-skeleton")
        }
        val button =
            when (phase) {
                Phase.ReadFailed -> R.string.retry
                Phase.RetryFollowup -> R.string.chat_remote_retry_followup
                Phase.Ready,
                Phase.ApplyFailed ->
                    when (action) {
                        is Authorize ->
                            if (reuseAccount) R.string.chat_connector_continue else title
                        is MemberApproval ->
                            if (entry?.needsPolicyChange == true) R.string.chat_remote_allow
                            else R.string.chat_connector_continue
                        else -> R.string.chat_connector_review
                    }
                else -> null
            }
        if (button != null) {
            Button(
                onClick = {
                    when {
                        phase == Phase.ReadFailed -> model.prepare(id, request)
                        phase == Phase.RetryFollowup -> model.retryFollowup(id)
                        action is Authorize -> model.openAuthorization(id, account)
                        action is MemberApproval ->
                            model.confirmPolicy(
                                id,
                                changesConfirmed = entry?.needsPolicyChange == true,
                            )
                        action is Permissions -> review = true
                    }
                },
                modifier = Modifier.padding(top = 8.dp),
                enabled = action !is Authorize || snapshot.authorizing == null,
            ) {
                Text(stringResource(button))
            }
        }
    }
    if (
        review &&
            action is Permissions &&
            entry != null &&
            phase in setOf(Phase.Ready, Phase.ApplyFailed, Phase.CheckingPolicy, Phase.Applying)
    ) {
        PermissionReviewSheet(
            action,
            entry,
            onDismiss = { review = false },
            onConfirm = { confirmed, duration -> model.confirmPolicy(id, confirmed, duration) },
        )
    } else if (
        review &&
            phase in
                setOf(
                    Phase.Applied,
                    Phase.Sent,
                    Phase.ReadFailed,
                    Phase.RetryFollowup,
                    Phase.Continuing,
                    Phase.Unavailable,
                )
    ) {
        androidx.compose.runtime.LaunchedEffect(phase) { review = false }
    }
}

@Composable
internal fun ConnectorConversationAuthorizationHost(model: ConnectorConversationModel) {
    val snapshot by model.state.collectAsStateWithLifecycle()
    val panel = snapshot.authorizing ?: return
    val key = panel.entryId
    val request = snapshot.entries[key]?.request?.action as? Authorize ?: return
    val authorization = model.authorization
    val state by authorization.uiState.collectAsStateWithLifecycle()
    val account =
        panel.connectionId?.let { id -> state.accountsFor(request.slug).find { it.id == id } }
    val feedback = remember(key) { SnackbarHostState() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { authorization.resume() }
    if (state.detail.data == null || panel.connectionId != null && account == null) {
        SettingsSheet(
            title =
                stringResource(
                    if (panel.connectionId == null) R.string.connector_connect
                    else R.string.connector_reauthorize,
                ),
            onDismiss = model::closeAuthorization,
            fullScreenInShortWindow = true,
        ) {
            val failed =
                state.detail.failure != null ||
                    state.accounts.failure != null ||
                    panel.connectionId != null && state.accounts.data != null
            if (failed) {
                CardText(stringResource(R.string.chat_remote_check_failed))
                if (state.accounts.failure != null || state.detail.failure != null) {
                    Button(onClick = authorization::resume) { Text(stringResource(R.string.retry)) }
                }
            } else {
                ConversationActionSkeleton(key, "connector-authorization-skeleton")
            }
        }
    } else {
        ConnectorAuthorizationSheet(
            authorization,
            state.detail.data?.entry?.name ?: request.slug,
            state.detail,
            account,
            addingAccount = state.accountsFor(request.slug).isNotEmpty(),
            canModify = state.canChangeAccounts,
            action = state.action,
            cancel = model::closeAuthorization,
            readFeedback = feedback,
        )
    }
}

@Composable
private fun PermissionReviewSheet(
    action: Permissions,
    entry: ConnectorConversationModel.Entry,
    onDismiss: () -> Unit,
    onConfirm: (Boolean, PermissionDuration?) -> Unit,
) {
    var duration by remember { mutableStateOf(entry.selectedDuration ?: action.duration) }
    var expanded by remember { mutableStateOf(false) }
    val busy = entry.phase == Phase.CheckingPolicy || entry.phase == Phase.Applying
    val needed = entry.needsPolicyChange
    SettingsSheet(
        title = stringResource(R.string.chat_connector_review_permissions),
        onDismiss = onDismiss,
        fullScreenInShortWindow = true,
        dismissible = !busy,
        pinActions = true,
        actions = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss, enabled = !busy) {
                    Text(stringResource(R.string.settings_cancel))
                }
                Button(
                    onClick = { onConfirm(needed, duration.takeIf { needed && action.allow }) },
                    enabled = !busy,
                ) {
                    Text(
                        stringResource(
                            when {
                                !needed -> R.string.chat_connector_continue
                                action.allow -> R.string.chat_connector_allow
                                else -> R.string.chat_connector_deny
                            },
                        ),
                    )
                }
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
                Text(permissionName(row.permission.name))
                row.description?.let { CardText(it) }
                row.allowed?.let {
                    CardText(
                        stringResource(
                            if (it) R.string.chat_connector_currently_allowed
                            else R.string.chat_connector_currently_denied,
                        ),
                    )
                }
            }
        }
        action.reason?.let { CardText(it) }
        listOfNotNull(action.method, action.path)
            .joinToString(" ")
            .takeIf { it.isNotEmpty() }
            ?.let { CardText(it) }
        if (action.allow && needed) {
            OutlinedButton(
                onClick = { expanded = true },
                enabled = !busy && entry.selectedDuration == null,
            ) {
                Text(stringResource(duration.label()))
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (option in PermissionDuration.entries) {
                    DropdownMenuItem(
                        text = { Text(stringResource(option.label())) },
                        onClick = {
                            duration = option
                            expanded = false
                        },
                    )
                }
            }
        }
        when (entry.phase) {
            Phase.CheckingPolicy -> CardText(stringResource(R.string.chat_remote_checking))
            Phase.ApplyFailed -> CardText(stringResource(R.string.chat_connector_apply_failed))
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

@Composable
private fun CardText(text: String) {
    Text(
        text,
        Modifier.padding(top = 4.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

package ai.okou.android.chat

import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.Authorization
import ai.okou.android.chat.ConnectorConversationAction.Authorize
import ai.okou.android.chat.ConnectorConversationAction.CustomAuthorization
import ai.okou.android.chat.ConnectorConversationAction.CustomConnect
import ai.okou.android.chat.ConnectorConversationAction.CustomReconnect
import ai.okou.android.connectors.ConnectorAuthorizationSheet
import ai.okou.android.connectors.ConnectorMark
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.CustomConnectorAuthorizationHost
import ai.okou.android.connectors.CustomConnectorMark
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R as ConnectorsR
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun ConnectorAuthorizationCard(
    id: String,
    request: ConnectorConversationRequest,
    action: Authorization,
    model: ConnectorAuthorizationCardStore?,
    modifier: Modifier,
) {
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    LifecycleResumeEffect(id, model, request) {
        model.activate(id, request)
        onPauseOrDispose { model.deactivate(id) }
    }
    val card by
        remember(model, id) { model.observe(id) }
            .collectAsStateWithLifecycle(remember(model, id) { model.currentCard(id) })
    val entry = card.entry
    if (entry?.phase == Phase.Unavailable || entry != null && entry.request != request) {
        ConversationUnavailableActionCard(modifier)
        return
    }
    val account = entry?.account
    val builtin = entry?.review as? ConnectorAuthorizationCardStore.Review.Builtin
    val reuseAccount = entry?.reuseAccount == true
    val title =
        when (action) {
            is Authorize ->
                if (action.connectionId != null || account?.connected == false)
                    ConnectorsR.string.connector_reauthorize
                else ConnectorsR.string.connector_connect
            is CustomConnect ->
                if (
                    entry?.customConnector?.integrationManaged != true &&
                        entry?.customAccount?.connected == false
                )
                    ConnectorsR.string.connector_reauthorize
                else ConnectorsR.string.connector_connect
            is CustomReconnect -> ConnectorsR.string.connector_reauthorize
        }
    val phase = entry?.phase ?: Phase.Initial
    val followup = entry?.followup ?: FollowupState.Idle
    val cards = LocalConversationActionCards.current
    val authFocus = cards?.let {
        rememberCardOverlayFocus(
            it,
            id,
            busy =
                phase == Phase.Reading ||
                    phase == Phase.Applying ||
                    followup == FollowupState.Sending ||
                    !card.canOpenAuthorization,
            enabled =
                card.canOpenAuthorization &&
                    phase == Phase.Ready &&
                    followup == FollowupState.Idle &&
                    !reuseAccount,
        )
    }
    ConversationActionCard(title, modifier, testTag = "connector-conversation-card") {
        when (action) {
            is Authorize -> {
                Row(
                    Modifier.padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ConnectorMark(builtin?.icon, 24.dp)
                    Text(
                        builtin?.label ?: action.slug,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                account?.label?.let { ConversationActionText(it) }
                account?.identity?.let { ConversationActionText(it) }
                if (!followup.isReceipt && phase != Phase.Applied && account?.connected == false) {
                    ConversationActionNote(
                        stringResource(ConnectorsR.string.connector_needs_auth),
                        error = true,
                        announced = true,
                    )
                }
            }
            is CustomAuthorization -> {
                val connector = entry?.customConnector
                val displayName = connector?.displayName ?: (action as? CustomConnect)?.slug
                if (displayName != null) {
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
                            iconDataUrl = connector?.iconDataUrl,
                            size = 24.dp,
                        )
                        Text(displayName, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                entry?.customAccount?.label?.let { ConversationActionText(it) }
                entry?.customAccount?.identity?.let { ConversationActionText(it) }
                if (
                    !followup.isReceipt &&
                        phase != Phase.Applied &&
                        connector?.integrationManaged != true &&
                        entry?.customAccount?.connected == false
                ) {
                    ConversationActionNote(
                        stringResource(ConnectorsR.string.connector_needs_auth),
                        error = true,
                        announced = true,
                    )
                }
            }
        }
        if (reuseAccount && followup == FollowupState.Idle && phase == Phase.Ready) {
            ConversationActionNote(
                stringResource(ConnectorsR.string.connector_connected),
                announced = true,
            )
        }
        val button =
            if (reuseAccount)
                UiR.string.conversation_action_continue.takeIf { request.prompt != null }
            else title
        ConnectorCardFooter(
            id,
            phase,
            followup,
            hasDetails = entry?.review != null,
            applied = ConnectorsR.string.connector_connected,
            button = button,
            enabled = reuseAccount || card.canOpenAuthorization,
            focusRequester = authFocus?.requester,
        ) {
            if (phase == Phase.Applied && followup == FollowupState.Failed) {
                model.retryFollowup(id)
            } else {
                val open = {
                    when (action) {
                        is Authorize -> model.openAuthorization(id, account)
                        is CustomAuthorization ->
                            model.openCustomAuthorization(
                                id,
                                entry?.customConnector,
                                entry?.customAccount,
                            )
                    }
                }
                if (!reuseAccount && authFocus != null) {
                    authFocus.track(ConversationAuthorizationOwner.ConnectorCard, open)
                } else {
                    open().let {}
                }
            }
        }
    }
}

@Composable
internal fun ConnectorConversationAuthorizationHost(model: ConnectorAuthorizationCardStore) {
    val current by model.authorizing.collectAsStateWithLifecycle()
    val panel = current ?: return
    if (panel.builtinSlug != null) {
        ConnectorAccountAuthorizationHost(
            model.authorization,
            panel.builtinSlug,
            panel.connectionId,
            model::closeAuthorization,
            presented = panel.presented,
        )
    } else {
        CustomConnectorAuthorizationHost(
            model.customAuthorization,
            model::closeAuthorization,
            presented = panel.presented,
        )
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
    val activeAuthorization = verifyingReceipt || state.action?.authorization != null
    val account = connectionId?.let { id -> state.accountsFor(slug).find { it.id == id } }
    val feedback = remember(slug, connectionId) { SnackbarHostState() }
    val accountsFailed =
        !activeAuthorization && state.accounts.data == null && state.accounts.failure != null
    val waitingForAccount =
        !activeAuthorization &&
            connectionId != null &&
            account == null &&
            !accountsFailed &&
            state.accounts.data == null
    val accountUnavailable =
        !activeAuthorization &&
            connectionId != null &&
            account == null &&
            !accountsFailed &&
            state.accounts.data != null
    ConnectorAuthorizationSheet(
        model = authorization,
        service = state.detail.data?.entry?.name,
        detail = state.detail,
        account = account,
        addingAccount = state.accountsFor(slug).isNotEmpty(),
        canModify = state.canChangeAccounts,
        action = state.action,
        cancel = close,
        readFeedback = feedback,
        allowDismiss = dismissible,
        reauthorizing = connectionId != null,
        waitingForAccount = waitingForAccount,
        accountUnavailable = accountUnavailable,
        accountsFailed = accountsFailed,
        loadingStartedAt = state.detail.startedAt ?: state.accounts.startedAt,
        contentKey = slug to connectionId,
    )
}

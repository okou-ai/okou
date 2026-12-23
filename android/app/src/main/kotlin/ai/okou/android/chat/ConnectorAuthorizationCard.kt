package ai.okou.android.chat

import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.Authorization
import ai.okou.android.chat.ConnectorConversationAction.Authorize
import ai.okou.android.chat.ConnectorConversationAction.CustomAuthorization
import ai.okou.android.chat.ConnectorConversationAction.CustomConnect
import ai.okou.android.chat.ConnectorConversationAction.CustomReconnect
import ai.okou.android.connectors.ConnectorAuthorizationSheet
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.CustomConnectorAuthorizationHost
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R as ConnectorsR
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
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
                    UiR.string.okou_action_reconnect
                else ConnectorsR.string.connector_connect
            is CustomConnect ->
                if (
                    entry?.customConnector?.integrationManaged != true &&
                        entry?.customAccount?.connected == false
                )
                    UiR.string.okou_action_reconnect
                else ConnectorsR.string.connector_connect
            is CustomReconnect -> UiR.string.okou_action_reconnect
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
    val connector = entry?.customConnector
    val name =
        when (action) {
            is Authorize -> builtin?.label ?: action.slug
            is CustomConnect -> connector?.displayName ?: action.slug
            is CustomReconnect -> connector?.displayName ?: stringResource(title)
        }
    val accountLabel =
        when (action) {
            is Authorize -> account?.label ?: account?.identity
            is CustomAuthorization -> entry?.customAccount?.label ?: entry?.customAccount?.identity
        }
    val needsAuthorization =
        !followup.isReceipt &&
            phase != Phase.Applied &&
            when (action) {
                is Authorize -> account?.connected == false
                is CustomAuthorization ->
                    connector?.integrationManaged != true &&
                        entry?.customAccount?.connected == false
            }
    val button =
        if (reuseAccount) UiR.string.conversation_action_continue.takeIf { request.prompt != null }
        else title
    val status =
        connectorCardStatus(
            phase,
            followup,
            hasDetails = entry?.review != null,
            applied = ConnectorsR.string.connector_connected,
            button = button,
            enabled = reuseAccount || card.canOpenAuthorization,
        )
    val connected = reuseAccount && followup == FollowupState.Idle && phase == Phase.Ready
    val statusLabel =
        listOfNotNull(
                stringResource(ConnectorsR.string.connector_connected).takeIf { connected },
                stringResource(ConnectorsR.string.connector_needs_auth).takeIf {
                    needsAuthorization
                },
                // "Reconnect required" already says what a tap does.
                status.label().takeUnless {
                    connected && button == null || needsAuthorization && status.note == null
                },
            )
            .joinToString(" · ")
    // The connection has a flow of its own, so the card opens it rather than a detail sheet.
    ConversationApprovalCard(
        title = name,
        icon = UiR.drawable.okou_ic_link,
        subtitle = accountLabel,
        status = statusLabel,
        testTag = "connector-conversation-card",
        modifier = modifier,
        focusRequester = authFocus?.requester,
        enabled = status.enabled,
        onOpen = {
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
        },
    )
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

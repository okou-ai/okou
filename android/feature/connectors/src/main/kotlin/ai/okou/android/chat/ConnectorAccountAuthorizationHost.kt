package ai.okou.android.chat

import ai.okou.android.connectors.ConnectorAction
import ai.okou.android.connectors.ConnectorAuthorizationSheet
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorResult
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun ConnectorAccountAuthorizationHost(
    authorization: ConnectorModel,
    slug: String,
    connectionId: String?,
    close: () -> Unit,
    presented: Boolean = true,
    accessLost: State<Boolean>? = null,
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
        accessLost = accessLost,
    )
}

internal val ConnectorAction.canDismissConversationPanel: Boolean
    // The request owner still needs to consume the verified result after the readback completes.
    get() = !busy && !reconciling && result != ConnectorResult.Authorized

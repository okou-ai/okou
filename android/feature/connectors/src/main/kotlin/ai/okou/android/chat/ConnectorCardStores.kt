package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.connectors.ConnectorPermissionInvalidation
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorVisual
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow

class ConnectorCardStores(
    private val service: ConnectorService,
    continuation: ConversationActionContinuation,
    val overlayAuthorization: ConversationConnectorAuthorization,
    onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    scope: CoroutineScope,
    onConnectorChanged: (ConnectorTarget, String?) -> Unit = { _, _ -> },
    clock: Clock = Clock.System,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    onPermissionsChanged: (String) -> Unit = {},
    monotonicClock: TimeSource = TimeSource.Monotonic,
) {
    private val claims = ConnectorCardClaims()
    val policy =
        ConnectorPolicyApprovalStore(
            service,
            continuation,
            onAccepted,
            onSessionFailure,
            scope,
            overlayAuthorization.overlays::isReviewingPermissions,
            onConnectorChanged,
            clock,
            permissionInvalidations,
            onPermissionsChanged,
            claims,
        )
    val authorization =
        ConnectorAuthorizationCardStore(
            service,
            continuation,
            overlayAuthorization,
            onAccepted,
            onSessionFailure,
            scope,
            onCustomAuthorized = { connectorId ->
                policy.refreshCustomMembers(connectorId)
                onConnectorChanged(ConnectorTarget.Custom(connectorId), null)
            },
            monotonicClock,
            claims,
        )

    fun confirmationVisual(target: ConnectorTarget): Flow<ConnectorVisual?> = flow {
        val visual =
            try {
                service.confirmationVisual(target)
            } catch (failure: ApiFailure) {
                if (failure.isWorkspaceSessionFailure()) onSessionFailure(failure)
                null
            }
        emit(visual)
    }

    fun onChatChanges(changes: ChatChanges) {
        authorization.onChatChanges(changes)
        policy.onChatChanges(changes)
    }

    fun onAuthorizationReturn(attemptId: String, ticket: String? = null): Boolean {
        val builtin = authorization.authorization.onNativeAuthorizationReturn(attemptId, ticket)
        val custom =
            authorization.customAuthorization.onNativeAuthorizationReturn(attemptId, ticket)
        return builtin || custom
    }
}

package ai.okou.android.connectors

import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.chat.ChatChanges
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.mapNotNull

/** The workspace entry owns sync. Conversation authorization shares its service. */
fun workspaceConnectorModel(
    service: ConnectorService,
    userId: String,
    workspaceId: String,
    cache: WorkspaceSnapshot,
    changes: Flow<ChatChanges>,
    foreground: StateFlow<Boolean>,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
): ConnectorModel {
    val model =
        ConnectorModel(
            service,
            authorized = authorized,
            permissionInvalidations =
                changes.mapNotNull { if (it.resync || it.connectorPermissions) Unit else null },
            realtimeInvalidations = changes.mapNotNull { it.connectorInvalidation() },
            sessionFailure = onFailure,
        )
    service.directory.startSync(
        model.viewModelScope,
        userId,
        workspaceId,
        cache,
        changes,
        foreground,
        authorized,
        onFailure,
        model::directoryChanged,
    )
    return model
}

private fun ChatChanges.connectorInvalidation(): ConnectorRealtimeInvalidation? {
    val targets = connectorSlugs.mapNotNull(ConnectorTarget::parseWireKey).toSet()
    if (!resync && !connectorAccountAccess && targets.isEmpty()) return null
    return ConnectorRealtimeInvalidation(
        targets = targets,
        accountAccessChanged = connectorAccountAccess,
        resync = resync,
    )
}

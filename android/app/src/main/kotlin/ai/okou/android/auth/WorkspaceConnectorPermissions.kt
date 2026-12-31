package ai.okou.android.auth

import ai.okou.android.chat.ChatChanges
import ai.okou.android.connectors.ConnectorPermissionInvalidation
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

internal class WorkspaceConnectorPermissions(
    chatChanges: Flow<ChatChanges>,
    private val authorized: () -> Boolean,
) : ViewModel() {
    private val changes =
        MutableSharedFlow<ConnectorPermissionInvalidation>(extraBufferCapacity = 1)
    val invalidations = changes.asSharedFlow()

    init {
        viewModelScope.launch {
            chatChanges.collect {
                // Cards already receive remote changes through onChatChanges and skip Refresh.
                if (it.resync || it.connectorPermissions) {
                    publish(ConnectorPermissionInvalidation.Refresh)
                }
            }
        }
    }

    fun directoryChanged() = publish(ConnectorPermissionInvalidation.Refresh)

    fun editorSaved() = publish(ConnectorPermissionInvalidation.EditorSaved)

    fun cardApplied(id: String) = publish(ConnectorPermissionInvalidation.CardApplied(id))

    private fun publish(change: ConnectorPermissionInvalidation) {
        if (!authorized()) return
        if (!changes.tryEmit(change)) viewModelScope.launch { changes.emit(change) }
    }
}

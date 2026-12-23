package ai.okou.android.instructions

import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.instructions.PersonalInstructionsOwner.Connection
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

/** A workspace-authorized controller of the application's shared Instructions transaction. */
class PersonalInstructionsModel(
    service: PersonalInstructionsService,
    private val store: PersonalInstructionsDraftStore,
    private val identity: WorkspaceIdentity,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    realtimeInvalidations: Flow<Unit> = emptyFlow(),
    foreground: () -> Boolean = { true },
) : ViewModel() {
    private val connection = Connection(service, viewModelScope, authorized, onFailure, foreground)
    private val editor = store.attach(identity, connection)
    val uiState = editor.uiState
    internal val refreshFailureAnnouncement = PaneReadAnnouncements()

    init {
        viewModelScope.launch {
            realtimeInvalidations.collect { refreshFromForeground() }
        }
    }

    fun open(restoring: Boolean = false) = editor.open(connection, restoring)

    fun closePanel(clearFeedback: Boolean = false) = editor.closePanel(connection, clearFeedback)

    fun refreshFromForeground() = editor.refreshFromForeground(connection)

    fun edit(content: String) = editor.edit(connection, content)

    fun discardEdits(draftRevision: Long) = editor.discardEdits(connection, draftRevision)

    fun refresh() = editor.refresh(connection)

    fun save() = editor.save(connection)

    override fun onCleared() {
        connection.retire()
        store.detach(identity, connection, editor)
    }
}

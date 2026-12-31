package ai.okou.android.auth

import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationSharingModel
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectExpansionStore
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.preferences.MemberPreferences
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.preferences.MemberPreferencesService
import ai.okou.android.preferences.PreferenceChange
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory

internal inline fun <reified T : ViewModel> ViewModelStore.workspaceModel(
    key: String = T::class.java.name,
    crossinline create: () -> T,
): T = ViewModelProvider(this, viewModelFactory { initializer { create() } })[key, T::class.java]

internal fun ViewModelStore.workspaceNamePresentation() = workspaceModel {
    WorkspaceNamePresentation()
}

internal fun ViewModelStore.workspaceProjectExpansion(
    store: ProjectExpansionStore,
    identity: WorkspaceIdentity,
) = workspaceModel { ProjectExpansionModel(store, identity) }

internal fun ViewModelStore.workspacePreferences(
    service: MemberPreferencesService,
    initial: MemberPreferences,
    pending: PreferenceChange?,
    foreground: Boolean,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
) = workspaceModel {
    MemberPreferencesModel(initial, service, authorized, onFailure, initialPending = pending).also {
        it.foreground(foreground)
    }
}

internal fun ViewModelStore.workspaceSharing(
    owner: WorkspaceSession,
    history: ConversationHistoryModel,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
) = workspaceModel {
    ConversationSharingModel(
        service = owner.conversationSharing,
        history = history.uiState,
        authorized = authorized,
        onSessionFailure = onFailure,
        onCreated = artifactChanges()::shareCreated,
    )
}

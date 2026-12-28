package ai.okou.android.auth

import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.composerChromeProfiles
import ai.okou.android.chat.composerHistory
import ai.okou.android.chat.composerMentions
import ai.okou.android.chat.composerRecovery
import ai.okou.android.chat.composerSendActions
import ai.okou.android.chat.composerSkillWorkspaces
import ai.okou.android.chat.composerWorkflowCatalog
import ai.okou.android.chat.composerWorkspaceFiles
import ai.okou.android.chat.reconcileWorkspaceProjectChildren
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorTarget
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow

internal fun ViewModelStore.startupDraft(
    journal: ComposerJournalStore,
    identity: WorkspaceIdentity,
    authorized: () -> Boolean,
) =
    workspaceModel("startup-draft") {
        ChatComposerModel(null, journal, identity, authorized, {}, {})
    }

internal data class WorkspaceRunModels(
    val controls: RunControlsModel,
    val recovery: AssistantRecoveryModel,
)

internal fun ViewModelStore.workspaceRuns(
    owner: WorkspaceSession,
    identity: WorkspaceIdentity,
    chatModels: WorkspaceChatModels,
    runControlOwners: RunControlOwners,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    dispatcher: CoroutineDispatcher,
    foreground: StateFlow<Boolean>,
): WorkspaceRunModels {
    val (chats, history) = chatModels
    val controls = workspaceModel {
        RunControlsModel(
            owner.conversation,
            runControlOwners,
            identity,
            history,
            authorized,
            onFailure,
            dispatcher,
        )
    }
    val recovery = workspaceModel {
        AssistantRecoveryModel(
            owner,
            history,
            controls,
            authorized,
            onFailure,
            dispatcher,
            retryWhenActive = foreground,
            modelSaving = { threadId ->
                chats.uiState.value.hasPendingModelSwitch(threadId)
            },
        )
    }
    return WorkspaceRunModels(controls, recovery)
}

internal data class WorkspaceConversationModels(
    val composer: ChatComposerModel,
    val actionCards: ConversationActionCards,
)

internal fun ViewModelStore.workspaceConversation(
    owner: WorkspaceSession,
    identity: WorkspaceIdentity,
    chatModels: WorkspaceChatModels,
    entries: WorkspaceEntryModels,
    projectExpansion: ProjectExpansionModel,
    recovery: AssistantRecoveryModel,
    composerJournal: ComposerJournalStore,
    foreground: StateFlow<Boolean>,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    onMessageAccepted: () -> Unit,
): WorkspaceConversationModels {
    val (chats, history) = chatModels
    val changes = entries.realtime.changes
    val composer = workspaceModel {
        ChatComposerModel(
                owner.composer,
                composerJournal,
                identity,
                authorized,
                onFailure,
                chatModels::refreshAfterSend,
                recovery.composerRecovery(),
                history.composerHistory(),
                sendActions = chats.composerSendActions(),
                foreground = foreground,
                onMessageAccepted = onMessageAccepted,
                mentionSource =
                    composerMentions(
                        chats.uiState,
                        owner.remoteDeviceDirectory,
                        owner.artifacts,
                        changes,
                        authorized = authorized,
                        sessionFailure = onFailure,
                        chromeProfiles =
                            owner.remoteDeviceDirectory?.let { computers ->
                                owner.chromeProfileDiscovery?.let { discovery ->
                                    composerChromeProfiles(
                                        switches = entries.featureSwitches,
                                        computers = computers,
                                        discovery = discovery,
                                        invalidations = changes,
                                        authorized = authorized,
                                        sessionFailure = onFailure,
                                    )
                                }
                            },
                    ),
                workflowCatalog = entries.workflows?.repository?.composerWorkflowCatalog(),
                onWorkflowsAccepted = entries.workflows?.repository?.let { it::recordUse } ?: {},
                workspaceFiles =
                    owner.workspaceFileSearch?.let { search ->
                        composerWorkspaceFiles(
                            owner.chatList::projectDetail,
                            search,
                            changes,
                            authorized = authorized,
                            onFailure = onFailure,
                        )
                    },
                skillWorkspaces = chats.uiState.composerSkillWorkspaces(),
                skillInvalidations = changes,
                templateImageCategories = {
                    "composerImageCategories" in entries.featureSwitches.read()
                },
            )
            .also { model ->
                model.viewModelScope.reconcileWorkspaceProjectChildren(
                    model,
                    chats,
                    projectExpansion,
                    authorized,
                )
            }
    }
    val onConnectorChanged: (ConnectorTarget, String?) -> Unit = { target, connectionId ->
        entries.connectors?.invalidateExternalChange(target, connectionId)
    }
    val connectorAuthorization =
        owner.connectors?.let { service ->
            workspaceModel("conversation-connector-authorization") {
                ConnectorModel(
                    service,
                    authorized = authorized,
                    onAccountChanged = onConnectorChanged,
                    sessionFailure = onFailure,
                )
            }
        }
    val actionCards = workspaceModel {
        ConversationActionCards.workspace(
            owner = owner,
            chats = chats,
            history = history.uiState,
            refreshAfterSend = chatModels::refreshAfterSend,
            changes = changes,
            featureSwitches = entries.featureSwitches,
            connectorAuthorization = connectorAuthorization,
            permissionInvalidations = entries.connectorPermissions.invalidations,
            onPermissionsChanged = entries.connectorPermissions::cardApplied,
            onSessionFailure = onFailure,
            onPlanChanged = {
                recovery.refresh()
                entries.settings.defaultModel.evictCatalogOptions()
                entries.settings.defaultModel.foreground(foreground.value)
            },
            onConnectorChanged = onConnectorChanged,
            onRemoteDeviceChanged = {
                entries.computers?.onExternalChange()
            },
            recovery = recovery,
            composer = composer,
        )
    }
    return WorkspaceConversationModels(composer, actionCards)
}

package ai.okou.android.auth

import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatHistoryWarming
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.GmailReviewSwitch
import ai.okou.android.chat.SearchRecentChatsStore
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorRealtimeInvalidation
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.foryou.ForYouResponses
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.instructions.PersonalInstructionsModel
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceRealtimeInvalidation
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.settings.WorkspaceSettingsCache
import ai.okou.android.settings.WorkspaceSettingsModel
import ai.okou.android.settings.WorkspaceSettingsRealtimeInvalidation
import ai.okou.android.workflows.WorkflowModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch

class WorkspaceEntryModels
internal constructor(
    val artifacts: ArtifactCatalogModel,
    val chatArtifacts: ArtifactCatalogModel,
    val search: WorkspaceSearchModel,
    val workflows: WorkflowModel?,
    val connectors: ConnectorModel?,
    internal val connectorPermissions: WorkspaceConnectorPermissions,
    val computers: RemoteDeviceDirectoryModel?,
    internal val featureSwitches: WorkspaceFeatureSwitches,
    val settings: WorkspaceSettingsModel,
    val instructions: PersonalInstructionsModel,
    internal val realtime: WorkspaceRealtime,
    internal val warming: ChatHistoryWarming,
) {
    internal val workflowDirectoryReadAnnouncements = workflows?.let { PaneReadAnnouncements() }
    internal val workflowDetailReadAnnouncements = workflows?.let { PaneReadAnnouncements() }
}

internal fun ViewModelStore.artifactChanges() = workspaceModel { WorkspaceArtifactChanges() }

private fun ViewModelStore.realtime() = workspaceModel { WorkspaceRealtime() }

internal fun ViewModelStore.workspaceForYou(
    owner: WorkspaceSession,
    responses: Deferred<ForYouResponses>,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
): ForYouModel? =
    owner.forYou?.let { service ->
        workspaceModel {
            ForYouModel(
                service,
                responses,
                authorized,
                onFailure,
                realtimeInvalidations =
                    realtime().changes.mapNotNull { changes ->
                        if (changes.forYou || changes.resync) Unit else null
                    },
            )
        }
    }

/** Register the entry features on the same store as the chats that supply their history. */
internal fun ViewModelStore.workspaceEntries(
    owner: WorkspaceSession,
    identity: WorkspaceIdentity,
    role: String,
    chatModels: WorkspaceChatModels,
    cache: ChatCacheStore.Lease,
    forYou: ForYouModel?,
    searchRecents: SearchRecentChatsStore?,
    instructionsDrafts: PersonalInstructionsDraftStore,
    defaultModelStore: DefaultModelStore,
    settingsCache: WorkspaceSettingsCache?,
    composerJournal: ComposerJournalStore,
    dispatcher: CoroutineDispatcher,
    foreground: StateFlow<Boolean>,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
    readWorkspaceAdmin: suspend () -> Boolean,
    actionCards: () -> ConversationActionCards?,
): WorkspaceEntryModels {
    val (chats, history) = chatModels
    val realtime = realtime()
    val warming = workspaceModel {
        ChatHistoryWarming(
            service = owner.historyWarming,
            cache = cache,
            authorized = authorized,
            candidates = chats::historyWarmingCandidates,
            selected = { history.uiState.value.thread?.id },
            onFailure = onFailure,
            dispatcher = dispatcher,
            onUnavailable = history::forgetWarmedHistory,
        )
    }
    lateinit var evictCatalogs: () -> Unit
    val onCatalogDenied = { evictCatalogs() }
    val search = workspaceModel {
        WorkspaceSearchModel(
            owner,
            identity,
            searchRecents,
            authorized,
            onFailure,
            onCatalogDenied = onCatalogDenied,
        )
    }
    val chatArtifacts =
        workspaceModel("chat-artifacts") {
            ArtifactCatalogModel(
                owner.artifacts,
                cache = cache,
                catalogChanges = artifactChanges().forChatCatalog(realtime.changes),
                unavailableThreads = history.unavailableThreads,
                onCatalogDenied = onCatalogDenied,
                onArtifactsUnavailable = search::artifactsUnavailable,
                authorized = authorized,
                sessionFailure = onFailure,
            )
        }
    val artifacts = workspaceModel {
        ArtifactCatalogModel(
            owner.artifacts,
            catalogChanges = realtime.changes,
            onCatalogDenied = onCatalogDenied,
            onCatalogRefreshed = search::catalogRefreshed,
            sharedInlineImages = chatArtifacts.inlineImages,
            sharedLinkEditors = chatArtifacts.linkEditors,
            sharedActions = chatArtifacts.actions,
            authorized = authorized,
            sessionFailure = onFailure,
        )
    }
    evictCatalogs = {
        search.evictDeniedArtifacts()
        artifacts.evictDeniedCatalogs()
        chatArtifacts.evictDeniedCatalogs()
    }
    val instructions = workspaceModel {
        PersonalInstructionsModel(
            owner,
            instructionsDrafts,
            identity,
            authorized,
            onFailure,
            realtimeInvalidations =
                realtime.changes.mapNotNull { changes ->
                    if (changes.personalInstructions || changes.resync) Unit else null
                },
            foreground = { foreground.value },
        )
    }
    val featureSwitches = workspaceModel {
        WorkspaceFeatureSwitches(
            readEnabled = { owner.featureSwitches().enabled.toSet() },
            authorized = authorized,
        )
    }
    val settings = workspaceModel {
        WorkspaceSettingsModel(
                owner,
                identity,
                defaultModelStore,
                role == "org:admin",
                readWorkspaceAdmin,
                authorized,
                onFailure,
                cache = settingsCache,
                onFeedSourcesChanged = { forYou?.refresh() },
                workspaceFeatureSwitches = featureSwitches,
                realtimeInvalidations = realtime.changes.mapNotNull { it.settingsInvalidation() },
            )
            .also { it.defaultModel.foreground(foreground.value) }
    }
    val workflows =
        owner.workflowService?.let { service ->
            workspaceModel {
                WorkflowModel(
                        service,
                        authorized = authorized,
                        onFailure = onFailure,
                        onRunAccepted = history::invalidate,
                        commandCache = composerJournal.workflowCacheFile(identity),
                        gmailMcpEnabled = {
                            featureSwitches.snapshot.value[GmailReviewSwitch] == true
                        },
                    )
                    .also { workflows ->
                        workflows.viewModelScope.launch {
                            realtime.changes.collect { changes ->
                                workflows.realtimeChanged(
                                    automationThreads = changes.automationThreads,
                                    workflowThreads = changes.workflowThreads,
                                    skillImport = changes.skillImport,
                                    connectorSlugs = changes.connectorSlugs,
                                    accountAccessChanged = changes.connectorAccountAccess,
                                    resync = changes.resync,
                                )
                            }
                        }
                    }
            }
        }
    val connectorPermissions = workspaceModel {
        WorkspaceConnectorPermissions(realtime.changes, authorized)
    }
    val connectors =
        owner.connectors?.let { service ->
            workspaceModel {
                ConnectorModel(
                    service,
                    authorized = authorized,
                    permissionInvalidations = connectorPermissions.invalidations,
                    realtimeInvalidations =
                        realtime.changes.mapNotNull { it.connectorInvalidation() },
                    onPermissionsSaved = connectorPermissions::editorSaved,
                    sessionFailure = onFailure,
                )
            }
        }
    val computers =
        owner.remoteDeviceDirectory?.let { service ->
            workspaceModel {
                RemoteDeviceDirectoryModel(
                    service = service,
                    phone = owner.thisPhone,
                    authorized = authorized,
                    realtimeInvalidations =
                        realtime.changes.mapNotNull { it.directoryInvalidation() },
                    onDirectoryMutated = {
                        if (authorized())
                            actionCards()?.remoteDeviceActions?.onDirectoryInvalidated()
                    },
                    onSessionFailure = onFailure,
                )
            }
        }
    return WorkspaceEntryModels(
        artifacts,
        chatArtifacts,
        search,
        workflows,
        connectors,
        connectorPermissions,
        computers,
        featureSwitches,
        settings,
        instructions,
        realtime,
        warming,
    )
}

private fun ChatChanges.settingsInvalidation(): WorkspaceSettingsRealtimeInvalidation? {
    val creditUsage = usageThreads.isNotEmpty()
    if (!resync && !billing && !runModels && !defaultModel && !defaultImageModel && !creditUsage)
        return null
    return WorkspaceSettingsRealtimeInvalidation(
        billing = billing,
        runModels = runModels,
        resync = resync,
        defaultModel = defaultModel,
        defaultImageModel = defaultImageModel,
        creditUsage = creditUsage,
    )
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

private fun ChatChanges.directoryInvalidation(): RemoteDeviceRealtimeInvalidation? {
    val cloudUsage = runQueue || indicators || list
    if (!resync && !remoteDevices && !cloudUsage) return null
    return RemoteDeviceRealtimeInvalidation(
        remoteDevices = remoteDevices,
        cloudUsage = cloudUsage,
        resync = resync,
    )
}

package ai.okou.android.chat

import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.artifacts.ArtifactService
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.remotedevices.ChromeProfile
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import ai.okou.android.settings.SubscriptionResetOutcome
import ai.okou.android.workflows.WorkflowDirectoryState
import ai.okou.android.workflows.WorkflowRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

fun interface ChromeProfileDiscovery {
    suspend fun list(host: String, checkOwner: suspend () -> Unit): List<ChromeProfile>
}

internal class ChromeProfileSource(
    val switches: WorkspaceFeatureSwitches,
    val discovery: ChromeProfileDiscovery,
    val computers: RemoteDeviceDirectoryService? = null,
)

internal fun ChatListModel.composerSendActions() =
    ComposerSendActions(
        showOutgoingActivity = ::showOutgoingActivity,
        acknowledgeOutgoingActivity = ::acknowledgeOutgoingActivity,
        refreshAfterSendFailure = ::refreshAfterSendFailure,
        invalidateProjectMetadata = ::invalidateProjectMetadata,
        retainChat = { retainAcceptedNewChats(listOf(it)) },
        restoreChats = { retainAcceptedNewChats(it, restored = true) },
        missingAcceptedChats = missingAcceptedChats,
    )

internal fun ConversationHistoryModel.composerHistory(): ComposerHistory {
    fun snapshot(state: ConversationUiState): ComposerHistoryEvidence {
        val threadId = state.thread?.id ?: return ComposerHistoryEvidence()
        val transcript = state.transcript ?: return ComposerHistoryEvidence(threadId = threadId)
        return ComposerHistoryEvidence(
            threadId = threadId,
            persistedIds = transcript.persistedIds,
            pendingInputIds = transcript.pendingInputIds,
            hasConfirmedTranscript = true,
            hasConfirmedCheckpoint = checkpoint(threadId) != null,
        )
    }
    return ComposerHistory(current = { snapshot(uiState.value) }, updates = uiState.map(::snapshot))
}

internal fun ChatComposerModel.startFork(
    thread: ConfirmedChat,
    reply: HistoryMessage,
    initialFeedback: ComposerFeedbackSelection? = null,
): Boolean {
    if (!reply.canFork()) return false
    val runId = reply.runId ?: return false
    return startFork(ReplyForkOrigin(thread.id, thread.projectId, runId, reply.id), initialFeedback)
}

internal fun AssistantRecoveryModel.composerRecovery(): ComposerRecoveryAccess =
    object : ComposerRecoveryAccess {
        override fun current(threadId: String, failureId: String): ComposerRecoveryContext? {
            val selected =
                selection()?.takeIf { it.failureId == failureId && it.threadId == threadId }
                    ?: return null
            val displayed =
                uiState.value.data
                    ?.takeIf { it.selection == selected }
                    ?.let { DisplayedRecoveryAccount(it.account?.id, it.resetAccount?.id) }
            return ComposerRecoveryContext(selected, generation, displayed)
        }

        override suspend fun validate(
            selection: RecoverySelection,
            generation: Long,
        ): ComposerRecoverySnapshot =
            this@composerRecovery.validate(selection, generation).toComposerSnapshot()

        override suspend fun requireWritable(selection: RecoverySelection, generation: Long) =
            this@composerRecovery.requireWritable(selection, generation)

        override suspend fun resetAccount(
            accountId: String,
            idempotencyKey: String,
        ): RecoveryResetOutcome =
            service.resetSubscription(accountId, idempotencyKey).outcome.toComposerOutcome()

        override suspend fun hasNewerMessage(selection: RecoverySelection): Boolean =
            this@composerRecovery.hasNewerMessage(selection)
    }

private fun FailureRecoveryData.toComposerSnapshot(): ComposerRecoverySnapshot {
    val selected = selection
    val supportsPriority =
        selected.priority &&
            selected.model?.let { model ->
                model == "auto" || models?.any { it.id == model } == true
            } == true
    val canResetAccount =
        classification.kind == FailureKind.Usage &&
            classification.framework == RecoveryFramework.Codex &&
            classification.limit != RecoveryLimit.Model
    return ComposerRecoverySnapshot(
        selection = selected,
        canSend = canSend,
        accountId = account?.id,
        resetAccountId = resetAccount?.id,
        resetTimes = resetTimes,
        canResetAccount = canResetAccount,
        supportsPriorityTier = supportsPriority,
        hasQueuedMessage = hasQueuedMessage,
    )
}

private fun SubscriptionResetOutcome.toComposerOutcome(): RecoveryResetOutcome =
    when (this) {
        SubscriptionResetOutcome.RESET -> RecoveryResetOutcome.RESET
        SubscriptionResetOutcome.NOTHINGTORESET -> RecoveryResetOutcome.NOTHINGTORESET
        SubscriptionResetOutcome.NOCREDIT -> RecoveryResetOutcome.NOCREDIT
        SubscriptionResetOutcome.ALREADYREDEEMED -> RecoveryResetOutcome.ALREADYREDEEMED
    }

internal fun WorkflowRepository.accepted(message: SendRequestVariant1UserMessage) =
    recordUse(sentWorkflowNames(message))

internal fun WorkflowRepository.composerWorkflows(): ComposerWorkflows =
    object : ComposerWorkflows {
        @Volatile
        private var cached: Pair<WorkflowDirectoryState, ComposerWorkflowDirectory>? = null

        private fun convert(source: WorkflowDirectoryState): ComposerWorkflowDirectory {
            cached?.let { (previous, converted) -> if (previous === source) return converted }
            val converted = source.toComposerDirectory()
            cached = source to converted
            return converted
        }

        override val current: ComposerWorkflowDirectory
            get() = convert(state.value)

        override val states: Flow<ComposerWorkflowDirectory> = state.map(::convert)

        override suspend fun showSuggestions(threadId: String?) =
            this@composerWorkflows.showSuggestions(threadId)

        override fun recordUse(names: Set<String>) = this@composerWorkflows.recordUse(names)
    }

private fun WorkflowDirectoryState.toComposerDirectory(): ComposerWorkflowDirectory =
    ComposerWorkflowDirectory(
        snapshot =
            snapshot?.let { current ->
                ComposerWorkflowCatalog(
                    workflows =
                        current.workflows.map {
                            ComposerWorkflowChoice(
                                id = it.id,
                                name = it.name,
                                displayName = it.displayName,
                                description = it.description,
                            )
                        },
                    recent = current.recent,
                )
            },
        failed = failed,
        accessGeneration = accessGeneration,
    )

internal fun composerMentionSource(
    projects: List<ConfirmedProject>,
    chats: List<ConfirmedChat>,
): ComposerMentionSource =
    ComposerMentionSource(
        projects.mapNotNull {
            ComposerMentionTarget.Project(it.id, it.name)
                .takeIf(ComposerMentionTarget::isValidMention)
        },
        chats.mapNotNull {
            val title = it.title?.takeIf { title -> title.isNotEmpty() }
            if (it.hidden == true || title == null) null
            else
                ComposerMentionTarget.Chat(it.id, title)
                    .takeIf(ComposerMentionTarget::isValidMention)
        },
    )

internal fun ChatListUiState.mentionProject(destination: MentionDestination): MentionProject? =
    mentionProject(projects, confirmedThreads, destination)

private fun mentionProject(
    projects: List<ConfirmedProject>,
    confirmedThreads: List<ConfirmedChat>,
    destination: MentionDestination,
): MentionProject? {
    if (destination.unavailable) return null
    val threadId = destination.threadId
    val projectId =
        if (threadId == null) destination.destination.projectId
        else confirmedThreads.firstOrNull { it.id == threadId && it.hidden != true }?.projectId
    if (projectId == null || projects.none { it.id == projectId }) return null
    val members =
        confirmedThreads
            .asSequence()
            .filter { it.hidden != true && it.projectId == projectId }
            .map { it.id }
            .toSet()
    val anchor = threadId ?: members.firstOrNull() ?: return null
    return MentionProject(projectId, anchor, members)
}

private fun composerMentionCatalog(
    projects: List<ConfirmedProject>,
    confirmedThreads: List<ConfirmedChat>,
    destination: MentionDestination,
): ComposerMentionCatalog {
    val local = composerMentionSource(projects, confirmedThreads)
    return ComposerMentionCatalog(
        projects = local.projects,
        chats = local.chats,
        project = mentionProject(projects, confirmedThreads, destination),
    )
}

internal fun StateFlow<ChatListUiState>.composerMentionDirectory(): ComposerMentionDirectory =
    object : ComposerMentionDirectory {
        override fun catalog(destination: MentionDestination): Flow<ComposerMentionCatalog> =
            map { it.projects to it.confirmedThreads }
                .distinctUntilChanged()
                .map { (projects, threads) ->
                    composerMentionCatalog(projects, threads, destination)
                }
                .distinctUntilChanged()

        override fun currentCatalog(destination: MentionDestination): ComposerMentionCatalog {
            val state = value
            return composerMentionCatalog(state.projects, state.confirmedThreads, destination)
        }
    }

internal fun Flow<ChatChanges>.composerMentionInvalidations(): Flow<ComposerMentionInvalidation> =
    map {
            ComposerMentionInvalidation(
                refreshDevices = it.resync || it.remoteDevices,
                refreshAllArtifacts = it.resync,
                artifactThreads = it.artifactThreads,
            )
        }
        .filter { it.refreshDevices || it.refreshAllArtifacts || it.artifactThreads.isNotEmpty() }

internal fun composerMentions(
    chats: StateFlow<ChatListUiState>,
    computers: RemoteDeviceDirectoryService?,
    artifacts: ArtifactService?,
    invalidations: Flow<ChatChanges>,
    authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
): ComposerMentions =
    ComposerMentions(
        directory = chats.composerMentionDirectory(),
        loadComputers =
            computers?.let { service ->
                {
                    service.listDevices().mapNotNull {
                        if (!it.isLinkedComputer) null
                        else
                            ComposerMentionTarget.Computer(it.id, it.displayName)
                                .takeIf(ComposerMentionTarget::isValidMention)
                    }
                }
            },
        loadArtifacts =
            artifacts?.let { service ->
                { threadId, query ->
                    val page = service.mentionCandidates(threadId, query)
                    ComposerArtifactMentionPage(
                        projectId = page.projectId,
                        items =
                            page.items.map {
                                ComposerArtifactMention(it.id, it.title, it.sourceChatTitle)
                            },
                        hasMore = page.hasMore,
                    )
                }
            },
        invalidations = invalidations.composerMentionInvalidations(),
        authorized = authorized,
        sessionFailure = sessionFailure,
    )

internal fun composerWorkspaceFiles(
    projectDetail: suspend (String) -> ConfirmedProject,
    search: WorkspaceFileSearch,
    changes: Flow<ChatChanges>,
    authorized: () -> Boolean,
    onFailure: (Exception) -> Unit,
): ComposerWorkspaceFiles =
    ComposerWorkspaceFiles(
        resolveFolder = { projectId ->
            val project = projectDetail(projectId)
            val host = project.connectionId
            val root = project.path
            if (
                project.id == projectId &&
                    project.archived != true &&
                    host != null &&
                    isStrictUuid(host) &&
                    root != null &&
                    root.startsWith('/')
            ) {
                ComposerWorkspaceFolder(host, root)
            } else null
        },
        search = search,
        invalidations = changes.filter { it.remoteDevices || it.resync }.map { Unit },
        authorized = authorized,
        onFailure = onFailure,
    )

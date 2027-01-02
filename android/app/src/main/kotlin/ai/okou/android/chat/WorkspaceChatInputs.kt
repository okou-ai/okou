package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactMentionContext
import ai.okou.android.artifacts.ArtifactService
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import ai.okou.android.remotedevices.chromeProfileGrant
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.SubscriptionResetOutcome
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowSnapshot
import ai.okou.android.workflows.WorkflowDirectoryState
import ai.okou.android.workflows.WorkflowRepository
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

internal fun composerChromeProfiles(
    switches: WorkspaceFeatureSwitches,
    computers: RemoteDeviceDirectoryService,
    discovery: ChromeProfileDiscovery,
    invalidations: Flow<ChatChanges>,
    authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
): ComposerChromeProfiles =
    ComposerChromeProfilePicker(
        switches = switches,
        resolveTarget = { deviceId ->
            computers
                .listDevices()
                .firstOrNull { it.id.equals(deviceId, ignoreCase = true) }
                ?.chromeProfileGrant(Clock.System.now())
                ?.let { ComposerChromeProfileTarget(it.host, it.expiresAt) }
        },
        discovery = discovery,
        invalidations = invalidations.composerDeviceInvalidations(),
        authorized = authorized,
        sessionFailure = sessionFailure,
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
                    ?.let {
                        DisplayedRecoveryAccount(
                            it.usage.account?.id,
                            it.usage.resetAccount?.reviewedRecoveryAccount(),
                        )
                    }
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

private fun FailureRecoveryData.toComposerSnapshot(): ComposerRecoverySnapshot =
    ComposerRecoverySnapshot(
        selection = selection,
        canSend = canSend,
        accountId = usage.account?.id,
        resetAccount = usage.resetAccount?.reviewedRecoveryAccount(),
        resetTimes = usage.resetTimes,
        canResetAccount = usage.canResetAccount,
        supportsPriorityTier = supportsPriorityTier,
        hasQueuedMessage = hasQueuedMessage,
    )

internal fun ModelAccountSubscription.reviewedRecoveryAccount(): ReviewedRecoveryAccount =
    ReviewedRecoveryAccount(id, visibleName)

private fun SubscriptionResetOutcome.toComposerOutcome(): RecoveryResetOutcome =
    when (this) {
        SubscriptionResetOutcome.RESET -> RecoveryResetOutcome.RESET
        SubscriptionResetOutcome.NOTHINGTORESET -> RecoveryResetOutcome.NOTHINGTORESET
        SubscriptionResetOutcome.NOCREDIT -> RecoveryResetOutcome.NOCREDIT
        SubscriptionResetOutcome.ALREADYREDEEMED -> RecoveryResetOutcome.ALREADYREDEEMED
    }

private fun ConfirmedChat.isValidMentionChat(): Boolean =
    hidden != true && !title.isNullOrEmpty() && isStrictUuid(id)

private fun ConfirmedChat.toMentionTarget(title: String): ComposerMentionTarget.Chat? =
    if (isStrictUuid(id)) ComposerMentionTarget.Chat(id, title) else null

private class WorkspaceMentionLocalCatalog(
    private val confirmedThreads: List<ConfirmedChat>,
) : ComposerMentionLocalCatalog {
    // A chat without a title can still own artifacts.
    override val canSearchArtifacts = confirmedThreads.isNotEmpty()

    override fun hasSameArtifactSources(other: ComposerMentionLocalCatalog): Boolean {
        if (other !is WorkspaceMentionLocalCatalog) return false
        val previous = other.confirmedThreads
        if (confirmedThreads === previous) return true
        if (confirmedThreads.size != previous.size) return false
        return confirmedThreads.indices.all { index ->
            val a = confirmedThreads[index]
            val b = previous[index]
            a === b || (a.id == b.id && a.hidden == b.hidden && a.projectId == b.projectId)
        }
    }

    // One immutable directory per open picker. Bare @ needs no search text.
    private val searchTitles by
        lazy(LazyThreadSafetyMode.NONE) {
            arrayOfNulls<String>(confirmedThreads.size)
        }

    override val isEmpty by
        lazy(LazyThreadSafetyMode.NONE) {
            confirmedThreads.none(ConfirmedChat::isValidMentionChat)
        }

    override fun rankChats(needle: String, limit: Int): List<MentionCandidate> =
        confirmedThreads.rankMentionItems(
            needle = needle,
            limit = limit,
            titleOf = { if (it.hidden == true) null else it.title?.takeIf(String::isNotEmpty) },
            buildTarget = { item, title -> item.toMentionTarget(title) },
            searchTitle = { index, title ->
                val titles = searchTitles
                titles[index] ?: title.lowercase().also { titles[index] = it }
            },
        )
}

internal fun composerMentionSource(chats: List<ConfirmedChat>): ComposerMentionSource =
    ComposerMentionSource(WorkspaceMentionLocalCatalog(chats))

private fun List<ConfirmedChat>.visibleChat(id: String) = firstOrNull {
    it.id == id && it.hidden != true
}

internal fun StateFlow<ChatListUiState>.composerMentionDirectory(): ComposerMentionDirectory =
    object : ComposerMentionDirectory {
        override fun observe(): ComposerMentionCatalogObservation {
            val initial = value.confirmedThreads
            val delivered = AtomicReference(initial)
            val updates = flow {
                this@composerMentionDirectory.collect { state ->
                    val threads = state.confirmedThreads
                    val previous = delivered.get()
                    if (threads === previous) return@collect
                    if (threads != previous) {
                        emit(ComposerMentionCatalog(WorkspaceMentionLocalCatalog(threads)))
                    }
                    delivered.set(threads)
                }
            }
            return ComposerMentionCatalogObservation(
                initial = ComposerMentionCatalog(WorkspaceMentionLocalCatalog(initial)),
                updates = updates,
            )
        }

        override fun containsChat(target: ComposerMentionTarget.Chat): Boolean =
            target.isValidMention() &&
                value.confirmedThreads.visibleChat(target.threadId)?.title == target.titleSnapshot
    }

internal fun ConfirmedProject.skillProject() = SkillProject(id, deviceId, path)

// A cached Project may lack folder metadata. The skills endpoint determines availability.
internal fun ChatListUiState.skillWorkspace(
    target: ComposerTarget,
    entry: ComposerEntry,
): ConfirmedProject? = skillWorkspace(entry.mentionDestination(target))

private fun ChatListUiState.skillWorkspace(destination: MentionDestination): ConfirmedProject? =
    if (destination.unavailable) null
    else skillWorkspaceProject(destination.threadId, destination.destination.projectId)

internal fun StateFlow<ChatListUiState>.composerSkillWorkspaces(): ComposerSkillWorkspaces =
    object : ComposerSkillWorkspaces {
        override fun observe(destination: MentionDestination): Flow<SkillProject?> = map {
            it.skillWorkspace(destination)?.skillProject()
        }
            .distinctUntilChanged()

        override fun current(destination: MentionDestination): SkillProject? =
            value.skillWorkspace(destination)?.skillProject()
    }

internal fun Flow<ChatChanges>.composerDeviceInvalidations(): Flow<Unit> = filter {
    it.resync || it.remoteDevices
}
    .map {}

internal fun composerMentions(
    chats: StateFlow<ChatListUiState>,
    computers: RemoteDeviceDirectoryModel?,
    artifacts: ArtifactService?,
    switches: WorkspaceFeatureSwitches,
    invalidations: Flow<ChatChanges>,
    authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
    chromeProfiles: ComposerChromeProfiles? = null,
    localOnly: Boolean = false,
): ComposerMentions =
    ComposerMentions(
        directory = chats.composerMentionDirectory(),
        loadComputers =
            computers?.let { model ->
                {
                    model.listForMentions().mapNotNull {
                        if (!it.isLinkedComputer) null
                        else ComposerMentionTarget.Computer(it.id, it.displayName)
                    }
                }
            },
        rankArtifacts =
            switches.snapshot.map { it["artifactMentionRanking"] == true }.distinctUntilChanged(),
        artifactInvalidations = artifacts?.mentionInvalidations ?: emptyFlow(),
        loadArtifacts =
            artifacts?.let { service ->
                { keyword, destination, ranked ->
                    // First sync can suspend. Capture the chats when the directory is ready.
                    val threads by lazy { chats.value.confirmedThreads }
                    service
                        .mentionCandidates(keyword, localOnly) {
                            threads.artifactMentionContext(destination, ranked)
                        }
                        .mapNotNull { match ->
                            val target = ComposerMentionTarget.Artifact(match.id, match.title)
                            if (!target.isValidMention()) return@mapNotNull null
                            val original = ComposerArtifactSource(match.sourceChatTitle)
                            ComposerArtifactMention(target) {
                                val latest = chats.value.confirmedThreads
                                when {
                                    !service.isCurrentMention(match) -> null
                                    latest === threads -> original
                                    else ->
                                        latest.visibleChat(match.sourceThreadId)?.let {
                                            ComposerArtifactSource(it.title)
                                        }
                                }
                            }
                        }
                }
            },
        invalidations = invalidations.composerDeviceInvalidations(),
        authorized = authorized,
        sessionFailure = sessionFailure,
        chromeProfiles = chromeProfiles,
    )

private fun List<ConfirmedChat>.artifactMentionContext(
    destination: MentionDestination,
    ranked: Boolean,
): ArtifactMentionContext {
    val visible = asSequence().filter { it.hidden != true }.associate { it.id to it.title }
    if (!ranked) return ArtifactMentionContext(visible)
    val threadId = destination.threadId
    val project =
        if (threadId == null) destination.destination.projectId
        else firstOrNull { it.id == threadId && it.hidden != true }?.projectId
    val related =
        if (project == null) emptySet()
        else asSequence().filter { it.projectId == project }.map { it.id }.toSet()
    return ArtifactMentionContext(
        visible,
        ranked = true,
        threadId = threadId,
        projectThreads = related,
    )
}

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
            val host = project.deviceId
            val root = project.path
            if (
                project.id == projectId && project.archived != true && host != null && root != null
            ) {
                ComposerWorkspaceFolder(host, root)
            } else null
        },
        search = search,
        invalidations = changes.composerDeviceInvalidations(),
        authorized = authorized,
        onFailure = onFailure,
    )

internal fun WorkflowRepository.composerWorkflowCatalog(): ComposerWorkflowCatalog =
    object : ComposerWorkflowCatalog {
        override val updates: Flow<ComposerWorkflowState> =
            state.map(WorkflowDirectoryState::toComposerState).distinctUntilChanged()

        override fun current(): ComposerWorkflowState = state.value.toComposerState()

        override suspend fun showSuggestions(threadId: String?) =
            this@composerWorkflowCatalog.showSuggestions(threadId)
    }

private fun WorkflowDirectoryState.toComposerState(): ComposerWorkflowState =
    ComposerWorkflowState(
        snapshot = snapshot?.toComposerSnapshot(),
        failed = failed,
        accessGeneration = accessGeneration,
    )

private fun ComposerWorkflowSnapshot.toComposerSnapshot(): ComposerWorkflowCatalogSnapshot =
    ComposerWorkflowCatalogSnapshot(
        workflows = workflows.map(ComposerWorkflow::toComposerChoice),
        recent = recent,
    )

private fun ComposerWorkflow.toComposerChoice(): ComposerWorkflowChoice =
    ComposerWorkflowChoice(
        id = id,
        name = name,
        displayName = displayName,
        description = description,
    )

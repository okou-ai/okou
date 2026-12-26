package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.artifacts.ArtifactService
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.remotedevices.ChromeProfileGrant
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import ai.okou.android.remotedevices.chromeProfileGrant
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.SubscriptionResetOutcome
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowSnapshot
import ai.okou.android.workflows.WorkflowDirectoryState
import ai.okou.android.workflows.WorkflowRepository
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ChromeExtensionSwitch = "okouChromeExtension"

fun interface ChromeProfileDiscovery {
    suspend fun list(host: String, checkOwner: suspend () -> Unit): List<ComputerChromeProfile>
}

internal fun composerChromeProfiles(
    switches: WorkspaceFeatureSwitches,
    computers: RemoteDeviceDirectoryService,
    discovery: ChromeProfileDiscovery,
    invalidations: Flow<ChatChanges>,
    authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
    now: () -> Instant = Clock.System::now,
): ComposerChromeProfiles {
    val deviceInvalidations = invalidations.filter { it.resync || it.remoteDevices }
    return object : ComposerChromeProfiles {
        override val enabled: Flow<Boolean> =
            switches.snapshot
                .map { authorized() && it[ChromeExtensionSwitch] == true }
                .distinctUntilChanged()

        override fun isEnabledNow(): Boolean =
            authorized() && switches.snapshot.value[ChromeExtensionSwitch] == true

        override suspend fun ensureEnabled() {
            if (!authorized() || switches.snapshot.value[ChromeExtensionSwitch] != null) return
            try {
                switches.read()
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (authorized() && error.isWorkspaceSessionFailure()) {
                    sessionFailure(error)
                }
            }
        }

        override fun observeProfiles(
            deviceId: String,
            isRequestCurrent: () -> Boolean,
        ): Flow<ComposerChromeProfileRead> = channelFlow {
            val active = AtomicBoolean(true)
            val retiredByRequest = AtomicBoolean(false)
            val publishLock = Any()
            val stop = CompletableDeferred<Unit>()
            val grantExpiry = CompletableDeferred<Instant>()
            val verifiedGrant = AtomicReference<ChromeProfileGrant?>(null)

            fun current(): Boolean {
                if (
                    !active.get() ||
                        !authorized() ||
                        switches.snapshot.value[ChromeExtensionSwitch] != true
                ) {
                    return false
                }
                val deadline = verifiedGrant.get()?.expiresAt ?: return true
                return now() < deadline
            }

            suspend fun requestIsCurrent(): Boolean =
                withContext(Dispatchers.Main.immediate) { isRequestCurrent() }

            fun invalidate() {
                val stopped =
                    synchronized(publishLock) {
                        if (active.compareAndSet(true, false)) {
                            trySend(ComposerChromeProfileRead.Unavailable)
                            true
                        } else {
                            false
                        }
                    }
                if (stopped) stop.complete(Unit)
            }

            fun retireWithoutUnavailable() {
                val stopped = synchronized(publishLock) { active.compareAndSet(true, false) }
                if (stopped) stop.complete(Unit)
            }

            if (!current()) {
                send(ComposerChromeProfileRead.Unavailable)
                return@channelFlow
            }

            // Subscribe before emitting Loading or starting work so hot invalidations cannot race.
            val invalidationJob =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    deviceInvalidations.collect { invalidate() }
                }
            val switchJob =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    switches.snapshot.collect { snapshot ->
                        if (!authorized() || snapshot[ChromeExtensionSwitch] != true) {
                            invalidate()
                        }
                    }
                }
            val expiryJob =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    val deadline = grantExpiry.await()
                    while (true) {
                        val currentTime = now()
                        if (currentTime >= deadline) {
                            invalidate()
                            break
                        }
                        delay(minOf(1.minutes, deadline - currentTime))
                    }
                }
            val publishedLoading =
                synchronized(publishLock) {
                    if (active.get()) {
                        trySend(ComposerChromeProfileRead.Loading)
                        true
                    } else {
                        false
                    }
                }
            if (!publishedLoading) {
                invalidationJob.cancel()
                switchJob.cancel()
                expiryJob.cancel()
                return@channelFlow
            }

            val workJob = launch {
                try {
                    if (!requestIsCurrent()) {
                        retireWithoutUnavailable()
                        return@launch
                    }
                    val directory = computers.listDevices()
                    currentCoroutineContext().ensureActive()
                    if (!requestIsCurrent()) {
                        retireWithoutUnavailable()
                        return@launch
                    }
                    val grant =
                        directory
                            .firstOrNull { it.id.equals(deviceId, ignoreCase = true) }
                            ?.chromeProfileGrant(now())
                    if (grant == null) {
                        invalidate()
                        return@launch
                    }
                    verifiedGrant.set(grant)
                    if (!current()) {
                        invalidate()
                        return@launch
                    }
                    grant.expiresAt?.let(grantExpiry::complete)
                    val profiles =
                        discovery.list(grant.host) {
                            withContext(Dispatchers.Main.immediate) {
                                if (!current()) {
                                    throw CancellationException("Chrome picker retired")
                                }
                                if (!isRequestCurrent()) {
                                    retiredByRequest.set(true)
                                    throw CancellationException("Chrome picker retired")
                                }
                            }
                        }
                    currentCoroutineContext().ensureActive()
                    val valid =
                        profiles.size <= MaxComputerChromeProfiles &&
                            profiles.all(ComputerChromeProfile::isValid)
                    if (!valid) {
                        invalidate()
                        return@launch
                    }
                    if (!requestIsCurrent()) {
                        retireWithoutUnavailable()
                        return@launch
                    }
                    val distinct = profiles.distinctBy { it.profileId.lowercase(Locale.ROOT) }
                    val published =
                        synchronized(publishLock) {
                            if (active.get() && current()) {
                                trySend(ComposerChromeProfileRead.Available(distinct, ::current))
                                true
                            } else {
                                false
                            }
                        }
                    if (!published) invalidate()
                } catch (cancelled: CancellationException) {
                    if (currentCoroutineContext().isActive) {
                        if (retiredByRequest.get() && current()) {
                            retireWithoutUnavailable()
                        } else {
                            invalidate()
                        }
                    }
                    throw cancelled
                } catch (error: Exception) {
                    // The Control handshake can also reject missing fields in a remote frame.
                    currentCoroutineContext().ensureActive()
                    if (authorized() && error.isWorkspaceSessionFailure()) {
                        sessionFailure(error)
                    }
                    invalidate()
                }
            }

            try {
                stop.await()
            } finally {
                active.set(false)
                invalidationJob.cancel()
                switchJob.cancel()
                expiryJob.cancel()
                workJob.cancel()
            }
        }
    }
}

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
                            it.account?.id,
                            it.resetAccount?.reviewedRecoveryAccount(),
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
        resetAccount = resetAccount?.reviewedRecoveryAccount(),
        resetTimes = resetTimes,
        canResetAccount = canResetAccount,
        supportsPriorityTier = supportsPriority,
        hasQueuedMessage = hasQueuedMessage,
    )
}

internal fun ModelAccountSubscription.reviewedRecoveryAccount(): ReviewedRecoveryAccount =
    ReviewedRecoveryAccount(id, visibleName)

private fun SubscriptionResetOutcome.toComposerOutcome(): RecoveryResetOutcome =
    when (this) {
        SubscriptionResetOutcome.RESET -> RecoveryResetOutcome.RESET
        SubscriptionResetOutcome.NOTHINGTORESET -> RecoveryResetOutcome.NOTHINGTORESET
        SubscriptionResetOutcome.NOCREDIT -> RecoveryResetOutcome.NOCREDIT
        SubscriptionResetOutcome.ALREADYREDEEMED -> RecoveryResetOutcome.ALREADYREDEEMED
    }

private fun ConfirmedProject.isValidMentionProject(): Boolean =
    isStrictUuid(id) && name.isNotEmpty() && name.hasAtMostCodePoints(120)

private fun ConfirmedProject.toMentionTarget(): ComposerMentionTarget.Project? =
    if (isValidMentionProject()) ComposerMentionTarget.Project(id, name) else null

private fun ConfirmedChat.isValidMentionChat(): Boolean =
    hidden != true && !title.isNullOrEmpty() && isStrictUuid(id)

private fun ConfirmedChat.toMentionTarget(title: String): ComposerMentionTarget.Chat? =
    if (isStrictUuid(id)) ComposerMentionTarget.Chat(id, title) else null

private class WorkspaceMentionLocalCatalog(
    private val projects: List<ConfirmedProject>,
    private val confirmedThreads: List<ConfirmedChat>,
) : ComposerMentionLocalCatalog {
    override val isEmpty: Boolean
        get() =
            projects.none(ConfirmedProject::isValidMentionProject) &&
                confirmedThreads.none(ConfirmedChat::isValidMentionChat)

    override fun rankProjects(needle: String, limit: Int): List<MentionCandidate> =
        projects.rankMentionItems(
            needle = needle,
            limit = limit,
            titleOf = { it.name.takeIf(String::isNotEmpty) },
            buildTarget = { item, _ -> item.toMentionTarget() },
        )

    override fun rankChats(needle: String, limit: Int): List<MentionCandidate> =
        confirmedThreads.rankMentionItems(
            needle = needle,
            limit = limit,
            titleOf = { if (it.hidden == true) null else it.title?.takeIf(String::isNotEmpty) },
            buildTarget = { item, title -> item.toMentionTarget(title) },
        )
}

internal fun composerMentionSource(
    projects: List<ConfirmedProject>,
    chats: List<ConfirmedChat>,
): ComposerMentionSource = ComposerMentionSource(WorkspaceMentionLocalCatalog(projects, chats))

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
    var anchor = threadId
    var members: LinkedHashSet<String>? = null
    for (thread in confirmedThreads) {
        if (thread.hidden == true || thread.projectId != projectId) continue
        if (anchor == null) anchor = thread.id
        val set = members ?: LinkedHashSet<String>().also { members = it }
        set.add(thread.id)
    }
    val resolvedAnchor = anchor ?: return null
    return MentionProject(projectId, resolvedAnchor, members ?: emptySet())
}

private fun composerMentionCatalog(
    projects: List<ConfirmedProject>,
    confirmedThreads: List<ConfirmedChat>,
    destination: MentionDestination,
): ComposerMentionCatalog =
    ComposerMentionCatalog(
        local = WorkspaceMentionLocalCatalog(projects, confirmedThreads),
        project = mentionProject(projects, confirmedThreads, destination),
    )

private class DeliveredMentionCatalog(
    val projects: List<ConfirmedProject>,
    val threads: List<ConfirmedChat>,
    val catalog: ComposerMentionCatalog,
)

internal fun StateFlow<ChatListUiState>.composerMentionDirectory(): ComposerMentionDirectory =
    object : ComposerMentionDirectory {
        override fun observe(destination: MentionDestination): ComposerMentionCatalogObservation {
            val initialState = value
            val initialProjects = initialState.projects
            val initialThreads = initialState.confirmedThreads
            val initialCatalog =
                composerMentionCatalog(initialProjects, initialThreads, destination)
            val delivered =
                AtomicReference(
                    DeliveredMentionCatalog(initialProjects, initialThreads, initialCatalog),
                )
            val updates = flow {
                this@composerMentionDirectory.collect { state ->
                    val current = delivered.get()
                    val projects = state.projects
                    val threads = state.confirmedThreads
                    if (projects === current.projects && threads === current.threads) {
                        return@collect
                    }
                    if (projects == current.projects && threads == current.threads) {
                        delivered.set(DeliveredMentionCatalog(projects, threads, current.catalog))
                        return@collect
                    }
                    val next = composerMentionCatalog(projects, threads, destination)
                    emit(next)
                    delivered.set(DeliveredMentionCatalog(projects, threads, next))
                }
            }
            return ComposerMentionCatalogObservation(
                initial = initialCatalog,
                updates = updates,
                currentProject = {
                    val state = value
                    val current = delivered.get()
                    if (
                        state.projects === current.projects &&
                            state.confirmedThreads === current.threads
                    ) {
                        current.catalog.project
                    } else {
                        mentionProject(state.projects, state.confirmedThreads, destination)
                    }
                },
            )
        }

        override fun containsProject(target: ComposerMentionTarget.Project): Boolean =
            target.isValidMention() &&
                value.projects.any { it.id == target.projectId && it.name == target.nameSnapshot }

        override fun containsChat(target: ComposerMentionTarget.Chat): Boolean =
            target.isValidMention() &&
                value.confirmedThreads.any {
                    it.hidden != true &&
                        it.id == target.threadId &&
                        it.title == target.titleSnapshot
                }
    }

internal fun ConfirmedProject.skillProject() = SkillProject(id, connectionId, path)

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

internal fun Flow<ChatChanges>.composerMentionInvalidations(): Flow<ComposerMentionInvalidation> {
    val mapped = map {
        ComposerMentionInvalidation(
            refreshDevices = it.resync || it.remoteDevices,
            refreshAllArtifacts = it.resync,
            artifactThreads = it.artifactThreads,
        )
    }
    return mapped.filter {
        it.refreshDevices || it.refreshAllArtifacts || it.artifactThreads.isNotEmpty()
    }
}

internal fun composerMentions(
    chats: StateFlow<ChatListUiState>,
    computers: RemoteDeviceDirectoryService?,
    artifacts: ArtifactService?,
    invalidations: Flow<ChatChanges>,
    authorized: () -> Boolean,
    sessionFailure: (Exception) -> Unit,
    chromeProfiles: ComposerChromeProfiles? = null,
): ComposerMentions =
    ComposerMentions(
        directory = chats.composerMentionDirectory(),
        loadComputers =
            computers?.let { service ->
                {
                    service.listDevices().mapNotNull {
                        if (!it.isLinkedComputer) null
                        else ComposerMentionTarget.Computer(it.id, it.displayName)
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
        chromeProfiles = chromeProfiles,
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
                project.id == projectId && project.archived != true && host != null && root != null
            ) {
                ComposerWorkspaceFolder(host, root)
            } else null
        },
        search = search,
        invalidations = changes.filter { it.remoteDevices || it.resync }.map { Unit },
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

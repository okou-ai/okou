package ai.okou.android.auth

import ai.okou.android.ConnectorAuthorizationReturnInbox
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.WorkspaceForYouResponses
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.InterruptibleRetryWait
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryContinuousForegroundRead
import ai.okou.android.auth.ExternalWorkspaceSwitches.Activation
import ai.okou.android.auth.ExternalWorkspaceSwitches.Outcome
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatUpdatesModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.ConversationHistoryModel
import ai.okou.android.chat.ConversationSharingModel
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectExpansionStore
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.SearchRecentChatsStore
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.entry.AppEntryInbox
import ai.okou.android.entry.HomeScreenSource
import ai.okou.android.entry.HomeScreenSync
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.foryou.ForYouResponses
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberPreferencesCache
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.preferences.PreferenceChange
import ai.okou.android.push.AndroidNotificationReconciler
import ai.okou.android.push.AndroidPushRegistrar
import ai.okou.android.push.NotificationTapInbox
import ai.okou.android.push.PushForegroundTracker
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.settings.WorkspaceSettingsCache
import ai.okou.android.share.IncomingShareInbox
import ai.okou.android.web.AuthenticatedWebProfileStore
import ai.okou.android.web.AuthenticatedWebSessionScope
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class SessionStage {
    Restoring,
    InitializationFailed,
    SignIn,
    ChooseWorkspace,
    LoadingWorkspace,
    Ready,
    Unavailable,
    AccessRemoved,
    UpdateRequired,
}

data class ReadyWorkspace(
    val identity: WorkspaceIdentity,
    val organization: Organization,
    val preferences: MemberPreferencesModel,
    val updates: ChatUpdatesModel,
    val chats: ChatListModel,
    val history: ConversationHistoryModel,
    val projectExpansion: ProjectExpansionModel,
    val composer: ChatComposerModel,
    val controls: RunControlsModel,
    val recovery: AssistantRecoveryModel,
    val sharing: ConversationSharingModel,
    val entries: WorkspaceEntryModels,
    internal val namePresentation: WorkspaceNamePresentation,
    val forYou: ForYouModel? = null,
    val actionCards: ConversationActionCards? = null,
) {
    val instructions
        get() = entries.instructions

    val artifacts
        get() = entries.artifacts

    val chatArtifacts
        get() = entries.chatArtifacts

    val settings
        get() = entries.settings

    val workflows
        get() = entries.workflows

    val connectors
        get() = entries.connectors

    val computers
        get() = entries.computers

    val search
        get() = entries.search
}

sealed interface OpeningWorkspace {
    val identity: WorkspaceIdentity

    data class CheckingAccess(
        override val identity: WorkspaceIdentity,
        val draftComposer: ChatComposerModel? = null,
        internal val namePresentation: WorkspaceNamePresentation? = null,
    ) : OpeningWorkspace

    data class Cached(
        override val identity: WorkspaceIdentity,
        val chats: ChatListModel,
        val history: ConversationHistoryModel,
        val projectExpansion: ProjectExpansionModel,
        val draftComposer: ChatComposerModel,
        val forYou: ForYouModel?,
        val entries: WorkspaceEntryModels,
        internal val namePresentation: WorkspaceNamePresentation,
    ) : OpeningWorkspace

    data class Authorized(
        override val identity: WorkspaceIdentity,
        val role: String,
        val organization: Organization?,
        val chats: ChatListModel,
        val history: ConversationHistoryModel,
        val projectExpansion: ProjectExpansionModel,
        val composer: ChatComposerModel,
        val controls: RunControlsModel,
        val recovery: AssistantRecoveryModel,
        val entries: WorkspaceEntryModels,
        internal val namePresentation: WorkspaceNamePresentation,
        val forYou: ForYouModel?,
        val actionCards: ConversationActionCards? = null,
    ) : OpeningWorkspace
}

internal fun OpeningWorkspace?.entryModels(): WorkspaceEntryModels? =
    when (this) {
        is OpeningWorkspace.Cached -> entries
        is OpeningWorkspace.Authorized -> entries
        else -> null
    }

data class SessionUiState(
    val generation: Long,
    val stage: SessionStage = SessionStage.Restoring,
    val memberships: List<WorkspaceMembership> = emptyList(),
    val invitations: List<WorkspaceInvitation> = emptyList(),
    val canCreateWorkspace: Boolean = false,
    val ready: ReadyWorkspace? = null,
    val working: Boolean = false,
    val cachedPreferences: CachedMemberPreferences? = null,
    val opening: OpeningWorkspace? = null,
    val checkingWorkspace: Boolean = false,
    val entryFailure: SessionEntryFailure? = null,
    val entryReadFailed: Boolean = false,
    // An unavailable page whose read is still being tried again.
    val retrying: Boolean = false,
    // An in-place check can retire its work while the entry page stays open.
    val entryPageGeneration: Long = generation,
    val workspaceSwitch: WorkspaceSwitch? = null,
    val signingOut: Boolean = false,
    internal val webSessionScope: AuthenticatedWebSessionScope? = null,
)

// A transient entry error can change the screen while the same read keeps retrying.
internal val SessionUiState.canHandleChatLaunch: Boolean
    get() = stage != SessionStage.Unavailable || working || (entryReadFailed && retrying)

internal const val CREATE_WORKSPACE_TARGET = "workspace-action:create"

internal fun invitationTargetKey(invitationId: String): String =
    "workspace-action:invite:$invitationId"

enum class WorkspaceSwitchKind {
    Switch,
    Join,
    Create,
}

data class WorkspaceSwitch(
    val target: String,
    val failed: Boolean = false,
    val kind: WorkspaceSwitchKind = WorkspaceSwitchKind.Switch,
    val workspaceId: String? = null,
)

enum class SessionEntryFailure {
    Check,
    Selection,
    Join,
    Create,
    SignOut,
}

private sealed interface WorkspaceEntry {
    // Creation has no target ID until the server returns it.
    data object Creating : WorkspaceEntry
}

private class EntrySelection(
    private val session: NativeSession,
    val workspaceId: String,
    val picker: SessionUiState,
    val failure: SessionEntryFailure = SessionEntryFailure.Selection,
) : WorkspaceEntry {
    fun matches(current: NativeSession?): Boolean =
        current != null &&
            current.sessionId == session.sessionId &&
            current.userId == session.userId &&
            current.workspaceId == workspaceId
}

private data class EntryWorkspaces(
    val memberships: List<WorkspaceMembership>,
    val invitations: List<WorkspaceInvitation>,
    val canCreateWorkspace: Boolean,
)

private class SessionWorkspaceSetupState(val sessionKey: Pair<String, String>) {
    var pendingCreatedWorkspace: WorkspaceMembership? = null
    var creationDenied: Boolean = false
}

private class WorkspaceActionEffect(
    val workspaceId: String,
    val addedMembership: WorkspaceMembership? = null,
    val removedInvitationId: String? = null,
)

private fun WorkspaceInvitation.toMembership(id: String = workspaceId): WorkspaceMembership =
    WorkspaceMembership(id, workspaceName, role, uploadedImageUrl)

internal fun NativeSession?.sameSignIn(other: NativeSession?): Boolean =
    this?.sessionId == other?.sessionId && this?.userId == other?.userId

internal fun AuthenticationState.effectiveForSession(): AuthenticationState {
    val activeWorkspaceId = session?.workspaceId ?: return copy(membershipAccess = null)
    val access = membershipAccess ?: return this
    return copy(membershipAccess = access.filter { it.workspaceId == activeWorkspaceId })
}

/** One owner for authorization, pending work and the currently permitted workspace resource. */
class SessionModel(
    private val authentication: Authentication,
    private val factory: WorkspaceSessionFactory,
    private val apiOrigin: String,
    private val chatCache: ChatCacheStore,
    private val instructionsDrafts: PersonalInstructionsDraftStore,
    private val composerJournal: ComposerJournalStore,
    private val runControlOwners: RunControlOwners,
    private val preferencesCache: MemberPreferencesCache,
    private val projectExpansionStore: ProjectExpansionStore,
    private val defaultModelStore: DefaultModelStore,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    updatesRequired: Flow<Boolean?>,
    private val settingsCache: WorkspaceSettingsCache? = null,
    private val searchRecents: SearchRecentChatsStore? = null,
    incomingShares: IncomingShareInbox? = null,
    private val connectorAuthorizationReturns: ConnectorAuthorizationReturnInbox? = null,
    private val pushRegistrar: AndroidPushRegistrar? = null,
    private val pushForeground: PushForegroundTracker? = null,
    notificationTaps: NotificationTapInbox? = null,
    private val notificationReconciler: AndroidNotificationReconciler? = null,
    appEntries: AppEntryInbox? = null,
    private val homeScreenSync: HomeScreenSync? = null,
    private val authenticatedWebProfileStore: AuthenticatedWebProfileStore? = null,
    private val defaultWorkspaceName: () -> String = { "My Workspace" },
) : ViewModel() {
    @Volatile private var generation = 0L
    private val mutable = MutableStateFlow(SessionUiState(generation))
    val uiState = mutable.asStateFlow()
    val account = authentication.account
    private val mutableMessageAccepted =
        MutableSharedFlow<Unit>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val messageAccepted: SharedFlow<Unit> = mutableMessageAccepted.asSharedFlow()
    private val workspaceFilters = mutableMapOf<Pair<String, String>, ChatListFilter>()
    private val pendingPreferences = mutableMapOf<Pair<String, String>, PreferenceChange>()
    private var observed: AuthenticationState? = null
    private var operation: Job? = null
    // Retrying metadata must keep the opening's pending list read cancellable until retirement.
    private var metadataRetry: Job? = null
    private var organizationObserver: Job? = null
    private var organizationRefreshRequests: Channel<Unit>? = null
    private var membershipLoad: Job? = null
    private var membershipLoadIncludesInvitations = false
    private var membershipsComplete = false
    private var unauthorizedVerification: Job? = null
    private var workspace: WorkspaceSession? = null
    internal var workspaceCache: ChatCacheStore.Lease? = null
        private set

    private var presentation: ViewModelStore? = null
    private var requiredUpdate = false
    private var workspaceEntry: WorkspaceEntry? = null
    private var workspaceSetup: SessionWorkspaceSetupState? = null
    private var workspaceSwitchJob: Job? = null
    private val externalSwitches =
        ExternalWorkspaceSwitches(
            viewModelScope,
            authentication.state,
            uiState,
            notificationTaps,
            appEntries,
            incomingShares,
            activate = ::activateExternalWorkspace,
        )
    internal val notificationSwitchFailureId = externalSwitches.failureId
    private var signOutJob: Job? = null
    private val foreground = MutableStateFlow(false)

    init {
        // Opening the existing database does not require a workspace identity.
        viewModelScope.launch {
            try {
                chatCache.warmConnection()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The scoped cache read owns reporting and recovery.
            }
        }
        viewModelScope.launch {
            updatesRequired.filterNotNull().collectLatest { required ->
                if (required) {
                    if (!requiredUpdate) enterRequiredUpdate()
                } else {
                    authentication.state.collect { reconcile(it) }
                }
            }
        }
        externalSwitches.observe(::updateExternalSwitches)
        if (connectorAuthorizationReturns != null) {
            viewModelScope.launch {
                connectorAuthorizationReturns.pending.collect { pending ->
                    if (pending == null) return@collect
                    val consumed =
                        connectorAuthorizationReturns.consume(pending.id) ?: return@collect
                    val ready = mutable.value.ready ?: return@collect
                    ready.entries.connectors?.onNativeAuthorizationReturn(
                        consumed.attemptId,
                        consumed.ticket,
                    )
                    ready.actionCards?.onConnectorAuthorizationReturn(
                        consumed.attemptId,
                        consumed.ticket,
                    )
                }
            }
        }
    }

    private fun retire(retainWorkspaceMemory: Boolean = true) {
        val state = mutable.value
        val ready = state.ready
        val opened = state.opening as? OpeningWorkspace.Authorized
        val cached = state.opening as? OpeningWorkspace.Cached
        val identity = ready?.identity ?: opened?.identity ?: cached?.identity
        if (retainWorkspaceMemory && identity != null) {
            val key = identity.userId to identity.workspaceId
            val filter = (ready?.chats ?: opened?.chats ?: cached?.chats)?.uiState?.value?.filter
            if (filter != null) workspaceFilters[key] = filter
            if (ready != null) {
                val intent = ready.preferences.pendingForWorkspaceRestore()
                if (intent == null) pendingPreferences.remove(key)
                else pendingPreferences[key] = intent
            }
        }
        generation++
        connectorAuthorizationReturns?.clear()
        pushForeground?.clearWorkspace(this)
        workspaceEntry = null
        workspaceSwitchJob?.cancel()
        workspaceSwitchJob = null
        operation?.cancel()
        operation = null
        metadataRetry?.cancel()
        metadataRetry = null
        organizationObserver?.cancel()
        organizationObserver = null
        organizationRefreshRequests?.close()
        organizationRefreshRequests = null
        cancelMembershipLoad()
        membershipsComplete = false
        unauthorizedVerification?.cancel()
        unauthorizedVerification = null
        val retiredWorkspace = workspace
        val retiredPresentation = presentation
        workspace = null
        presentation = null
        workspaceCache?.close()
        workspaceCache = null
        try {
            retiredWorkspace?.close()
        } finally {
            retiredPresentation?.clear()
        }
    }

    private fun clearWorkspaceMemory() {
        workspaceFilters.clear()
        pendingPreferences.clear()
    }

    private fun evictWorkspaceMemory(identity: WorkspaceIdentity) {
        val key = identity.userId to identity.workspaceId
        workspaceFilters.remove(key)
        pendingPreferences.remove(key)
    }

    private fun evictUserWorkspaceMemory(userId: String) {
        workspaceFilters.keys.removeAll { it.first == userId }
        pendingPreferences.keys.removeAll { it.first == userId }
    }

    private fun pruneNonMemberWorkspaces(userId: String, memberships: List<WorkspaceMembership>) {
        if (workspaceFilters.isEmpty() && pendingPreferences.isEmpty()) return
        val allowed = memberships.mapTo(mutableSetOf()) { it.id }
        workspaceFilters.keys.removeAll { (user, workspace) ->
            user == userId && workspace !in allowed
        }
        pendingPreferences.keys.removeAll { (user, workspace) ->
            user == userId && workspace !in allowed
        }
    }

    private fun cancelSignOut() {
        signOutJob?.cancel()
        signOutJob = null
    }

    internal fun dismissNotificationSwitchFailure(id: String) = externalSwitches.dismissFailure(id)

    private fun selectingWorkspace(): String? {
        val switch =
            mutable.value.workspaceSwitch ?: return (workspaceEntry as? EntrySelection)?.workspaceId
        if (switch.failed) return null
        return if (switch.kind == WorkspaceSwitchKind.Switch) switch.target else switch.workspaceId
    }

    private fun updateExternalSwitches() {
        if (externalSwitches.hasPendingShare) {
            (workspaceEntry as? InitialWorkspaceEntry)?.chat = null
            externalSwitches.clearRequests()
            return
        }
        externalSwitches.update(selectingWorkspace()) { activation ->
            when (val entry = workspaceEntry) {
                is InitialWorkspaceEntry -> entry.route(activation)
                // Let a picker action finish before checking a chat against its result.
                is EntrySelection,
                WorkspaceEntry.Creating -> Unit
                null -> activation.start()
            }
        }
    }

    // A launch belongs to this opening from the moment it is accepted, even while the
    // membership read is pending. Dismissing its error does not change the entry decision.
    private inner class InitialWorkspaceEntry : WorkspaceEntry {
        val retryWait = InterruptibleRetryWait()
        var memberships: List<WorkspaceMembership>? = null
        var chat: Activation? = null

        fun route(activation: Activation) {
            chat = activation
            val confirmed = memberships ?: return
            if (confirmed.any { it.id == activation.workspaceId }) activation.start()
            else activation.reject()
        }

        fun selectedMemberships(session: NativeSession): List<WorkspaceMembership>? {
            val launch = chat ?: return null
            if (session.workspaceId != launch.workspaceId || !launch.isCurrent(session)) return null
            return memberships
        }

        suspend fun allowsAutomaticEntry(): Boolean {
            // The inbox collector can still be queued when either startup or selection finishes.
            updateExternalSwitches()
            while (true) {
                val launch = chat ?: return true
                val outcome = launch.awaitOutcome()
                updateExternalSwitches()
                if (chat === launch) return outcome == Outcome.Superseded
            }
        }
    }

    private suspend fun activateExternalWorkspace(activation: Activation): Boolean {
        // A picker action may have changed the active workspace while this launch waited.
        val session = authentication.state.value.session ?: return false
        if (!activation.isCurrent(session)) return false
        val workspaceId = activation.workspaceId
        if (
            workspaceSwitchJob?.isActive == true || mutable.value.workspaceSwitch?.failed == false
        ) {
            workspaceSwitchJob?.cancel()
            workspaceSwitchJob = null
            if (mutable.value.workspaceSwitch != null) {
                setUiState(mutable.value.copy(workspaceSwitch = null))
            }
        }
        val authorized =
            mutable.value.memberships.any { it.id == workspaceId } ||
                authentication.memberships(session).any { it.id == workspaceId }
        currentCoroutineContext().ensureActive()
        val live = authentication.state.value
        val liveSession = live.session ?: return false
        if (!authorized || !activation.isCurrent(liveSession)) return false
        val needsSelect =
            !live.complete || !liveSession.active || liveSession.workspaceId != workspaceId
        if (needsSelect) authentication.selectWorkspace(liveSession, workspaceId)
        currentCoroutineContext().ensureActive()
        val updated = authentication.state.value
        val updatedSession = updated.session
        if (
            !activation.isCurrent(updatedSession) ||
                updated.failed ||
                !updated.complete ||
                updatedSession?.active != true ||
                updatedSession.workspaceId != workspaceId
        )
            return false
        reconcile(
            updated,
            force = !needsSelect && mutable.value.stage == SessionStage.ChooseWorkspace,
        )
        return true
    }

    private fun setUiState(state: SessionUiState) {
        // Bind the launch to this presentation. A role refresh can revoke Web without
        // replacing the native workspace, and an old opener must keep its old token.
        val identity = state.ready?.identity ?: state.opening?.identity
        val webScope = identity?.let { authenticatedWebProfileStore?.sessionScope(it) }
        mutable.value =
            if (state.webSessionScope == webScope) state else state.copy(webSessionScope = webScope)
        syncPushForeground(state)
        homeScreenSync?.update(this, state.toHomeScreenSource(requiredUpdate))
    }

    private fun SessionUiState.toHomeScreenSource(updateRequired: Boolean): HomeScreenSource =
        when {
            signingOut ||
                updateRequired ||
                stage == SessionStage.SignIn ||
                stage == SessionStage.ChooseWorkspace ||
                stage == SessionStage.AccessRemoved ||
                stage == SessionStage.UpdateRequired -> HomeScreenSource.Clear
            ready != null -> HomeScreenSource.Active(ready.identity, ready.chats, ready.composer)
            opening?.identity != null -> HomeScreenSource.Active(opening.identity)
            else -> HomeScreenSource.Hold
        }

    private fun syncPushForeground(state: SessionUiState) {
        val tracker = pushForeground ?: return
        if (state.signingOut) {
            tracker.clearWorkspace(this)
            return
        }
        val opened = state.opening as? OpeningWorkspace.Authorized
        val identity =
            state.ready?.identity
                ?: opened?.identity
                ?: (state.opening as? OpeningWorkspace.Cached)?.identity
        if (identity == null) {
            tracker.clearWorkspace(this)
            return
        }
        val warming = state.ready?.entries?.warming ?: opened?.entries?.warming
        tracker.setActiveWorkspace(
            owner = this,
            userId = identity.userId,
            workspaceId = identity.workspaceId,
            suppressInForeground =
                state.stage == SessionStage.Ready || state.stage == SessionStage.LoadingWorkspace,
            warmThread = warming?.let { it::warmThread },
        )
    }

    private fun publishSessionState(state: SessionUiState) {
        // A workspace can retire while its Clerk sign-out is still pending.
        val signingOut = signOutJob != null
        setUiState(
            if (state.signingOut == signingOut) state else state.copy(signingOut = signingOut),
        )
    }

    private fun enterRequiredUpdate() {
        val state = mutable.value
        val cachedPreferences =
            state.ready?.preferences?.uiState?.value?.localSnapshot ?: state.cachedPreferences
        requiredUpdate = true
        externalSwitches.cancel()
        cancelSignOut()
        retire()
        setUiState(
            SessionUiState(
                generation,
                SessionStage.UpdateRequired,
                cachedPreferences = cachedPreferences,
            ),
        )
    }

    private fun effectiveAuthState(): AuthenticationState =
        authentication.state.value.effectiveForSession()

    private fun reconcile(rawSnapshot: AuthenticationState, force: Boolean = false) {
        if (requiredUpdate) return
        val snapshot = rawSnapshot.effectiveForSession()
        // SDK token refreshes and non-active workspace membership changes do not disrupt this view.
        if (!force && observed == snapshot) return
        authenticatedWebProfileStore?.syncAuthentication()
        val session = snapshot.session
        val previousEntry = workspaceEntry
        val checkingFrom =
            mutable.value.takeIf {
                it.checkingWorkspace && observed?.session == snapshot.session
            }
        val previousSession = observed?.session
        val previousIdentity = mutable.value.ready?.identity ?: mutable.value.opening?.identity
        val signInReset =
            !snapshot.failed &&
                snapshot.initialized &&
                (session == null || (!snapshot.complete && !session.choosingWorkspace))
        val replacedSignIn = previousSession != null && !session.sameSignIn(previousSession)
        val resetWorkspaceMemory = signInReset || replacedSignIn
        if (signOutJob != null && !session.sameSignIn(previousSession)) cancelSignOut()
        if (previousSession != null) {
            val sessionEnded =
                !session.sameSignIn(previousSession) ||
                    snapshot.failed ||
                    (!snapshot.complete && session?.choosingWorkspace != true)
            if (sessionEnded) {
                if (!session.sameSignIn(previousSession)) {
                    externalSwitches.sessionChanged(session)
                } else {
                    if (snapshot.failed || session?.active != true) {
                        externalSwitches.cancel()
                    } else externalSwitches.clearFailure()
                }
                instructionsDrafts.forgetSession(
                    apiOrigin,
                    previousSession.userId,
                    previousSession.sessionId,
                )
            } else if (
                previousSession.workspaceId != null &&
                    (!snapshot.complete ||
                        session?.active != true ||
                        session.workspaceId != previousSession.workspaceId)
            ) {
                previousSession.workspaceIdentity()?.let(instructionsDrafts::forgetWorkspace)
            } else if (observed?.membershipAccess != snapshot.membershipAccess) {
                (previousIdentity ?: previousSession.workspaceIdentity())?.let(
                    instructionsDrafts::forgetWorkspace,
                )
            }
        }
        if (
            session != null &&
                snapshot.complete &&
                session.active &&
                session.workspaceId != null &&
                session.workspaceId != previousSession?.workspaceId
        ) {
            externalSwitches.clearFailure()
        }
        observed = snapshot
        if (resetWorkspaceMemory) {
            clearWorkspaceMemory()
            workspaceSetup = null
        }
        retire(retainWorkspaceMemory = !resetWorkspaceMemory)
        when {
            snapshot.failed && session == null ->
                publishSessionState(SessionUiState(generation, SessionStage.InitializationFailed))
            snapshot.failed ->
                publishSessionState(SessionUiState(generation, SessionStage.Unavailable))
            !snapshot.initialized -> publishSessionState(SessionUiState(generation))
            session == null -> {
                externalSwitches.clearRequests(includeActions = false)
                publishSessionState(SessionUiState(generation, SessionStage.SignIn))
            }
            !snapshot.complete && !session.choosingWorkspace -> {
                if (!session.active) {
                    externalSwitches.clearRequests(includeActions = false)
                } else if (!replacedSignIn) {
                    // Clerk may publish the active workspace before sign-in completion.
                    workspaceEntry = previousEntry
                }
                publishSessionState(SessionUiState(generation, SessionStage.SignIn))
            }
            else ->
                prepare(
                    snapshot,
                    checkingFrom?.copy(generation = generation, checkingWorkspace = false),
                    previousEntry,
                )
        }
    }

    // An immediate dispatcher can start a replacement from inside the current operation.
    private fun launchOperation(block: suspend CoroutineScope.() -> Unit) {
        val request = viewModelScope.launch(start = CoroutineStart.LAZY, block = block)
        operation = request
        request.start()
    }

    private fun prepare(
        snapshot: AuthenticationState,
        checkingFrom: SessionUiState? = null,
        previousEntry: WorkspaceEntry? = null,
        verifiedAccess: VerifiedWorkspaceAccess? = null,
    ) {
        WorkspaceOpening(snapshot, checkingFrom, previousEntry).start(verifiedAccess)
    }

    private inner class WorkspaceOpening(
        private val snapshot: AuthenticationState,
        private val checkingFrom: SessionUiState?,
        previousEntry: WorkspaceEntry?,
    ) {
        private val ticket = generation
        private val session = checkNotNull(snapshot.session)
        private val identity =
            session.takeIf { snapshot.complete && it.active }?.workspaceIdentity()
        private val selection = (previousEntry as? EntrySelection)?.takeIf { it.matches(session) }
        private val launchMemberships = identity?.let {
            (previousEntry as? InitialWorkspaceEntry)?.selectedMemberships(session)
        }
        private val startup =
            if (identity == null && checkingFrom == null) InitialWorkspaceEntry() else null
        private val cachedMembership = identity?.let {
            authentication.cachedWorkspaceMembership(session)
        }
        private val authorized = { current(ticket, snapshot) }
        private val onFailure: (Exception) -> Unit = { businessFailure(ticket, snapshot, it) }
        private val responses = CompletableDeferred<ForYouResponses>()
        private val preparation =
            workspacePreparation(
                ticket,
                snapshot,
                retryStartup = identity != null && checkingFrom == null && selection == null,
            )

        fun start(verifiedAccess: VerifiedWorkspaceAccess?) {
            workspaceEntry = startup ?: selection
            val checking =
                identity
                    ?.takeIf { checkingFrom == null && selection == null }
                    ?.let {
                        val store = presentationStore()
                        OpeningWorkspace.CheckingAccess(
                            it,
                            store.startupDraft(composerJournal, it, authorized),
                            store.workspaceNamePresentation(),
                        )
                    }
            publishSessionState(
                checkingFrom?.copy(checkingWorkspace = true)
                    ?: SessionUiState(
                        ticket,
                        SessionStage.LoadingWorkspace,
                        memberships = listOfNotNull(cachedMembership),
                        working = true,
                        opening = checking,
                    ),
            )
            launchOperation {
                val local =
                    WorkspaceCachePreparation(
                        this,
                        chatCache,
                        dispatcher,
                        preferencesCache,
                        ::applyCachedPreferences,
                    )
                try {
                    if (startup != null) {
                        val entry = startup.readEntryWorkspaces(ticket, snapshot, session)
                        preparation.ensureCurrent()
                        membershipsComplete = true
                        showPicker(entry, entry.memberships)
                        return@launchOperation
                    }
                    val access =
                        preparation.verifyAccess(
                            identity,
                            checking,
                            verifiedAccess,
                            local,
                            showCached = { scoped, role, draft, gate ->
                                val owner = createWorkspaceSession(scoped, ticket, snapshot, gate)
                                val prepared = prepareModels(owner, scoped, role, local, gate)
                                setUiState(mutable.value.copy(opening = prepared.cached(draft)))
                                prepared
                            },
                            onChanged = ::replaceAccess,
                            onUnavailable = { responses.completeExceptionally(it) },
                        ) ?: return@launchOperation
                    if (
                        access.cached == null && verifiedAccess == null && access.membership != null
                    ) {
                        authenticatedWebProfileStore?.confirmMembership(access.membership)
                    }
                    openSelected(access, local)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failed(error)
                } finally {
                    if (!responses.isCompleted) responses.cancel()
                    local.close()
                }
            }
        }

        private fun replaceAccess(scoped: WorkspaceIdentity, refreshed: VerifiedWorkspaceAccess) {
            authenticatedWebProfileStore?.confirmMembership(refreshed.membership)
            instructionsDrafts.forgetConfirmed(scoped)
            retire()
            prepare(snapshot, verifiedAccess = refreshed)
        }

        private fun applyCachedPreferences(
            restored: WorkspaceIdentity,
            preferences: CachedMemberPreferences,
        ) {
            val state = mutable.value
            if (authorized() && state.opening?.identity?.workspaceId == restored.workspaceId) {
                setUiState(state.copy(cachedPreferences = preferences))
            }
        }

        private suspend fun openSelected(
            access: VerifiedWorkspaceAccess,
            local: WorkspaceCachePreparation,
        ) {
            val selected =
                preparation.memberships(
                    access.membership,
                    identity,
                    launchMemberships,
                    cachedMembership,
                ) ?: return
            val memberships = selected.memberships
            val role = selected.role
            if (checkingFrom != null) sessionSetup(session)?.creationDenied = false
            membershipsComplete = !selected.hasPermissions
            if (identity != null && role == null && checkingFrom == null) {
                returnToPickerAfterRemoval(snapshot, memberships)
                return
            }
            if (membershipsComplete && launchMemberships == null) {
                if (role != null) authenticatedWebProfileStore?.observeRole(role)
                confirmMemberships(session.userId, memberships)
            }
            if (identity == null || role == null) {
                showPicker(null, memberships)
                return
            }
            if (access.cached != null) {
                open(access.cached, memberships, null, local)
                return
            }
            val scoped = identity.withAccess(role, access.membership)
            local.prepareList(scoped)
            val owner = createWorkspaceSession(scoped, ticket, snapshot)
            // Fresh selected permissions authorize the scoped list while metadata loads.
            val organization =
                if (selected.hasPermissions) null else preparation.organization(owner) ?: return
            preparation.ensureCurrent()
            if (organization != null) authenticatedWebProfileStore?.observeRole(organization.role)
            val prepared = prepareModels(owner, scoped, role, local)
            open(prepared, memberships, organization, local)
        }

        private suspend fun showPicker(
            entry: EntryWorkspaces?,
            memberships: List<WorkspaceMembership>,
        ) {
            identity?.let(::discardFirstInputsAndInstructions)
            val invitations = entry?.invitations ?: authentication.pendingInvitations(session)
            preparation.ensureCurrent()
            val canCreate = entry?.canCreateWorkspace ?: canCreateWorkspace(session)
            val resumeEntry = startup?.allowsAutomaticEntry() == true
            preparation.ensureCurrent()
            workspaceEntry = null
            // Signing out also releases the chat wait. Keep progress or rejection visible.
            val state = mutable.value
            val entryFeedback = state.entryFailure?.takeIf { it == SessionEntryFailure.SignOut }
            if (
                resumeEntry && invitations.isEmpty() && !state.signingOut && entryFeedback == null
            ) {
                if (memberships.size == 1) {
                    autoSelectInitialWorkspace(ticket, session, memberships, canCreate)
                    return
                }
                if (memberships.isEmpty() && canCreate) {
                    autoCreateInitialWorkspace(ticket, session)
                    return
                }
            }
            publishSessionState(
                SessionUiState(
                    ticket,
                    SessionStage.ChooseWorkspace,
                    memberships = memberships,
                    invitations = invitations,
                    canCreateWorkspace = canCreate,
                    entryFailure = selection?.failure ?: entryFeedback,
                    entryPageGeneration = checkingFrom?.entryPageGeneration ?: ticket,
                ),
            )
        }

        private fun presentationStore() =
            presentation ?: ViewModelStore().also { presentation = it }

        private fun prepareModels(
            owner: WorkspaceSession,
            scoped: WorkspaceIdentity,
            role: String,
            local: WorkspaceCachePreparation,
            gate: CompletableDeferred<Unit>? = null,
        ): PreparedWorkspace {
            val store = presentationStore()
            val cache = chatCache.open(scoped, authorized).also { workspaceCache = it }
            val chats = store.chatModels(owner, scoped, cache, authorized, onFailure, gate)
            val expansion = store.workspaceProjectExpansion(projectExpansionStore, scoped)
            val forYou = store.workspaceForYou(owner, responses, authorized, onFailure)
            val entries =
                store.entryModels(
                    owner,
                    scoped,
                    role,
                    chats,
                    cache,
                    forYou,
                    authorized,
                    onFailure,
                    session,
                )
            local.handOffTo(chats.list)
            return PreparedWorkspace(
                store,
                owner,
                scoped,
                role,
                chats,
                expansion,
                forYou,
                entries,
                authorized,
                onFailure,
            )
        }

        private suspend fun open(
            prepared: PreparedWorkspace,
            memberships: List<WorkspaceMembership>,
            organization: Organization?,
            local: WorkspaceCachePreparation,
        ) {
            preparation.ensureCurrent()
            val opened =
                prepared.authorize(
                    organization,
                    runControlOwners,
                    dispatcher,
                    foreground,
                    composerJournal,
                ) {
                    mutableMessageAccepted.tryEmit(Unit)
                }
            workspaceEntry = null
            setUiState(
                mutable.value.copy(
                    stage = SessionStage.LoadingWorkspace,
                    working = true,
                    memberships = memberships,
                    canCreateWorkspace = canCreateWorkspace(session),
                    opening = opened,
                    checkingWorkspace = false,
                ),
            )
            responses.complete(WorkspaceForYouResponses(opened.chats, opened.composer))
            local.restorePreferences(opened.identity)
            opened.chats.refresh()
            if (launchMemberships != null) membershipsComplete = true
            refreshMemberships(ticket, snapshot)
            finishPreparation(ticket, snapshot, opened, preparation)
        }

        private fun failed(error: Exception) {
            if (!authorized() || workspaceFailure(ticket, snapshot, error)) return
            val state = mutable.value
            val pendingSelection = workspaceEntry as? EntrySelection
            when {
                checkingFrom != null && state.checkingWorkspace -> {
                    retire()
                    publishSessionState(
                        checkingFrom.copy(
                            generation = generation,
                            entryFailure = SessionEntryFailure.Check,
                        ),
                    )
                }
                pendingSelection != null ->
                    restoreEntryPicker(pendingSelection.picker, pendingSelection.failure)
                else -> {
                    retire()
                    publishSessionState(
                        SessionUiState(
                            generation,
                            SessionStage.Unavailable,
                            cachedPreferences = state.cachedPreferences,
                            entryFailure =
                                state.entryFailure?.takeIf { it == SessionEntryFailure.SignOut },
                            entryReadFailed = identity == null,
                        ),
                    )
                }
            }
        }
    }

    private fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        ticket: Long,
        snapshot: AuthenticationState,
        verification: CompletableDeferred<Unit>? = null,
    ): WorkspaceSession {
        val session = checkNotNull(snapshot.session)
        val reverification = SessionReverification(viewModelScope)
        return factory
            .create(
                identity,
                object : WorkspaceTokenProvider {
                    private val renewal = Mutex()

                    override suspend fun reverify(required: suspend () -> Boolean) {
                        verification?.await()
                        requireCurrent(ticket, snapshot)
                        val needsVerification = required()
                        requireCurrent(ticket, snapshot)
                        if (needsVerification) reverification.verify(authentication, session)
                        currentCoroutineContext().ensureActive()
                        requireCurrent(ticket, snapshot)
                    }

                    override suspend fun token(): String? = whileCurrent {
                        authentication.token(session)
                    }

                    override suspend fun renew(rejectedToken: String): String? = renewal.withLock {
                        token()?.takeIf { it != rejectedToken }
                            ?: whileCurrent { authentication.renewToken(session) }
                    }

                    private suspend fun whileCurrent(read: suspend () -> String?): String? {
                        verification?.await()
                        requireCurrent(ticket, snapshot)
                        val credential = read()
                        currentCoroutineContext().ensureActive()
                        requireCurrent(ticket, snapshot)
                        return credential
                    }
                },
            )
            .also { workspace = it }
    }

    private fun ViewModelStore.chatModels(
        owner: WorkspaceSession,
        identity: WorkspaceIdentity,
        cache: ChatCacheStore.Lease,
        authorized: () -> Boolean,
        onFailure: (Exception) -> Unit,
        verification: CompletableDeferred<Unit>? = null,
    ) =
        workspaceChats(
            service = owner.chatList,
            historyService = owner.conversation,
            cache = cache,
            identity = identity,
            authorized = authorized,
            onFailure = onFailure,
            dispatcher = dispatcher,
            initialFilter =
                workspaceFilters[identity.userId to identity.workspaceId] ?: ChatListFilter.Inbox,
            remoteAccessVerified = {
                verification == null || (verification.isCompleted && !verification.isCancelled)
            },
            initiallyInForeground = foreground.value,
            runUsageService = owner.conversationRunUsage,
            onNotificationsMayBeRead =
                notificationReconciler?.let { reconciler ->
                    { debounceMillis -> reconciler.requestReconcile(debounceMillis) }
                },
        )

    private fun ViewModelStore.entryModels(
        owner: WorkspaceSession,
        identity: WorkspaceIdentity,
        role: String,
        chatModels: WorkspaceChatModels,
        cache: ChatCacheStore.Lease,
        forYou: ForYouModel?,
        authorized: () -> Boolean,
        onFailure: (Exception) -> Unit,
        session: NativeSession,
    ) =
        workspaceEntries(
            owner = owner,
            identity = identity,
            role = role,
            chatModels = chatModels,
            cache = cache,
            forYou = forYou,
            searchRecents = searchRecents,
            instructionsDrafts = instructionsDrafts,
            defaultModelStore = defaultModelStore,
            settingsCache = settingsCache,
            composerJournal = composerJournal,
            dispatcher = dispatcher,
            foreground = foreground,
            authorized = authorized,
            onFailure = onFailure,
            readWorkspaceAdmin = {
                authentication.memberships(session).any {
                    it.id == identity.workspaceId && it.role == "org:admin"
                }
            },
            actionCards = {
                val state = mutable.value
                state.ready?.actionCards
                    ?: (state.opening as? OpeningWorkspace.Authorized)?.actionCards
            },
        )

    private suspend fun InitialWorkspaceEntry.readEntryWorkspaces(
        ticket: Long,
        snapshot: AuthenticationState,
        session: NativeSession,
    ): EntryWorkspaces {
        var failures = 0
        return retryContinuousForegroundRead(
            canRead = { current(ticket, snapshot) },
            foreground =
                combine(foreground, mutable) { active, state -> active && !state.signingOut },
            clock = MemorySnapshotClock,
            onFailure = { error, retryable ->
                if (!retryable) throw error
                if (failures < 3 && ++failures == 3) {
                    setUiState(
                        mutable.value.copy(
                            stage = SessionStage.Unavailable,
                            working = false,
                            entryReadFailed = true,
                            retrying = true,
                        ),
                    )
                }
                true
            },
            retryWait = retryWait,
            read = {
                requireCurrent(ticket, snapshot)
                authentication.refresh(session)
                requireCurrent(ticket, snapshot)
                coroutineScope {
                    val membershipRead = async { authentication.memberships(session) }
                    val invitations = async { authentication.pendingInvitations(session) }
                    val resolvedMemberships = membershipRead.await()
                    currentCoroutineContext().ensureActive()
                    requireCurrent(ticket, snapshot)
                    pruneNonMemberWorkspaces(session.userId, resolvedMemberships)
                    memberships = resolvedMemberships
                    setUiState(mutable.value.copy(memberships = resolvedMemberships))
                    updateExternalSwitches()
                    val resolvedInvitations = invitations.await()
                    requireCurrent(ticket, snapshot)
                    EntryWorkspaces(
                        memberships = resolvedMemberships,
                        invitations = resolvedInvitations,
                        canCreateWorkspace = canCreateWorkspace(session),
                    )
                }
            },
        ) ?: throw CancellationException("Workspace entry retired")
    }

    private suspend fun autoSelectInitialWorkspace(
        ticket: Long,
        session: NativeSession,
        memberships: List<WorkspaceMembership>,
        canCreateWorkspace: Boolean,
    ) {
        val target = memberships.single()
        val picker =
            SessionUiState(
                ticket,
                SessionStage.ChooseWorkspace,
                memberships = memberships,
                canCreateWorkspace = canCreateWorkspace,
                entryPageGeneration = ticket,
            )
        try {
            activateEntryWorkspace(
                ticket,
                session,
                target.id,
                picker,
                SessionEntryFailure.Selection,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (generation == ticket) reconcile(authentication.state.value)
            if (acceptsAction(ticket)) restoreEntryPicker(picker, SessionEntryFailure.Selection)
        }
    }

    private suspend fun autoCreateInitialWorkspace(ticket: Long, session: NativeSession) {
        workspaceEntry = WorkspaceEntry.Creating
        val setup = requireSessionSetup(session)
        var createdMembership = setup.pendingCreatedWorkspace
        try {
            val targetWorkspaceId =
                if (createdMembership != null) {
                    createdMembership.id
                } else {
                    try {
                        val created =
                            authentication.createWorkspace(
                                session,
                                defaultWorkspaceName(),
                                deterministicSlug = true,
                            )
                        createdMembership = created
                        setup.pendingCreatedWorkspace = created
                        created.id
                    } catch (_: WorkspaceSlugConflictException) {
                        currentCoroutineContext().ensureActive()
                        val liveSession =
                            authentication.state.value.session?.takeIf { it.sameSignIn(session) }
                                ?: return
                        if (generation != ticket) return
                        val latestMemberships = authentication.memberships(liveSession)
                        currentCoroutineContext().ensureActive()
                        if (generation != ticket) return
                        when {
                            latestMemberships.size == 1 -> {
                                val existing = latestMemberships.single()
                                createdMembership = existing
                                existing.id
                            }
                            latestMemberships.size > 1 -> {
                                reconcile(authentication.state.value)
                                if (!acceptsAction(ticket)) return
                                val canCreate = canCreateWorkspace(liveSession)
                                retire()
                                publishSessionState(
                                    SessionUiState(
                                        generation,
                                        SessionStage.ChooseWorkspace,
                                        memberships = latestMemberships,
                                        canCreateWorkspace = canCreate,
                                        entryPageGeneration = generation,
                                    ),
                                )
                                return
                            }
                            else -> {
                                val fallback =
                                    authentication.createWorkspace(
                                        liveSession,
                                        defaultWorkspaceName(),
                                        deterministicSlug = false,
                                    )
                                createdMembership = fallback
                                setup.pendingCreatedWorkspace = fallback
                                fallback.id
                            }
                        }
                    }
                }
            currentCoroutineContext().ensureActive()
            val liveSession =
                authentication.state.value.session?.takeIf { it.sameSignIn(session) } ?: return
            if (generation != ticket) return
            val picker =
                SessionUiState(
                    ticket,
                    SessionStage.ChooseWorkspace,
                    memberships = listOfNotNull(createdMembership),
                    canCreateWorkspace = canCreateWorkspace(liveSession),
                    entryPageGeneration = ticket,
                )
            activateEntryWorkspace(
                ticket,
                liveSession,
                targetWorkspaceId,
                picker,
                SessionEntryFailure.Create,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (generation == ticket) reconcile(authentication.state.value)
            if (acceptsAction(ticket)) {
                if (error is WorkspaceCreationForbiddenException) {
                    setup.creationDenied = true
                    retire()
                    publishSessionState(
                        SessionUiState(
                            generation,
                            SessionStage.ChooseWorkspace,
                            canCreateWorkspace = false,
                            entryPageGeneration = generation,
                        ),
                    )
                } else {
                    val liveSession = observed?.session
                    restoreEntryPicker(
                        SessionUiState(
                            ticket,
                            SessionStage.ChooseWorkspace,
                            memberships = listOfNotNull(createdMembership),
                            canCreateWorkspace = liveSession?.let(::canCreateWorkspace) ?: true,
                            entryPageGeneration = ticket,
                        ),
                        SessionEntryFailure.Create,
                    )
                }
            }
        }
    }

    private fun NativeSession.workspaceIdentity() = workspaceId?.let {
        WorkspaceIdentity(apiOrigin, userId, sessionId, it)
    }

    private fun cancelMembershipLoad() {
        membershipLoad?.cancel()
        membershipLoad = null
        membershipLoadIncludesInvitations = false
    }

    private fun refreshMemberships(
        ticket: Long,
        snapshot: AuthenticationState,
        includeInvitations: Boolean = false,
    ) {
        if (mutable.value.workspaceSwitch?.failed == false) return
        if (includeInvitations) {
            if (membershipLoad?.isActive == true && membershipLoadIncludesInvitations) return
            cancelMembershipLoad()
        } else if (membershipsComplete || membershipLoad?.isActive == true) {
            return
        }
        val session = checkNotNull(snapshot.session)
        val request =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val memberships =
                        try {
                            authentication.memberships(session)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            currentCoroutineContext().ensureActive()
                            workspaceFailure(ticket, snapshot, error)
                            return@launch
                        }
                    currentCoroutineContext().ensureActive()
                    requireCurrent(ticket, snapshot)
                    membershipsComplete = true
                    val selected = memberships.firstOrNull { it.id == session.workspaceId }
                    if (selected == null) {
                        returnToPickerAfterRemoval(snapshot, memberships)
                        return@launch
                    }
                    authenticatedWebProfileStore?.observeRole(selected.role)
                    confirmMemberships(session.userId, memberships)
                    setUiState(
                        mutable.value.copy(
                            memberships = memberships,
                            canCreateWorkspace = canCreateWorkspace(session),
                        ),
                    )
                    if (includeInvitations) {
                        val invitations = refreshInvitations(ticket, snapshot) ?: return@launch
                        setUiState(mutable.value.copy(invitations = invitations))
                    }
                } finally {
                    if (membershipLoad == currentCoroutineContext()[Job]) {
                        membershipLoad = null
                        membershipLoadIncludesInvitations = false
                    }
                }
            }
        membershipLoad = request
        membershipLoadIncludesInvitations = includeInvitations
        request.start()
    }

    private fun discardFirstInputsAndInstructions(identity: WorkspaceIdentity) {
        composerJournal.discardFirstInputs(identity)
        instructionsDrafts.forgetWorkspace(identity)
    }

    private fun confirmMemberships(userId: String, memberships: List<WorkspaceMembership>) {
        pruneNonMemberWorkspaces(userId, memberships)
        externalSwitches.confirmMemberships(memberships)
    }

    private fun returnToPickerAfterRemoval(
        snapshot: AuthenticationState,
        memberships: List<WorkspaceMembership>,
    ) {
        val session = checkNotNull(snapshot.session)
        val removed = checkNotNull(session.workspaceIdentity())
        discardFirstInputsAndInstructions(removed)
        authenticatedWebProfileStore?.clearAllAsync()
        externalSwitches.discardRevoked(removed)
        confirmMemberships(session.userId, memberships)
        val failure =
            (workspaceEntry as? EntrySelection)?.failure
                ?: mutable.value.entryFailure?.takeIf { it == SessionEntryFailure.SignOut }
        // The workspace is already revoked. Only the picker needs the invitation request.
        retire(retainWorkspaceMemory = false)
        val loading =
            SessionUiState(
                generation,
                SessionStage.LoadingWorkspace,
                memberships = memberships,
                invitations = mutable.value.invitations,
                working = true,
                entryFailure = failure,
            )
        publishSessionState(loading)
        homeScreenSync?.update(this, HomeScreenSource.Clear)
        launchOperation {
            val invitations =
                refreshInvitations(loading.generation, snapshot) ?: return@launchOperation
            publishSessionState(
                mutable.value.copy(
                    stage = SessionStage.ChooseWorkspace,
                    invitations = invitations,
                    canCreateWorkspace = canCreateWorkspace(session),
                    working = false,
                ),
            )
        }
    }

    private suspend fun refreshInvitations(
        ticket: Long,
        snapshot: AuthenticationState,
    ): List<WorkspaceInvitation>? {
        val invitations =
            try {
                authentication.pendingInvitations(checkNotNull(snapshot.session))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (workspaceFailure(ticket, snapshot, error)) return null
                mutable.value.invitations
            }
        currentCoroutineContext().ensureActive()
        requireCurrent(ticket, snapshot)
        return invitations
    }

    private fun observeOrganizationChanges(
        owner: WorkspaceSession,
        chatChanges: Flow<ChatChanges>,
        ticket: Long,
        snapshot: AuthenticationState,
    ) {
        organizationObserver?.cancel()
        organizationRefreshRequests?.close()
        val requests = Channel<Unit>(Channel.CONFLATED)
        organizationRefreshRequests = requests
        organizationObserver = viewModelScope.launch {
            val collector = launch {
                chatChanges.collect { changes ->
                    if (changes.organization || changes.billing || changes.resync) {
                        requests.trySend(Unit)
                    }
                }
            }
            try {
                for (ignored in requests) {
                    if (!current(ticket, snapshot)) break
                    try {
                        val updated =
                            readWithBoundedRetry({ current(ticket, snapshot) }) {
                                // This attempt covers changes received during the retry delay.
                                val _ = requests.tryReceive()
                                if (foreground.value) owner.organization() else null
                            } ?: continue
                        if (!current(ticket, snapshot)) break
                        val state = mutable.value
                        val ready = state.ready ?: continue
                        if (ready.organization != updated) {
                            authenticatedWebProfileStore?.observeRole(updated.role)
                            setUiState(state.copy(ready = ready.copy(organization = updated)))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        when {
                            error is ApiFailure.Http && error.status == 401 ->
                                verifySessionAfterUnauthorized(ticket, snapshot)
                            error is ApiFailure.Http &&
                                error.status in setOf(403, 404) &&
                                error.code == null -> Unit
                            workspaceFailure(ticket, snapshot, error) -> break
                        }
                    }
                }
            } finally {
                collector.cancel()
            }
        }
    }

    private suspend fun finishPreparation(
        ticket: Long,
        snapshot: AuthenticationState,
        opened: OpeningWorkspace.Authorized,
        preparation: WorkspacePreparation = workspacePreparation(ticket, snapshot),
    ) {
        preparation.ensureCurrent()
        val owner = checkNotNull(workspace)
        val store = checkNotNull(presentation)
        val metadata =
            preparation.metadata(owner, opened.organization) { organization ->
                authenticatedWebProfileStore?.observeRole(organization.role)
                val state = mutable.value
                val memberships =
                    state.memberships.ifEmpty {
                        listOf(WorkspaceMembership(organization.id, organization.name, opened.role))
                    }
                setUiState(
                    state.copy(
                        memberships = memberships,
                        opening = opened.copy(organization = organization),
                    ),
                )
            } ?: return
        val authorized = { current(ticket, snapshot) }
        val onFailure: (Exception) -> Unit = { businessFailure(ticket, snapshot, it) }
        val realtime = opened.entries.realtime
        val updates =
            realtime.attach(
                owner.realtime,
                opened.chats,
                opened.history,
                opened.entries.warming,
                authorized = authorized,
                onFailure = onFailure,
                onDraftChanged = opened.composer::draftChanged,
                onNotificationsMayBeRead = { notificationReconciler?.requestReconcile(it) },
            )
        val preferences =
            store.workspacePreferences(
                owner.memberPreferences,
                metadata.preferences,
                pendingPreferences[opened.identity.userId to opened.identity.workspaceId],
                foreground.value,
                authorized,
                onFailure,
            )
        val sharing = store.workspaceSharing(owner, opened.history, authorized, onFailure)
        workspaceSetup?.pendingCreatedWorkspace = null
        setUiState(
            mutable.value.copy(
                stage = SessionStage.Ready,
                ready =
                    ReadyWorkspace(
                        opened.identity,
                        metadata.organization,
                        preferences,
                        updates,
                        opened.chats,
                        opened.history,
                        opened.projectExpansion,
                        opened.composer,
                        opened.controls,
                        opened.recovery,
                        sharing,
                        opened.entries,
                        namePresentation = opened.namePresentation,
                        forYou = opened.forYou,
                        actionCards = opened.actionCards,
                    ),
                working = false,
                cachedPreferences = null,
                opening = null,
            ),
        )
        observeOrganizationChanges(owner, realtime.changes, ticket, snapshot)
        preferences.uiState
            .map { it.localSnapshot }
            .distinctUntilChanged()
            .collect { preferencesCache.save(opened.identity, it) }
    }

    private fun workspacePreparation(
        ticket: Long,
        snapshot: AuthenticationState,
        retryStartup: Boolean = true,
    ) =
        WorkspacePreparation(
            authentication,
            snapshot,
            foreground,
            current = { current(ticket, snapshot) },
            onFailure = { error, retryable ->
                if (!current(ticket, snapshot) || workspaceFailure(ticket, snapshot, error)) {
                    false
                } else if (retryable) {
                    true
                } else {
                    setUiState(
                        mutable.value.copy(
                            stage = SessionStage.Unavailable,
                            working = false,
                            retrying = false,
                        ),
                    )
                    false
                }
            },
            retryStartup = retryStartup,
        )

    private fun sessionSetup(session: NativeSession): SessionWorkspaceSetupState? =
        workspaceSetup?.takeIf {
            it.sessionKey == (session.userId to session.sessionId)
        }

    private fun requireSessionSetup(session: NativeSession): SessionWorkspaceSetupState {
        val key = session.userId to session.sessionId
        return workspaceSetup?.takeIf { it.sessionKey == key }
            ?: SessionWorkspaceSetupState(key).also { workspaceSetup = it }
    }

    private fun canCreateWorkspace(session: NativeSession): Boolean =
        sessionSetup(session)?.creationDenied != true && authentication.canCreateWorkspace(session)

    private fun current(ticket: Long, snapshot: AuthenticationState): Boolean =
        ticket == generation &&
            snapshot.initialized &&
            !snapshot.failed &&
            (snapshot.complete || snapshot.session?.choosingWorkspace == true) &&
            effectiveAuthState() == snapshot

    private fun requireCurrent(ticket: Long, snapshot: AuthenticationState) {
        if (!current(ticket, snapshot)) throw CancellationException("Workspace owner retired")
    }

    private fun acceptsAction(expectedGeneration: Long): Boolean =
        expectedGeneration == generation && effectiveAuthState() == observed

    fun isPresentationCurrent(expectedGeneration: Long): Boolean = acceptsAction(expectedGeneration)

    fun foregroundChanged(active: Boolean) {
        val returning = active && !foreground.value
        foreground.value = active
        pushForeground?.setForeground(this, active)
        if (active && signOutJob == null && !requiredUpdate) {
            pushRegistrar?.onForeground()
            notificationReconciler?.requestReconcile(0L)
            if (returning) homeScreenSync?.onForeground(this)
        }
        val state = mutable.value
        val snapshot = observed
        if (
            returning &&
                state.stage == SessionStage.Unavailable &&
                !state.working &&
                !state.signingOut &&
                snapshot?.complete == true &&
                snapshot.session?.workspaceId != null
        ) {
            retry(state.generation)
            // A metadata retry keeps the list and settings that were paused in the background.
            if (generation != state.generation) return
        }
        val settings = state.ready?.settings ?: state.opening.entryModels()?.settings
        settings?.defaultModel?.foreground(active)
        state.ready?.preferences?.foreground(active)
        val openingChats =
            when (val opening = state.opening) {
                is OpeningWorkspace.Authorized -> opening.chats
                is OpeningWorkspace.Cached -> opening.chats
                else -> null
            }
        (state.ready?.chats ?: openingChats)?.activityForegroundChanged(active)
        if (!active) return
        if (state.ready != null) {
            observed?.let { refreshMemberships(state.generation, it) }
            if (returning) organizationRefreshRequests?.trySend(Unit)
        }
    }

    private fun Exception.isConfirmedApiAccessDenial(): Boolean =
        this is ApiFailure.Http && status in setOf(403, 404) && code != null

    private fun businessFailure(
        ticket: Long,
        snapshot: AuthenticationState,
        error: Exception,
    ) {
        if (!current(ticket, snapshot)) return
        when {
            error is ApiFailure.UpdateRequired -> enterRequiredUpdate()
            error is ApiFailure.Unauthenticated -> workspaceFailure(ticket, snapshot, error)
            error is ApiFailure.Http && error.status == 401 ->
                verifySessionAfterUnauthorized(ticket, snapshot)
        }
    }

    private fun verifySessionAfterUnauthorized(ticket: Long, snapshot: AuthenticationState) {
        if (!current(ticket, snapshot)) return
        if (unauthorizedVerification?.isActive == true) return
        val session = snapshot.session ?: return
        val request =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val refreshed =
                        try {
                            authentication.refresh(session)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            currentCoroutineContext().ensureActive()
                            if (error is ApiFailure.Unauthenticated) {
                                workspaceFailure(ticket, snapshot, error)
                            }
                            return@launch
                        }
                    currentCoroutineContext().ensureActive()
                    if (!current(ticket, snapshot)) return@launch
                    if (refreshed?.workspaceId != session.workspaceId) {
                        val memberships =
                            try {
                                authentication.memberships(session)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                currentCoroutineContext().ensureActive()
                                if (error is ApiFailure.Unauthenticated) {
                                    workspaceFailure(ticket, snapshot, error)
                                }
                                return@launch
                            }
                        currentCoroutineContext().ensureActive()
                        if (!current(ticket, snapshot)) return@launch
                        if (memberships.none { it.id == session.workspaceId }) {
                            returnToPickerAfterRemoval(snapshot, memberships)
                            return@launch
                        }
                    }
                    val owner = workspace ?: return@launch
                    val updated =
                        try {
                            owner.organization()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            currentCoroutineContext().ensureActive()
                            if (
                                error is ApiFailure.UpdateRequired ||
                                    error is ApiFailure.Unauthenticated ||
                                    error.isConfirmedApiAccessDenial()
                            ) {
                                workspaceFailure(ticket, snapshot, error)
                            }
                            return@launch
                        }
                    currentCoroutineContext().ensureActive()
                    if (!current(ticket, snapshot)) return@launch
                    val state = mutable.value
                    val ready = state.ready ?: return@launch
                    if (ready.organization != updated) {
                        authenticatedWebProfileStore?.observeRole(updated.role)
                        setUiState(state.copy(ready = ready.copy(organization = updated)))
                    }
                } finally {
                    if (unauthorizedVerification == currentCoroutineContext()[Job]) {
                        unauthorizedVerification = null
                    }
                }
            }
        unauthorizedVerification = request
        request.start()
    }

    private fun workspaceFailure(
        ticket: Long,
        snapshot: AuthenticationState,
        error: Exception,
    ): Boolean {
        if (!current(ticket, snapshot)) return false
        if (error is ApiFailure.UpdateRequired) {
            enterRequiredUpdate()
            return true
        }
        val accessRemoved =
            error is ApiFailure.Unauthenticated || error.isConfirmedApiAccessDenial()
        if (!accessRemoved) return false
        val identity = snapshot.session?.workspaceIdentity()
        identity?.let(::discardFirstInputsAndInstructions)
        authenticatedWebProfileStore?.clearAllAsync()
        val session = snapshot.session
        if (error is ApiFailure.Unauthenticated) {
            if (session == null) clearWorkspaceMemory()
            else evictUserWorkspaceMemory(session.userId)
            externalSwitches.discardRevoked(null)
        } else {
            identity?.let(::evictWorkspaceMemory)
            externalSwitches.discardRevoked(identity)
        }
        retire(retainWorkspaceMemory = false)
        publishSessionState(SessionUiState(generation, SessionStage.AccessRemoved))
        return true
    }

    fun retry(expectedGeneration: Long) {
        if (!acceptsAction(expectedGeneration)) return
        val state = mutable.value
        if (state.signingOut || state.checkingWorkspace) return
        val snapshot = checkNotNull(observed)
        if (state.stage == SessionStage.Unavailable && state.entryReadFailed && state.retrying) {
            if (state.entryFailure != null) setUiState(state.copy(entryFailure = null))
            (workspaceEntry as? InitialWorkspaceEntry)?.retryWait?.advance()
            return
        }
        if (
            snapshot.session != null &&
                (state.stage == SessionStage.ChooseWorkspace ||
                    state.stage == SessionStage.AccessRemoved)
        ) {
            prepare(snapshot, state.copy(entryFailure = null))
            return
        }
        val opened = state.opening as? OpeningWorkspace.Authorized
        if (opened != null) {
            if (state.working) return
            setUiState(state.copy(stage = SessionStage.LoadingWorkspace, working = true))
            val request =
                viewModelScope.launch(start = CoroutineStart.LAZY) {
                    finishPreparation(expectedGeneration, snapshot, opened)
                }
            metadataRetry = request
            request.start()
            return
        }
        authentication.initialize()
        reconcile(authentication.state.value, force = true)
    }

    fun refreshWorkspaceChooser(expectedGeneration: Long) {
        if (!acceptsAction(expectedGeneration)) return
        val state = mutable.value
        if (state.signingOut || state.ready == null) return
        val snapshot = observed ?: return
        if (snapshot.session == null) return
        refreshMemberships(expectedGeneration, snapshot, includeInvitations = true)
    }

    private suspend fun activateEntryWorkspace(
        ticket: Long,
        session: NativeSession,
        workspaceId: String,
        picker: SessionUiState,
        failure: SessionEntryFailure,
    ) {
        val selection = EntrySelection(session, workspaceId, picker, failure)
        workspaceEntry = selection
        authentication.selectWorkspace(session, workspaceId)
        currentCoroutineContext().ensureActive()
        val confirmed = authentication.state.value
        if (generation == ticket && selection.matches(confirmed.session)) {
            reconcile(confirmed, force = true)
        }
    }

    private fun SessionUiState.applyWorkspaceActionEffect(
        effect: WorkspaceActionEffect?,
        canCreate: Boolean = canCreateWorkspace,
    ): SessionUiState {
        val added = effect?.addedMembership
        val updatedMemberships =
            if (added != null && memberships.none { it.id == added.id }) memberships + added
            else memberships
        val removedInvitation = effect?.removedInvitationId
        val updatedInvitations =
            if (removedInvitation != null) invitations.filterNot { it.id == removedInvitation }
            else invitations
        return copy(
            memberships = updatedMemberships,
            invitations = updatedInvitations,
            canCreateWorkspace = canCreate,
        )
    }

    private fun runInAppWorkspaceAction(
        expectedGeneration: Long,
        session: NativeSession,
        targetKey: String,
        kind: WorkspaceSwitchKind,
        workspaceId: String? = null,
        prepareTarget: suspend () -> WorkspaceActionEffect,
    ) {
        val previous = mutable.value
        if (previous.workspaceSwitch?.failed == false) return
        cancelMembershipLoad()
        setUiState(
            previous.copy(
                workspaceSwitch =
                    WorkspaceSwitch(targetKey, kind = kind, workspaceId = workspaceId),
            ),
        )
        workspaceSwitchJob = viewModelScope.launch {
            var effect: WorkspaceActionEffect? = null
            try {
                val prepared = prepareTarget()
                effect = prepared
                currentCoroutineContext().ensureActive()
                val liveSession =
                    authentication.state.value.session?.takeIf { it.sameSignIn(session) }
                        ?: return@launch
                authentication.selectWorkspace(liveSession, prepared.workspaceId)
                currentCoroutineContext().ensureActive()
                reconcile(authentication.state.value)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (acceptsAction(expectedGeneration)) {
                    externalSwitches.selectionFailed(selectingWorkspace())
                    val current = mutable.value
                    val canCreate =
                        if (error is WorkspaceCreationForbiddenException) {
                            requireSessionSetup(session).creationDenied = true
                            false
                        } else current.canCreateWorkspace
                    val failedWorkspaceId =
                        if (kind == WorkspaceSwitchKind.Join) effect?.workspaceId ?: workspaceId
                        else workspaceId
                    val updated = current.applyWorkspaceActionEffect(effect, canCreate)
                    setUiState(
                        updated.copy(
                            workspaceSwitch =
                                WorkspaceSwitch(
                                    targetKey,
                                    failed = true,
                                    kind = kind,
                                    workspaceId = failedWorkspaceId,
                                ),
                        ),
                    )
                }
            }
        }
    }

    private fun runEntryWorkspaceAction(
        session: NativeSession,
        previous: SessionUiState,
        failure: SessionEntryFailure,
        workspaceId: String? = null,
        prepareTarget: suspend () -> WorkspaceActionEffect,
    ) {
        if (previous.stage != SessionStage.ChooseWorkspace || previous.opening != null) return
        retire()
        val ticket = generation
        workspaceEntry =
            if (workspaceId == null) WorkspaceEntry.Creating
            else EntrySelection(session, workspaceId, previous, failure)
        setUiState(SessionUiState(generation, SessionStage.LoadingWorkspace, working = true))
        launchOperation {
            var effect: WorkspaceActionEffect? = null
            try {
                val prepared = prepareTarget()
                effect = prepared
                currentCoroutineContext().ensureActive()
                val liveSession =
                    authentication.state.value.session?.takeIf { it.sameSignIn(session) }
                        ?: return@launchOperation
                if (generation != ticket) return@launchOperation
                activateEntryWorkspace(
                    ticket,
                    liveSession,
                    prepared.workspaceId,
                    previous.applyWorkspaceActionEffect(prepared),
                    failure,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation == ticket) reconcile(authentication.state.value)
                if (acceptsAction(ticket)) {
                    val canCreate =
                        if (error is WorkspaceCreationForbiddenException) {
                            requireSessionSetup(session).creationDenied = true
                            false
                        } else previous.canCreateWorkspace
                    restoreEntryPicker(
                        previous.applyWorkspaceActionEffect(effect, canCreate),
                        failure,
                    )
                }
            }
        }
    }

    fun acceptInvitation(invitationId: String, expectedGeneration: Long) {
        if (!acceptsAction(expectedGeneration)) return
        val session = authentication.state.value.session ?: return
        val previous = mutable.value
        val invitation = previous.invitations.firstOrNull { it.id == invitationId } ?: return
        if (previous.signingOut || previous.working || previous.checkingWorkspace) return
        externalSwitches.clearRequests(includeActions = previous.ready != null)
        val prepareJoin: suspend () -> WorkspaceActionEffect = {
            val workspaceId = authentication.acceptInvitation(session, invitationId)
            WorkspaceActionEffect(
                workspaceId = workspaceId,
                addedMembership = invitation.toMembership(workspaceId),
                removedInvitationId = invitationId,
            )
        }
        if (previous.ready != null) {
            runInAppWorkspaceAction(
                expectedGeneration,
                session,
                targetKey = invitationTargetKey(invitationId),
                kind = WorkspaceSwitchKind.Join,
                workspaceId = invitation.workspaceId,
                prepareTarget = prepareJoin,
            )
        } else {
            runEntryWorkspaceAction(
                session,
                previous,
                SessionEntryFailure.Join,
                invitation.workspaceId,
                prepareJoin,
            )
        }
    }

    fun createWorkspace(expectedGeneration: Long) {
        if (!acceptsAction(expectedGeneration)) return
        val session = authentication.state.value.session ?: return
        val previous = mutable.value
        if (
            previous.signingOut ||
                previous.working ||
                previous.checkingWorkspace ||
                !previous.canCreateWorkspace
        ) {
            return
        }
        externalSwitches.clearRequests(includeActions = previous.ready != null)
        val workspaceName = defaultWorkspaceName()
        val prepareCreate: suspend () -> WorkspaceActionEffect = {
            val created =
                authentication.createWorkspace(session, workspaceName, deterministicSlug = false)
            WorkspaceActionEffect(workspaceId = created.id, addedMembership = created)
        }
        if (previous.ready != null) {
            runInAppWorkspaceAction(
                expectedGeneration,
                session,
                targetKey = CREATE_WORKSPACE_TARGET,
                kind = WorkspaceSwitchKind.Create,
                prepareTarget = prepareCreate,
            )
        } else {
            runEntryWorkspaceAction(
                session,
                previous,
                SessionEntryFailure.Create,
                prepareTarget = prepareCreate,
            )
        }
    }

    fun chooseWorkspace(id: String, expectedGeneration: Long) {
        if (!acceptsAction(expectedGeneration)) return
        val snapshot = authentication.state.value
        val session = snapshot.session ?: return
        val previous = mutable.value
        if (
            previous.signingOut ||
                previous.working ||
                previous.checkingWorkspace ||
                previous.memberships.none { it.id == id }
        ) {
            return
        }
        if (mutable.value.ready?.identity?.workspaceId == id) return
        externalSwitches.clearRequests(includeActions = previous.ready != null)
        if (previous.ready != null) {
            runInAppWorkspaceAction(
                expectedGeneration,
                session,
                targetKey = id,
                kind = WorkspaceSwitchKind.Switch,
            ) {
                WorkspaceActionEffect(id)
            }
            return
        }
        retire()
        val ticket = generation
        val selection =
            if (previous.stage == SessionStage.ChooseWorkspace && previous.opening == null)
                EntrySelection(session, id, previous)
            else null
        workspaceEntry = selection
        setUiState(SessionUiState(generation, SessionStage.LoadingWorkspace, working = true))
        launchOperation {
            try {
                if (
                    selection == null ||
                        !snapshot.complete ||
                        !session.active ||
                        !selection.matches(session)
                ) {
                    authentication.selectWorkspace(session, id)
                }
                currentCoroutineContext().ensureActive()
                val confirmed = authentication.state.value
                if (
                    generation == ticket &&
                        (selection == null || selection.matches(confirmed.session))
                ) {
                    reconcile(confirmed, force = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (selection != null && ticket == generation) {
                    reconcile(authentication.state.value)
                }
                if (acceptsAction(ticket)) {
                    if (selection != null) restoreEntryPicker(selection.picker)
                    else setUiState(SessionUiState(ticket, SessionStage.Unavailable))
                }
            }
        }
    }

    private fun restoreEntryPicker(
        picker: SessionUiState,
        failure: SessionEntryFailure = SessionEntryFailure.Selection,
    ) {
        externalSwitches.selectionFailed(selectingWorkspace())
        retire()
        publishSessionState(
            picker.copy(
                generation = generation,
                checkingWorkspace = false,
                entryFailure = failure,
            ),
        )
    }

    fun signOut(expectedGeneration: Long) {
        if (!acceptsAction(expectedGeneration)) return
        val previous = mutable.value
        if (previous.signingOut || previous.workspaceSwitch?.failed == false) return
        val session = observed?.session ?: return
        // Supersede an explicit picker recheck. Startup and membership retries belong to
        // the session and must survive until Clerk actually ends or replaces it.
        if (previous.checkingWorkspace) retire()
        val request =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val before = authentication.state.value
                if (!session.sameSignIn(before.session)) {
                    reconcile(before)
                    return@launch
                }
                try {
                    externalSwitches.clearRequests()
                    homeScreenSync?.clearAndAwait(this@SessionModel)
                    notificationReconciler?.clearSession(session)
                    pushRegistrar?.unregisterForSignOut(session)
                    currentCoroutineContext().ensureActive()
                    authentication.signOut(session)
                    currentCoroutineContext().ensureActive()
                    try {
                        authenticatedWebProfileStore?.clearAll()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Pre-open owner check repeats cleanup before any authenticated load.
                    }
                } catch (cancelled: CancellationException) {
                    if (!requiredUpdate && session.sameSignIn(authentication.state.value.session)) {
                        pushRegistrar?.onSignOutAborted(session)
                    }
                    throw cancelled
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    val current = authentication.state.value
                    reconcile(current)
                    if (session.sameSignIn(current.session)) {
                        pushRegistrar?.onSignOutAborted(session)
                    }
                    if (signOutJob == currentCoroutineContext()[Job]) {
                        signOutJob = null
                        setUiState(
                            mutable.value.copy(
                                signingOut = false,
                                entryFailure = SessionEntryFailure.SignOut,
                            ),
                        )
                    }
                }
            }
        signOutJob = request
        externalSwitches.clearFailure()
        publishSessionState(
            previous.copy(
                generation = generation,
                checkingWorkspace = false,
                entryFailure = null,
            ),
        )
        request.start()
    }

    override fun onCleared() {
        pushForeground?.clearOwner(this)
        homeScreenSync?.detach(this)
        externalSwitches.cancel()
        cancelSignOut()
        retire()
    }
}

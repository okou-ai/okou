package ai.okou.android.auth

import ai.okou.android.ConnectorAuthorizationReturnInbox
import ai.okou.android.WorkspaceForYouResponses
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryContinuousForegroundRead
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
import ai.okou.android.entry.AppEntryAction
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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
)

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

private class EntrySelection(
    private val session: NativeSession,
    val workspaceId: String,
    val picker: SessionUiState,
    val failure: SessionEntryFailure = SessionEntryFailure.Selection,
) {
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

private class VerifiedWorkspaceAccess(val membership: MembershipAccess?)

private class ExternalWorkspaceSwitchState {
    var id: String? = null
        private set

    var job: Job? = null
        private set

    // A request can be in the inbox before its collector gets a turn on Main.
    fun track(requestId: String?) {
        if (id == requestId) return
        job?.cancel()
        job = null
        id = requestId
    }

    fun cancel() = track(null)

    fun start(scope: CoroutineScope, block: suspend CoroutineScope.() -> Unit) {
        val switch = scope.launch(start = CoroutineStart.LAZY, block = block)
        job = switch
        switch.start()
    }
}

private data class ExternalWorkspaceSwitchRequest(
    val id: String,
    val userId: String,
    val workspaceId: String,
    val isCurrent: () -> Boolean,
    val consume: () -> Boolean,
)

private fun NotificationTapInbox.switchRequest(): ExternalWorkspaceSwitchRequest? {
    val tap = pending.value ?: return null
    return ExternalWorkspaceSwitchRequest(
        tap.id,
        tap.userId,
        tap.workspaceId,
        isCurrent = { pending.value?.id == tap.id },
        consume = { consume(tap.id) != null },
    )
}

private fun AppEntryInbox.switchRequest(): ExternalWorkspaceSwitchRequest? {
    val entry = pending.value ?: return null
    val chat = entry.action as? AppEntryAction.OpenChat ?: return null
    return ExternalWorkspaceSwitchRequest(
        entry.id,
        chat.userId,
        chat.workspaceId,
        isCurrent = { pending.value?.id == entry.id },
        consume = { consume(entry.id) != null },
    )
}

private fun NativeSession?.sameSignIn(other: NativeSession?): Boolean =
    this?.sessionId == other?.sessionId && this?.userId == other?.userId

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
    private val incomingShares: IncomingShareInbox? = null,
    private val connectorAuthorizationReturns: ConnectorAuthorizationReturnInbox? = null,
    private val pushRegistrar: AndroidPushRegistrar? = null,
    private val pushForeground: PushForegroundTracker? = null,
    private val notificationTaps: NotificationTapInbox? = null,
    private val notificationReconciler: AndroidNotificationReconciler? = null,
    private val appEntries: AppEntryInbox? = null,
    private val homeScreenSync: HomeScreenSync? = null,
    private val authenticatedWebProfileStore: AuthenticatedWebProfileStore? = null,
    private val defaultWorkspaceName: () -> String = { "My Workspace" },
) : ViewModel() {
    @Volatile private var generation = 0L
    private val mutable = MutableStateFlow(SessionUiState(generation))
    val uiState = mutable.asStateFlow()
    private val mutableNotificationSwitchFailureId = MutableStateFlow<String?>(null)
    internal val notificationSwitchFailureId = mutableNotificationSwitchFailureId.asStateFlow()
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
    private var workspace: WorkspaceSession? = null
    internal var workspaceCache: ChatCacheStore.Lease? = null
        private set

    private var presentation: ViewModelStore? = null
    private var requiredUpdate = false
    private var entrySelection: EntrySelection? = null
    private var failedInitialSwitchTarget: String? = null
    private var workspaceSetup: SessionWorkspaceSetupState? = null
    private var workspaceSwitchJob: Job? = null
    private val notificationSwitch = ExternalWorkspaceSwitchState()
    private val appEntrySwitch = ExternalWorkspaceSwitchState()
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
        notificationTaps?.let { taps ->
            observeExternalSwitch(taps.pending, notificationSwitch, taps::switchRequest)
        }
        appEntries?.let { entries ->
            observeExternalSwitch(entries.pending, appEntrySwitch, entries::switchRequest)
        }
        if (incomingShares != null && (notificationTaps != null || appEntries != null)) {
            viewModelScope.launch {
                incomingShares.pending.collect { pending ->
                    if (pending.isNotEmpty()) {
                        cancelExternalSwitches()
                        notificationTaps?.clear()
                        appEntries?.clear()
                    }
                }
            }
        }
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
        entrySelection = null
        failedInitialSwitchTarget = null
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

    private fun cancelExternalSwitches() {
        notificationSwitch.cancel()
        appEntrySwitch.cancel()
    }

    internal fun dismissNotificationSwitchFailure(id: String) {
        mutableNotificationSwitchFailureId.compareAndSet(id, null)
    }

    private fun observeExternalSwitch(
        pending: Flow<*>,
        switchState: ExternalWorkspaceSwitchState,
        request: () -> ExternalWorkspaceSwitchRequest?,
    ) {
        viewModelScope.launch {
            // Retirement can change both sources while an older emission is queued.
            combine(pending, mutable) { _, _ -> Unit }
                .collect {
                    handleExternalWorkspaceSwitch(switchState, request(), mutable.value)
                }
        }
    }

    private fun handleExternalWorkspaceSwitch(
        switchState: ExternalWorkspaceSwitchState,
        request: ExternalWorkspaceSwitchRequest?,
        state: SessionUiState,
    ) {
        if (request == null) {
            switchState.cancel()
            return
        }
        if (switchState.id != request.id) switchState.cancel()
        if (requiredUpdate || state.signingOut) return
        val snapshot = authentication.state.value
        if (!snapshot.initialized || snapshot.failed) return
        val session = snapshot.session
        if (session == null || (!snapshot.complete && !session.choosingWorkspace)) {
            if (session?.active == true) return
            switchState.cancel()
            val _ = request.consume()
            return
        }
        // The access-removed page only continues requests retained when the origin retired.
        if (
            session.userId != request.userId ||
                (state.stage == SessionStage.AccessRemoved && switchState.id != request.id) ||
                (state.stage == SessionStage.Unavailable && !state.working)
        ) {
            switchState.cancel()
            val _ = request.consume()
            return
        }
        if (state.stage == SessionStage.Restoring || state.stage == SessionStage.UpdateRequired) {
            return
        }
        val activeWorkspaceId =
            state.ready?.identity?.workspaceId
                ?: state.opening?.identity?.workspaceId
                ?: entrySelection?.workspaceId
        if (activeWorkspaceId == request.workspaceId) return
        val switch = switchState.job
        if (switch != null) {
            if (!switch.isActive && request.consume()) {
                mutableNotificationSwitchFailureId.value = request.id
            }
            return
        }
        switchState.track(request.id)
        val initialEntry =
            state.stage == SessionStage.LoadingWorkspace &&
                (!snapshot.complete || !session.active || session.workspaceId == null)
        // With no active workspace, entry is already reading the full membership list.
        if (initialEntry && state.memberships.none { it.id == request.workspaceId }) return
        if (workspaceSwitchJob?.isActive == true || state.workspaceSwitch?.failed == false) {
            workspaceSwitchJob?.cancel()
            workspaceSwitchJob = null
            if (mutable.value.workspaceSwitch != null) {
                setUiState(mutable.value.copy(workspaceSwitch = null))
            }
        }
        switchState.start(viewModelScope) {
            fun reportFailure() {
                val current = authentication.state.value
                if (current.session.sameSignIn(session) && request.consume()) {
                    if (initialEntry) failedInitialSwitchTarget = request.workspaceId
                    if (
                        !current.failed &&
                            (current.complete || current.session?.choosingWorkspace == true)
                    ) {
                        mutableNotificationSwitchFailureId.value = request.id
                    }
                }
            }

            try {
                val knownMemberships = mutable.value.memberships
                val authorized =
                    knownMemberships.any { it.id == request.workspaceId } ||
                        authentication.memberships(session).any { it.id == request.workspaceId }
                currentCoroutineContext().ensureActive()
                val live = authentication.state.value
                if (!live.session.sameSignIn(session) || !request.isCurrent()) return@start
                if (!authorized) {
                    reportFailure()
                    return@start
                }
                val liveSession = live.session ?: return@start
                val needsSelect =
                    !live.complete ||
                        !liveSession.active ||
                        liveSession.workspaceId != request.workspaceId
                if (needsSelect) {
                    authentication.selectWorkspace(liveSession, request.workspaceId)
                }
                currentCoroutineContext().ensureActive()
                val updated = authentication.state.value
                if (!updated.session.sameSignIn(session) || !request.isCurrent()) return@start
                val updatedSession = updated.session
                if (
                    !updated.failed &&
                        updated.complete &&
                        updatedSession?.active == true &&
                        updatedSession.workspaceId == request.workspaceId
                ) {
                    reconcile(
                        updated,
                        force = !needsSelect && mutable.value.stage == SessionStage.ChooseWorkspace,
                    )
                } else {
                    reportFailure()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                reportFailure()
            }
        }
    }

    private fun setUiState(state: SessionUiState) {
        mutable.value = state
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
        cancelExternalSwitches()
        mutableNotificationSwitchFailureId.value = null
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

    private fun AuthenticationState.effectiveForSession(): AuthenticationState {
        val activeWorkspaceId = session?.workspaceId ?: return copy(membershipAccess = null)
        val access = membershipAccess ?: return this
        return copy(membershipAccess = access.filter { it.workspaceId == activeWorkspaceId })
    }

    private fun effectiveAuthState(): AuthenticationState =
        authentication.state.value.effectiveForSession()

    private fun reconcile(rawSnapshot: AuthenticationState, force: Boolean = false) {
        if (requiredUpdate) return
        val snapshot = rawSnapshot.effectiveForSession()
        // SDK token refreshes and non-active workspace membership changes do not disrupt this view.
        if (!force && observed == snapshot) return
        val session = snapshot.session
        val selection = entrySelection?.takeIf { it.matches(session) }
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
                    incomingShares?.clear()
                    cancelExternalSwitches()
                    mutableNotificationSwitchFailureId.value = null
                    if (session == null) {
                        notificationTaps?.clear()
                        appEntries?.clear()
                    } else {
                        notificationTaps?.clearUnlessUser(session.userId)
                        appEntries?.clearUnlessUser(session.userId)
                    }
                } else {
                    if (snapshot.failed || session?.active != true) {
                        cancelExternalSwitches()
                    }
                    mutableNotificationSwitchFailureId.value = null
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
            mutableNotificationSwitchFailureId.value = null
        }
        observed = snapshot
        if (resetWorkspaceMemory) {
            clearWorkspaceMemory()
            workspaceSetup = null
            authenticatedWebProfileStore?.clearAllAsync()
        }
        retire(retainWorkspaceMemory = !resetWorkspaceMemory)
        when {
            snapshot.failed && session == null ->
                publishSessionState(SessionUiState(generation, SessionStage.InitializationFailed))
            snapshot.failed ->
                publishSessionState(SessionUiState(generation, SessionStage.Unavailable))
            !snapshot.initialized -> publishSessionState(SessionUiState(generation))
            session == null -> {
                notificationTaps?.clear()
                appEntries?.clearOpenChat()
                publishSessionState(SessionUiState(generation, SessionStage.SignIn))
            }
            !snapshot.complete && !session.choosingWorkspace -> {
                if (!session.active) {
                    notificationTaps?.clear()
                    appEntries?.clearOpenChat()
                }
                publishSessionState(SessionUiState(generation, SessionStage.SignIn))
            }
            else ->
                prepare(
                    snapshot,
                    checkingFrom?.copy(generation = generation, checkingWorkspace = false),
                    selection,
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
        selection: EntrySelection? = null,
        verifiedAccess: VerifiedWorkspaceAccess? = null,
    ) {
        WorkspaceOpening(snapshot, checkingFrom, selection).start(verifiedAccess)
    }

    private inner class WorkspaceOpening(
        private val snapshot: AuthenticationState,
        private val checkingFrom: SessionUiState?,
        private val selection: EntrySelection?,
    ) {
        private val ticket = generation
        private val session = checkNotNull(snapshot.session)
        private val identity =
            session.takeIf { snapshot.complete && it.active }?.workspaceIdentity()
        private val cachedMembership = identity?.let {
            authentication.cachedWorkspaceMembership(session)
        }
        private val authorized = { current(ticket, snapshot) }
        private val onFailure: (Exception) -> Unit = { workspaceFailure(ticket, snapshot, it) }
        private val responses = CompletableDeferred<ForYouResponses>()

        fun start(verifiedAccess: VerifiedWorkspaceAccess?) {
            entrySelection = selection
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
                    ensureCurrent()
                    if (checking != null) local.restorePreferences(checking.identity)
                    // A replacement must use the refresh result, even when it removed membership.
                    val known =
                        if (verifiedAccess == null)
                            snapshot.membershipAccess?.firstOrNull(::hasSelectedPermissions)
                        else null
                    if (identity != null && known != null) {
                        val scoped = identity.withAccess(known.role, known)
                        local.prepareList(scoped)
                        val draft = checking?.draftComposer
                        if (draft != null) {
                            val prepared =
                                verifyCached(scoped, known, draft, local) ?: return@launchOperation
                            open(prepared, listOfNotNull(cachedMembership), null, local)
                            return@launchOperation
                        }
                    }
                    verifyAccess(verifiedAccess, local)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failed(error)
                } finally {
                    responses.cancel()
                    local.close()
                }
            }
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

        private fun hasSelectedPermissions(access: MembershipAccess) =
            access.workspaceId == identity?.workspaceId && access.permissions != null

        private suspend fun verifyCached(
            scoped: WorkspaceIdentity,
            known: MembershipAccess,
            draft: ChatComposerModel,
            local: WorkspaceCachePreparation,
        ): PreparedWorkspace? {
            val gate = CompletableDeferred<Unit>(currentCoroutineContext()[Job])
            try {
                val owner = createWorkspaceSession(scoped, ticket, snapshot, gate)
                val prepared = prepareModels(owner, scoped, known.role, local, gate)
                setUiState(mutable.value.copy(opening = prepared.cached(draft)))
                val verified =
                    readWorkspacePreparation(ticket, snapshot) {
                        VerifiedWorkspaceAccess(authentication.refresh(session))
                    } ?: return null
                ensureCurrent()
                if (verified.membership != known) {
                    instructionsDrafts.forgetConfirmed(scoped)
                    retire()
                    prepare(snapshot, verifiedAccess = verified)
                    return null
                }
                gate.complete(Unit)
                return prepared
            } finally {
                if (!gate.isCompleted) gate.cancel()
            }
        }

        private suspend fun verifyAccess(
            verifiedAccess: VerifiedWorkspaceAccess?,
            local: WorkspaceCachePreparation,
        ) {
            val initialEntry = identity == null && checkingFrom == null
            val refreshed =
                when {
                    verifiedAccess != null -> verifiedAccess.membership
                    initialEntry -> null
                    else -> authentication.refresh(session)
                }
            ensureCurrent()
            val fastAccess = refreshed?.takeIf(::hasSelectedPermissions)
            val entry = if (initialEntry) readEntryWorkspaces(ticket, snapshot, session) else null
            val memberships =
                when {
                    entry != null -> entry.memberships
                    fastAccess == null -> authentication.memberships(session)
                    else -> listOfNotNull(cachedMembership)
                }
            ensureCurrent()
            if (checkingFrom != null) sessionSetup(session)?.creationDenied = false
            membershipsComplete = fastAccess == null
            val role =
                fastAccess?.role ?: memberships.firstOrNull { it.id == identity?.workspaceId }?.role
            if (identity != null && role == null && checkingFrom == null) {
                returnToPickerAfterRemoval(snapshot, memberships)
                return
            }
            if (membershipsComplete && entry == null)
                confirmMemberships(session.userId, memberships)
            if (identity == null || role == null) {
                showPicker(entry, memberships)
                return
            }

            val scoped = identity.withAccess(role, refreshed)
            local.prepareList(scoped)
            val owner = createWorkspaceSession(scoped, ticket, snapshot)
            // Fresh selected permissions authorize the scoped list while metadata loads.
            val organization = if (fastAccess == null) owner.organization() else null
            ensureCurrent()
            val prepared = prepareModels(owner, scoped, role, local)
            open(prepared, memberships, organization, local)
        }

        private suspend fun showPicker(
            entry: EntryWorkspaces?,
            memberships: List<WorkspaceMembership>,
        ) {
            identity?.let(::discardFirstInputsAndInstructions)
            entrySelection = null
            val invitations = entry?.invitations ?: authentication.pendingInvitations(session)
            ensureCurrent()
            val canCreate = entry?.canCreateWorkspace ?: canCreateWorkspace(session)
            if (entry != null && invitations.isEmpty()) {
                if (memberships.size == 1 && shouldAutoSelect(memberships.single().id)) {
                    autoSelectInitialWorkspace(ticket, session, memberships, canCreate)
                    return
                }
                if (memberships.isEmpty() && canCreate) {
                    autoCreateInitialWorkspace(ticket, session)
                    return
                }
            }
            val entryFeedback =
                mutable.value.entryFailure?.takeIf { it == SessionEntryFailure.SignOut }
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

        private suspend fun shouldAutoSelect(workspaceId: String): Boolean {
            fun matches(request: ExternalWorkspaceSwitchRequest?) =
                request != null &&
                    request.userId == session.userId &&
                    request.workspaceId == workspaceId
            fun pending() =
                matches(notificationTaps?.switchRequest()) || matches(appEntries?.switchRequest())

            // Keep the picker hidden while a chat launch selects the only workspace.
            // Success retires this opening. A superseding share resumes normal entry.
            if (pending()) {
                combine(
                        notificationTaps?.pending ?: flowOf(null),
                        appEntries?.pending ?: flowOf(null),
                    ) { _, _ ->
                        pending()
                    }
                    .first { !it }
                ensureCurrent()
            }
            // Dismissing the failure does not authorize a second selection.
            return failedInitialSwitchTarget != workspaceId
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
            ensureCurrent()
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
            entrySelection = null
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
            refreshMemberships(ticket, snapshot)
            finishPreparation(ticket, snapshot, opened)
        }

        private suspend fun ensureCurrent() {
            currentCoroutineContext().ensureActive()
            requireCurrent(ticket, snapshot)
        }

        private fun failed(error: Exception) {
            if (!authorized() || workspaceFailure(ticket, snapshot, error)) return
            val state = mutable.value
            val pendingSelection = entrySelection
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
                            opening = identity?.let { OpeningWorkspace.CheckingAccess(it) },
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
            historyService = owner,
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

    private suspend fun readEntryWorkspaces(
        ticket: Long,
        snapshot: AuthenticationState,
        session: NativeSession,
    ): EntryWorkspaces {
        var failures = 0
        return retryContinuousForegroundRead(
            canRead = { current(ticket, snapshot) },
            foreground =
                combine(foreground, mutable) { active, state -> active && !state.signingOut },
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
            read = {
                requireCurrent(ticket, snapshot)
                authentication.refresh(session)
                requireCurrent(ticket, snapshot)
                coroutineScope {
                    val memberships = async { authentication.memberships(session) }
                    val invitations = async { authentication.pendingInvitations(session) }
                    val resolvedMemberships = memberships.await()
                    currentCoroutineContext().ensureActive()
                    requireCurrent(ticket, snapshot)
                    // A retry can remove the target of a switch started by the preceding read.
                    confirmMemberships(session.userId, resolvedMemberships)
                    setUiState(mutable.value.copy(memberships = resolvedMemberships))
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
                    if (memberships.none { it.id == session.workspaceId }) {
                        returnToPickerAfterRemoval(snapshot, memberships)
                        return@launch
                    }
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
        fun rejectMissingTarget(
            switch: ExternalWorkspaceSwitchState,
            request: ExternalWorkspaceSwitchRequest?,
        ) {
            // A newer inbox item may still be waiting for its own authorization check.
            if (request == null || switch.id != request.id) return
            if (memberships.any { it.id == request.workspaceId }) return
            switch.cancel()
            if (request.consume()) mutableNotificationSwitchFailureId.value = request.id
        }

        pruneNonMemberWorkspaces(userId, memberships)
        rejectMissingTarget(notificationSwitch, notificationTaps?.switchRequest())
        rejectMissingTarget(appEntrySwitch, appEntries?.switchRequest())
    }

    private fun discardRevokedWorkspaceInputs(removed: WorkspaceIdentity?) {
        fun retainOtherWorkspace(
            switch: ExternalWorkspaceSwitchState,
            request: ExternalWorkspaceSwitchRequest?,
        ) {
            if (
                request == null ||
                    removed == null ||
                    request.userId != removed.userId ||
                    request.workspaceId == removed.workspaceId
            ) {
                switch.cancel()
                val _ = request?.consume()
                return
            }
            switch.track(request.id)
        }

        incomingShares?.clear()
        mutableNotificationSwitchFailureId.value = null
        appEntries?.pending?.value?.let { entry ->
            if (entry.action !is AppEntryAction.OpenChat) appEntries.clearIfId(entry.id)
        }
        retainOtherWorkspace(notificationSwitch, notificationTaps?.switchRequest())
        retainOtherWorkspace(appEntrySwitch, appEntries?.switchRequest())
    }

    private fun returnToPickerAfterRemoval(
        snapshot: AuthenticationState,
        memberships: List<WorkspaceMembership>,
    ) {
        val session = checkNotNull(snapshot.session)
        val removed = checkNotNull(session.workspaceIdentity())
        discardFirstInputsAndInstructions(removed)
        discardRevokedWorkspaceInputs(removed)
        confirmMemberships(session.userId, memberships)
        val failure =
            entrySelection?.failure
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
                                if (foreground.value) owner.organization() else null
                            } ?: continue
                        if (!current(ticket, snapshot)) break
                        val state = mutable.value
                        val ready = state.ready ?: continue
                        if (ready.organization != updated) {
                            setUiState(state.copy(ready = ready.copy(organization = updated)))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (workspaceFailure(ticket, snapshot, error)) break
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
    ) {
        requireCurrent(ticket, snapshot)
        val owner = checkNotNull(workspace)
        val store = checkNotNull(presentation)
        var organization = opened.organization
        val initial =
            readWorkspacePreparation(ticket, snapshot) {
                if (organization == null) {
                    val resolved = owner.organization()
                    currentCoroutineContext().ensureActive()
                    requireCurrent(ticket, snapshot)
                    val state = mutable.value
                    val memberships =
                        state.memberships.ifEmpty {
                            listOf(WorkspaceMembership(resolved.id, resolved.name, opened.role))
                        }
                    organization = resolved
                    setUiState(
                        state.copy(
                            memberships = memberships,
                            opening = opened.copy(organization = resolved),
                        ),
                    )
                }
                owner.preferences()
            } ?: return
        currentCoroutineContext().ensureActive()
        requireCurrent(ticket, snapshot)
        val resolvedOrganization = checkNotNull(organization)
        val authorized = { current(ticket, snapshot) }
        val onFailure: (Exception) -> Unit = { workspaceFailure(ticket, snapshot, it) }
        val realtime = opened.entries.realtime
        val updates =
            realtime.attach(
                owner,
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
                owner,
                initial,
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
                        resolvedOrganization,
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

    private suspend fun <T : Any> readWorkspacePreparation(
        ticket: Long,
        snapshot: AuthenticationState,
        read: suspend () -> T,
    ): T? =
        retryContinuousForegroundRead(
            canRead = { current(ticket, snapshot) },
            foreground = foreground,
            onFailure = { error, retryable ->
                if (!current(ticket, snapshot) || workspaceFailure(ticket, snapshot, error)) {
                    false
                } else {
                    setUiState(
                        mutable.value.copy(
                            stage = SessionStage.Unavailable,
                            working = retryable,
                            retrying = retryable,
                        ),
                    )
                    retryable
                }
            },
            read = {
                requireCurrent(ticket, snapshot)
                read()
            },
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
        if (active && signOutJob == null) {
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
        val stage =
            when {
                error is ApiFailure.Http && error.status == 401 -> SessionStage.Unavailable
                error is ApiFailure.Unauthenticated ||
                    error is ApiFailure.Http && error.status in setOf(403, 404) ->
                    SessionStage.AccessRemoved
                else -> return false
            }
        val identity = snapshot.session?.workspaceIdentity()
        identity?.let(::discardFirstInputsAndInstructions)
        if (stage == SessionStage.AccessRemoved) {
            val session = snapshot.session
            if (error is ApiFailure.Unauthenticated) {
                if (session == null) clearWorkspaceMemory()
                else evictUserWorkspaceMemory(session.userId)
                discardRevokedWorkspaceInputs(null)
            } else {
                identity?.let(::evictWorkspaceMemory)
                discardRevokedWorkspaceInputs(identity)
            }
        }
        retire(retainWorkspaceMemory = stage == SessionStage.Unavailable)
        publishSessionState(SessionUiState(generation, stage))
        return true
    }

    fun retry(expectedGeneration: Long) {
        if (!acceptsAction(expectedGeneration)) return
        val state = mutable.value
        if (state.signingOut || state.checkingWorkspace) return
        val snapshot = checkNotNull(observed)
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
        entrySelection = selection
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
                if (acceptsAction(expectedGeneration)) {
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
        prepareTarget: suspend () -> WorkspaceActionEffect,
    ) {
        if (previous.stage != SessionStage.ChooseWorkspace || previous.opening != null) return
        retire()
        val ticket = generation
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
        cancelExternalSwitches()
        mutableNotificationSwitchFailureId.value = null
        notificationTaps?.clear()
        if (previous.ready != null) appEntries?.clear() else appEntries?.clearOpenChat()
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
            runEntryWorkspaceAction(session, previous, SessionEntryFailure.Join, prepareJoin)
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
        cancelExternalSwitches()
        mutableNotificationSwitchFailureId.value = null
        notificationTaps?.clear()
        if (previous.ready != null) appEntries?.clear() else appEntries?.clearOpenChat()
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
            runEntryWorkspaceAction(session, previous, SessionEntryFailure.Create, prepareCreate)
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
        cancelExternalSwitches()
        mutableNotificationSwitchFailureId.value = null
        notificationTaps?.clear()
        if (previous.ready != null) appEntries?.clear() else appEntries?.clearOpenChat()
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
        entrySelection = selection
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
                    cancelExternalSwitches()
                    notificationTaps?.clear()
                    appEntries?.clear()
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
        mutableNotificationSwitchFailureId.value = null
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
        cancelExternalSwitches()
        cancelSignOut()
        retire()
    }
}

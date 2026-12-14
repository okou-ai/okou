package ai.okou.android.auth

import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.retryContinuousForegroundRead
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.BankingActionModel
import ai.okou.android.chat.BankingRecovery
import ai.okou.android.chat.BrowserActionRecovery
import ai.okou.android.chat.BrowserAuthorizationModel
import ai.okou.android.chat.BrowserSessionModel
import ai.okou.android.chat.BrowserUserActionModel
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.CodexResetModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ConnectorConversationModel
import ai.okou.android.chat.ConnectorPermissionInvalidation
import ai.okou.android.chat.ConversationConnectorAuthorization
import ai.okou.android.chat.ConversationHandoff
import ai.okou.android.chat.ConversationHandoffModel
import ai.okou.android.chat.ConversationWorkspaceRequest
import ai.okou.android.chat.ElicitationActionModel
import ai.okou.android.chat.ElicitationReceiptKey
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.MailDraftModel
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectExpansionStore
import ai.okou.android.chat.RemoteDeviceActionModel
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.SearchRecentChatsStore
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.connectorSlug
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.instructions.PersonalInstructionsModel
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberPreferencesCache
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.preferences.PreferenceChange
import ai.okou.android.push.AndroidNotificationReconciler
import ai.okou.android.push.AndroidPushRegistrar
import ai.okou.android.push.NotificationDestination
import ai.okou.android.push.NotificationTapInbox
import ai.okou.android.push.PushForegroundTracker
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.settings.WorkspaceSettingsCache
import ai.okou.android.settings.WorkspaceSettingsModel
import ai.okou.android.share.IncomingShareInbox
import ai.okou.android.workflows.WorkflowModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class SessionStage {
    Restoring,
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
    val chats: ChatListModel,
    val projectExpansion: ProjectExpansionModel,
    val composer: ChatComposerModel,
    val controls: RunControlsModel,
    val recovery: AssistantRecoveryModel,
    val entries: WorkspaceEntryModels,
    internal val namePresentation: WorkspaceNamePresentation,
    val forYou: ai.okou.android.foryou.ForYouModel? = null,
    val remoteDeviceActions: RemoteDeviceActionModel? = null,
    val connectorConversation: ConnectorConversationModel? = null,
    val browserAuthorizations: BrowserAuthorizationModel? = null,
    val codexResets: CodexResetModel? = null,
    val conversationHandoffs: ConversationHandoffModel? = null,
    val mailDrafts: MailDraftModel? = null,
    val browserSessions: BrowserSessionModel? = null,
    val bankingActions: BankingActionModel? = null,
    val browserUserActions: BrowserUserActionModel? = null,
    val elicitationActions: ElicitationActionModel? = null,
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

    val search
        get() = entries.search
}

class WorkspaceEntryModels
internal constructor(
    val artifacts: ArtifactCatalogModel,
    val chatArtifacts: ArtifactCatalogModel,
    val search: WorkspaceSearchModel,
    val workflows: WorkflowModel?,
    val connectors: ConnectorModel?,
    val settings: WorkspaceSettingsModel,
    val instructions: PersonalInstructionsModel,
) {
    internal val workflowDirectoryReadAnnouncements = workflows?.let { PaneReadAnnouncements() }
    internal val workflowDetailReadAnnouncements = workflows?.let { PaneReadAnnouncements() }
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
        val projectExpansion: ProjectExpansionModel,
        val draftComposer: ChatComposerModel,
        val forYou: ai.okou.android.foryou.ForYouModel?,
        val entries: WorkspaceEntryModels,
        internal val namePresentation: WorkspaceNamePresentation,
    ) : OpeningWorkspace

    data class Authorized(
        override val identity: WorkspaceIdentity,
        val role: String,
        val organization: Organization?,
        val chats: ChatListModel,
        val projectExpansion: ProjectExpansionModel,
        val composer: ChatComposerModel,
        val controls: RunControlsModel,
        val recovery: AssistantRecoveryModel,
        val entries: WorkspaceEntryModels,
        internal val namePresentation: WorkspaceNamePresentation,
        val forYou: ai.okou.android.foryou.ForYouModel?,
        val remoteDeviceActions: RemoteDeviceActionModel? = null,
        val connectorConversation: ConnectorConversationModel? = null,
        val browserAuthorizations: BrowserAuthorizationModel? = null,
        val codexResets: CodexResetModel? = null,
        val conversationHandoffs: ConversationHandoffModel? = null,
        val mailDrafts: MailDraftModel? = null,
        val browserSessions: BrowserSessionModel? = null,
        val bankingActions: BankingActionModel? = null,
        val browserUserActions: BrowserUserActionModel? = null,
        val elicitationActions: ElicitationActionModel? = null,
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

private fun WorkspaceInvitation.toMembership(id: String = workspaceId): WorkspaceMembership =
    WorkspaceMembership(id, workspaceName, role, uploadedImageUrl)

private class VerifiedWorkspaceAccess(val membership: MembershipAccess?)

private class ConversationActionRecovery(
    val identity: WorkspaceIdentity,
    val devices: List<RemoteDeviceActionModel.Entry>,
    val connectors: Map<String, ConnectorConversationModel.Entry>,
    val browserAuthorizations:
        Map<ConversationWorkspaceRequest.Browser, BrowserAuthorizationModel.Entry>,
    val codexResets: Map<ConversationWorkspaceRequest.Reset, CodexResetModel.Entry>,
    val conversationHandoffs: Map<ConversationHandoff, ConversationHandoffModel.Entry>,
    val mailWrites: Map<String, MailDraftModel.PendingWrite>,
    val bankingEntries: Map<String, BankingRecovery>,
    val browserUserActionEntries: Map<String, BrowserActionRecovery>,
    val elicitationRequests: Set<ElicitationReceiptKey>,
)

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
    updatesRequired: Flow<Boolean> = emptyFlow(),
    private val settingsCache: WorkspaceSettingsCache? = null,
    private val searchRecents: SearchRecentChatsStore? = null,
    private val incomingShares: IncomingShareInbox? = null,
    private val pushRegistrar: AndroidPushRegistrar? = null,
    private val pushForeground: PushForegroundTracker? = null,
    private val notificationTaps: NotificationTapInbox? = null,
    private val notificationReconciler: AndroidNotificationReconciler? = null,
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
    private var membershipLoad: Job? = null
    private var membershipsComplete = false
    private var workspace: WorkspaceSession? = null
    private var presentation: ViewModelStore? = null
    private var actionRecovery: ConversationActionRecovery? = null
    private var requiredUpdate = false
    private var entryActionPending = false
    private var entrySelection: EntrySelection? = null
    private var pendingCreatedWorkspace: Pair<Pair<String, String>, WorkspaceMembership>? = null
    private var workspaceCreationDeniedSession: Pair<String, String>? = null
    private var workspaceSwitchJob: Job? = null
    private var chooserRefreshJob: Job? = null
    private var notificationSwitchJob: Job? = null
    private var notificationSwitchId: String? = null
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
        viewModelScope.launch { authentication.state.collect { reconcile(it) } }
        viewModelScope.launch {
            updatesRequired.collect { required ->
                if (required && !requiredUpdate) enterRequiredUpdate()
            }
        }
        if (notificationTaps != null) {
            viewModelScope.launch {
                combine(notificationTaps.pending, mutable) { pending, state -> pending to state }
                    .collect { (pending, state) -> handleNotificationTap(pending, state) }
            }
        }
    }

    private fun retire(reauthorizing: Boolean = false, retainWorkspaceMemory: Boolean = true) {
        val state = mutable.value
        val ready = state.ready
        val opened = state.opening as? OpeningWorkspace.Authorized
        val cached = state.opening as? OpeningWorkspace.Cached
        val identity = ready?.identity ?: opened?.identity ?: cached?.identity
        if (reauthorizing) {
            val devices = ready?.remoteDeviceActions ?: opened?.remoteDeviceActions
            val connectors = ready?.connectorConversation ?: opened?.connectorConversation
            val browserAuthorizations =
                ready?.browserAuthorizations ?: opened?.browserAuthorizations
            val codexResets = ready?.codexResets ?: opened?.codexResets
            val conversationHandoffs = ready?.conversationHandoffs ?: opened?.conversationHandoffs
            val mailDrafts = ready?.mailDrafts ?: opened?.mailDrafts
            val bankingActions = ready?.bankingActions ?: opened?.bankingActions
            val browserUserActions = ready?.browserUserActions ?: opened?.browserUserActions
            val elicitationActions = ready?.elicitationActions ?: opened?.elicitationActions
            if (
                identity != null &&
                    (devices != null ||
                        connectors != null ||
                        browserAuthorizations != null ||
                        codexResets != null ||
                        conversationHandoffs != null ||
                        mailDrafts != null ||
                        bankingActions != null ||
                        browserUserActions != null ||
                        elicitationActions != null)
            ) {
                actionRecovery =
                    ConversationActionRecovery(
                        identity,
                        devices?.recoveryEntries().orEmpty(),
                        connectors?.recoveryEntries().orEmpty(),
                        browserAuthorizations?.recoveryEntries().orEmpty(),
                        codexResets?.recoveryEntries().orEmpty(),
                        conversationHandoffs?.recoveryEntries().orEmpty(),
                        mailDrafts?.recoverWrites().orEmpty(),
                        bankingActions?.recoverEntries().orEmpty(),
                        browserUserActions?.recoverEntries().orEmpty(),
                        elicitationActions?.recoverRequests().orEmpty(),
                    )
            }
        } else {
            actionRecovery = null
        }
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
        pushForeground?.clearWorkspace(this)
        entryActionPending = false
        entrySelection = null
        workspaceSwitchJob?.cancel()
        workspaceSwitchJob = null
        chooserRefreshJob?.cancel()
        chooserRefreshJob = null
        operation?.cancel()
        operation = null
        membershipLoad?.cancel()
        membershipLoad = null
        membershipsComplete = false
        val retiredWorkspace = workspace
        val retiredPresentation = presentation
        workspace = null
        presentation = null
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

    private fun cancelNotificationSwitch() {
        notificationSwitchJob?.cancel()
        notificationSwitchJob = null
        notificationSwitchId = null
    }

    internal fun dismissNotificationSwitchFailure(id: String) {
        mutableNotificationSwitchFailureId.compareAndSet(id, null)
    }

    private fun handleNotificationTap(pending: NotificationDestination?, state: SessionUiState) {
        val taps = notificationTaps ?: return
        if (pending == null) {
            cancelNotificationSwitch()
            return
        }
        if (notificationSwitchId != null && notificationSwitchId != pending.id) {
            cancelNotificationSwitch()
        }
        if (requiredUpdate || state.signingOut) return
        val snapshot = authentication.state.value
        if (!snapshot.initialized || snapshot.failed) return
        val session = snapshot.session
        if (session == null || (!snapshot.complete && !session.choosingWorkspace)) {
            if (session?.active == true) return
            cancelNotificationSwitch()
            taps.clearIfId(pending.id)
            return
        }
        if (session.userId != pending.userId) {
            cancelNotificationSwitch()
            taps.clearIfId(pending.id)
            return
        }
        if (state.stage == SessionStage.AccessRemoved) {
            cancelNotificationSwitch()
            taps.clearIfId(pending.id)
            return
        }
        if (state.stage == SessionStage.Restoring || state.stage == SessionStage.UpdateRequired) {
            return
        }
        if (state.stage == SessionStage.Unavailable && !state.working) {
            cancelNotificationSwitch()
            taps.clearIfId(pending.id)
            return
        }
        val activeWorkspaceId =
            state.ready?.identity?.workspaceId
                ?: state.opening?.identity?.workspaceId
                ?: entrySelection?.workspaceId
        if (activeWorkspaceId == pending.workspaceId) return
        if (notificationSwitchId == pending.id) {
            if (notificationSwitchJob?.isActive != true && taps.consume(pending.id) != null) {
                mutableNotificationSwitchFailureId.value = pending.id
            }
            return
        }
        if (workspaceSwitchJob?.isActive == true || state.workspaceSwitch?.failed == false) {
            workspaceSwitchJob?.cancel()
            workspaceSwitchJob = null
            if (mutable.value.workspaceSwitch != null) {
                setUiState(mutable.value.copy(workspaceSwitch = null))
            }
        }
        cancelNotificationSwitch()
        notificationSwitchId = pending.id
        notificationSwitchJob = viewModelScope.launch {
            fun reportFailure() {
                val current = authentication.state.value
                if (current.session.sameSignIn(session) && taps.consume(pending.id) != null) {
                    if (
                        !current.failed &&
                            (current.complete || current.session?.choosingWorkspace == true)
                    ) {
                        mutableNotificationSwitchFailureId.value = pending.id
                    }
                }
            }

            try {
                val knownMemberships = mutable.value.memberships
                val authorized =
                    knownMemberships.any { it.id == pending.workspaceId } ||
                        authentication.memberships(session).any { it.id == pending.workspaceId }
                currentCoroutineContext().ensureActive()
                val live = authentication.state.value
                if (!live.session.sameSignIn(session) || taps.pending.value?.id != pending.id)
                    return@launch
                if (!authorized) {
                    reportFailure()
                    return@launch
                }
                val liveSession = live.session ?: return@launch
                val needsSelect =
                    !live.complete ||
                        !liveSession.active ||
                        liveSession.workspaceId != pending.workspaceId
                if (needsSelect) {
                    authentication.selectWorkspace(liveSession, pending.workspaceId)
                }
                currentCoroutineContext().ensureActive()
                val updated = authentication.state.value
                if (!updated.session.sameSignIn(session) || taps.pending.value?.id != pending.id)
                    return@launch
                if (
                    !updated.failed &&
                        updated.complete &&
                        updated.session?.active == true &&
                        updated.session.workspaceId == pending.workspaceId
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
            } finally {
                if (notificationSwitchId == pending.id) notificationSwitchJob = null
            }
        }
    }

    private fun setUiState(state: SessionUiState) {
        mutable.value = state
        syncPushForeground(state)
    }

    private fun syncPushForeground(state: SessionUiState) {
        val tracker = pushForeground ?: return
        if (state.signingOut) {
            tracker.clearWorkspace(this)
            return
        }
        val authorized =
            state.ready?.let { it.identity to it.chats }
                ?: (state.opening as? OpeningWorkspace.Authorized)?.let { it.identity to it.chats }
        val cached = (state.opening as? OpeningWorkspace.Cached)?.identity
        val identity = authorized?.first ?: cached
        if (identity == null) {
            tracker.clearWorkspace(this)
            return
        }
        val suppressInForeground =
            state.stage == SessionStage.Ready ||
                (state.stage == SessionStage.LoadingWorkspace &&
                    (authorized != null || cached != null))
        tracker.setActiveWorkspace(
            owner = this,
            userId = identity.userId,
            workspaceId = identity.workspaceId,
            suppressInForeground = suppressInForeground,
            warmThread = authorized?.second?.warming?.let { it::warmThread },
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
        cancelNotificationSwitch()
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

    private fun reconcile(snapshot: AuthenticationState, force: Boolean = false) {
        if (requiredUpdate) return
        // SDK token refreshes do not replace a stable identity or its presentation owner.
        if (!force && observed == snapshot) return
        val session = snapshot.session
        val selection = entrySelection?.takeIf { it.matches(session) }
        val awaitingSelection = entrySelection != null && selection == null
        val activeIdentity = mutable.value.ready?.identity
        val preservingWorkspaceAction =
            workspaceSwitchJob?.isActive == true &&
                preservesActiveWorkspaceAccess(observed, snapshot, activeIdentity)
        if (
            !force &&
                (entryActionPending || awaitingSelection || preservingWorkspaceAction) &&
                observed?.copy(membershipAccess = snapshot.membershipAccess) == snapshot
        ) {
            // Keep the pending workspace action alive while Clerk publishes membership metadata.
            observed = snapshot
            return
        }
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
                    cancelNotificationSwitch()
                    mutableNotificationSwitchFailureId.value = null
                    if (session == null) notificationTaps?.clear()
                    else notificationTaps?.clearUnlessUser(session.userId)
                } else {
                    if (snapshot.failed || session?.active != true) cancelNotificationSwitch()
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
            pendingCreatedWorkspace = null
            workspaceCreationDeniedSession = null
        }
        retire(
            reauthorizing =
                snapshot.complete &&
                    !snapshot.failed &&
                    session?.workspaceId != null &&
                    session.active &&
                    session.sameSignIn(previousSession) &&
                    session.workspaceId == previousSession?.workspaceId,
            retainWorkspaceMemory = !resetWorkspaceMemory,
        )
        when {
            snapshot.failed ->
                publishSessionState(SessionUiState(generation, SessionStage.Unavailable))
            !snapshot.initialized -> publishSessionState(SessionUiState(generation))
            session == null -> {
                notificationTaps?.clear()
                publishSessionState(SessionUiState(generation, SessionStage.SignIn))
            }
            !snapshot.complete && !session.choosingWorkspace -> {
                if (!session.active) notificationTaps?.clear()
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

    private fun prepare(
        snapshot: AuthenticationState,
        checkingFrom: SessionUiState? = null,
        selection: EntrySelection? = null,
        verifiedAccess: VerifiedWorkspaceAccess? = null,
    ) {
        val session = checkNotNull(snapshot.session)
        val ticket = generation
        entrySelection = selection
        val initialIdentity = session.takeIf { snapshot.complete && it.active }?.workspaceIdentity()
        val cachedMembership = initialIdentity?.let {
            authentication.cachedWorkspaceMembership(session)
        }
        val draftComposer =
            initialIdentity
                ?.takeIf { checkingFrom == null && selection == null }
                ?.let { identity ->
                    val store = presentation ?: ViewModelStore().also { presentation = it }
                    store.workspaceModel("startup-draft") {
                        ChatComposerModel(
                            null,
                            composerJournal,
                            identity,
                            { current(ticket, snapshot) },
                            {},
                            {},
                        )
                    }
                }
        val namePresentation = presentation?.workspaceModel { WorkspaceNamePresentation() }
        publishSessionState(
            checkingFrom?.copy(checkingWorkspace = true)
                ?: SessionUiState(
                    ticket,
                    SessionStage.LoadingWorkspace,
                    memberships = listOfNotNull(cachedMembership),
                    working = true,
                    opening =
                        initialIdentity
                            ?.takeIf { selection == null }
                            ?.let {
                                OpeningWorkspace.CheckingAccess(it, draftComposer, namePresentation)
                            },
                ),
        )
        operation = viewModelScope.launch {
            val knownAccess = initialIdentity?.let { identity ->
                val memberships =
                    if (verifiedAccess == null) snapshot.membershipAccess.orEmpty()
                    else listOfNotNull(verifiedAccess.membership)
                memberships.firstOrNull {
                    it.workspaceId == identity.workspaceId && it.permissions != null
                }
            }
            val preparedIdentity = knownAccess?.let { access ->
                checkNotNull(initialIdentity).withAccess(access.role, access)
            }
            var preparation = preparedIdentity?.let { identity ->
                async { prepareChatList(identity) }
            }
            fun restorePreferences(identity: WorkspaceIdentity) = launch {
                val preferences = preferencesCache.load(identity) ?: return@launch
                val state = mutable.value
                if (
                    current(ticket, snapshot) &&
                        state.opening?.identity?.workspaceId == identity.workspaceId
                ) {
                    setUiState(state.copy(cachedPreferences = preferences))
                }
            }
            var preferencesRead =
                initialIdentity?.takeIf { mutable.value.opening != null }?.let(::restorePreferences)
            val forYouComposer = CompletableDeferred<ChatComposerModel>()
            try {
                val initialEntry = initialIdentity == null && checkingFrom == null
                val cached =
                    if (
                        verifiedAccess == null &&
                            preparedIdentity != null &&
                            checkingFrom == null &&
                            selection == null
                    ) {
                        val gate = CompletableDeferred<Unit>(currentCoroutineContext()[Job])
                        val owner = createWorkspaceSession(preparedIdentity, ticket, snapshot, gate)
                        val store = checkNotNull(presentation)
                        val chats = store.chatList(owner, preparedIdentity, ticket, snapshot, gate)
                        val cached =
                            OpeningWorkspace.Cached(
                                preparedIdentity,
                                chats,
                                store.workspaceModel {
                                    ProjectExpansionModel(projectExpansionStore, preparedIdentity)
                                },
                                checkNotNull(draftComposer),
                                store.forYou(owner, chats, forYouComposer, ticket, snapshot),
                                store.entryModels(
                                    owner,
                                    preparedIdentity,
                                    checkNotNull(knownAccess).role,
                                    chats,
                                    ticket,
                                    snapshot,
                                ),
                                checkNotNull(namePresentation),
                            )
                        cached.chats.restoreStartupCache(checkNotNull(preparation))
                        preparation = null
                        setUiState(mutable.value.copy(opening = cached))
                        try {
                            val verified =
                                readWorkspacePreparation(ticket, snapshot) {
                                    VerifiedWorkspaceAccess(authentication.refresh(session))
                                } ?: return@launch
                            requireCurrent(ticket, snapshot)
                            if (verified.membership != knownAccess) {
                                instructionsDrafts.forgetConfirmed(preparedIdentity)
                                retire(reauthorizing = true)
                                prepare(snapshot, verifiedAccess = verified)
                                return@launch
                            }
                            gate.complete(Unit)
                            cached
                        } finally {
                            if (!gate.isCompleted) gate.cancel()
                        }
                    } else null
                val refreshedAccess =
                    when {
                        cached != null -> knownAccess
                        verifiedAccess != null -> verifiedAccess.membership
                        initialEntry -> null
                        else -> authentication.refresh(session)
                    }
                requireCurrent(ticket, snapshot)
                val fastAccess = refreshedAccess?.takeIf {
                    it.workspaceId == initialIdentity?.workspaceId && it.permissions != null
                }
                val entryWorkspaces =
                    if (initialEntry) readEntryWorkspaces(ticket, snapshot, session) else null
                val memberships =
                    when {
                        entryWorkspaces != null -> entryWorkspaces.memberships
                        fastAccess == null -> authentication.memberships(session)
                        else -> listOfNotNull(cachedMembership)
                    }
                requireCurrent(ticket, snapshot)
                if (
                    checkingFrom != null &&
                        workspaceCreationDeniedSession == (session.userId to session.sessionId)
                ) {
                    workspaceCreationDeniedSession = null
                }
                membershipsComplete = fastAccess == null
                if (membershipsComplete) pruneNonMemberWorkspaces(session.userId, memberships)
                val membership = initialIdentity?.let { identity ->
                    memberships.firstOrNull { it.id == identity.workspaceId }
                }
                val role = fastAccess?.role ?: membership?.role
                if (initialIdentity == null || role == null) {
                    actionRecovery = null
                    initialIdentity?.let {
                        evictWorkspaceMemory(it)
                        composerJournal.discardFirstInputs(it)
                        instructionsDrafts.forgetWorkspace(it)
                    }
                    entrySelection = null
                    val invitations =
                        when {
                            entryWorkspaces != null -> entryWorkspaces.invitations
                            checkingFrom != null -> authentication.pendingInvitations(session)
                            else ->
                                try {
                                    authentication.pendingInvitations(session)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    if (error is ApiFailure.Unauthenticated) throw error
                                    emptyList()
                                }
                        }
                    requireCurrent(ticket, snapshot)
                    val canCreateWorkspace =
                        entryWorkspaces?.canCreateWorkspace ?: canCreateWorkspace(session)
                    if (initialEntry && invitations.isEmpty()) {
                        if (memberships.size == 1) {
                            autoSelectInitialWorkspace(
                                ticket,
                                session,
                                memberships,
                                canCreateWorkspace,
                            )
                            return@launch
                        }
                        if (memberships.isEmpty() && canCreateWorkspace) {
                            autoCreateInitialWorkspace(ticket, session)
                            return@launch
                        }
                    }
                    val entryFeedback =
                        mutable.value.entryFailure?.takeIf { it == SessionEntryFailure.SignOut }
                    publishSessionState(
                        SessionUiState(
                            generation,
                            SessionStage.ChooseWorkspace,
                            memberships = memberships,
                            invitations = invitations,
                            canCreateWorkspace = canCreateWorkspace,
                            entryFailure = selection?.failure ?: entryFeedback,
                            entryPageGeneration = checkingFrom?.entryPageGeneration ?: generation,
                        ),
                    )
                    return@launch
                }
                val identity = initialIdentity.withAccess(role, refreshedAccess)
                if (identity != preparedIdentity) {
                    preparation?.cancel()
                    preparation = async { prepareChatList(identity) }
                }
                val owner =
                    if (cached != null) checkNotNull(workspace)
                    else createWorkspaceSession(identity, ticket, snapshot)
                // Fresh selected permissions authorize the scoped list while metadata loads.
                val organization = if (fastAccess == null) owner.organization() else null
                currentCoroutineContext().ensureActive()
                requireCurrent(ticket, snapshot)
                val store = presentation ?: ViewModelStore()
                presentation = store
                val projectExpansion =
                    cached?.projectExpansion
                        ?: store.workspaceModel {
                            ProjectExpansionModel(projectExpansionStore, identity)
                        }
                val chats = cached?.chats ?: store.chatList(owner, identity, ticket, snapshot)
                val controls = store.workspaceModel {
                    RunControlsModel(
                        owner,
                        runControlOwners,
                        identity,
                        chats.history,
                        { current(ticket, snapshot) },
                        { workspaceFailure(ticket, snapshot, it) },
                        dispatcher,
                    )
                }
                val recovery = store.workspaceModel {
                    AssistantRecoveryModel(
                        owner,
                        chats.history,
                        controls,
                        { current(ticket, snapshot) },
                        { workspaceFailure(ticket, snapshot, it) },
                        dispatcher,
                        retryWhenActive = foreground,
                        modelSaving = { threadId ->
                            chats.uiState.value.conversationModelEdits[threadId]?.pending?.any {
                                it.isModelSwitch
                            } == true
                        },
                    )
                }
                val composer = store.workspaceModel {
                    ChatComposerModel(
                        owner,
                        composerJournal,
                        identity,
                        { current(ticket, snapshot) },
                        { workspaceFailure(ticket, snapshot, it) },
                        chats::refreshAfterSend,
                        recovery,
                        chats.history,
                        chats,
                        onMessageAccepted = { mutableMessageAccepted.tryEmit(Unit) },
                        projectExpansion = projectExpansion,
                    )
                }
                val forYou =
                    cached?.forYou ?: store.forYou(owner, chats, forYouComposer, ticket, snapshot)
                val recoveredActions = actionRecovery?.takeIf { it.identity == identity }
                actionRecovery = null
                val remoteDeviceActions =
                    owner.remoteDevices?.let { service ->
                        store.workspaceModel {
                            RemoteDeviceActionModel(
                                service,
                                owner,
                                chats.remoteDeviceChanges,
                                onContinuationAccepted = chats::refreshAfterSend,
                                onSessionFailure = { error ->
                                    workspaceFailure(ticket, snapshot, error)
                                },
                                recoveredEntries = recoveredActions?.devices.orEmpty(),
                                history = chats.history.uiState,
                            )
                        }
                    }
                val entries =
                    cached?.entries
                        ?: store.entryModels(owner, identity, role, chats, ticket, snapshot)
                val featureSwitches = store.workspaceFeatureSwitches(owner, ticket, snapshot)
                val conversationConnectorAuthorization =
                    owner.connectors?.let { service ->
                        ConversationConnectorAuthorization(
                            store.workspaceModel("conversation-connector-authorization") {
                                ConnectorModel(
                                    service,
                                    authorized = { current(ticket, snapshot) },
                                    onAccountChanged = { slug, connectionId ->
                                        entries.connectors?.invalidateExternalChange(
                                            slug,
                                            connectionId,
                                        )
                                    },
                                    sessionFailure = { workspaceFailure(ticket, snapshot, it) },
                                )
                            },
                        )
                    }
                val connectorConversation =
                    owner.connectors?.let { service ->
                        store.workspaceModel {
                            ConnectorConversationModel(
                                service,
                                owner,
                                checkNotNull(conversationConnectorAuthorization),
                                chats::refreshAfterSend,
                                { workspaceFailure(ticket, snapshot, it) },
                                recoveredEntries = recoveredActions?.connectors.orEmpty(),
                                invalidations = chats.actionCardInvalidations,
                                history = chats.history.uiState,
                                permissionInvalidations = chats.connectorPermissionInvalidations,
                                onPermissionsChanged = { cardId ->
                                    chats.notifyConnectorPermissionsChanged(
                                        ConnectorPermissionInvalidation.CardApplied(cardId),
                                    )
                                },
                                onConnectorChanged = { slug, connectionId ->
                                    entries.connectors?.invalidateExternalChange(slug, connectionId)
                                },
                            )
                        }
                    }
                val browserAuthorizations =
                    owner.conversationActions?.let { service ->
                        store.workspaceModel {
                            BrowserAuthorizationModel(
                                service,
                                owner,
                                chats::refreshAfterSend,
                                { workspaceFailure(ticket, snapshot, it) },
                                recovered = recoveredActions?.browserAuthorizations.orEmpty(),
                                invalidations = chats.actionCardInvalidations,
                                history = chats.history.uiState,
                            )
                        }
                    }
                val codexResets =
                    owner.conversationActions?.let { service ->
                        store.workspaceModel {
                            CodexResetModel(
                                service,
                                { workspaceFailure(ticket, snapshot, it) },
                                recovered = recoveredActions?.codexResets.orEmpty(),
                                invalidations = chats.modelInvalidations,
                            )
                        }
                    }
                val conversationHandoffs =
                    owner.conversationActions?.let { service ->
                        store.workspaceModel {
                            ConversationHandoffModel(
                                service::handoff,
                                owner,
                                chats::refreshAfterSend,
                                { workspaceFailure(ticket, snapshot, it) },
                                onPlanChanged = {
                                    recovery.refresh()
                                    entries.settings.defaultModel.evictCatalogOptions()
                                    entries.settings.defaultModel.foreground(foreground.value)
                                },
                                recovered = recoveredActions?.conversationHandoffs.orEmpty(),
                                invalidations = chats.actionCardInvalidations,
                                history = chats.history.uiState,
                            )
                        }
                    }
                val mailDrafts =
                    owner.mailDrafts?.let { service ->
                        val mailConnectors = owner.connectors
                        store.workspaceModel {
                            MailDraftModel(
                                service,
                                featureSwitches = featureSwitches,
                                onSessionFailure = { workspaceFailure(ticket, snapshot, it) },
                                overlayAuthorization = conversationConnectorAuthorization,
                                providerMark = {
                                    mailConnectors?.detail(it.connectorSlug)?.entry?.icon
                                },
                                changes = chats.mailDraftInvalidations,
                                recoveredWrites = recoveredActions?.mailWrites.orEmpty(),
                            )
                        }
                    }
                val bankingActions =
                    owner.bankingActions?.let { service ->
                        store.workspaceModel {
                            BankingActionModel(
                                service,
                                owner,
                                chats.bankingInvalidations,
                                chats::refreshAfterSend,
                                { workspaceFailure(ticket, snapshot, it) },
                                Clock.System,
                                recoveredActions?.bankingEntries.orEmpty(),
                                history = chats.history.uiState,
                            )
                        }
                    }
                val browserSessions =
                    owner.browserSessions?.let { service ->
                        store.workspaceModel {
                            BrowserSessionModel(
                                service,
                                chats.browserInvalidations,
                                { workspaceFailure(ticket, snapshot, it) },
                                owner.artifacts.images,
                            )
                        }
                    }
                val browserUserActions =
                    owner.browserUserActions?.let { service ->
                        store.workspaceModel {
                            BrowserUserActionModel(
                                service,
                                owner,
                                chats.browserInvalidations,
                                chats::refreshAfterSend,
                                { workspaceFailure(ticket, snapshot, it) },
                                recoveredActions?.browserUserActionEntries.orEmpty(),
                                history = chats.history.uiState,
                            )
                        }
                    }
                val elicitationActions = store.workspaceModel {
                    ElicitationActionModel(
                        owner,
                        featureSwitches,
                        chats.history.uiState,
                        chats::refreshAfterSend,
                        { workspaceFailure(ticket, snapshot, it) },
                        chats.elicitationInvalidations,
                        recoveredActions?.elicitationRequests.orEmpty(),
                    )
                }
                val opened =
                    OpeningWorkspace.Authorized(
                        identity,
                        role,
                        organization,
                        chats,
                        projectExpansion,
                        composer,
                        controls,
                        recovery,
                        entries,
                        store.workspaceModel { WorkspaceNamePresentation() },
                        forYou,
                        remoteDeviceActions,
                        connectorConversation,
                        browserAuthorizations,
                        codexResets,
                        conversationHandoffs,
                        mailDrafts,
                        browserSessions,
                        bankingActions,
                        browserUserActions,
                        elicitationActions,
                    )
                entrySelection = null
                setUiState(
                    mutable.value.copy(
                        stage = SessionStage.LoadingWorkspace,
                        working = true,
                        memberships = memberships,
                        canCreateWorkspace = canCreateWorkspace(session),
                        opening = opened,
                        checkingWorkspace = false,
                        entryFailure = null,
                    ),
                )
                forYouComposer.complete(composer)
                preferencesRead = preferencesRead ?: restorePreferences(identity)
                preparation?.let(chats::restoreStartupCache)
                // The list owns restoration after handoff, including during bootstrap retries.
                preparation = null
                chats.refresh()
                loadRemainingMemberships(ticket, snapshot)
                finishPreparation(ticket, snapshot, opened)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!current(ticket, snapshot) || workspaceFailure(ticket, snapshot, error))
                    return@launch
                if (checkingFrom != null && mutable.value.checkingWorkspace) {
                    retire()
                    publishSessionState(
                        checkingFrom.copy(
                            generation = generation,
                            entryFailure = SessionEntryFailure.Check,
                        ),
                    )
                } else {
                    val pendingSelection = entrySelection
                    if (pendingSelection != null) {
                        restoreEntryPicker(pendingSelection.picker, pendingSelection.failure)
                        return@launch
                    }
                    val state = mutable.value
                    retire(reauthorizing = initialIdentity != null)
                    publishSessionState(
                        SessionUiState(
                            generation,
                            SessionStage.Unavailable,
                            cachedPreferences = state.cachedPreferences,
                            opening = initialIdentity?.let { OpeningWorkspace.CheckingAccess(it) },
                            entryFailure =
                                state.entryFailure?.takeIf {
                                    it == SessionEntryFailure.SignOut
                                },
                            entryReadFailed = initialIdentity == null,
                        ),
                    )
                }
            } finally {
                forYouComposer.cancel()
                preferencesRead?.cancel()
                preparation?.cancel()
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
        return factory
            .create(
                identity,
                object : WorkspaceTokenProvider {
                    private val renewal = Mutex()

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

    private fun ViewModelStore.chatList(
        owner: WorkspaceSession,
        identity: WorkspaceIdentity,
        ticket: Long,
        snapshot: AuthenticationState,
        verification: CompletableDeferred<Unit>? = null,
    ) = workspaceModel {
        ChatListModel(
            owner,
            chatCache,
            identity,
            authorized = { current(ticket, snapshot) },
            onFailure = { error -> workspaceFailure(ticket, snapshot, error) },
            dispatcher = dispatcher,
            realtime = owner,
            initialFilter =
                workspaceFilters[identity.userId to identity.workspaceId] ?: ChatListFilter.Inbox,
            remoteAccessVerified = {
                verification == null || (verification.isCompleted && !verification.isCancelled)
            },
            initiallyInForeground = foreground.value,
            shareService = owner.conversationSharing,
            runUsageService = owner.conversationRunUsage,
            onNotificationsMayBeRead =
                notificationReconciler?.let { reconciler ->
                    { debounceMillis -> reconciler.requestReconcile(debounceMillis) }
                },
        )
    }

    private fun ViewModelStore.forYou(
        owner: WorkspaceSession,
        chats: ChatListModel,
        composer: Deferred<ChatComposerModel>,
        ticket: Long,
        snapshot: AuthenticationState,
    ) =
        owner.forYou?.let { service ->
            workspaceModel {
                ai.okou.android.foryou.ForYouModel(
                    service,
                    chats,
                    composer,
                    { current(ticket, snapshot) },
                    { workspaceFailure(ticket, snapshot, it) },
                )
            }
        }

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
                        ),
                    )
                }
                true
            },
            read = {
                requireCurrent(ticket, snapshot)
                authentication.refresh(session)
                requireCurrent(ticket, snapshot)
                val memberships = authentication.memberships(session)
                requireCurrent(ticket, snapshot)
                val invitations = authentication.pendingInvitations(session)
                requireCurrent(ticket, snapshot)
                EntryWorkspaces(
                    memberships = memberships,
                    invitations = invitations,
                    canCreateWorkspace = canCreateWorkspace(session),
                )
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
        val selection = EntrySelection(session, target.id, picker, SessionEntryFailure.Selection)
        entrySelection = selection
        entryActionPending = true
        try {
            authentication.selectWorkspace(session, target.id)
            currentCoroutineContext().ensureActive()
            val confirmed = authentication.state.value
            if (generation == ticket && selection.matches(confirmed.session)) {
                reconcile(confirmed, force = true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (settleEntryAction(ticket)) {
                restoreEntryPicker(picker, SessionEntryFailure.Selection)
            }
        }
    }

    private suspend fun autoCreateInitialWorkspace(ticket: Long, session: NativeSession) {
        val sessionKey = session.userId to session.sessionId
        val existingCreated = pendingCreatedWorkspace?.takeIf { it.first == sessionKey }?.second
        entryActionPending = true
        var createdMembership: WorkspaceMembership? = existingCreated
        try {
            val targetWorkspaceId =
                if (existingCreated != null) {
                    existingCreated.id
                } else {
                    try {
                        val created =
                            authentication.createWorkspace(
                                session,
                                defaultWorkspaceName(),
                                deterministicSlug = true,
                            )
                        createdMembership = created
                        pendingCreatedWorkspace = sessionKey to created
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
                                if (!settleEntryAction(ticket)) return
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
                                pendingCreatedWorkspace = sessionKey to fallback
                                fallback.id
                            }
                        }
                    }
                }
            currentCoroutineContext().ensureActive()
            val liveSession =
                authentication.state.value.session?.takeIf { it.sameSignIn(session) } ?: return
            if (generation != ticket) return
            val canCreate = canCreateWorkspace(liveSession)
            val picker =
                SessionUiState(
                    ticket,
                    SessionStage.ChooseWorkspace,
                    memberships = listOfNotNull(createdMembership),
                    canCreateWorkspace = canCreate,
                    entryPageGeneration = ticket,
                )
            val selection =
                EntrySelection(liveSession, targetWorkspaceId, picker, SessionEntryFailure.Create)
            entrySelection = selection
            authentication.selectWorkspace(liveSession, targetWorkspaceId)
            currentCoroutineContext().ensureActive()
            val confirmed = authentication.state.value
            if (generation == ticket && selection.matches(confirmed.session)) {
                reconcile(confirmed, force = true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (settleEntryAction(ticket)) {
                if (error is WorkspaceCreationForbiddenException) {
                    workspaceCreationDeniedSession = sessionKey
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
                    val canCreate = liveSession?.let(::canCreateWorkspace) ?: true
                    restoreEntryPicker(
                        SessionUiState(
                            ticket,
                            SessionStage.ChooseWorkspace,
                            memberships = listOfNotNull(createdMembership),
                            canCreateWorkspace = canCreate,
                            entryPageGeneration = ticket,
                        ),
                        SessionEntryFailure.Create,
                    )
                }
            }
        }
    }

    private suspend fun prepareChatList(identity: WorkspaceIdentity) =
        try {
            chatCache.prepareChatList(identity, dispatcher)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The authorized cache read owns reporting and recovery.
            null
        }

    private fun NativeSession.workspaceIdentity() = workspaceId?.let {
        WorkspaceIdentity(apiOrigin, userId, sessionId, it)
    }

    private fun WorkspaceIdentity.withAccess(role: String, access: MembershipAccess?) =
        copy(
            authorizationScope =
                scopeHash(
                    listOf(role) +
                        access
                            ?.let {
                                listOf(
                                    it.role,
                                    if (it.permissions == null) "unknown" else "known",
                                ) + it.permissions.orEmpty().sorted()
                            }
                            .orEmpty(),
                ),
        )

    private fun loadRemainingMemberships(ticket: Long, snapshot: AuthenticationState) {
        if (
            membershipsComplete ||
                membershipLoad?.isActive == true ||
                chooserRefreshJob?.isActive == true ||
                mutable.value.workspaceSwitch?.failed == false
        ) {
            return
        }
        val session = checkNotNull(snapshot.session)
        membershipLoad = viewModelScope.launch {
            val memberships =
                try {
                    authentication.memberships(session)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    workspaceFailure(ticket, snapshot, error)
                    return@launch
                }
            requireCurrent(ticket, snapshot)
            membershipsComplete = true
            pruneNonMemberWorkspaces(session.userId, memberships)
            val canCreate = canCreateWorkspace(session)
            if (memberships.none { it.id == session.workspaceId }) {
                val invitations =
                    try {
                        authentication.pendingInvitations(session)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (workspaceFailure(ticket, snapshot, error)) return@launch
                        mutable.value.invitations
                    }
                requireCurrent(ticket, snapshot)
                session.workspaceIdentity()?.let {
                    composerJournal.discardFirstInputs(it)
                    instructionsDrafts.forgetWorkspace(it)
                }
                retire(retainWorkspaceMemory = false)
                publishSessionState(
                    SessionUiState(
                        generation,
                        SessionStage.ChooseWorkspace,
                        memberships = memberships,
                        invitations = invitations,
                        canCreateWorkspace = canCreate,
                    ),
                )
            } else if (mutable.value.workspaceSwitch?.failed != false) {
                setUiState(
                    mutable.value.copy(
                        memberships = memberships,
                        canCreateWorkspace = canCreate,
                    ),
                )
            }
        }
    }

    private fun ViewModelStore.workspaceFeatureSwitches(
        owner: WorkspaceSession,
        ticket: Long,
        snapshot: AuthenticationState,
    ): WorkspaceFeatureSwitches = workspaceModel {
        WorkspaceFeatureSwitches(
            readEnabled = { owner.featureSwitches().enabled.toSet() },
            authorized = { current(ticket, snapshot) },
        )
    }

    private fun ViewModelStore.entryModels(
        owner: WorkspaceSession,
        identity: WorkspaceIdentity,
        role: String,
        chats: ChatListModel,
        ticket: Long,
        snapshot: AuthenticationState,
    ): WorkspaceEntryModels {
        var clearWorkspaceArtifacts: () -> Unit = {}
        val chatArtifacts =
            workspaceModel("chat-artifacts") {
                ArtifactCatalogModel(
                    owner.artifacts,
                    cache = chats.cache,
                    catalogChanges = chats.artifactCatalogChanges,
                    unavailableChat =
                        chats.history.uiState
                            .map { history ->
                                if (history.phase == HistoryPhase.Missing) history.thread?.id
                                else null
                            }
                            .distinctUntilChanged(),
                    onCatalogDenied = { clearWorkspaceArtifacts() },
                ) {
                    workspaceFailure(ticket, snapshot, it)
                }
            }
        val artifacts = workspaceModel {
            ArtifactCatalogModel(
                owner.artifacts,
                onCatalogDenied = chatArtifacts::evictDeniedCatalogs,
                sharedInlineImages = chatArtifacts.inlineImages,
                sharedLinkEditors = chatArtifacts.linkEditors,
            ) {
                workspaceFailure(ticket, snapshot, it)
            }
        }
        clearWorkspaceArtifacts = artifacts::evictDeniedCatalogs
        val instructions = workspaceModel {
            PersonalInstructionsModel(
                owner,
                instructionsDrafts,
                identity,
                { current(ticket, snapshot) },
                { workspaceFailure(ticket, snapshot, it) },
            )
        }
        val featureSwitches = workspaceFeatureSwitches(owner, ticket, snapshot)
        val settings = workspaceModel {
            WorkspaceSettingsModel(
                    owner,
                    identity,
                    defaultModelStore,
                    role == "org:admin",
                    {
                        authentication.memberships(checkNotNull(snapshot.session)).any {
                            it.id == identity.workspaceId && it.role == "org:admin"
                        }
                    },
                    { current(ticket, snapshot) },
                    { workspaceFailure(ticket, snapshot, it) },
                    cache = settingsCache,
                    onFeedSourcesChanged = chats::invalidateForYou,
                    workspaceFeatureSwitches = featureSwitches,
                )
                .also { it.defaultModel.foreground(foreground.value) }
        }
        val workflows =
            owner.workflowService?.let { service ->
                workspaceModel {
                    WorkflowModel(
                        service,
                        authorized = { current(ticket, snapshot) },
                        onFailure = { workspaceFailure(ticket, snapshot, it) },
                    )
                }
            }
        val connectors =
            owner.connectors?.let { service ->
                workspaceModel {
                    ConnectorModel(
                        service,
                        authorized = { current(ticket, snapshot) },
                        permissionInvalidations = chats.connectorPermissionInvalidations,
                        onPermissionsSaved = {
                            chats.notifyConnectorPermissionsChanged(
                                ConnectorPermissionInvalidation.EditorSaved,
                            )
                        },
                        sessionFailure = { error -> workspaceFailure(ticket, snapshot, error) },
                    )
                }
            }
        val search = workspaceModel {
            WorkspaceSearchModel(
                owner,
                identity,
                searchRecents,
                { current(ticket, snapshot) },
                { workspaceFailure(ticket, snapshot, it) },
            )
        }
        return WorkspaceEntryModels(
            artifacts,
            chatArtifacts,
            search,
            workflows,
            connectors,
            settings,
            instructions,
        )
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
        val preferences = store.workspaceModel {
            MemberPreferencesModel(
                    initial,
                    owner,
                    authorized = { current(ticket, snapshot) },
                    onFailure = { error -> workspaceFailure(ticket, snapshot, error) },
                    initialPending =
                        pendingPreferences[opened.identity.userId to opened.identity.workspaceId],
                )
                .also { it.foreground(foreground.value) }
        }
        pendingCreatedWorkspace = null
        setUiState(
            mutable.value.copy(
                stage = SessionStage.Ready,
                ready =
                    ReadyWorkspace(
                        opened.identity,
                        resolvedOrganization,
                        preferences,
                        opened.chats,
                        opened.projectExpansion,
                        opened.composer,
                        opened.controls,
                        opened.recovery,
                        opened.entries,
                        namePresentation = opened.namePresentation,
                        forYou = opened.forYou,
                        remoteDeviceActions = opened.remoteDeviceActions,
                        connectorConversation = opened.connectorConversation,
                        browserAuthorizations = opened.browserAuthorizations,
                        codexResets = opened.codexResets,
                        conversationHandoffs = opened.conversationHandoffs,
                        mailDrafts = opened.mailDrafts,
                        browserSessions = opened.browserSessions,
                        bankingActions = opened.bankingActions,
                        browserUserActions = opened.browserUserActions,
                        elicitationActions = opened.elicitationActions,
                    ),
                working = false,
                cachedPreferences = null,
                opening = null,
            ),
        )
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

    private fun preservesActiveWorkspaceAccess(
        previous: AuthenticationState?,
        current: AuthenticationState,
        activeIdentity: WorkspaceIdentity?,
    ): Boolean {
        val activeId = current.session?.workspaceId ?: return false
        if (previous?.session?.workspaceId != activeId) return false
        val previousMemberships = previous.membershipAccess
        val currentMemberships = current.membershipAccess
        if (previousMemberships == null && currentMemberships == null) return true
        if (currentMemberships == null) return false
        val currentAccess =
            currentMemberships.firstOrNull { it.workspaceId == activeId } ?: return false
        if (previousMemberships == null) {
            return activeIdentity != null &&
                activeIdentity.withAccess(currentAccess.role, currentAccess) == activeIdentity
        }
        val previousAccess = previousMemberships.firstOrNull { it.workspaceId == activeId }
        return previousAccess == currentAccess
    }

    private fun absorbPreservedMembershipUpdate(expectedGeneration: Long) {
        if (expectedGeneration != generation) return
        val live = authentication.state.value
        if (
            observed?.copy(membershipAccess = live.membershipAccess) == live &&
                preservesActiveWorkspaceAccess(observed, live, mutable.value.ready?.identity)
        ) {
            observed = live
        }
    }

    private fun canCreateWorkspace(session: NativeSession): Boolean =
        workspaceCreationDeniedSession != (session.userId to session.sessionId) &&
            authentication.canCreateWorkspace(session)

    private fun settleEntryAction(ticket: Long): Boolean {
        if (generation == ticket) {
            reconcile(authentication.state.value)
            if (generation == ticket) entryActionPending = false
        }
        return acceptsAction(ticket)
    }

    private fun current(ticket: Long, snapshot: AuthenticationState): Boolean {
        if (ticket != generation || !snapshot.initialized || snapshot.failed) return false
        if (!snapshot.complete && snapshot.session?.choosingWorkspace != true) return false
        val live = authentication.state.value
        if (live == snapshot) return true
        return live == observed &&
            snapshot.copy(membershipAccess = live.membershipAccess) == live &&
            preservesActiveWorkspaceAccess(snapshot, live, mutable.value.ready?.identity)
    }

    private fun requireCurrent(ticket: Long, snapshot: AuthenticationState) {
        if (!current(ticket, snapshot)) throw CancellationException("Workspace owner retired")
    }

    private fun acceptsAction(expectedGeneration: Long): Boolean =
        expectedGeneration == generation && authentication.state.value == observed

    fun isPresentationCurrent(expectedGeneration: Long): Boolean = acceptsAction(expectedGeneration)

    fun foregroundChanged(active: Boolean) {
        val returning = active && !foreground.value
        foreground.value = active
        pushForeground?.setForeground(this, active)
        if (active && signOutJob == null) {
            pushRegistrar?.onForeground()
            notificationReconciler?.requestReconcile(0L)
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
            return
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
        if (state.ready != null) observed?.let { loadRemainingMemberships(state.generation, it) }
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
        snapshot.session?.workspaceIdentity()?.let {
            composerJournal.discardFirstInputs(it)
            instructionsDrafts.forgetWorkspace(it)
        }
        if (stage == SessionStage.AccessRemoved) {
            val session = snapshot.session
            if (error is ApiFailure.Unauthenticated) {
                if (session == null) clearWorkspaceMemory()
                else evictUserWorkspaceMemory(session.userId)
            } else {
                session?.workspaceIdentity()?.let(::evictWorkspaceMemory)
            }
            incomingShares?.clear()
            cancelNotificationSwitch()
            mutableNotificationSwitchFailureId.value = null
            notificationTaps?.clear()
        }
        val reauthorizing = stage == SessionStage.Unavailable
        retire(reauthorizing = reauthorizing, retainWorkspaceMemory = reauthorizing)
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
            operation = viewModelScope.launch {
                finishPreparation(expectedGeneration, snapshot, opened)
            }
            return
        }
        authentication.initialize()
        reconcile(authentication.state.value, force = true)
    }

    fun refreshWorkspaceChooser(expectedGeneration: Long) {
        if (!acceptsAction(expectedGeneration)) return
        val state = mutable.value
        if (state.signingOut || state.ready == null || state.workspaceSwitch?.failed == false) {
            return
        }
        val snapshot = observed ?: return
        val session = snapshot.session ?: return
        if (chooserRefreshJob?.isActive == true) return
        membershipLoad?.cancel()
        membershipLoad = null
        chooserRefreshJob = viewModelScope.launch {
            val memberships =
                try {
                    authentication.memberships(session)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    workspaceFailure(expectedGeneration, snapshot, error)
                    return@launch
                }
            requireCurrent(expectedGeneration, snapshot)
            membershipsComplete = true
            pruneNonMemberWorkspaces(session.userId, memberships)
            val canCreate = canCreateWorkspace(session)
            val invitations =
                try {
                    authentication.pendingInvitations(session)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (workspaceFailure(expectedGeneration, snapshot, error)) return@launch
                    mutable.value.invitations
                }
            requireCurrent(expectedGeneration, snapshot)
            if (memberships.none { it.id == session.workspaceId }) {
                session.workspaceIdentity()?.let {
                    composerJournal.discardFirstInputs(it)
                    instructionsDrafts.forgetWorkspace(it)
                }
                retire(retainWorkspaceMemory = false)
                publishSessionState(
                    SessionUiState(
                        generation,
                        SessionStage.ChooseWorkspace,
                        memberships = memberships,
                        invitations = invitations,
                        canCreateWorkspace = canCreate,
                    ),
                )
            } else if (mutable.value.workspaceSwitch?.failed != false) {
                setUiState(
                    mutable.value.copy(
                        memberships = memberships,
                        invitations = invitations,
                        canCreateWorkspace = canCreate,
                    ),
                )
            }
        }
    }

    fun acceptInvitation(invitationId: String, expectedGeneration: Long) {
        if (!acceptsAction(expectedGeneration)) return
        val snapshot = authentication.state.value
        val session = snapshot.session ?: return
        val previous = mutable.value
        val invitation = previous.invitations.firstOrNull { it.id == invitationId } ?: return
        if (previous.signingOut || previous.working || previous.checkingWorkspace) return
        cancelNotificationSwitch()
        mutableNotificationSwitchFailureId.value = null
        notificationTaps?.clear()
        val targetKey = invitationTargetKey(invitationId)
        if (previous.ready != null) {
            if (previous.workspaceSwitch?.failed == false) return
            chooserRefreshJob?.cancel()
            chooserRefreshJob = null
            membershipLoad?.cancel()
            membershipLoad = null
            setUiState(
                previous.copy(
                    workspaceSwitch =
                        WorkspaceSwitch(
                            targetKey,
                            kind = WorkspaceSwitchKind.Join,
                            workspaceId = invitation.workspaceId,
                        ),
                ),
            )
            workspaceSwitchJob = viewModelScope.launch {
                var joinedWorkspaceId: String? = null
                try {
                    val workspaceId = authentication.acceptInvitation(session, invitationId)
                    joinedWorkspaceId = workspaceId
                    currentCoroutineContext().ensureActive()
                    val liveSession =
                        authentication.state.value.session?.takeIf { it.sameSignIn(session) }
                            ?: return@launch
                    authentication.selectWorkspace(liveSession, workspaceId)
                    currentCoroutineContext().ensureActive()
                    reconcile(authentication.state.value)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    absorbPreservedMembershipUpdate(expectedGeneration)
                    if (acceptsAction(expectedGeneration)) {
                        val current = mutable.value
                        val updatedMemberships =
                            if (
                                joinedWorkspaceId != null &&
                                    current.memberships.none { it.id == joinedWorkspaceId }
                            ) {
                                current.memberships + invitation.toMembership(joinedWorkspaceId)
                            } else current.memberships
                        val updatedInvitations =
                            if (joinedWorkspaceId != null) {
                                current.invitations.filterNot { it.id == invitationId }
                            } else current.invitations
                        setUiState(
                            current.copy(
                                memberships = updatedMemberships,
                                invitations = updatedInvitations,
                                workspaceSwitch =
                                    WorkspaceSwitch(
                                        targetKey,
                                        failed = true,
                                        kind = WorkspaceSwitchKind.Join,
                                        workspaceId = joinedWorkspaceId ?: invitation.workspaceId,
                                    ),
                            ),
                        )
                    }
                }
            }
            return
        }
        if (previous.stage != SessionStage.ChooseWorkspace || previous.opening != null) return
        retire()
        val ticket = generation
        entryActionPending = true
        setUiState(SessionUiState(generation, SessionStage.LoadingWorkspace, working = true))
        operation = viewModelScope.launch {
            var joinedWorkspaceId: String? = null
            var selection: EntrySelection? = null
            fun pickerAfterAttempt(): SessionUiState {
                val id = joinedWorkspaceId ?: return previous
                val updatedMemberships =
                    if (previous.memberships.any { it.id == id }) previous.memberships
                    else previous.memberships + invitation.toMembership(id)
                return previous.copy(
                    memberships = updatedMemberships,
                    invitations = previous.invitations.filterNot { it.id == invitationId },
                )
            }
            try {
                val workspaceId = authentication.acceptInvitation(session, invitationId)
                joinedWorkspaceId = workspaceId
                currentCoroutineContext().ensureActive()
                val liveSession =
                    authentication.state.value.session?.takeIf { it.sameSignIn(session) }
                        ?: return@launch
                if (generation != ticket) return@launch
                val activeSelection =
                    EntrySelection(
                        liveSession,
                        workspaceId,
                        pickerAfterAttempt(),
                        SessionEntryFailure.Join,
                    )
                selection = activeSelection
                entrySelection = activeSelection
                authentication.selectWorkspace(liveSession, workspaceId)
                currentCoroutineContext().ensureActive()
                val confirmed = authentication.state.value
                if (generation == ticket && activeSelection.matches(confirmed.session)) {
                    reconcile(confirmed, force = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (settleEntryAction(ticket)) {
                    restoreEntryPicker(
                        selection?.picker ?: pickerAfterAttempt(),
                        SessionEntryFailure.Join,
                    )
                }
            }
        }
    }

    fun createWorkspace(expectedGeneration: Long) {
        if (!acceptsAction(expectedGeneration)) return
        val snapshot = authentication.state.value
        val session = snapshot.session ?: return
        val previous = mutable.value
        if (
            previous.signingOut ||
                previous.working ||
                previous.checkingWorkspace ||
                !previous.canCreateWorkspace
        ) {
            return
        }
        cancelNotificationSwitch()
        mutableNotificationSwitchFailureId.value = null
        notificationTaps?.clear()
        val workspaceName = defaultWorkspaceName()
        if (previous.ready != null) {
            if (previous.workspaceSwitch?.failed == false) return
            chooserRefreshJob?.cancel()
            chooserRefreshJob = null
            membershipLoad?.cancel()
            membershipLoad = null
            setUiState(
                previous.copy(
                    workspaceSwitch =
                        WorkspaceSwitch(
                            CREATE_WORKSPACE_TARGET,
                            kind = WorkspaceSwitchKind.Create,
                        ),
                ),
            )
            workspaceSwitchJob = viewModelScope.launch {
                var created: WorkspaceMembership? = null
                try {
                    val membership =
                        authentication.createWorkspace(
                            session,
                            workspaceName,
                            deterministicSlug = false,
                        )
                    created = membership
                    currentCoroutineContext().ensureActive()
                    val liveSession =
                        authentication.state.value.session?.takeIf { it.sameSignIn(session) }
                            ?: return@launch
                    authentication.selectWorkspace(liveSession, membership.id)
                    currentCoroutineContext().ensureActive()
                    reconcile(authentication.state.value)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    absorbPreservedMembershipUpdate(expectedGeneration)
                    if (acceptsAction(expectedGeneration)) {
                        val current = mutable.value
                        val updatedMemberships =
                            if (
                                created != null && current.memberships.none { it.id == created.id }
                            ) {
                                current.memberships + created
                            } else current.memberships
                        val canCreate =
                            if (error is WorkspaceCreationForbiddenException) {
                                workspaceCreationDeniedSession = session.userId to session.sessionId
                                false
                            } else current.canCreateWorkspace
                        setUiState(
                            current.copy(
                                memberships = updatedMemberships,
                                canCreateWorkspace = canCreate,
                                workspaceSwitch =
                                    WorkspaceSwitch(
                                        CREATE_WORKSPACE_TARGET,
                                        failed = true,
                                        kind = WorkspaceSwitchKind.Create,
                                    ),
                            ),
                        )
                    }
                }
            }
            return
        }
        if (previous.stage != SessionStage.ChooseWorkspace || previous.opening != null) return
        retire()
        val ticket = generation
        entryActionPending = true
        setUiState(SessionUiState(generation, SessionStage.LoadingWorkspace, working = true))
        operation = viewModelScope.launch {
            var created: WorkspaceMembership? = null
            var selection: EntrySelection? = null
            fun pickerAfterAttempt(
                canCreate: Boolean = previous.canCreateWorkspace,
            ): SessionUiState {
                val membership = created
                val updatedMemberships =
                    if (
                        membership != null && previous.memberships.none { it.id == membership.id }
                    ) {
                        previous.memberships + membership
                    } else previous.memberships
                return previous.copy(
                    memberships = updatedMemberships,
                    canCreateWorkspace = canCreate,
                )
            }
            try {
                val membership =
                    authentication.createWorkspace(
                        session,
                        workspaceName,
                        deterministicSlug = false,
                    )
                created = membership
                currentCoroutineContext().ensureActive()
                val liveSession =
                    authentication.state.value.session?.takeIf { it.sameSignIn(session) }
                        ?: return@launch
                if (generation != ticket) return@launch
                val activeSelection =
                    EntrySelection(
                        liveSession,
                        membership.id,
                        pickerAfterAttempt(),
                        SessionEntryFailure.Create,
                    )
                selection = activeSelection
                entrySelection = activeSelection
                authentication.selectWorkspace(liveSession, membership.id)
                currentCoroutineContext().ensureActive()
                val confirmed = authentication.state.value
                if (generation == ticket && activeSelection.matches(confirmed.session)) {
                    reconcile(confirmed, force = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (settleEntryAction(ticket)) {
                    val canCreate =
                        if (error is WorkspaceCreationForbiddenException) {
                            workspaceCreationDeniedSession = session.userId to session.sessionId
                            false
                        } else previous.canCreateWorkspace
                    restoreEntryPicker(
                        selection?.picker ?: pickerAfterAttempt(canCreate),
                        SessionEntryFailure.Create,
                    )
                }
            }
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
        cancelNotificationSwitch()
        mutableNotificationSwitchFailureId.value = null
        notificationTaps?.clear()
        if (previous.ready != null) {
            if (previous.workspaceSwitch?.failed == false) return
            chooserRefreshJob?.cancel()
            chooserRefreshJob = null
            membershipLoad?.cancel()
            membershipLoad = null
            setUiState(previous.copy(workspaceSwitch = WorkspaceSwitch(id)))
            workspaceSwitchJob = viewModelScope.launch {
                try {
                    authentication.selectWorkspace(session, id)
                    currentCoroutineContext().ensureActive()
                    reconcile(authentication.state.value)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    absorbPreservedMembershipUpdate(expectedGeneration)
                    if (acceptsAction(expectedGeneration)) {
                        setUiState(
                            mutable.value.copy(
                                workspaceSwitch = WorkspaceSwitch(id, failed = true),
                            ),
                        )
                    }
                }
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
        operation = viewModelScope.launch {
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
        val session = observed?.session
        // Keep the current workspace or scheduled entry retry available if sign-out fails.
        val readingEntry = previous.entryReadFailed && operation?.isActive == true
        if (
            !readingEntry &&
                previous.ready == null &&
                previous.opening !is OpeningWorkspace.Authorized &&
                previous.opening !is OpeningWorkspace.Cached
        ) {
            retire()
        }
        val request =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val before = authentication.state.value
                if (!session.sameSignIn(before.session)) {
                    reconcile(before)
                    return@launch
                }
                val activeSession = before.session ?: session
                try {
                    cancelNotificationSwitch()
                    notificationTaps?.clear()
                    if (activeSession != null) notificationReconciler?.clearSession(activeSession)
                    if (activeSession != null) pushRegistrar?.unregisterForSignOut(activeSession)
                    currentCoroutineContext().ensureActive()
                    authentication.signOut()
                    currentCoroutineContext().ensureActive()
                    // A signed-in request stays pending until Clerk publishes a session change.
                    if (session == null) {
                        incomingShares?.clear()
                        signOutJob = null
                        reconcile(authentication.state.value, force = true)
                    }
                } catch (cancelled: CancellationException) {
                    if (
                        activeSession != null &&
                            !requiredUpdate &&
                            activeSession.sameSignIn(authentication.state.value.session)
                    ) {
                        pushRegistrar?.onSignOutAborted(activeSession)
                    }
                    throw cancelled
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    val current = authentication.state.value
                    reconcile(current)
                    if (activeSession != null && activeSession.sameSignIn(current.session)) {
                        pushRegistrar?.onSignOutAborted(activeSession)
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
        cancelNotificationSwitch()
        cancelSignOut()
        retire()
    }
}

private inline fun <reified T : ViewModel> ViewModelStore.workspaceModel(
    key: String = T::class.java.name,
    crossinline create: () -> T,
): T = ViewModelProvider(this, viewModelFactory { initializer { create() } })[key, T::class.java]

package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.PreviewTarget
import ai.okou.android.artifacts.attachmentPreviewId
import ai.okou.android.artifacts.parsePreviewTarget
import ai.okou.android.artifacts.rememberArtifactSaveLauncher
import ai.okou.android.chat.AssistantRecoveryModel
import ai.okou.android.chat.ChatAttachmentPicker
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerWorkflowOverlay
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConversationCodeReading
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.ConversationShareVisit
import ai.okou.android.chat.MermaidChatImageSource
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.RunControlsModel
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceSearchInputFocus
import ai.okou.android.chat.WorkspaceSearchModel
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.entry.PendingComposerEntry
import ai.okou.android.foryou.ForYouModel
import ai.okou.android.foryou.ForYouState
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.settings.DefaultModelSettings
import ai.okou.android.settings.OpenSourceLicensesVisit
import ai.okou.android.settings.rememberOpenSourceLicensesVisit
import ai.okou.android.state.ArtifactPageState
import ai.okou.android.state.AuthenticatedWebVisit
import ai.okou.android.state.ChatSearchHost
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.ComputersDirectoryState
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.state.ConnectorDirectoryState
import ai.okou.android.state.ConversationFindHost
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.ConversationUiState
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.HubArtifactNavigation
import ai.okou.android.state.HubArtifactVisit
import ai.okou.android.state.RecentPageState
import ai.okou.android.state.RetainedExternalImagePreview
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowChatReturn
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspacePageState
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.rememberAuthenticatedWebVisit
import ai.okou.android.state.rememberComputersDirectory
import ai.okou.android.state.rememberConnectorDirectory
import ai.okou.android.state.rememberConversationCodeVisit
import ai.okou.android.state.rememberConversationFindHost
import ai.okou.android.state.rememberConversationLinkPosition
import ai.okou.android.state.rememberConversationLinkReturns
import ai.okou.android.state.rememberConversationShareFocus
import ai.okou.android.state.rememberConversationUiState
import ai.okou.android.state.rememberDirectoryOpeningRow
import ai.okou.android.state.rememberDirectoryReturnFocus
import ai.okou.android.state.rememberDismissedComposerOptions
import ai.okou.android.state.rememberForYouCardPositions
import ai.okou.android.state.rememberForYouEditorState
import ai.okou.android.state.rememberForYouEntryReturn
import ai.okou.android.state.rememberHubArtifactNavigation
import ai.okou.android.state.rememberRecoveryNewChatOrigin
import ai.okou.android.state.rememberWorkflowChatReturns
import ai.okou.android.state.rememberWorkflowConnectorVisit
import ai.okou.android.state.rememberWorkflowsRoute
import ai.okou.android.state.rememberWorkspaceNavigation
import ai.okou.android.state.rememberWorkspacePageState
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.web.AuthenticatedWebPolicy
import ai.okou.android.workflows.WorkflowDraftHandoff
import ai.okou.android.workflows.WorkflowModel
import android.content.Context
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal data class ChatMoveTarget(val threadId: String, val fromList: Boolean)

internal data class WorkspaceActionStrings(
    val linkUnavailable: String,
    val browserUnavailable: String,
    val mailAppUnavailable: String,
    val missingChat: String,
    val historyFailed: String,
    val missingMessage: String,
    val workflowCreationPrompt: String,
)

@Stable
internal data class WorkspaceModels(
    val dependencies: OkouAppModels,
    val listOwner: ChatListModel?,
    val listState: State<ChatListUiState>,
    val threadsState: State<List<ConfirmedChat>>,
    val projectsState: State<List<ConfirmedProject>>,
    val composerInput: State<ComposerState>?,
    val forYouState: State<ForYouState>?,
    val snackbar: SnackbarHostState,
    val feedbackInOverlay: Boolean,
    val workflowTimezone: String,
    val debugRunLinksEnabled: Boolean,
    val htmlPreviewEnabled: Boolean,
    val actionOrgId: String?,
    val actionUserId: String?,
    val workspaceName: String?,
    val computerLimit: Int? = null,
    val isWorkspaceAdmin: Boolean = false,
    val renderContext: Context,
    val mermaidRenderer: ConversationMermaidRenderer,
) {
    val chats: ChatListModel? = dependencies.chats
    val cachedStartupChats: ChatListModel? = dependencies.cachedStartupChats
    val composer: ChatComposerModel? = dependencies.composer
    val controls: RunControlsModel? = dependencies.controls
    val projectExpansion: ProjectExpansionModel? = dependencies.projectExpansion
    val recovery: AssistantRecoveryModel? = dependencies.recovery
    val artifacts: ArtifactCatalogModel? = dependencies.artifacts
    val chatArtifacts: ArtifactCatalogModel? = dependencies.chatArtifacts
    val workspaceSearch: WorkspaceSearchModel? = dependencies.workspaceSearch
    val connectors: ConnectorModel? = dependencies.connectors
    val computers: RemoteDeviceDirectoryModel? = dependencies.computers
    val workflows: WorkflowModel? = dependencies.workflows
    val defaultModel: DefaultModelSettings? = dependencies.defaultModel
    val memberPreferences: MemberPreferencesModel? = dependencies.memberPreferences
    val forYou: ForYouModel? = dependencies.forYou
    val namePresentation: WorkspaceNamePresentation? = dependencies.namePresentation
}

@Stable
internal class WorkspacePlatform(
    var focus: FocusManager,
    var keyboard: SoftwareKeyboardController?,
    var returnInputMode: InputModeManager,
    var context: Context,
    var strings: WorkspaceActionStrings,
    var dismissHostOverlays: () -> Unit,
    var cancelNotificationRouting: () -> Unit,
) {
    var activeShare: ConversationShareVisit? = null
}

@Stable
internal class WorkspaceChatScopedState {
    var linkFocusKey by mutableStateOf<String?>(null)
    val copyFeedback = ConversationCopyFeedback()
    val conversationNavigationErrors = mutableStateListOf<ConversationNavigationError>()
    val listNavigationErrors = mutableStateListOf<ListNavigationError>()
    var confirmingProjectDelete by mutableStateOf<String?>(null)
    var moveTarget by mutableStateOf<ChatMoveTarget?>(null)
    var moveFocus by mutableStateOf<ProjectMoveFocus?>(null)
}

@Stable
internal class WorkspaceConnectorScopedState(initialScope: ConnectorDirectoryScope) {
    val directoryAnnouncements = PaneReadAnnouncements()
    val detailAnnouncements = PaneReadAnnouncements()
    var enteredDirectory by mutableStateOf(false)
    var enteredScope by mutableStateOf(initialScope)
    var pendingPermissionExit by mutableStateOf<(() -> Unit)?>(null)
    var pendingCustomEditorExit by mutableStateOf<(() -> Unit)?>(null)
    var restoreCreateCustomFocus by mutableStateOf(false)
}

@Stable
internal class WorkspaceConversationScopedState {
    var conversationFeedbackInOptions by mutableStateOf(false)
    var restoreModelAccountsFailureId by mutableStateOf<String?>(null)
}

@Stable
internal class WorkspaceChromeState(
    val conversations: ConversationUiState,
    val forYouPositions: RecentPageState,
    val forYouEditorState: RecentPageState,
    val listPositions: List<LazyListState>,
    val settingsPosition: ScrollState,
    val developerOptionsPosition: ScrollState,
    val workflowPageState: WorkspacePageState,
    val workflowDirectoryPosition: LazyListState,
    val connectorPosition: LazyListState,
    val computersPosition: LazyListState,
    val resourcesPageState: WorkspacePageState,
    val inlineArtifactPageState: WorkspacePageState,
) {
    val workflowOverlay = ComposerWorkflowOverlay()
    val searchInputFocus = WorkspaceSearchInputFocus()
    val chatFilterFocus = FocusRequester()
    val settingsFocus = FocusRequester()
    val searchEntryFocus = FocusRequester()
    val resourcesFocus = FocusRequester()
    val shareCloseFocus = FocusRequester()

    var focusSearch by mutableStateOf(false)
    var searchEntryFocused by mutableStateOf(false)
    var restoreSearchFocus by mutableStateOf(false)
    var restoreSettingsFocus by mutableStateOf(false)
    var restoreConversationActionsFocus by mutableStateOf(false)
    var composerOverlayDismiss by mutableIntStateOf(0)
    var shareEpoch by mutableIntStateOf(0)

    var chatScoped by mutableStateOf(WorkspaceChatScopedState())
    var connectorScoped by
        mutableStateOf(WorkspaceConnectorScopedState(ConnectorDirectoryScope.All))
    var conversationScoped by mutableStateOf(WorkspaceConversationScopedState())
    var unavailableTriggerLinksState by mutableStateOf(mutableStateOf(emptySet<ConversationLink>()))
    var artifactRefreshAnnouncements by mutableStateOf(PaneReadAnnouncements())
    var hubChatReturn by mutableStateOf(ArtifactChatReturnState())
    var chatDocumentReturn by mutableStateOf(ArtifactChatReturnState())
    var directoryReadAnnouncements by mutableStateOf(PaneReadAnnouncements())
    var detailReadAnnouncements by mutableStateOf(PaneReadAnnouncements())
    var workflowPositions by mutableStateOf<List<LazyListState>>(emptyList())
    var artifactSaveLauncher by mutableStateOf<ActivityResultLauncher<Intent>?>(null)
    var workflowReturnFocus by mutableStateOf(DirectoryReturnFocus())
    var workflowOpeningRowState by mutableStateOf(mutableStateOf<DirectoryOpeningRow?>(null))
    var connectorReturnFocus by mutableStateOf(DirectoryReturnFocus())
    var connectorOpeningRowState by mutableStateOf(mutableStateOf<DirectoryOpeningRow?>(null))
    var computersDirectoryAnnouncements by mutableStateOf(PaneReadAnnouncements())
    var computersDetailAnnouncements by mutableStateOf(PaneReadAnnouncements())
    var computersReturnFocus by mutableStateOf(DirectoryReturnFocus())
    var computersOpeningRowState by mutableStateOf(mutableStateOf<DirectoryOpeningRow?>(null))
    var previousArtifactQueryState by mutableStateOf(mutableStateOf(ArtifactQuery()))
    var listUndoFocus by mutableStateOf(DirectoryReturnFocus())
    var restoreShareFocusState by mutableStateOf(mutableStateOf(false))

    var linkFocusKey: String?
        get() = chatScoped.linkFocusKey
        set(value) {
            chatScoped.linkFocusKey = value
        }

    val copyFeedback: ConversationCopyFeedback
        get() = chatScoped.copyFeedback

    val conversationNavigationErrors
        get() = chatScoped.conversationNavigationErrors

    val listNavigationErrors
        get() = chatScoped.listNavigationErrors

    var confirmingProjectDelete: String?
        get() = chatScoped.confirmingProjectDelete
        set(value) {
            chatScoped.confirmingProjectDelete = value
        }

    var moveTarget: ChatMoveTarget?
        get() = chatScoped.moveTarget
        set(value) {
            chatScoped.moveTarget = value
        }

    var moveFocus: ProjectMoveFocus?
        get() = chatScoped.moveFocus
        set(value) {
            chatScoped.moveFocus = value
        }

    val connectorDirectoryAnnouncements: PaneReadAnnouncements
        get() = connectorScoped.directoryAnnouncements

    val connectorDetailAnnouncements: PaneReadAnnouncements
        get() = connectorScoped.detailAnnouncements

    var enteredConnectorDirectory: Boolean
        get() = connectorScoped.enteredDirectory
        set(value) {
            connectorScoped.enteredDirectory = value
        }

    var enteredConnectorScope: ConnectorDirectoryScope
        get() = connectorScoped.enteredScope
        set(value) {
            connectorScoped.enteredScope = value
        }

    var pendingPermissionExit: (() -> Unit)?
        get() = connectorScoped.pendingPermissionExit
        set(value) {
            connectorScoped.pendingPermissionExit = value
        }

    var pendingCustomEditorExit: (() -> Unit)?
        get() = connectorScoped.pendingCustomEditorExit
        set(value) {
            connectorScoped.pendingCustomEditorExit = value
        }

    var restoreCreateCustomFocus: Boolean
        get() = connectorScoped.restoreCreateCustomFocus
        set(value) {
            connectorScoped.restoreCreateCustomFocus = value
        }

    var conversationFeedbackInOptions: Boolean
        get() = conversationScoped.conversationFeedbackInOptions
        set(value) {
            conversationScoped.conversationFeedbackInOptions = value
        }

    var restoreModelAccountsFailureId: String?
        get() = conversationScoped.restoreModelAccountsFailureId
        set(value) {
            conversationScoped.restoreModelAccountsFailureId = value
        }

    var unavailableTriggerLinks: Set<ConversationLink>
        get() = unavailableTriggerLinksState.value
        set(value) {
            unavailableTriggerLinksState.value = value
        }

    var workflowOpeningRow: DirectoryOpeningRow?
        get() = workflowOpeningRowState.value
        set(value) {
            workflowOpeningRowState.value = value
        }

    var connectorOpeningRow: DirectoryOpeningRow?
        get() = connectorOpeningRowState.value
        set(value) {
            connectorOpeningRowState.value = value
        }

    var computersOpeningRow: DirectoryOpeningRow?
        get() = computersOpeningRowState.value
        set(value) {
            computersOpeningRowState.value = value
        }

    var previousArtifactQuery: ArtifactQuery
        get() = previousArtifactQueryState.value
        set(value) {
            previousArtifactQueryState.value = value
        }

    var restoreShareFocus: Boolean
        get() = restoreShareFocusState.value
        set(value) {
            restoreShareFocusState.value = value
        }
}

@Stable
internal class WorkspaceState(
    private val navigationState: MutableState<WorkspaceNavigation>,
    private val workflowOriginState: MutableState<WorkspaceNavigation>,
    private val workflowRouteState: MutableState<WorkflowsRoute>,
    private val workflowChatReturnsState: MutableState<List<WorkflowChatReturn>>,
    private val linkReturnsState: MutableState<List<ConversationLinkReturn>>,
    private val recoveryNewChatOriginState: MutableState<WorkspaceNavigation?>,
    private val linkPositionState: MutableState<ConversationLinkPosition?>,
    private val dismissedComposerOptionsState: MutableState<List<String>>,
    private val workflowConnectorVisitState: MutableState<WorkflowConnectorVisit?>,
    private val authenticatedWebVisitState: MutableState<AuthenticatedWebVisit?>,
    private val restoreForYouEntryState: MutableState<Boolean>,
    val connectorDirectory: ConnectorDirectoryState,
    val computersDirectory: ComputersDirectoryState,
    val hubArtifacts: HubArtifactNavigation,
    val findHost: ConversationFindHost,
    val chrome: WorkspaceChromeState,
    val platform: WorkspacePlatform,
    initialModels: WorkspaceModels,
    initialCodeReading: ConversationCodeReading,
) {
    var navigation by navigationState
    var workflowOrigin by workflowOriginState
    var workflowRoute by workflowRouteState
    var workflowChatReturns by workflowChatReturnsState
    var linkReturns by linkReturnsState
    var recoveryNewChatOrigin by recoveryNewChatOriginState
    var linkPosition by linkPositionState
    var dismissedComposerOptions by dismissedComposerOptionsState
    var workflowConnectorVisit by workflowConnectorVisitState
    var authenticatedWebVisit by authenticatedWebVisitState
    var restoreForYouEntry by restoreForYouEntryState

    var workflowReturnDepth by mutableIntStateOf(workflowChatReturnsState.value.size)
    var linkDepth by mutableIntStateOf(linkReturnsState.value.size)
    var linkGeneration by mutableIntStateOf(0)
    var deepLinkEpoch by mutableIntStateOf(0)
    var renderedDeepLinkEpoch by mutableIntStateOf(0)
    var workflowConnectionReturn by mutableStateOf<WorkflowConnectorVisit?>(null)
    var workflowDraftError by mutableStateOf<WorkflowDraftError?>(null)
    var pendingHubDiscard by mutableStateOf<(() -> Unit)?>(null)

    var models by mutableStateOf(initialModels)
    var attachmentPicker by mutableStateOf<ChatAttachmentPicker?>(null)
    var updateToolbarAction by mutableStateOf<UpdateToolbarAction?>(null)
    var codeReading by mutableStateOf(initialCodeReading)
    var listWidth by mutableStateOf<Int?>(null)
    var windowWidthDp by mutableIntStateOf(0)
    var windowHeightDp by mutableIntStateOf(0)
    var workspaceReady by mutableStateOf(false)
    var hasPendingNotification by mutableStateOf(false)
    var draftHandoff by mutableStateOf<WorkflowDraftHandoff?>(null)
    var selection by
        mutableStateOf(
            WorkspaceChatNavigation(
                thread = null,
                awaitingCreatedChat = false,
                missingFromReadyList = false,
            ),
        )
    var licensesVisit by mutableStateOf<OpenSourceLicensesVisit?>(null)
    var connectorNavigation by mutableStateOf<State<ConnectorUiState>?>(null)
    var connectorPermissionsOpen by mutableStateOf(false)
    var connectorEditorCreating by mutableStateOf(false)
    var pendingCreatedCustomConnector by mutableStateOf<ConnectorTarget?>(null)
    var connectorEditorOwnsBack by mutableStateOf(false)
    var authenticatedWebCanGoBack by mutableStateOf(false)
    var draftPreviewVisit by mutableStateOf<ChatDraftPreviewVisit?>(null)
    var retainedCodeVisit by mutableStateOf<ConversationCodeVisit?>(null)
    var pendingComposerEntry by mutableStateOf<PendingComposerEntry?>(null)

    val actions = WorkspaceNavigationActions(this)

    private val openComposerAttachmentCallback: (ChatAttachmentReference) -> Unit = { attachment ->
        actions.openChatArtifact(attachment.attachmentPreviewId(), null)
    }

    val openComposerAttachment: ((ChatAttachmentReference) -> Unit)?
        get() = if (models.chatArtifacts == null) null else openComposerAttachmentCallback

    val animateNavigation: Boolean
        get() = deepLinkEpoch == renderedDeepLinkEpoch

    val canOpenConnectors: Boolean
        get() = models.connectors != null

    val handoffPending: Boolean
        get() = draftHandoff != null

    val directConnectorSlug: String?
        get() = workflowConnectorVisit?.slug

    val showingDirectConnector: Boolean
        get() = directConnectorSlug != null

    val showingAuthenticatedWeb: Boolean
        get() = authenticatedWebVisit != null

    val chatFromWorkflows: Boolean
        get() = models.workflows != null && workflowRoute.mode == WorkflowsMode.Chat

    val artifactVisit: HubArtifactVisit
        get() = hubArtifacts.active

    val artifactPage: ArtifactPageState
        get() = artifactVisit.page

    val artifactPosition: LazyListState
        get() = artifactVisit.position

    val artifactReturnFocus: DirectoryReturnFocus
        get() = artifactVisit.returnFocus

    val searchHost: ChatSearchHost
        get() = artifactVisit.search

    val activeHubSearch: ChatSearchState
        get() = searchHost.visit

    private val targetState =
        derivedStateOf(structuralEqualityPolicy()) {
            resolveWorkspaceTarget(
                requested = navigationTarget(navigation),
                hasListOwner = models.listOwner != null,
                hasComposer = models.composer != null,
                hasForYou = models.forYou != null,
            )
        }

    val target: WorkspaceTarget
        get() = targetState.value

    val activeChatId: String?
        get() = (target as? WorkspaceTarget.Chat)?.id

    val thread: ConfirmedChat?
        get() = selection.thread

    fun liveActiveThread(): ConfirmedChat? {
        val chatId = activeChatId ?: return null
        return models.listState.value.threads.visibleChat(chatId)
    }

    private val hubState =
        derivedStateOf(structuralEqualityPolicy()) {
            computeWorkspaceHubVisibility(
                navigation = navigation,
                workflowRoute = workflowRoute,
                artifactSelectedId = artifactPage.selectedId,
                connectorDirectory = connectorDirectory,
                computersDirectory = computersDirectory,
                activeHubSearchType = activeHubSearch.type,
                activeHubSearchKeyword = activeHubSearch.keyword,
                showingDirectConnector = showingDirectConnector,
                directConnectorSlug = directConnectorSlug,
                wide = listWidth != null,
                hasWorkflows = models.workflows != null,
                hasArtifacts = models.artifacts != null,
                hasConnectors = models.connectors != null,
                hasComputers = models.computers != null,
                hasListOwner = models.listOwner != null,
                hubCreatingCustomConnector = connectorEditorCreating,
                pendingCreatedCustomConnector = pendingCreatedCustomConnector,
                showingAuthenticatedWeb = showingAuthenticatedWeb,
            )
        }

    val hub: WorkspaceHubVisibility
        get() = hubState.value

    val findVisit: ConversationFindVisit?
        get() = findHost.visit?.takeIf { models.listOwner != null && it.threadId == activeChatId }

    internal fun resourcesIdFor(thread: ConfirmedChat?): String? =
        thread?.id?.takeIf {
            models.chatArtifacts != null &&
                !hub.hubShowingDirectoryDetail &&
                navigation.chatResourcesId == it
        }

    val resourcesId: String?
        get() = resourcesIdFor(thread)

    internal fun showingFindFor(resourcesId: String?): Boolean =
        !hub.hubShowingDirectoryDetail &&
            resourcesId == null &&
            findVisit?.let { it.target == null } == true

    val showingFind: Boolean
        get() = showingFindFor(resourcesId)

    val findVisible: Boolean
        get() = hub.workspaceActive && showingFind

    internal fun inlineArtifactLinkFor(thread: ConfirmedChat?, resourcesId: String?): String? {
        val chatArtifacts = models.chatArtifacts
        return when (val link = navigation.chatArtifactLink) {
            RetainedExternalImagePreview -> chatArtifacts?.previewStore?.retainedExternalImageId()
            MermaidChatImageSource ->
                chatArtifacts?.previewVisit?.initialLink?.takeIf { it == link }
            else -> link
        }.takeIf {
            val composerPreview =
                it != null &&
                    parsePreviewTarget(it) is PreviewTarget.ChatAttachment &&
                    (target is WorkspaceTarget.NewChat ||
                        target == WorkspaceTarget.ForYou ||
                        listWidth != null && target == WorkspaceTarget.List)
            (thread != null || composerPreview) &&
                chatArtifacts != null &&
                !hub.hubShowingDirectoryDetail &&
                resourcesId == null &&
                (listWidth != null || !hub.workspaceSearchOpen)
        }
    }

    val inlineArtifactLink: String?
        get() = inlineArtifactLinkFor(thread, resourcesId)

    val lostInMemoryArtifactPreview: Boolean
        get() {
            val chatArtifacts = models.chatArtifacts ?: return false
            return when (navigation.chatArtifactLink) {
                RetainedExternalImagePreview ->
                    chatArtifacts.previewStore.retainedExternalImageId() == null
                MermaidChatImageSource ->
                    chatArtifacts.previewVisit?.initialLink != MermaidChatImageSource
                else -> false
            }
        }

    internal fun codeVisitFor(
        thread: ConfirmedChat?,
        resourcesId: String?,
        showingFind: Boolean,
        inlineArtifactLink: String?,
        draftPreviewVisit: ChatDraftPreviewVisit?,
    ): ConversationCodeVisit? =
        codeReading.visit?.takeIf {
            it.threadId == activeChatId &&
                thread != null &&
                !hub.hubShowingDirectoryDetail &&
                resourcesId == null &&
                !showingFind &&
                inlineArtifactLink == null &&
                draftPreviewVisit == null
        }

    val codeVisit: ConversationCodeVisit?
        get() =
            codeVisitFor(
                thread = thread,
                resourcesId = resourcesId,
                showingFind = showingFind,
                inlineArtifactLink = inlineArtifactLink,
                draftPreviewVisit = draftPreviewVisit,
            )

    val codeVisible: Boolean
        get() = hub.workspaceActive && codeVisit != null

    val expandedCode: Boolean
        get() = listWidth != null && codeVisit?.expanded == true

    val paneCodeVisit: ConversationCodeVisit?
        get() = codeVisit.takeUnless { expandedCode }

    val showList: Boolean
        get() =
            resolveShowList(
                codeVisit,
                hub.phoneHubDetailVisible,
                listWidth != null,
                hub.workspaceSearchOpen,
                target,
            )

    val showChatList: Boolean
        get() = hub.workspaceActive && showList && !hub.workspaceSearchOpen

    val linkedFrom: ConversationLinkReturn?
        get() = linkReturns.lastOrNull()

    val showWorkspaceBack: Boolean
        get() =
            resolveShowWorkspaceBack(
                hasLinkedFrom = linkedFrom != null,
                hasRecoveryNewChatOrigin = recoveryNewChatOrigin != null,
                artifactSource = hub.artifactSource,
                chatFromWorkflows = chatFromWorkflows,
                target = target,
                forYouReturnThread = navigation.forYouReturnThread,
                wide = listWidth != null,
                workspaceSearchOpen = hub.workspaceSearchOpen,
            )

    val forYouVisible: Boolean
        get() =
            target == WorkspaceTarget.ForYou &&
                navigation.settings == null &&
                inlineArtifactLink == null &&
                draftPreviewVisit == null &&
                (!hub.searchActive || (listWidth != null && !hub.hubShowingDirectoryDetail)) &&
                !hub.showingDirectWorkflow &&
                !showingDirectConnector &&
                !showingAuthenticatedWeb &&
                hub.artifactSource == null

    val searchPaneVisible: Boolean
        get() =
            hub.searchActive &&
                showList &&
                when (activeHubSearch.type) {
                    WorkspaceSearchType.All,
                    WorkspaceSearchType.Chats,
                    WorkspaceSearchType.Messages -> true
                    else -> false
                }

    val listNavigationError: FeedbackReceipt<String>?
        get() =
            chrome.listNavigationErrors
                .firstOrNull { if (it.inSearch) searchPaneVisible else showChatList }
                ?.receipt

    val visibleThread: ConfirmedChat?
        get() = thread?.takeIf {
            navigation.settings == null &&
                !hub.showingDirectWorkflow &&
                !showingDirectConnector &&
                !showingAuthenticatedWeb &&
                !hub.hubShowingDirectoryDetail &&
                (!hub.searchActive || listWidth != null)
        }

    val detailArtifactFromAllSearch: Boolean
        get() = navigation.artifacts?.searchResultId != null

    val detailHubArtifactId: String?
        get() = navigation.artifacts?.searchResultId ?: artifactPage.selectedId

    val openingHubMode: ArtifactPreviewMode
        get() =
            if (detailArtifactFromAllSearch) {
                navigation.artifacts?.searchResultMode ?: ArtifactPreviewMode.Standard
            } else {
                artifactPage.catalogOpening?.mode ?: ArtifactPreviewMode.Standard
            }

    val searchMessageAnchor: SearchMessageAnchor?
        get() =
            navigation.searchMessageAnchor.takeIf {
                hub.artifactSource == null && navigation.target == target
            }
}

@Composable
internal fun rememberWorkspaceState(
    models: WorkspaceModels,
    attachmentPicker: ChatAttachmentPicker?,
    updateToolbarAction: UpdateToolbarAction?,
    initialTarget: WorkspaceTarget,
    workspaceReady: Boolean,
    hasPendingNotification: Boolean,
    workflowDirectoryReadAnnouncements: PaneReadAnnouncements?,
    workflowDetailReadAnnouncements: PaneReadAnnouncements?,
    dismissHostOverlays: () -> Unit,
    cancelNotificationRouting: () -> Unit,
    authenticatedWebPolicy: AuthenticatedWebPolicy =
        AuthenticatedWebPolicy.forApp(BuildConfig.WEB_ORIGIN, BuildConfig.CLERK_PUBLISHABLE_KEY),
): WorkspaceState {
    val navigationState = rememberWorkspaceNavigation(initialTarget = initialTarget)
    val forYouPositions = rememberForYouCardPositions()
    val forYouEditorState = rememberForYouEditorState()
    val restoreForYouEntryState = rememberForYouEntryReturn()
    val linkReturnsState = rememberConversationLinkReturns()
    val recoveryNewChatOriginState = rememberRecoveryNewChatOrigin()
    val linkPositionState = rememberConversationLinkPosition()
    val dismissedComposerOptionsState = rememberDismissedComposerOptions()
    val workflowConnectorVisitState = rememberWorkflowConnectorVisit()
    val authenticatedWebVisitState = rememberAuthenticatedWebVisit(authenticatedWebPolicy)
    val connectorDirectory = rememberConnectorDirectory()
    val connectorPosition = rememberLazyListState()
    val computersDirectory = rememberComputersDirectory()
    val computersPosition = rememberLazyListState()
    val workflowPageState = rememberWorkspacePageState()
    val workflowOriginState = rememberWorkspaceNavigation()
    val workflowRouteState = rememberWorkflowsRoute()
    val workflowChatReturnsState = rememberWorkflowChatReturns()
    val workflowDirectoryPosition = rememberLazyListState()
    val hubArtifacts = rememberHubArtifactNavigation { id ->
        models.artifacts?.observePreview(id)?.value?.info?.item?.kind
    }
    val resourcesPageState = rememberWorkspacePageState()
    val inlineArtifactPageState = rememberWorkspacePageState()
    val findHost = rememberConversationFindHost()
    val savedCodeVisit = rememberConversationCodeVisit()
    val listPositions =
        ChatListFilter.entries.map { filter -> key(filter) { rememberLazyListState() } }
    val settingsPosition = rememberScrollState()
    val developerOptionsPosition = rememberScrollState()
    val conversations = rememberConversationUiState()

    val chatScoped = remember(models.chats) { WorkspaceChatScopedState() }
    val connectorScoped =
        remember(models.connectors) { WorkspaceConnectorScopedState(connectorDirectory.scope) }
    val computersDirectoryAnnouncements = remember(models.computers) { PaneReadAnnouncements() }
    val computersDetailAnnouncements = remember(models.computers) { PaneReadAnnouncements() }
    val unavailableTriggerLinksState =
        remember(models.chats, models.workflows) { mutableStateOf(emptySet<ConversationLink>()) }
    val artifactRefreshAnnouncements = remember(models.artifacts) { PaneReadAnnouncements() }
    val hubChatReturn = remember(models.chats, models.artifacts) { ArtifactChatReturnState() }
    val chatDocumentReturn =
        remember(models.chats, models.chatArtifacts) { ArtifactChatReturnState() }
    val directoryReadAnnouncements =
        workflowDirectoryReadAnnouncements ?: remember(models.workflows) { PaneReadAnnouncements() }
    val detailReadAnnouncements =
        workflowDetailReadAnnouncements ?: remember(models.workflows) { PaneReadAnnouncements() }
    val codeReading =
        remember(models.listOwner, savedCodeVisit, models.mermaidRenderer) {
            ConversationCodeReading(savedCodeVisit, models.mermaidRenderer)
        }
    val workflowPositions =
        key(workflowRouteState.value.id) {
            WorkflowTab.entries.map { tab -> key(tab) { rememberLazyListState() } }
        }
    val artifactSaveLauncher =
        models.artifacts?.let { rememberArtifactSaveLauncher(it, hubArtifacts.active.page) }

    // Window configuration changes on resize. IME insets only change the space inside the panes.
    val window = currentWindowSizeDp()
    val listWidth = workspaceListPaneWidth(window.width, window.height)
    val draftHandoff = models.workflows?.draftHandoff?.collectAsStateWithLifecycle()?.value
    val customConnectorHubFlow =
        remember(models.connectors) {
            models.connectors
                ?.uiState
                ?.map { ui ->
                    (ui.customEditor?.session?.isCreate == true) to
                        ui.createdCustomConnector?.target
                }
                ?.distinctUntilChanged()
        }
    val initialCustomConnectorHub =
        models.connectors?.uiState?.value?.let { ui ->
            (ui.customEditor?.session?.isCreate == true) to ui.createdCustomConnector?.target
        } ?: (false to null)
    val (connectorEditorCreating, pendingCreatedCustomConnector) =
        customConnectorHubFlow
            ?.collectAsStateWithLifecycle(initialValue = initialCustomConnectorHub)
            ?.value ?: (false to null)
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val returnInputMode = LocalInputModeManager.current
    val strings =
        WorkspaceActionStrings(
            linkUnavailable = stringResource(R.string.conversation_link_unavailable),
            browserUnavailable = stringResource(UiR.string.browser_unavailable),
            mailAppUnavailable = stringResource(UiR.string.mail_app_unavailable),
            missingChat = stringResource(UiR.string.history_missing),
            historyFailed = stringResource(R.string.history_failed),
            missingMessage = stringResource(R.string.chat_search_message_unavailable),
            workflowCreationPrompt = stringResource(R.string.workflow_creation_prompt),
        )

    val state = remember {
        val chrome =
            WorkspaceChromeState(
                conversations = conversations,
                forYouPositions = forYouPositions,
                forYouEditorState = forYouEditorState,
                listPositions = listPositions,
                settingsPosition = settingsPosition,
                developerOptionsPosition = developerOptionsPosition,
                workflowPageState = workflowPageState,
                workflowDirectoryPosition = workflowDirectoryPosition,
                connectorPosition = connectorPosition,
                computersPosition = computersPosition,
                resourcesPageState = resourcesPageState,
                inlineArtifactPageState = inlineArtifactPageState,
            )
        val platform =
            WorkspacePlatform(
                focus = focus,
                keyboard = keyboard,
                returnInputMode = returnInputMode,
                context = context,
                strings = strings,
                dismissHostOverlays = dismissHostOverlays,
                cancelNotificationRouting = cancelNotificationRouting,
            )
        WorkspaceState(
            navigationState = navigationState,
            workflowOriginState = workflowOriginState,
            workflowRouteState = workflowRouteState,
            workflowChatReturnsState = workflowChatReturnsState,
            linkReturnsState = linkReturnsState,
            recoveryNewChatOriginState = recoveryNewChatOriginState,
            linkPositionState = linkPositionState,
            dismissedComposerOptionsState = dismissedComposerOptionsState,
            workflowConnectorVisitState = workflowConnectorVisitState,
            authenticatedWebVisitState = authenticatedWebVisitState,
            restoreForYouEntryState = restoreForYouEntryState,
            connectorDirectory = connectorDirectory,
            computersDirectory = computersDirectory,
            hubArtifacts = hubArtifacts,
            findHost = findHost,
            chrome = chrome,
            platform = platform,
            initialModels = models,
            initialCodeReading = codeReading,
        )
    }

    // Stage 1 (writer-only in OkouApp's RecomposeScope): update live inputs without reading any
    // of these snapshot properties back here, preventing self-invalidation loops.
    state.models = models
    state.attachmentPicker = attachmentPicker
    state.updateToolbarAction = updateToolbarAction
    state.codeReading = codeReading
    state.listWidth = listWidth
    state.windowWidthDp = window.width
    state.windowHeightDp = window.height
    state.workspaceReady = workspaceReady
    state.hasPendingNotification = hasPendingNotification
    state.draftHandoff = draftHandoff
    state.connectorEditorCreating = connectorEditorCreating
    state.pendingCreatedCustomConnector = pendingCreatedCustomConnector
    state.platform.focus = focus
    state.platform.keyboard = keyboard
    state.platform.returnInputMode = returnInputMode
    state.platform.context = context
    state.platform.strings = strings
    state.platform.dismissHostOverlays = dismissHostOverlays
    state.platform.cancelNotificationRouting = cancelNotificationRouting
    state.chrome.chatScoped = chatScoped
    state.chrome.connectorScoped = connectorScoped
    state.chrome.computersDirectoryAnnouncements = computersDirectoryAnnouncements
    state.chrome.computersDetailAnnouncements = computersDetailAnnouncements
    state.chrome.unavailableTriggerLinksState = unavailableTriggerLinksState
    state.chrome.artifactRefreshAnnouncements = artifactRefreshAnnouncements
    state.chrome.hubChatReturn = hubChatReturn
    state.chrome.chatDocumentReturn = chatDocumentReturn
    state.chrome.directoryReadAnnouncements = directoryReadAnnouncements
    state.chrome.detailReadAnnouncements = detailReadAnnouncements
    state.chrome.workflowPositions = workflowPositions
    state.chrome.artifactSaveLauncher = artifactSaveLauncher

    return state
}

@Composable
internal fun WorkspaceDerivedStateHost(
    state: WorkspaceState,
    content: @Composable () -> Unit,
) {
    // Stage 2 (own Unit RecomposeScope): reads Stage-1 inputs and writes Stage-2 derived state
    // strictly through local values without reading any Stage-2 snapshot property back.
    val models = state.models
    val listWidth = state.listWidth
    val connectorDirectory = state.connectorDirectory
    val settings = state.navigation.settings
    state.licensesVisit =
        if (
            settings == SettingsDestination.OpenSourceLicenses ||
                settings == SettingsDestination.OpenSourceLicenseDetail
        ) {
            rememberOpenSourceLicensesVisit()
        } else null

    val target = state.target
    val activeChatId = state.activeChatId
    val selection = rememberWorkspaceChatNavigation(models.listState, activeChatId).value
    state.selection = selection

    val hub = state.hub
    val activeHubSearch = state.activeHubSearch
    val workflowRoute = state.workflowRoute
    val artifactVisit = state.artifactVisit
    val computersDirectory = state.computersDirectory
    state.chrome.workflowReturnFocus =
        rememberDirectoryReturnFocus(activeHubSearch.keyword, workflowRoute.scope)
    state.chrome.workflowOpeningRowState =
        rememberDirectoryOpeningRow(activeHubSearch.keyword, workflowRoute.scope)
    state.chrome.connectorReturnFocus =
        rememberDirectoryReturnFocus(
            connectorDirectory.scope,
            hub.connectorBrowseFilter?.keyword,
            hub.connectorBrowseFilter?.category,
            activeHubSearch.keyword,
        )
    state.chrome.connectorOpeningRowState =
        rememberDirectoryOpeningRow(
            connectorDirectory.scope,
            hub.connectorBrowseFilter?.keyword,
            hub.connectorBrowseFilter?.category,
            activeHubSearch.keyword,
        )
    state.chrome.computersReturnFocus =
        rememberDirectoryReturnFocus(computersDirectory.scope, activeHubSearch.keyword)
    state.chrome.computersOpeningRowState =
        rememberDirectoryOpeningRow(computersDirectory.scope, activeHubSearch.keyword)
    state.chrome.previousArtifactQueryState =
        remember(artifactVisit) {
            mutableStateOf(ArtifactQuery(artifactVisit.page.filter, activeHubSearch.keyword))
        }
    val connectorNavigation =
        if (hub.connectorsOpen) models.connectors?.uiState?.collectAsStateWithLifecycle() else null
    state.connectorNavigation = connectorNavigation
    state.connectorPermissionsOpen =
        remember(connectorNavigation, hub.selectedConnector) {
                derivedStateOf(structuralEqualityPolicy()) {
                    connectorNavigation?.value?.let {
                        it.target == hub.selectedConnector && it.permissionsOpen
                    } == true
                }
            }
            .value
    state.connectorEditorOwnsBack =
        remember(connectorNavigation, hub.selectedConnector, hub.hubCreatingCustomConnector) {
                derivedStateOf(structuralEqualityPolicy()) {
                    connectorNavigation?.value?.customEditor?.let { editor ->
                        val selectedCustom = hub.selectedConnector as? ConnectorTarget.Custom
                        when {
                            hub.hubCreatingCustomConnector && editor.session.isCreate ->
                                editor.saving || editor.session.isDirty
                            selectedCustom != null &&
                                editor.session.editingId == selectedCustom.id -> true
                            else -> false
                        }
                    } == true
                }
            }
            .value

    val thread = selection.thread
    val resourcesId = state.resourcesIdFor(thread)
    val inlineArtifactLink = state.inlineArtifactLinkFor(thread, resourcesId)
    val showingFind = state.showingFindFor(resourcesId)
    val draftPreviewVisit =
        activeWorkspaceDraftPreview(
            composer = models.composer,
            target = target,
            hasChat = thread != null || selection.awaitingCreatedChat,
            wide = listWidth != null,
            forYou = models.forYou,
            blocked =
                hub.hubShowingDirectoryDetail ||
                    resourcesId != null ||
                    inlineArtifactLink != null ||
                    showingFind ||
                    (listWidth == null && hub.workspaceSearchOpen),
        )
    state.draftPreviewVisit = draftPreviewVisit

    val codeVisit =
        state.codeVisitFor(
            thread = thread,
            resourcesId = resourcesId,
            showingFind = showingFind,
            inlineArtifactLink = inlineArtifactLink,
            draftPreviewVisit = draftPreviewVisit,
        )
    val showList =
        resolveShowList(
            codeVisit,
            hub.phoneHubDetailVisible,
            listWidth != null,
            hub.workspaceSearchOpen,
            target,
        )
    val showChatList = hub.workspaceActive && showList && !hub.workspaceSearchOpen

    state.chrome.conversationScoped =
        remember(models.chats, target) { WorkspaceConversationScopedState() }
    state.chrome.listUndoFocus = remember(models.listOwner, showChatList) { DirectoryReturnFocus() }
    state.chrome.restoreShareFocusState =
        rememberConversationShareFocus((target as? WorkspaceTarget.Chat)?.id)

    val expandedCode = listWidth != null && codeVisit?.expanded == true
    val expandedCodeVisit = codeVisit?.takeIf { expandedCode }
    val lastExpandedCodeVisit = retainLivePageContent(expandedCodeVisit != null, expandedCodeVisit)
    state.retainedCodeVisit = expandedCodeVisit ?: lastExpandedCodeVisit

    content()
}

/**
 * Immutable composition-frame snapshot of workspace routing, visibility, and chrome values for the
 * `WorkspaceScreen.Workspace` subtree. Retaining this value across `retainLivePageContent` freezes
 * the workspace underlay while `Settings`, `DirectWorkflow`, or `DirectConnector` transitions over
 * it, preventing live mutable `WorkspaceState` reads from recomposing the exiting underlay.
 */
@Stable
internal data class WorkspaceFrameSnapshot(
    val models: WorkspaceModels,
    val session: WorkspaceConversationSession,
    val detailBarMetrics: WorkspaceDetailBarMetrics,
    val queue: WorkspaceQueueState,
    val backNavigation: WorkspaceBackNavigation,
    val navigation: WorkspaceNavigation,
    val target: WorkspaceTarget,
    val thread: ConfirmedChat?,
    val hub: WorkspaceHubVisibility,
    val showList: Boolean,
    val listWidth: Int?,
    val windowWidthDp: Int,
    val workspaceReady: Boolean,
    val animateNavigation: Boolean,
    val deepLinkEpoch: Int,
    val codeVisit: ConversationCodeVisit?,
    val expandedCode: Boolean,
    val retainedCodeVisit: ConversationCodeVisit?,
    val codeReading: ConversationCodeReading,
    val forYouVisible: Boolean,
    val searchPaneVisible: Boolean,
    val listNavigationError: FeedbackReceipt<String>?,
    val workflowRoute: WorkflowsRoute,
    val activeHubSearch: ChatSearchState,
    val artifactVisit: HubArtifactVisit,
    val detailHubArtifactId: String?,
    val detailArtifactFromAllSearch: Boolean,
    val openingHubMode: ArtifactPreviewMode,
    val connectorSelectedTarget: ConnectorTarget?,
    val connectorScope: ConnectorDirectoryScope,
    val connectorNavigation: State<ConnectorUiState>?,
    val showWorkspaceBack: Boolean,
    val findVisit: ConversationFindVisit?,
    val linkedFrom: ConversationLinkReturn?,
    val linkReturns: List<ConversationLinkReturn>,
    val linkPosition: ConversationLinkPosition?,
    val recoveryNewChatOrigin: WorkspaceNavigation?,
    val chatFromWorkflows: Boolean,
    val searchMessageAnchor: SearchMessageAnchor?,
    val lostInMemoryArtifactPreview: Boolean,
    val canOpenConnectors: Boolean,
    val handoffPending: Boolean,
    val workflowDraftError: WorkflowDraftError?,
    val workflowConnectionReturn: WorkflowConnectorVisit?,
    val pendingHubDiscard: (() -> Unit)?,
    val dismissedComposerOptions: List<String>,
    val attachmentPicker: ChatAttachmentPicker?,
    val openComposerAttachment: ((ChatAttachmentReference) -> Unit)?,
    val updateToolbarAction: UpdateToolbarAction?,
    val workflowPositions: List<LazyListState>,
    val workflowReturnFocus: DirectoryReturnFocus,
    val connectorReturnFocus: DirectoryReturnFocus,
    val computersReturnFocus: DirectoryReturnFocus,
    val artifactSaveLauncher: ActivityResultLauncher<Intent>?,
    val listUndoFocus: DirectoryReturnFocus,
    val pendingComposerEntry: PendingComposerEntry?,
)

internal fun snapshotWorkspaceFrame(
    state: WorkspaceState,
    session: WorkspaceConversationSession,
    detailBarMetrics: WorkspaceDetailBarMetrics,
    queue: WorkspaceQueueState,
    backNavigation: WorkspaceBackNavigation,
): WorkspaceFrameSnapshot =
    WorkspaceFrameSnapshot(
        models = state.models,
        session = session,
        detailBarMetrics = detailBarMetrics,
        queue = queue,
        backNavigation = backNavigation,
        navigation = state.navigation,
        target = state.target,
        thread = state.thread,
        hub = state.hub,
        showList = state.showList,
        listWidth = state.listWidth,
        windowWidthDp = state.windowWidthDp,
        workspaceReady = state.workspaceReady,
        animateNavigation = state.animateNavigation,
        deepLinkEpoch = state.deepLinkEpoch,
        codeVisit = state.codeVisit,
        expandedCode = state.expandedCode,
        retainedCodeVisit = state.retainedCodeVisit,
        codeReading = state.codeReading,
        forYouVisible = state.forYouVisible,
        searchPaneVisible = state.searchPaneVisible,
        listNavigationError = state.listNavigationError,
        workflowRoute = state.workflowRoute,
        activeHubSearch = state.activeHubSearch,
        artifactVisit = state.artifactVisit,
        detailHubArtifactId = state.detailHubArtifactId,
        detailArtifactFromAllSearch = state.detailArtifactFromAllSearch,
        openingHubMode = state.openingHubMode,
        connectorSelectedTarget = state.connectorDirectory.target,
        connectorScope = state.connectorDirectory.scope,
        connectorNavigation = state.connectorNavigation,
        showWorkspaceBack = state.showWorkspaceBack,
        findVisit = state.findVisit,
        linkedFrom = state.linkedFrom,
        linkReturns = state.linkReturns,
        linkPosition = state.linkPosition,
        recoveryNewChatOrigin = state.recoveryNewChatOrigin,
        chatFromWorkflows = state.chatFromWorkflows,
        searchMessageAnchor = state.searchMessageAnchor,
        lostInMemoryArtifactPreview = state.lostInMemoryArtifactPreview,
        canOpenConnectors = state.canOpenConnectors,
        handoffPending = state.handoffPending,
        workflowDraftError = state.workflowDraftError,
        workflowConnectionReturn = state.workflowConnectionReturn,
        pendingHubDiscard = state.pendingHubDiscard,
        dismissedComposerOptions = state.dismissedComposerOptions,
        attachmentPicker = state.attachmentPicker,
        openComposerAttachment = state.openComposerAttachment,
        updateToolbarAction = state.updateToolbarAction,
        workflowPositions = state.chrome.workflowPositions,
        workflowReturnFocus = state.chrome.workflowReturnFocus,
        connectorReturnFocus = state.chrome.connectorReturnFocus,
        computersReturnFocus = state.chrome.computersReturnFocus,
        artifactSaveLauncher = state.chrome.artifactSaveLauncher,
        listUndoFocus = state.chrome.listUndoFocus,
        pendingComposerEntry = state.pendingComposerEntry,
    )

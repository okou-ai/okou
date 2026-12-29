package ai.okou.android

import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.chat.ChatAttachmentPicker
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeReading
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.NewProjectChild
import ai.okou.android.chat.PendingComposerEntry
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.HubArtifactVisit
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import android.content.Intent
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State

/**
 * The outer transition retains all panes together. Routing and chrome belong to the displayed
 * frame. Observable inputs remain handles so only their readers subscribe to content changes.
 */
@Stable
internal data class WorkspaceFrameSnapshot(
    val listWidth: Int?,
    val showList: Boolean,
    val showDetail: Boolean,
    val phoneHubDetailVisible: Boolean,
    val recoveryAbovePanes: Boolean,
    val animateNavigation: Boolean,
    val animateDetail: Boolean,
    val panePredictiveBack: WorkspacePaneBack?,
    val detailBackStack: List<WorkspaceDetailRoute>,
    val detailBackAction: (() -> Unit)?,
    val codePane: WorkspacePane?,
    val retainedCodeVisit: ConversationCodeVisit?,
    val list: WorkspaceListPaneSnapshot,
    val conversation: WorkspaceConversationSnapshot,
    val hubDetail: WorkspaceHubDetailSnapshot,
)

/** The directory list and its detail must agree on the same selection, including during Back. */
@Stable
internal data class WorkspaceDirectorySnapshot(
    val artifactVisit: HubArtifactVisit,
    val workflowRoute: WorkflowsRoute,
    val selectedWorkflowId: String?,
    val handoffPending: Boolean,
    val workflowDraftError: WorkflowDraftError?,
    val connectorScope: ConnectorDirectoryScope,
    val connectorBrowseFilter: ConnectorBrowseFilter?,
    val selectedComputerId: String?,
)

@Stable
internal data class WorkspaceListPaneSnapshot(
    val inputs: WorkspaceInputs,
    val listWidth: Int?,
    val windowWidthDp: Int,
    val workspaceReady: Boolean,
    val animateNavigation: Boolean,
    val showHomeToolbar: Boolean,
    val selectedChatId: String?,
    val awaitingProjectChildren: State<Map<String, NewProjectChild>>,
    val forYouVisible: Boolean,
    val chatFromWorkflows: Boolean,
    val updateAvailable: Boolean,
    val listUndoFocus: DirectoryReturnFocus,
    val searchOpen: Boolean,
    val returnToSearch: Boolean,
    val searchPredictiveBackEnabled: Boolean,
    val activeHubSearch: ChatSearchState,
    val searchError: FeedbackReceipt<String>?,
    val searchEnabled: Boolean,
    val restoreSearchFocus: Boolean,
    val directory: WorkspaceDirectorySnapshot,
    val artifactSelectedId: String?,
    val connectorRowTarget: ConnectorTarget?,
    val connectorCategory: String?,
    val computersScope: ComputersDirectoryScope,
    val searchWorkflowsAvailable: Boolean,
    val searchArtifactsAvailable: Boolean,
    val searchConnectorsAvailable: Boolean,
    val searchComputersAvailable: Boolean,
    val workflowReturnFocus: DirectoryReturnFocus,
    val connectorReturnFocus: DirectoryReturnFocus,
    val computersReturnFocus: DirectoryReturnFocus,
)

@Stable
internal data class WorkspaceConversationSnapshot(
    val inputs: WorkspaceInputs,
    val listWidth: Int?,
    val workspaceReady: Boolean,
    val session: WorkspaceConversationSession,
    val detailBarMetrics: WorkspaceDetailBarMetrics,
    val queue: WorkspaceQueueState,
    val target: WorkspaceTarget,
    val thread: ConfirmedChat?,
    val backStep: WorkspaceBackStep,
    val subpageHandlesBack: Boolean,
    val showWorkspaceBack: Boolean,
    val deepLinkEpoch: Int,
    val codeReading: ConversationCodeReading,
    val artifactSource: String?,
    val chatArtifactFocusKey: String?,
    val findTarget: ConversationFindTarget?,
    val linkReturns: List<ConversationLinkReturn>,
    val linkPosition: ConversationLinkPosition?,
    val recoveryNewChatOrigin: WorkspaceNavigation?,
    val chatFromWorkflows: Boolean,
    val searchMessageAnchor: SearchMessageAnchor?,
    val dismissedComposerOptions: List<String>,
    val attachmentPicker: ChatAttachmentPicker?,
    val openComposerAttachment: ((ChatAttachmentReference) -> Unit)?,
    val pendingComposerEntry: PendingComposerEntry?,
) {
    val linkedFrom: ConversationLinkReturn?
        get() = linkReturns.lastOrNull()
}

@Stable
internal data class WorkspaceHubDetailSnapshot(
    val inputs: WorkspaceInputs,
    val wide: Boolean,
    val workspaceReady: Boolean,
    val directory: WorkspaceDirectorySnapshot,
    val selectedConnector: ConnectorTarget?,
    val workflowHandlesBack: Boolean,
    val workflowPositions: List<LazyListState>,
    val workflowConnectionReturn: WorkflowConnectorVisit?,
    val pendingHubDiscard: (() -> Unit)?,
    val detailHubArtifactId: String?,
    val detailArtifactFromAllSearch: Boolean,
    val openingHubMode: ArtifactPreviewMode,
    val artifactSaveLauncher: ActivityResultLauncher<Intent>?,
)

internal fun snapshotWorkspaceFrame(
    state: WorkspaceState,
    session: WorkspaceConversationSession,
    detailBarMetrics: WorkspaceDetailBarMetrics,
    queue: WorkspaceQueueState,
    backNavigation: WorkspaceBackNavigation,
): WorkspaceFrameSnapshot {
    val inputs = state.inputs
    val listWidth = state.listWidth
    val wide = listWidth != null
    val workspaceReady = state.workspaceReady
    val animateNavigation = state.animateNavigation
    val target = state.target
    val hub = state.hub
    val showList = state.showList
    val chatFromWorkflows = state.chatFromWorkflows
    val codePane =
        when {
            state.codeVisit == null -> null
            state.expandedCode -> WorkspacePane.ExpandedCode
            else -> WorkspacePane.Detail
        }
    val directory =
        WorkspaceDirectorySnapshot(
            artifactVisit = state.artifactVisit,
            workflowRoute = state.workflowRoute,
            selectedWorkflowId = hub.hubSelectedWorkflowId,
            handoffPending = state.handoffPending,
            workflowDraftError = state.workflowDraftError,
            connectorScope = state.connectorDirectory.scope,
            connectorBrowseFilter = hub.connectorBrowseFilter,
            selectedComputerId = hub.hubSelectedComputerId,
        )
    return WorkspaceFrameSnapshot(
        listWidth = listWidth,
        showList = showList,
        showDetail =
            hub.hubShowingDirectoryDetail ||
                session.wideWelcome ||
                codePane != null ||
                (!hub.workspaceSearchOpen && target != WorkspaceTarget.List) ||
                (inputs.models.chats != null && wide),
        phoneHubDetailVisible = hub.phoneHubDetailVisible,
        recoveryAbovePanes = !showList && !(hub.workspaceSearchOpen && hub.phoneHubDetailVisible),
        animateNavigation = animateNavigation,
        animateDetail =
            animateNavigation &&
                codePane != WorkspacePane.ExpandedCode &&
                !session.conversationMissing &&
                !state.lostInMemoryArtifactPreview,
        panePredictiveBack = backNavigation.panePredictiveBack,
        detailBackStack = backNavigation.detailBackStack,
        detailBackAction = backNavigation.detailBackAction,
        codePane = codePane,
        retainedCodeVisit = state.retainedCodeVisit,
        list =
            WorkspaceListPaneSnapshot(
                inputs = inputs,
                listWidth = listWidth,
                windowWidthDp = state.windowWidthDp,
                workspaceReady = workspaceReady,
                animateNavigation = animateNavigation,
                showHomeToolbar = detailBarMetrics.showHomeToolbar,
                selectedChatId = session.detailConversationId.takeIf { wide },
                awaitingProjectChildren = session.awaitingProjectChildrenState,
                forYouVisible = state.forYouVisible,
                chatFromWorkflows = chatFromWorkflows,
                updateAvailable = state.updateAvailable,
                listUndoFocus = state.chrome.listUndoFocus,
                searchOpen = hub.workspaceSearchOpen,
                returnToSearch =
                    target != WorkspaceTarget.List &&
                        hub.artifactSource == null &&
                        returnSearchRoute(state.navigation.search, wide).isOpen,
                searchPredictiveBackEnabled = backNavigation.searchPredictiveBackEnabled,
                activeHubSearch = state.activeHubSearch,
                searchError = state.listNavigationError.takeIf { state.searchPaneVisible },
                searchEnabled =
                    !state.connectorBlocksSearch &&
                        backNavigation.workflowGuards?.let { !it.editing && !it.writing } != false,
                restoreSearchFocus = hub.selectedHubDetail == null,
                directory = directory,
                artifactSelectedId = hub.hubSelectedArtifactId,
                connectorRowTarget = state.connectorDirectory.target,
                connectorCategory = state.connectorDirectory.category,
                computersScope = state.computersDirectory.scope,
                searchWorkflowsAvailable = hub.searchWorkflowsAvailable,
                searchArtifactsAvailable = hub.searchArtifactsAvailable,
                searchConnectorsAvailable = hub.searchConnectorsAvailable,
                searchComputersAvailable = hub.searchComputersAvailable,
                workflowReturnFocus = state.chrome.workflowReturnFocus,
                connectorReturnFocus = state.chrome.connectorReturnFocus,
                computersReturnFocus = state.chrome.computersReturnFocus,
            ),
        conversation =
            WorkspaceConversationSnapshot(
                inputs = inputs,
                listWidth = listWidth,
                workspaceReady = workspaceReady,
                session = session,
                detailBarMetrics = detailBarMetrics,
                queue = queue,
                target = target,
                thread = state.thread,
                backStep = backNavigation.backStep,
                subpageHandlesBack = backNavigation.detailBackAction == null,
                showWorkspaceBack = state.showWorkspaceBack,
                deepLinkEpoch = state.deepLinkEpoch,
                codeReading = state.codeReading,
                artifactSource = hub.artifactSource,
                chatArtifactFocusKey = state.navigation.chatArtifactFocusKey,
                findTarget = state.findVisit?.target,
                linkReturns = state.linkReturns,
                linkPosition = state.linkPosition,
                recoveryNewChatOrigin = state.recoveryNewChatOrigin,
                chatFromWorkflows = chatFromWorkflows,
                searchMessageAnchor = state.searchMessageAnchor,
                dismissedComposerOptions = state.dismissedComposerOptions,
                attachmentPicker = state.attachmentPicker,
                openComposerAttachment = state.openComposerAttachment,
                pendingComposerEntry = state.pendingComposerEntry,
            ),
        hubDetail =
            WorkspaceHubDetailSnapshot(
                inputs = inputs,
                wide = wide,
                workspaceReady = workspaceReady,
                directory = directory,
                selectedConnector = hub.hubSelectedConnectorTarget,
                workflowHandlesBack = backNavigation.hubWorkflowHandlesBack,
                workflowPositions = state.chrome.workflowPositions,
                workflowConnectionReturn = state.workflowConnectionReturn,
                pendingHubDiscard = state.pendingHubDiscard,
                detailHubArtifactId = state.detailHubArtifactId,
                detailArtifactFromAllSearch = state.detailArtifactFromAllSearch,
                openingHubMode = state.openingHubMode,
                artifactSaveLauncher = state.chrome.artifactSaveLauncher,
            ),
    )
}

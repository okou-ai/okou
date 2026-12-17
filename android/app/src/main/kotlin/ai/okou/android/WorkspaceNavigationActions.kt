package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactChatSourceRequest
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactPreviewEdge
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.previewMode
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationCodeReading
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.ConversationShareVisit
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.chat.SearchConnectorHit
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.SearchWorkflowHit
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.rowActions
import ai.okou.android.chat.triggerFocusMessage
import ai.okou.android.connectors.ConnectorAccountTarget
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.state.ArtifactCatalogOpening
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ChatConnectorVisit
import ai.okou.android.state.ChatSearchHost
import ai.okou.android.state.ConnectorDirectoryState
import ai.okou.android.state.ConversationFindHost
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.ConversationUiState
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.HubArtifactNavigation
import ai.okou.android.state.HubArtifactVisit
import ai.okou.android.state.SavedStatePolicy
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowChatReturn
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowDraftReturn
import ai.okou.android.state.WorkflowScope
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspacePageState
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.inlineArtifactPageKey
import ai.okou.android.workflows.WorkflowModel
import android.content.Context
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.SoftwareKeyboardController
import kotlin.time.Clock

internal data class ChatMoveTarget(val threadId: String, val fromList: Boolean)

internal data class WorkspaceActionStrings(
    val linkUnavailable: String,
    val browserUnavailable: String,
    val mailAppUnavailable: String,
    val workflowCreationPrompt: String,
)

internal class WorkspaceActionContext(
    val chats: ChatListModel?,
    val listOwner: ChatListModel?,
    val composer: ChatComposerModel?,
    val artifacts: ArtifactCatalogModel?,
    val chatArtifacts: ArtifactCatalogModel?,
    val connectors: ConnectorModel?,
    val workflows: WorkflowModel?,
    val hasForYou: Boolean,
    val namePresentation: WorkspaceNamePresentation?,
    val listState: State<ChatListUiState>,
    val listWidth: Int?,
    val workspaceReady: Boolean,
    val codeReading: ConversationCodeReading,
    val focus: FocusManager,
    val keyboard: SoftwareKeyboardController?,
    val returnInputMode: InputModeManager,
    val context: Context,
    val strings: WorkspaceActionStrings,
    val dismissHostOverlays: () -> Unit,
    val cancelNotificationRouting: () -> Unit,
    val activeShare: ConversationShareVisit?,
    val handoffPending: Boolean,
    val showChatList: Boolean,
    val chatFromWorkflows: Boolean,
    val navigationState: MutableState<WorkspaceNavigation>,
    val workflowOriginState: MutableState<WorkspaceNavigation>,
    val workflowRouteState: MutableState<WorkflowsRoute>,
    val workflowChatReturnsState: MutableState<List<WorkflowChatReturn>>,
    val workflowReturnDepthState: MutableIntState,
    val linkReturnsState: MutableState<List<ConversationLinkReturn>>,
    val linkDepthState: MutableIntState,
    val linkGenerationState: MutableIntState,
    val deepLinkEpochState: MutableIntState,
    val recoveryNewChatOriginState: MutableState<WorkspaceNavigation?>,
    val linkPositionState: MutableState<ConversationLinkPosition?>,
    val linkFocusKeyState: MutableState<String?>,
    val chatConnectorVisitState: MutableState<ChatConnectorVisit?>,
    val connectorPermissionsReturnKeyState: MutableState<String?>,
    val dismissedComposerOptionsState: MutableState<List<String>>,
    val workflowConnectorVisitState: MutableState<WorkflowConnectorVisit?>,
    val workflowConnectionReturnState: MutableState<WorkflowConnectorVisit?>,
    val connectorDirectory: ConnectorDirectoryState,
    val connectorPosition: LazyListState,
    val connectorReturnFocus: DirectoryReturnFocus,
    val connectorOpeningRowState: MutableState<DirectoryOpeningRow?>,
    val enteredConnectorDirectoryState: MutableState<Boolean>,
    val enteredConnectorConnectedState: MutableState<Boolean>,
    val workflowPageState: WorkspacePageState,
    val workflowDirectoryPosition: LazyListState,
    val workflowReturnFocus: DirectoryReturnFocus,
    val workflowOpeningRowState: MutableState<DirectoryOpeningRow?>,
    val hubArtifacts: HubArtifactNavigation,
    val artifactRefreshAnnouncements: PaneReadAnnouncements,
    val previousArtifactQueryState: MutableState<ArtifactQuery>,
    val resourcesPageState: WorkspacePageState,
    val inlineArtifactPageState: WorkspacePageState,
    val findHost: ConversationFindHost,
    val manageConnectorsSearch: ChatSearchHost,
    val focusSearchState: MutableState<Boolean>,
    val searchEntryFocusedState: MutableState<Boolean>,
    val restoreSearchFocusState: MutableState<Boolean>,
    val restoreSettingsFocusState: MutableState<Boolean>,
    val restoreForYouEntryState: MutableState<Boolean>,
    val restoreConversationActionsFocusState: MutableState<Boolean>,
    val restoreShareFocusState: MutableState<Boolean>,
    val restoreModelAccountsFailureIdState: MutableState<String?>,
    val workflowDraftErrorState: MutableState<WorkflowDraftError?>,
    val pendingHubDiscardState: MutableState<(() -> Unit)?>,
    val pendingPermissionExitState: MutableState<(() -> Unit)?>,
    val confirmingProjectDeleteState: MutableState<String?>,
    val moveTargetState: MutableState<ChatMoveTarget?>,
    val moveFocusState: MutableState<ProjectMoveFocus?>,
    val shareEpochState: MutableIntState,
    val composerOverlayDismissState: MutableIntState,
    val conversations: ConversationUiState,
    val hubChatReturn: ArtifactChatReturnState,
    val chatDocumentReturn: ArtifactChatReturnState,
    val conversationNavigationErrors: SnapshotStateList<ConversationNavigationError>,
    val unavailableTriggerLinksState: MutableState<Set<ConversationLink>>,
)

@Stable
internal class WorkspaceNavigationActions(private val contextState: State<WorkspaceActionContext>) {
    private val ctx: WorkspaceActionContext
        get() = contextState.value

    private fun currentTarget(c: WorkspaceActionContext = ctx): WorkspaceTarget =
        resolveWorkspaceTarget(
            requested = navigationTarget(c.navigationState.value),
            hasListOwner = c.listOwner != null,
            hasComposer = c.composer != null,
            hasForYou = c.hasForYou,
        )

    private fun currentThreads(c: WorkspaceActionContext = ctx): List<ConfirmedChat> =
        c.listState.value.threads

    private fun currentActiveThread(c: WorkspaceActionContext = ctx): ConfirmedChat? {
        val chatId = (currentTarget(c) as? WorkspaceTarget.Chat)?.id ?: return null
        return currentThreads(c).visibleChat(chatId)
    }

    private fun isManagingChatConnectors(c: WorkspaceActionContext = ctx): Boolean =
        c.chatConnectorVisitState.value != null && c.chatConnectorVisitState.value?.slug == null

    private fun isShowingDirectConnector(c: WorkspaceActionContext = ctx): Boolean =
        (c.workflowConnectorVisitState.value?.slug ?: c.chatConnectorVisitState.value?.slug) != null

    private fun isShowingDirectWorkflow(c: WorkspaceActionContext = ctx): Boolean =
        !isShowingDirectConnector(c) &&
            opensWorkflowDirectly(
                route = c.workflowRouteState.value,
                searchOpen = c.navigationState.value.search.isOpen,
                managingChatConnectors = isManagingChatConnectors(c),
            )

    private fun isWorkspaceActive(c: WorkspaceActionContext = ctx): Boolean =
        c.navigationState.value.settings == null &&
            !isShowingDirectConnector(c) &&
            !isShowingDirectWorkflow(c)

    private fun isWorkspaceSearchOpen(c: WorkspaceActionContext = ctx): Boolean =
        c.navigationState.value.artifacts?.sourceId == null &&
            (c.navigationState.value.search.isOpen || isManagingChatConnectors(c))

    private fun isSearchActive(c: WorkspaceActionContext = ctx): Boolean =
        isWorkspaceActive(c) && isWorkspaceSearchOpen(c)

    private fun currentSearchHost(c: WorkspaceActionContext = ctx): ChatSearchHost =
        if (isManagingChatConnectors(c)) c.manageConnectorsSearch else c.hubArtifacts.active.search

    private fun currentSelectedHubDetail(c: WorkspaceActionContext = ctx): HubDetailKind? {
        val searchOpen = isWorkspaceSearchOpen(c)
        val nav = c.navigationState.value
        val artifactPage = c.hubArtifacts.active.page
        val route = c.workflowRouteState.value
        val hubSelectedArtifactId =
            (nav.artifacts?.searchResultId ?: artifactPage.selectedId).takeIf { searchOpen }
        val hubSelectedWorkflowId =
            route.id.takeIf {
                searchOpen &&
                    route.mode == WorkflowsMode.Directory &&
                    !opensWorkflowDirectly(
                        route = route,
                        searchOpen = nav.search.isOpen,
                        managingChatConnectors = isManagingChatConnectors(c),
                    )
            }
        val hubSelectedConnectorSlug = c.connectorDirectory.slug.takeIf { searchOpen }
        return resolveSelectedHubDetail(
            hubSelectedWorkflowId = hubSelectedWorkflowId,
            hubSelectedConnectorSlug = hubSelectedConnectorSlug,
            hubSelectedArtifactId = hubSelectedArtifactId,
        )
    }

    private fun isChatFromWorkflows(c: WorkspaceActionContext = ctx): Boolean =
        c.workflows != null && c.workflowRouteState.value.mode == WorkflowsMode.Chat

    private fun currentFindVisit(c: WorkspaceActionContext = ctx): ConversationFindVisit? {
        val activeChatId = (currentTarget(c) as? WorkspaceTarget.Chat)?.id
        return c.findHost.visit?.takeIf { c.listOwner != null && it.threadId == activeChatId }
    }

    fun dismissComposerOptionsFor(composerKey: String?) {
        val c = ctx
        c.dismissedComposerOptionsState.value =
            appendDismissedComposerOption(
                c.dismissedComposerOptionsState.value,
                composerKey,
                SavedStatePolicy.CONVERSATION_STATES,
            )
    }

    fun syncWorkflowDestination(route: WorkflowsRoute, open: Boolean) {
        val c = ctx
        c.workflows?.let {
            if (open) it.select(route.id, route.tab)
            it.visibilityChanged(
                open,
                retainCurrentVisit = c.workflowConnectionReturnState.value != null,
            )
        }
    }

    fun changeWorkflowRoute(route: WorkflowsRoute) {
        val c = ctx
        if (route != c.workflowRouteState.value) c.workflowConnectionReturnState.value = null
        val routeOpen =
            isWorkflowDestinationOpen(
                route = route,
                showingDirectConnector = isShowingDirectConnector(c),
                searchActive = isSearchActive(c),
                searchType = currentSearchHost(c).visit.type,
                searchOpen = c.navigationState.value.search.isOpen,
                managingChatConnectors = isManagingChatConnectors(c),
            )
        syncWorkflowDestination(route, routeOpen)
        c.workflowRouteState.value = route
    }

    fun retainWorkflowPage(id: String): Boolean {
        val c = ctx
        return c.workflowRouteState.value.id == id ||
            c.workflowChatReturnsState.value.any { it.route.id == id }
    }

    fun retainInlineArtifactPage(stateKey: String): Boolean {
        val c = ctx
        return c.navigationState.value.inlineArtifactPageKey() == stateKey ||
            c.linkReturnsState.value.any { it.navigation.inlineArtifactPageKey() == stateKey }
    }

    fun retainResourcesPage(threadId: String): Boolean {
        val c = ctx
        return c.navigationState.value.chatResourcesId == threadId ||
            c.linkReturnsState.value.any { it.navigation.chatResourcesId == threadId }
    }

    fun retainHubArtifactPreview(visit: HubArtifactVisit, id: String): Boolean {
        val c = ctx
        return c.hubArtifacts.retainsPreview(
            visit,
            id,
            c.navigationState.value.artifacts?.searchResultId,
        )
    }

    fun removeSavedArtifactPreview(id: String?) {
        if (id != null) ctx.hubArtifacts.active.previews.removeState(id)
    }

    fun removeSavedWorkflowDetail(id: String?) {
        val c = ctx
        if (id != null && c.workflowChatReturnsState.value.none { it.route.id == id }) {
            c.workflowPageState.removeState("workflow:$id")
        }
    }

    fun replaceWorkflowReturns(returns: List<WorkflowChatReturn>, depth: Int = 0) {
        val c = ctx
        val retired = c.workflowChatReturnsState.value
        c.workflowChatReturnsState.value = returns
        c.workflowReturnDepthState.intValue = depth
        for (entry in retired) {
            val id = entry.route.id ?: continue
            if (!retainWorkflowPage(id)) c.workflowPageState.removeState("workflow:$id")
        }
    }

    fun retireLinkPages(links: List<ConversationLinkReturn>) {
        val c = ctx
        val keys =
            collectRetiredLinkPageKeys(
                retired = links,
                currentNavigation = c.navigationState.value,
                remainingReturns = c.linkReturnsState.value,
            )
        for (id in keys.resourcesThreadIds) {
            c.resourcesPageState.removeState(resourcesPageKey(id))
        }
        for (key in keys.inlineArtifactKeys) {
            c.inlineArtifactPageState.removeState(key)
        }
    }

    fun clearConversationLinks() {
        val c = ctx
        c.recoveryNewChatOriginState.value = null
        c.conversationNavigationErrors.clear()
        c.chatDocumentReturn.clearPending()
        if (c.linkReturnsState.value.isNotEmpty()) {
            val retired = c.linkReturnsState.value
            c.linkReturnsState.value = emptyList()
            c.linkDepthState.intValue = 0
            c.linkGenerationState.intValue++
            retireLinkPages(retired)
        }
        c.linkPositionState.value = null
        c.linkFocusKeyState.value = null
    }

    fun openChatArtifact(link: String, focusKey: String?, visit: ArtifactPreviewVisit? = null) {
        val c = ctx
        c.cancelNotificationRouting()
        c.focus.clearFocus()
        c.keyboard?.hide()
        c.chatDocumentReturn.clearPending()
        c.chatArtifacts?.showArtifactVisit(visit)
        c.navigationState.value =
            c.navigationState.value.copy(chatArtifactLink = link, chatArtifactFocusKey = focusKey)
    }

    fun clearChatArtifactFocus() {
        val current = ctx
        current.navigationState.value =
            current.navigationState.value.copy(
                chatArtifactLink = null,
                chatArtifactFocusKey = null,
            )
    }

    fun closeFind(returnToActions: Boolean = false) {
        val c = ctx
        val find = currentFindVisit(c) ?: return
        if (find.inputFocused) {
            c.focus.clearFocus()
            c.keyboard?.hide()
        }
        if (returnToActions) c.restoreConversationActionsFocusState.value = find.restoreActionsFocus
        c.findHost.visit = null
    }

    fun clearArtifactSelection() {
        val c = ctx
        val artifactPage = c.hubArtifacts.active.page
        val nav = c.navigationState.value
        removeSavedArtifactPreview(nav.artifacts?.searchResultId ?: artifactPage.selectedId)
        artifactPage.selectedId = null
        artifactPage.openingRow = null
        artifactPage.catalogOpening = null
        artifactPage.restoreSourceArtifactId = null
        c.hubChatReturn.clearPending()
        c.artifacts?.showArtifactVisit(null)
        c.artifacts?.select(null)
        if (nav.artifacts != null) {
            c.navigationState.value = nav.copy(artifacts = null)
        }
    }

    fun clearConnectorSelection() {
        val c = ctx
        c.pendingPermissionExitState.value = null
        c.connectorOpeningRowState.value = null
        c.connectorDirectory.slug = null
        c.connectors?.select(null)
    }

    fun clearWorkflowDraftReturn(draftReturn: WorkflowDraftReturn?) {
        val c = ctx
        val route = c.workflowRouteState.value
        if (
            route.mode == WorkflowsMode.Directory &&
                draftReturn?.restoreFocus == true &&
                route.draftReturn == draftReturn
        ) {
            c.workflowRouteState.value = route.copy(draftReturn = null)
        }
    }

    fun cancelWorkflowDraftHandoff() {
        clearWorkflowDraftReturn(ctx.workflows?.cancelDraftHandoff()?.draftReturn)
    }

    fun clearHubWorkflowSelection() {
        val c = ctx
        cancelWorkflowDraftHandoff()
        c.workflowOpeningRowState.value = null
        val route = c.workflowRouteState.value
        if (route.mode == WorkflowsMode.Directory && route.id != null) {
            removeSavedWorkflowDetail(route.id)
            changeWorkflowRoute(
                route.copy(
                    id = null,
                    tab = WorkflowTab.Instructions,
                    draftReturn = null,
                ),
            )
        }
    }

    fun clearHubDetails(
        keepWorkflow: Boolean = false,
        keepArtifact: Boolean = false,
        keepConnector: Boolean = false,
    ) {
        if (!keepWorkflow) clearHubWorkflowSelection()
        if (!keepArtifact) clearArtifactSelection()
        if (!keepConnector) clearConnectorSelection()
    }

    fun activeHubConnectorPermissions(): ConnectorUiState? {
        val c = ctx
        return c.connectors?.uiState?.value?.takeIf {
            isSearchActive(c) &&
                currentSelectedHubDetail(c) == HubDetailKind.Connector &&
                it.permissionsOpen
        }
    }

    fun guardHubEdit(action: () -> Unit): Boolean {
        val c = ctx
        val currentConnector = activeHubConnectorPermissions()
        if (currentConnector?.permissionSave == ConnectorPermissionSave.Saving) return false
        if (currentConnector?.permissionSavePlan(Clock.System.now()) != null) {
            c.pendingPermissionExitState.value = action
            return false
        }
        val current = c.workflows?.state?.value
        if (current?.writing == true) return false
        if (current?.editing?.draft?.changed == true) {
            c.pendingHubDiscardState.value = action
            return false
        }
        if (current?.editing != null) c.workflows.edit(null)
        action()
        return true
    }

    fun closeResources(
        returnToActions: Boolean = false,
        returnToCard: Boolean = false,
        preservePage: Boolean = false,
    ) {
        val c = ctx
        c.composer?.closeDraftPreview(restoreFocus = false)
        val nav = c.navigationState.value
        if (nav.chatArtifactLink != null) {
            val pageKey = nav.inlineArtifactPageKey()
            val savedFocus = nav.chatArtifactFocusKey.takeIf { returnToCard }
            val inlineLinkFocus =
                savedFocus?.takeIf { it.startsWith("link/") }?.removePrefix("link/")
            if (inlineLinkFocus != null) c.linkFocusKeyState.value = inlineLinkFocus
            c.navigationState.value =
                nav.copy(
                    chatArtifactLink = null,
                    chatArtifactFocusKey = if (inlineLinkFocus != null) null else savedFocus,
                )
            if (!preservePage) {
                c.chatDocumentReturn.clearPending()
                c.chatArtifacts?.showArtifactVisit(null)
                c.chatArtifacts?.select(null)
                if (
                    pageKey != null &&
                        c.linkReturnsState.value.none {
                            it.navigation.inlineArtifactPageKey() == pageKey
                        }
                ) {
                    c.inlineArtifactPageState.removeState(pageKey)
                }
            }
        }
        val updatedNav = c.navigationState.value
        if (!returnToCard && updatedNav.chatArtifactFocusKey != null) {
            c.navigationState.value = updatedNav.copy(chatArtifactFocusKey = null)
        }
        val resourcesThread = c.navigationState.value.chatResourcesId ?: return
        if (!returnToActions) c.restoreConversationActionsFocusState.value = false
        c.navigationState.value = c.navigationState.value.copy(chatResourcesId = null)
        if (!preservePage) {
            c.chatDocumentReturn.clearPending()
            c.chatArtifacts?.showArtifactVisit(null)
            c.chatArtifacts?.select(null)
            if (
                c.linkReturnsState.value.none {
                    it.navigation.chatResourcesId == resourcesThread
                }
            ) {
                c.resourcesPageState.removeState(resourcesPageKey(resourcesThread))
            }
        }
    }

    fun releaseSearchFocus() {
        val c = ctx
        c.focus.clearFocus()
        c.keyboard?.hide()
        c.focusSearchState.value = false
    }

    fun resetHubWorkflowRoute() {
        val c = ctx
        val route = c.workflowRouteState.value
        if (route.mode == WorkflowsMode.Directory) {
            removeSavedWorkflowDetail(route.id)
            changeWorkflowRoute(WorkflowsRoute())
        }
    }

    fun resetHubTransientState(
        preserveArtifactPage: Boolean = false,
        artifactId: String? =
            ctx.navigationState.value.artifacts?.searchResultId
                ?: ctx.hubArtifacts.active.page.selectedId,
    ) {
        val c = ctx
        cancelWorkflowDraftHandoff()
        c.pendingHubDiscardState.value = null
        c.pendingPermissionExitState.value = null
        c.previousArtifactQueryState.value = ArtifactQuery()
        c.artifactRefreshAnnouncements.retain(emptyList())
        if (!preserveArtifactPage) {
            c.hubArtifacts.active.reset(artifactId)
            c.hubChatReturn.clearPending()
        }
        c.artifacts?.showArtifactVisit(null)
        c.artifacts?.select(null)
        c.connectorOpeningRowState.value = null
        c.connectorReturnFocus.cancel()
        c.connectorPosition.requestScrollToItem(0)
        c.connectorDirectory.reset()
        c.connectors?.select(null)
        c.workflowOpeningRowState.value = null
        c.workflowReturnFocus.cancel()
        c.workflowDirectoryPosition.requestScrollToItem(0)
        c.workflowDraftErrorState.value = null
        resetHubWorkflowRoute()
    }

    fun closeSearchNow() {
        val c = ctx
        c.cancelNotificationRouting()
        releaseSearchFocus()
        val artifactId =
            c.navigationState.value.artifacts?.searchResultId
                ?: c.hubArtifacts.active.page.selectedId
        val managing = isManagingChatConnectors(c)
        val activeSearchHost = currentSearchHost(c)
        resetHubTransientState(artifactId = artifactId)
        activeSearchHost.reset()
        if (managing) {
            c.chatConnectorVisitState.value = null
            c.hubArtifacts.takeConnectorSource()?.let { source ->
                c.navigationState.value = source
                c.artifacts?.previewStore?.finishSourceDetour(restore = true)
            }
        } else {
            c.restoreSearchFocusState.value = true
            c.navigationState.value =
                c.navigationState.value.copy(search = SearchRoute.Closed, artifacts = null)
        }
    }

    fun closeSearch() {
        guardHubEdit { closeSearchNow() }
    }

    fun closeCodeReader() {
        val c = ctx
        c.cancelNotificationRouting()
        c.codeReading.close()
        if (c.listWidth == null && isSearchActive(c)) {
            releaseSearchFocus()
            c.navigationState.value =
                c.navigationState.value.copy(search = SearchRoute.ReturnOnBack)
        }
    }

    fun openSearch() {
        val c = ctx
        // Capture current target before clearArtifactSelection() removes artifacts.sourceId.
        val preservedTarget = currentTarget(c)
        val hadArtifactSource = c.navigationState.value.artifacts?.sourceId != null
        c.cancelNotificationRouting()
        closeResources()
        if (hadArtifactSource) {
            c.linkPositionState.value = null
            clearArtifactSelection()
        }
        c.restoreSearchFocusState.value = c.searchEntryFocusedState.value
        c.focus.clearFocus()
        c.restoreModelAccountsFailureIdState.value = null
        resetHubTransientState()
        c.hubArtifacts.active.search.reset()
        c.focusSearchState.value = true
        c.navigationState.value =
            c.navigationState.value.copy(
                target = preservedTarget,
                settings = null,
                settingsReturnDirectly = false,
                search = SearchRoute.Open,
                artifacts = null,
            )
    }

    fun openWorkflows(
        id: String,
        tab: WorkflowTab = WorkflowTab.Instructions,
        sourceRow: String? = null,
        triggerSource: ConversationLinkSource? = null,
    ) {
        val c = ctx
        c.cancelNotificationRouting()
        c.focus.clearFocus()
        c.keyboard?.hide()
        val transition =
            buildOpenWorkflowTransition(
                currentRoute = c.workflowRouteState.value,
                currentOrigin = c.workflowOriginState.value,
                currentNavigation = c.navigationState.value,
                currentReturns = c.workflowChatReturnsState.value,
                currentReturnDepth = c.workflowReturnDepthState.intValue,
                workflowId = id,
                tab = tab,
                sourceRow = sourceRow,
                triggerSource = triggerSource,
            )
        replaceWorkflowReturns(transition.nextReturns, transition.nextReturnDepth)
        c.workflowOriginState.value = transition.nextOrigin
        c.workflowDraftErrorState.value = null
        transition.evictedWorkflowId?.let(::removeSavedWorkflowDetail)
        changeWorkflowRoute(transition.nextRoute)
    }

    fun finishWorkflowArtifactSource(restore: Boolean) {
        val c = ctx
        val selectedId =
            c.navigationState.value.artifacts?.searchResultId
                ?: c.hubArtifacts.active.page.selectedId
        if (c.hubArtifacts.finishWorkflowDraft(selectedId, restore)) {
            c.artifacts?.previewStore?.finishSourceDetour(restore)
        }
    }

    fun replaceHubWorkflowOrigin() {
        val c = ctx
        finishWorkflowArtifactSource(restore = false)
        replaceWorkflowReturns(emptyList())
        c.workflowOriginState.value = c.navigationState.value
    }

    fun closeWorkflows(restoreSource: Boolean = true) {
        val c = ctx
        cancelWorkflowDraftHandoff()
        c.workflowConnectionReturnState.value = null
        val transition =
            buildCloseWorkflowTransition(
                currentRoute = c.workflowRouteState.value,
                currentOrigin = c.workflowOriginState.value,
                currentNavigation = c.navigationState.value,
                currentReturns = c.workflowChatReturnsState.value,
                currentReturnDepth = c.workflowReturnDepthState.intValue,
                restoreSource = restoreSource,
            )
        transition.restoreLinkPosition?.let { c.linkPositionState.value = it }
        transition.restoreLinkFocusKey?.let { c.linkFocusKeyState.value = it }
        c.workflowOriginState.value = transition.nextOrigin
        changeWorkflowRoute(transition.nextRoute)
        replaceWorkflowReturns(transition.nextReturns, transition.nextReturnDepth)
        transition.evictClosedId?.let(::removeSavedWorkflowDetail)
        if (transition.finishArtifactSource) finishWorkflowArtifactSource(restore = false)
    }

    fun leaveWorkflowChat() {
        if (isChatFromWorkflows()) closeWorkflows(restoreSource = false)
    }

    fun returnToWorkflows() {
        val c = ctx
        clearConversationLinks()
        c.composer?.closeDraftPreview(restoreFocus = false)
        if (c.workflowOriginState.value.artifacts?.sourceId != null) {
            finishWorkflowArtifactSource(restore = true)
        }
        c.navigationState.value = c.workflowOriginState.value
        changeWorkflowRoute(workflowReturnRoute(c.workflowRouteState.value, c.listWidth != null))
    }

    fun openSearchArtifact(searchResultId: String, visit: ArtifactPreviewVisit? = null) {
        val c = ctx
        c.cancelNotificationRouting()
        closeResources()
        val artifactPage = c.hubArtifacts.active.page
        val previousId =
            c.navigationState.value.artifacts?.searchResultId ?: artifactPage.selectedId
        if (searchResultId != previousId) {
            removeSavedArtifactPreview(previousId)
        }
        clearHubDetails(keepArtifact = true)
        releaseSearchFocus()
        artifactPage.restoreSourceArtifactId = null
        c.hubChatReturn.clearPending()
        c.artifacts?.showArtifactVisit(visit)
        val searchEntry = visit?.entries?.getOrNull(visit.selectedIndex)
        c.navigationState.value =
            c.navigationState.value.copy(
                artifacts =
                    ArtifactsDestination(
                        searchResultId = searchResultId,
                        searchResultMode = searchEntry?.previewMode ?: ArtifactPreviewMode.Standard,
                    ),
            )
    }

    fun closeHubArtifactDetail() {
        val c = ctx
        c.focus.clearFocus()
        c.keyboard?.hide()
        if (c.navigationState.value.artifacts?.searchResultId != null) {
            clearArtifactSelection()
            return
        }
        val visit = c.hubArtifacts.active
        val artifactPage = visit.page
        val current = artifactPage.selectedId ?: return
        val gallery = c.artifacts?.previewVisit?.takeIf { it.initialLink == current }
        val denied = gallery?.edge == ArtifactPreviewEdge.Denied
        val openingQuery =
            (gallery?.query ?: artifactPage.catalogOpening?.query).takeUnless { denied }
        val activeHubSearch = currentSearchHost(c).visit
        openingQuery?.let {
            c.previousArtifactQueryState.value = it
            artifactPage.filter = it.filter
            if (activeHubSearch.keyword != it.keyword) {
                activeHubSearch.restoreQuery(it.keyword)
            }
            c.artifacts?.query(it, debounce = false)
        }
        visit.returnFocus.returningFrom(
            current,
            c.returnInputMode.inputMode,
            keyboardOnly = false,
            previousIndex = artifactPage.openingRow?.index,
            rowOffset = artifactPage.openingRow?.offset.takeUnless { denied },
        )
        clearArtifactSelection()
    }

    fun closeHubWorkflowDetail() {
        val c = ctx
        c.focus.clearFocus()
        c.keyboard?.hide()
        val route = c.workflowRouteState.value
        val id = route.id
        if (id != null && !c.handoffPending) {
            if (currentSearchHost(c).visit.type == WorkspaceSearchType.Workflows) {
                c.workflowReturnFocus.returningFrom(
                    id,
                    c.returnInputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = c.workflowOpeningRowState.value?.index,
                    rowOffset = c.workflowOpeningRowState.value?.offset,
                )
            }
            c.workflowOpeningRowState.value = null
            removeSavedWorkflowDetail(id)
            changeWorkflowRoute(
                route.copy(
                    mode = WorkflowsMode.Directory,
                    id = null,
                    tab = WorkflowTab.Instructions,
                    draftReturn = null,
                ),
            )
        } else {
            closeSearch()
        }
    }

    fun closeHubConnectorDetail() {
        val c = ctx
        c.focus.clearFocus()
        c.keyboard?.hide()
        val slug = c.connectorDirectory.slug
        if (slug != null) {
            if (currentSearchHost(c).visit.type == WorkspaceSearchType.Connectors) {
                c.connectorReturnFocus.returningFrom(
                    "connector-$slug",
                    c.returnInputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = c.connectorOpeningRowState.value?.index,
                    rowOffset = c.connectorOpeningRowState.value?.offset,
                )
                if (c.listWidth == null) {
                    c.enteredConnectorDirectoryState.value = true
                    c.enteredConnectorConnectedState.value = c.connectorDirectory.connected
                    c.connectors?.enterDirectoryTab(c.connectorDirectory.connected)
                }
            }
            clearConnectorSelection()
        } else {
            closeSearch()
        }
    }

    fun resetSearchOnExit(next: SearchRoute) {
        val c = ctx
        if (
            shouldResetSearchOnExit(
                currentSearch = c.navigationState.value.search,
                nextSearch = next,
                workflowRouteMode = c.workflowRouteState.value.mode,
                workflowOriginSearchOpen = c.workflowOriginState.value.search.isOpen,
                chatFromWorkflows = c.chatFromWorkflows,
            )
        ) {
            c.hubArtifacts.active.search.reset()
        }
    }

    fun returnToList() {
        val c = ctx
        clearConversationLinks()
        closeResources()
        val search = returnSearchRoute(c.navigationState.value.search, c.listWidth != null)
        resetSearchOnExit(search)
        c.navigationState.value =
            c.navigationState.value.copy(
                target = WorkspaceTarget.List,
                search = search,
                searchMessageAnchor = null,
                forYouReturnThread = null,
            )
    }

    fun finishRenameFocus(request: WorkspaceRenameTarget) {
        ctx.namePresentation?.finishFocus(request)
    }

    fun leaveConnectorHubSource(keepCurrentArtifact: Boolean = false) {
        val c = ctx
        if (
            c.hubArtifacts.abandonConnectorSource(
                c.navigationState.value.artifacts?.searchResultId
                    ?: c.hubArtifacts.active.page.selectedId,
                keepCurrentVisit = keepCurrentArtifact,
            )
        ) {
            c.artifacts?.previewStore?.finishSourceDetour(restore = false)
        }
    }

    fun promoteManageConnectorsToOpenSearch(
        adoptSearch: Boolean = true,
        keepCurrentArtifact: Boolean = false,
    ): Boolean {
        val c = ctx
        val visit = c.chatConnectorVisitState.value?.takeIf { it.slug == null } ?: return false
        leaveConnectorHubSource(keepCurrentArtifact)
        if (adoptSearch) {
            c.hubArtifacts.active.search.visit.adoptFrom(c.manageConnectorsSearch.visit)
        }
        c.chatConnectorVisitState.value = null
        c.manageConnectorsSearch.reset()
        dismissComposerOptionsFor(visit.composerKey)
        return true
    }

    fun openConversation(
        threadId: String,
        destination: WorkspaceTarget,
        fromSearch: Boolean,
        fromLink: Boolean = false,
        searchMessageAnchor: SearchMessageAnchor? = null,
        keepAttachmentVisit: Boolean = false,
    ) {
        val c = ctx
        c.cancelNotificationRouting()
        if (!fromLink) clearConversationLinks()
        if (!keepAttachmentVisit) closeResources(preservePage = fromLink)
        // Close Find before clearArtifactSelection() removes artifacts.sourceId from the target.
        closeFind()
        val leavingArtifactSource = c.navigationState.value.artifacts?.sourceId != null && !fromLink
        if (leavingArtifactSource) {
            resetHubTransientState()
            clearArtifactSelection()
        }
        val search =
            resolveConversationSearchRoute(
                currentSearch = c.navigationState.value.search,
                fromSearch = fromSearch,
                fromLink = fromLink,
                leavingArtifactSource = leavingArtifactSource,
                wide = c.listWidth != null,
            )
        if (fromSearch) {
            clearHubDetails()
            if (
                !promoteManageConnectorsToOpenSearch(
                    adoptSearch = search != SearchRoute.Closed,
                ) && c.chatConnectorVisitState.value != null
            ) {
                dismissComposerOptionsFor(c.chatConnectorVisitState.value?.composerKey)
                c.chatConnectorVisitState.value = null
                c.manageConnectorsSearch.reset()
            }
        }
        if (fromSearch) releaseSearchFocus()
        resetSearchOnExit(search)
        c.conversations.open(threadId)
        if (destination is WorkspaceTarget.NewChat) {
            c.conversations.open(ComposerTarget(projectId = destination.projectId).key)
        }
        c.restoreModelAccountsFailureIdState.value = null
        val currentNav = c.navigationState.value
        c.navigationState.value =
            currentNav.copy(
                target = destination,
                settings = null,
                settingsReturnDirectly = false,
                search = search,
                artifacts = currentNav.artifacts.takeUnless { fromLink },
                searchMessageAnchor = searchMessageAnchor,
                forYouReturnThread = null,
            )
    }

    fun openChat(
        chat: ConfirmedChat,
        fromSearch: Boolean = false,
        fromLink: Boolean = false,
        keepAttachmentVisit: Boolean = false,
        refreshIfSame: Boolean = false,
    ) {
        val c = ctx
        val activeChats = c.listOwner ?: return
        val pending = c.composer?.uiState?.value?.pendingNewChat(chat.id).takeIf { c.chats != null }
        val destination =
            if (pending == null) WorkspaceTarget.Chat(chat.id)
            else WorkspaceTarget.NewChat(pending.projectId)
        openConversation(
            threadId = chat.id,
            destination = destination,
            fromSearch = fromSearch,
            fromLink = fromLink,
            keepAttachmentVisit = keepAttachmentVisit,
        )
        if (c.chats != null && pending == null) c.composer?.acknowledge(chat.id)
        activeChats.history.open(chat, refreshIfSame = refreshIfSame)
    }

    fun returnFromLink(chatUnavailable: Boolean = false): Boolean {
        val c = ctx
        val pop =
            popLinkReturn(
                current = c.linkReturnsState.value,
                currentDepth = c.linkDepthState.intValue,
                currentNavigation = c.navigationState.value,
            )
        c.linkReturnsState.value = pop.remaining
        c.linkDepthState.intValue = pop.nextDepth
        closeFind()
        closeResources()
        c.linkPositionState.value = pop.restorePosition
        c.linkFocusKeyState.value = pop.restoreFocusKey
        val returnedToDocument =
            if (pop.source.fromPreview) {
                val preview = pop.source.preview
                if (preview != null) c.chatArtifacts?.showArtifactVisit(preview)
                c.chatDocumentReturn.completeReturn(
                    origin = pop.source.documentOrigin,
                    chatUnavailable = chatUnavailable,
                    fallbackArtifactId = pop.fallbackArtifactId,
                )
            } else {
                false
            }
        c.navigationState.value = pop.nextNavigation
        currentThreads(c).visibleChat(pop.source.threadId)?.let { c.chats?.history?.open(it) }
        return returnedToDocument
    }

    fun showConversationNavigationError(threadId: String, message: String) {
        ctx.conversationNavigationErrors.add(ConversationNavigationError(threadId, message))
    }

    fun reportNotificationRunUnavailable(
        chatTarget: WorkspaceTarget.Chat?,
        position: ConversationLinkPosition,
        threadId: String,
        missingMessage: String,
    ) {
        val c = ctx
        if (
            c.navigationState.value.target == chatTarget && c.linkPositionState.value === position
        ) {
            c.linkPositionState.value = null
            showConversationNavigationError(threadId, missingMessage)
        }
    }

    fun resolveSearchMessage(
        chatTarget: WorkspaceTarget.Chat?,
        anchor: SearchMessageAnchor,
        found: Boolean,
        threadId: String,
        missingMessage: String,
    ) {
        val c = ctx
        val nav = c.navigationState.value
        if (nav.target == chatTarget && nav.searchMessageAnchor == anchor) {
            c.navigationState.value = nav.copy(searchMessageAnchor = null)
            if (!found) {
                showConversationNavigationError(threadId, missingMessage)
            }
        }
    }

    fun reportBrowserUnavailable(threadId: String) {
        showConversationNavigationError(threadId, ctx.strings.browserUnavailable)
    }

    fun openConversationWebLink(url: String, threadId: String?) {
        val c = ctx
        if (!openWebLink(c.context, url) && threadId != null) {
            reportBrowserUnavailable(threadId)
        }
    }

    fun returnFromUnavailableLink(source: ConversationLinkReturn, confirmed: Boolean = false) {
        val c = ctx
        if (c.linkReturnsState.value.lastOrNull() !== source) return
        resolveUnavailableTriggerLink(
                source = source,
                destination = c.linkPositionState.value?.destination,
                currentTarget = c.navigationState.value.target,
                confirmed = confirmed,
            )
            ?.let { c.unavailableTriggerLinksState.value += it }
        val returnedToDocument = returnFromLink(chatUnavailable = source.fromPreview)
        if (source.fromPreview && returnedToDocument) {
            return
        }
        showConversationNavigationError(source.threadId, c.strings.linkUnavailable)
    }

    fun openMessageLink(
        link: ConversationLink,
        source: ConversationLinkSource,
        fromArtifact: Boolean = false,
        documentOrigin: ArtifactDocumentChatOrigin? = null,
    ) {
        val c = ctx
        val target = currentTarget(c)
        val thread = currentActiveThread(c)
        when (link) {
            is ConversationLink.Mail -> {
                val threadId = (target as? WorkspaceTarget.Chat)?.id
                if (!openMailLink(c.context, link.uri) && threadId != null) {
                    showConversationNavigationError(threadId, c.strings.mailAppUnavailable)
                }
            }
            is ConversationLink.Workflow -> {
                val current = thread ?: return
                if (
                    link in c.unavailableTriggerLinksState.value ||
                        !c.workflows?.state?.value.allowsTriggerLinks
                ) {
                    showConversationNavigationError(current.id, c.strings.linkUnavailable)
                    return
                }
                c.linkFocusKeyState.value = null
                openWorkflows(link.workflowId, WorkflowTab.Automations, triggerSource = source)
            }
            is ConversationLink.Web -> {
                val artifactLink =
                    if (
                        !fromArtifact &&
                            c.navigationState.value.chatResourcesId == null &&
                            triggerFocusMessage(source.key) == null
                    ) {
                        c.chatArtifacts?.parseArtifactLink(link)
                    } else null
                if (artifactLink != null) {
                    openChatArtifact(artifactLink, "link/${source.key}")
                } else {
                    openConversationWebLink(
                        link.url.toString(),
                        (target as? WorkspaceTarget.Chat)?.id,
                    )
                }
            }
            is ConversationLink.Chat -> {
                val current = thread ?: return
                val destination = currentThreads(c).visibleChat(link.threadId)
                if (destination == null) {
                    showConversationNavigationError(current.id, c.strings.linkUnavailable)
                    return
                }
                if (destination.id == current.id && link.anchor == null && !fromArtifact) return
                val preview = c.chatArtifacts?.previewVisit.takeIf { fromArtifact }
                val entry =
                    ConversationLinkReturn(
                        navigation = c.navigationState.value,
                        threadId = current.id,
                        source = source,
                        fromPreview = fromArtifact,
                        preview = preview,
                        documentOrigin = documentOrigin.takeIf { fromArtifact },
                    )
                val pushed =
                    pushLinkReturn(
                        current = c.linkReturnsState.value,
                        currentDepth = c.linkDepthState.intValue,
                        entry = entry,
                    )
                c.linkReturnsState.value = pushed.kept
                c.linkDepthState.intValue = pushed.nextDepth
                if (fromArtifact) c.chatDocumentReturn.clearPending()
                retireLinkPages(pushed.retired)
                c.linkPositionState.value =
                    ConversationLinkPosition(
                        destination =
                            link.anchor?.let { ConversationFindTarget(it.id, null, it.isRun) },
                    )
                c.linkFocusKeyState.value = null
                c.focus.clearFocus()
                c.keyboard?.hide()
                openChat(destination, fromLink = true)
            }
        }
    }

    fun showArtifactSource(request: ArtifactChatSourceRequest) {
        ctx.cancelNotificationRouting()
        openMessageLink(
            request.chat,
            ConversationLinkSource("", null),
            fromArtifact = true,
            documentOrigin = request.origin,
        )
    }

    fun openSearchMessage(hit: SearchMessageHit) {
        val c = ctx
        val activeChats = c.chats ?: return
        val result =
            activeChats.uiState.value.threads.firstOrNull {
                it.id == hit.threadId && it.hidden != true
            } ?: return
        leaveWorkflowChat()
        openConversation(
            threadId = result.id,
            destination = WorkspaceTarget.Chat(result.id),
            fromSearch = true,
            searchMessageAnchor = SearchMessageAnchor(hit.seqId, hit.sourceRange),
        )
        c.composer?.acknowledge(result.id)
        activeChats.history.open(result)
    }

    fun openProvisionalChat(chat: ProvisionalChat) {
        val c = ctx
        leaveWorkflowChat()
        val entry =
            c.composer?.uiState?.value?.journal?.entries?.entries?.firstOrNull {
                it.key.startsWith("new:") && it.value.createdThreadId == chat.threadId
            }
        val pending = c.composer?.uiState?.value?.pendingNewChat(chat.threadId)
        val destination =
            resolveProvisionalChatDestination(
                threadId = chat.threadId,
                pendingNewChatProjectId = pending?.projectId,
                hasPendingNewChat = pending != null,
                journalEntryKey = entry?.key,
            )
        openConversation(chat.threadId, destination, fromSearch = false)
    }

    fun startNewChat(projectId: String?, resetDestination: Boolean = true) {
        val c = ctx
        val activeComposer = c.composer ?: return
        c.cancelNotificationRouting()
        leaveWorkflowChat()
        clearConversationLinks()
        closeResources()
        val leavingArtifactSource = c.navigationState.value.artifacts?.sourceId != null
        if (leavingArtifactSource) {
            resetHubTransientState()
            clearArtifactSelection()
        }
        if (resetDestination) activeComposer.beginNew(projectId)
        c.conversations.open(ComposerTarget(projectId = projectId).key)
        val search =
            resolveStartNewChatSearchRoute(
                currentSearch = c.navigationState.value.search,
                leavingArtifactSource = leavingArtifactSource,
            )
        resetSearchOnExit(search)
        c.navigationState.value =
            c.navigationState.value.copy(
                target = WorkspaceTarget.NewChat(projectId),
                search = search,
                searchMessageAnchor = null,
            )
    }

    fun dismissOverlaysForDeepLink() {
        val c = ctx
        // Capture current target and connector visit before closing workflows/hub state.
        val shareOriginComposerKey =
            resolveDeepLinkOriginComposerKey(
                chatConnectorVisit = c.chatConnectorVisitState.value,
                target = currentTarget(c),
                wide = c.listWidth != null,
            )
        c.deepLinkEpochState.intValue++
        c.dismissHostOverlays()
        if (c.workflowRouteState.value.mode != WorkflowsMode.Closed) {
            closeWorkflows(restoreSource = false)
        }
        resetHubTransientState()
        dismissComposerOptionsFor(shareOriginComposerKey)
        leaveConnectorHubSource()
        c.chatConnectorVisitState.value = null
        c.connectorPermissionsReturnKeyState.value = null
        c.workflowConnectorVisitState.value = null
        c.workflowConnectionReturnState.value = null
        c.connectors?.select(null)
        clearConversationLinks()
        closeResources()
        closeFind()
        c.codeReading.close()
        c.confirmingProjectDeleteState.value = null
        c.moveTargetState.value = null
        c.namePresentation?.editor?.let { c.namePresentation.dismiss(it) }
        c.namePresentation?.projectCreation?.let { editor ->
            c.namePresentation.dismissProjectCreation(editor, c.chats)
        }
        c.focusSearchState.value = false
        c.hubArtifacts.active.search.reset()
        c.manageConnectorsSearch.reset()
        c.restoreModelAccountsFailureIdState.value = null
        c.restoreForYouEntryState.value = false
        c.restoreConversationActionsFocusState.value = false
        c.restoreShareFocusState.value = false
        c.chats?.let { owner -> owner.shareVisit.value?.let(owner::closeConversationShare) }
        c.restoreSearchFocusState.value = false
        c.restoreSettingsFocusState.value = false
        c.focus.clearFocus()
        c.keyboard?.hide()
        c.composer?.closeDraftPreview(restoreFocus = false)
        c.composer?.replyFork?.let(c.composer::closeFork)
        c.shareEpochState.intValue++
        c.composerOverlayDismissState.intValue++
        c.navigationState.value = dismissOverlaysNavigation(c.navigationState.value)
    }

    fun workflowDraft(
        prefix: String,
        workflowId: String? = null,
        draftReturn: WorkflowDraftReturn? = null,
    ) {
        val c = ctx
        val activeComposer = c.composer ?: return
        val activeWorkflows = c.workflows ?: return
        if (!c.workspaceReady) return
        val route = c.workflowRouteState.value
        val useOriginTab = route.tab.takeIf { draftReturn?.action == WorkflowDraftAction.Use }
        val promoteManageConnectors = isManagingChatConnectors(c)
        val nav = c.navigationState.value
        val originNavigation =
            if (promoteManageConnectors) nav.copy(search = SearchRoute.Open) else nav
        val started =
            activeWorkflows.startDraftHandoff(
                workflowId,
                originNavigation,
                useOriginTab,
                promoteManageConnectors,
                draftReturn,
            ) {
                activeComposer.prefillNew(prefix)
            }
        if (!started) return
        c.cancelNotificationRouting()
        if (draftReturn?.restoreFocus == true) {
            c.workflowRouteState.value = route.copy(draftReturn = draftReturn)
        }
        c.workflowDraftErrorState.value = null
    }

    fun returnFromArtifactSource(chatUnavailable: Boolean = false) {
        val c = ctx
        c.linkPositionState.value = null
        closeResources()
        closeFind()
        c.codeReading.close()
        val nav = c.navigationState.value
        c.hubChatReturn.completeReturn(
            origin = nav.artifacts?.documentOrigin,
            chatUnavailable = chatUnavailable,
            fallbackArtifactId =
                nav.artifacts?.searchResultId ?: c.hubArtifacts.active.page.selectedId,
        )
        c.navigationState.value =
            nav.copy(
                artifacts =
                    nav.artifacts
                        ?.takeIf { it.searchResultId != null }
                        ?.copy(sourceId = null, documentOrigin = null),
            )
    }

    fun returnFromUnavailableDocumentLink(sourceId: String) {
        if (ctx.navigationState.value.artifacts?.sourceId != sourceId) return
        returnFromArtifactSource(chatUnavailable = true)
    }

    fun manageChatConnectors(
        origin: ComposerTarget,
        account: ConnectorAccountTarget?,
        openPermissions: Boolean = false,
    ) {
        val c = ctx
        val preservedTarget = currentTarget(c)
        val wideWelcome =
            c.listWidth != null && preservedTarget == WorkspaceTarget.List && c.composer != null
        val hadArtifactSource = c.navigationState.value.artifacts?.sourceId != null
        c.cancelNotificationRouting()
        c.connectorPermissionsReturnKeyState.value = null
        if (wideWelcome) {
            c.navigationState.value =
                c.navigationState.value.copy(target = WorkspaceTarget.NewChat(null))
        }
        c.dismissedComposerOptionsState.value -= origin.key
        if (account == null) {
            if (hadArtifactSource) {
                c.artifacts?.previewStore?.retainSourcePreview()
            }
            resetHubTransientState(preserveArtifactPage = hadArtifactSource)
            if (hadArtifactSource) {
                c.hubArtifacts.suspendForConnectors(c.navigationState.value)
                c.navigationState.value =
                    c.navigationState.value.copy(
                        target = preservedTarget,
                        search = SearchRoute.Closed,
                        artifacts = null,
                        searchMessageAnchor = null,
                        forYouReturnThread = null,
                    )
            }
            c.manageConnectorsSearch.reset()
            c.focusSearchState.value = false
        }
        c.chatConnectorVisitState.value =
            ChatConnectorVisit(
                origin.key,
                account?.slug,
                account?.connectionId,
                openPermissions,
            )
    }

    fun back() {
        val c = ctx
        c.cancelNotificationRouting()
        val nav = c.navigationState.value
        val target = currentTarget(c)
        val find = currentFindVisit(c)
        val returnsToForYou =
            nav.forYouReturnThread != null &&
                nav.forYouReturnThread == (target as? WorkspaceTarget.Chat)?.id
        when (
            val step =
                resolveWorkspaceBackStep(
                    settings = nav.settings,
                    settingsReturnDirectly = nav.settingsReturnDirectly,
                    hasFind = find != null,
                    hasFindTarget = find?.target != null,
                    hasLinkReturns = c.linkReturnsState.value.isNotEmpty(),
                    recoveryNewChatOrigin = c.recoveryNewChatOriginState.value,
                    target = target,
                    returnsToForYou = returnsToForYou,
                    artifactSource = nav.artifacts?.sourceId,
                    searchOpen = nav.search.isOpen,
                    managingChatConnectors = isManagingChatConnectors(c),
                    chatFromWorkflows = isChatFromWorkflows(c),
                )
        ) {
            WorkspaceBackStep.CloseFind -> closeFind(returnToActions = true)
            WorkspaceBackStep.ReturnFindToResults -> {
                c.focus.clearFocus()
                find?.returnToResults(c.returnInputMode.inputMode)
            }
            is WorkspaceBackStep.NavigateSettings -> {
                if (step.clearModelAccountsFailure) {
                    c.restoreModelAccountsFailureIdState.value = null
                }
                c.navigationState.value =
                    nav.copy(
                        settings = step.next,
                        settingsReturnDirectly =
                            if (step.resetReturnDirectly) false else nav.settingsReturnDirectly,
                    )
            }
            WorkspaceBackStep.ReturnFromLink -> returnFromLink()
            is WorkspaceBackStep.ReturnFromRecoveryNewChat -> {
                c.recoveryNewChatOriginState.value = null
                c.navigationState.value = step.origin
                val threadId = (step.origin.target as? WorkspaceTarget.Chat)?.id
                threadId?.let(c.conversations::open)
                threadId
                    ?.let { currentThreads(c).visibleChat(it) }
                    ?.let { c.chats?.history?.open(it) }
            }
            WorkspaceBackStep.ReturnToForYou ->
                c.navigationState.value =
                    nav.copy(target = WorkspaceTarget.ForYou, forYouReturnThread = null)
            WorkspaceBackStep.ExitForYouToList -> {
                c.restoreForYouEntryState.value = true
                returnToList()
            }
            WorkspaceBackStep.ReturnFromArtifactSource -> returnFromArtifactSource()
            WorkspaceBackStep.CloseSearch -> closeSearch()
            WorkspaceBackStep.ReturnToWorkflows -> returnToWorkflows()
            WorkspaceBackStep.ReturnToList -> returnToList()
        }
    }

    fun finishShare() {
        val c = ctx
        val visit = c.activeShare ?: return
        if (visit.replyId == null) {
            c.restoreConversationActionsFocusState.value = c.restoreShareFocusState.value
            c.restoreShareFocusState.value = false
        }
        c.chats?.closeConversationShare(visit)
    }

    fun isProjectDraftTargetActive(draft: ComposerTarget): Boolean {
        val c = ctx
        return when (val route = c.navigationState.value.target) {
            is WorkspaceTarget.NewChat -> route.projectId == draft.projectId
            WorkspaceTarget.List ->
                c.listWidth != null &&
                    currentTarget(c) == WorkspaceTarget.List &&
                    c.composer != null &&
                    draft.projectId == null
            else -> false
        }
    }

    fun handOffRecoveredProjectDraft(recovered: ComposerTarget) {
        val c = ctx
        val newChat = currentTarget(c) as? WorkspaceTarget.NewChat
        if (
            newChat?.projectId != null &&
                newChat.projectId == recovered.projectId &&
                c.navigationState.value.target == newChat
        ) {
            c.conversations.handOffNewChat(recovered.key)
            c.navigationState.value =
                c.navigationState.value.copy(target = WorkspaceTarget.NewChat(null))
        }
    }

    fun leaveDirectConnector() {
        val c = ctx
        if (c.workflowConnectorVisitState.value != null) {
            c.workflowConnectionReturnState.value = c.workflowConnectorVisitState.value
            c.workflowConnectorVisitState.value = null
        } else {
            c.connectorPermissionsReturnKeyState.value =
                c.chatConnectorVisitState.value?.takeIf { it.openPermissions }?.composerKey
            c.chatConnectorVisitState.value = null
        }
    }

    fun rowAction(id: String, action: ChatRowAction, fromConversation: Boolean = false): Boolean {
        val c = ctx
        val nav = c.navigationState.value
        val artifactSource = nav.artifacts?.sourceId
        val chatFromWorkflows = isChatFromWorkflows(c)
        val feedbackFromConversation = action == ChatRowAction.Delete && fromConversation
        val started =
            c.chats?.performRowAction(
                id,
                action,
                fromConversation,
                feedbackWorkflowId =
                    c.workflowRouteState.value.id.takeIf {
                        feedbackFromConversation && chatFromWorkflows
                    },
                feedbackInSearch =
                    feedbackFromConversation &&
                        !chatFromWorkflows &&
                        artifactSource != id &&
                        returnSearchRoute(nav.search, c.listWidth != null).isOpen,
            ) == true
        if (started && action == ChatRowAction.Delete) {
            when (
                resolveDeleteActiveChatFallback(
                    deletedId = id,
                    activeChatId = (currentTarget(c) as? WorkspaceTarget.Chat)?.id,
                    artifactSource = artifactSource,
                    chatFromWorkflows = chatFromWorkflows,
                )
            ) {
                DeleteActiveChatFallback.ReturnFromArtifactSource -> returnFromArtifactSource()
                DeleteActiveChatFallback.ReturnToWorkflows -> returnToWorkflows()
                DeleteActiveChatFallback.ReturnToList -> returnToList()
                null -> Unit
            }
        }
        return started
    }

    fun moveChat(from: ChatMoveTarget, destination: String?) {
        val c = ctx
        if (
            c.chats?.moveThreadToProject(
                from.threadId,
                destination,
                fromConversation = !from.fromList,
            ) == true &&
                c.showChatList &&
                destination != null &&
                c.returnInputMode.inputMode == InputMode.Keyboard
        ) {
            c.moveFocusState.value = ProjectMoveFocus(from.threadId, destination)
        }
    }

    fun requestMove(id: String, fromList: Boolean) {
        val c = ctx
        val list = c.listState.value
        val chat = list.threads.firstOrNull { it.id == id && it.hidden != true } ?: return
        if (ChatRowAction.MoveProject !in list.rowActions(chat) || id in list.pendingRowActions) {
            return
        }
        c.moveTargetState.value = ChatMoveTarget(id, fromList)
    }

    fun openForYou() {
        val c = ctx
        c.cancelNotificationRouting()
        leaveWorkflowChat()
        clearConversationLinks()
        closeResources()
        closeFind()
        if (c.navigationState.value.artifacts?.sourceId != null) {
            resetHubTransientState()
            clearArtifactSelection()
        }
        resetSearchOnExit(SearchRoute.Closed)
        c.navigationState.value =
            c.navigationState.value.copy(
                target = WorkspaceTarget.ForYou,
                search = SearchRoute.Closed,
                forYouReturnThread = null,
                searchMessageAnchor = null,
            )
    }

    fun openArtifactSourceFromHub(request: ArtifactChatSourceRequest) {
        val c = ctx
        val source = request.chat
        leaveWorkflowChat()
        clearConversationLinks()
        closeResources()
        closeFind()
        c.codeReading.close()
        val promoted = promoteManageConnectorsToOpenSearch(keepCurrentArtifact = true)
        c.hubChatReturn.clearPending()
        c.linkPositionState.value =
            source.anchor?.let {
                ConversationLinkPosition(
                    destination = ConversationFindTarget(it.id, null, it.isRun),
                )
            }
        c.conversations.open(source.threadId)
        val nav = c.navigationState.value
        c.navigationState.value =
            nav.copy(
                search = if (promoted) SearchRoute.Open else nav.search,
                artifacts =
                    (nav.artifacts ?: ArtifactsDestination()).copy(
                        sourceId = source.threadId,
                        documentOrigin = request.origin,
                    ),
            )
    }

    fun openSettings(restoreFocus: Boolean) {
        val c = ctx
        c.cancelNotificationRouting()
        c.restoreSettingsFocusState.value = restoreFocus
        c.restoreModelAccountsFailureIdState.value = null
        c.focus.clearFocus()
        c.keyboard?.hide()
        c.navigationState.value =
            c.navigationState.value.copy(
                settings = SettingsDestination.Overview,
                settingsReturnDirectly = false,
            )
    }

    fun openSettingsPage(page: SettingsDestination) {
        val c = ctx
        c.restoreModelAccountsFailureIdState.value = null
        c.navigationState.value =
            c.navigationState.value.copy(settings = page, settingsReturnDirectly = false)
    }

    fun openModelAccountsRecovery(failureId: String, restoreFocus: Boolean) {
        val c = ctx
        c.restoreModelAccountsFailureIdState.value = failureId.takeIf { restoreFocus }
        c.focus.clearFocus()
        c.keyboard?.hide()
        c.navigationState.value =
            c.navigationState.value.copy(
                settings = SettingsDestination.ModelAccounts,
                settingsReturnDirectly = true,
            )
    }

    fun openCreditsRecovery() {
        val c = ctx
        c.focus.clearFocus()
        c.keyboard?.hide()
        c.navigationState.value =
            c.navigationState.value.copy(
                settings = SettingsDestination.CreditBalance,
                settingsReturnDirectly = true,
            )
    }

    fun openRecoveryNewChat(projectId: String?) {
        val c = ctx
        val origin = c.navigationState.value
        startNewChat(projectId)
        c.recoveryNewChatOriginState.value = origin
    }

    fun openResources(threadId: String, restoreFocus: Boolean) {
        val c = ctx
        c.cancelNotificationRouting()
        c.restoreConversationActionsFocusState.value = restoreFocus
        c.focus.clearFocus()
        c.keyboard?.hide()
        c.navigationState.value = c.navigationState.value.copy(chatResourcesId = threadId)
    }

    fun openFind(
        selected: ConfirmedChat,
        restoreFocus: Boolean,
        actionOrgId: String?,
        actionUserId: String?,
    ) {
        val c = ctx
        c.cancelNotificationRouting()
        val find = currentFindVisit(c)
        if (find != null) {
            c.focus.clearFocus()
            find.returnToResults(c.returnInputMode.inputMode)
        } else {
            val history = c.chats?.history
            val transcript =
                history?.uiState?.value?.takeIf { it.thread?.id == selected.id }?.transcript
            val rows = history?.checkpoint(selected.id)?.rows.orEmpty()
            c.findHost.visit =
                ConversationFindVisit(
                    transcript,
                    rows,
                    c.chatArtifacts != null,
                    restoreFocus,
                    c.chatArtifacts?.inlineImages?.names(selected.id),
                    threadId = selected.id,
                    actionOrgId = actionOrgId,
                    actionUserId = actionUserId,
                    awaitingSnapshot = transcript == null,
                )
        }
    }

    fun openShare(threadId: String, restoreFocus: Boolean) {
        val c = ctx
        c.cancelNotificationRouting()
        c.restoreShareFocusState.value = restoreFocus
        c.focus.clearFocus()
        c.keyboard?.hide()
        c.chats?.shareConversation(threadId)
    }

    fun createWorkflow(focused: Boolean) {
        workflowDraft(
            "${ctx.strings.workflowCreationPrompt}\n\n",
            draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Create, focused),
        )
    }

    fun changeWorkflowDetailRoute(next: WorkflowsRoute) {
        val c = ctx
        if (
            next.id != c.workflowRouteState.value.id &&
                c.workflowDraftErrorState.value?.workflowId != null
        ) {
            c.workflowDraftErrorState.value = null
        }
        changeWorkflowRoute(next.copy(draftReturn = null))
    }

    fun clearWorkflowDraftFocus() {
        val c = ctx
        c.workflowRouteState.value = c.workflowRouteState.value.copy(draftReturn = null)
    }

    fun openWorkflowConnection(slug: String, ruleId: String?) {
        val c = ctx
        c.focus.clearFocus()
        c.keyboard?.hide()
        c.workflowConnectionReturnState.value = null
        c.workflowConnectorVisitState.value = WorkflowConnectorVisit(slug, ruleId)
    }

    fun openListChat(chat: ConfirmedChat) {
        if (currentTarget() != WorkspaceTarget.Chat(chat.id)) leaveWorkflowChat()
        openChat(chat)
    }

    fun openHubChat(chat: ConfirmedChat) {
        leaveWorkflowChat()
        openChat(chat, fromSearch = true)
    }

    fun selectHubSearchType(next: WorkspaceSearchType): Boolean {
        val c = ctx
        val defersUntilDiscard =
            c.workflows?.state?.value?.editing?.draft?.changed == true ||
                activeHubConnectorPermissions()?.permissionSavePlan(Clock.System.now()) != null
        return guardHubEdit {
            val current = ctx
            val activeHubSearch = currentSearchHost(current).visit
            val artifactPage = current.hubArtifacts.active.page
            when (next) {
                WorkspaceSearchType.Artifacts -> {
                    clearHubDetails(keepArtifact = true)
                    val searchArtifact = current.navigationState.value.artifacts
                    if (searchArtifact?.searchResultId != null) {
                        if (searchArtifact.sourceId != null) {
                            current.hubChatReturn.clearPending()
                        }
                        artifactPage.selectedId = searchArtifact.searchResultId
                        artifactPage.catalogOpening =
                            ArtifactCatalogOpening(
                                ArtifactQuery(artifactPage.filter, activeHubSearch.keyword),
                                searchArtifact.searchResultMode,
                            )
                        current.navigationState.value =
                            current.navigationState.value.copy(artifacts = null)
                    }
                }
                WorkspaceSearchType.Workflows -> clearHubDetails(keepWorkflow = true)
                WorkspaceSearchType.Connectors -> clearHubDetails(keepConnector = true)
                else -> clearHubDetails()
            }
            activeHubSearch.selectType(next)
            if (defersUntilDiscard) {
                if (next == WorkspaceSearchType.Messages && activeHubSearch.keyword.isEmpty()) {
                    current.focusSearchState.value = true
                } else {
                    releaseSearchFocus()
                }
            }
        }
    }

    fun openSearchWorkflow(hit: SearchWorkflowHit) {
        val c = ctx
        releaseSearchFocus()
        val route = c.workflowRouteState.value
        if (hit.id != route.id) {
            removeSavedWorkflowDetail(route.id)
        }
        clearHubDetails(keepWorkflow = true)
        c.workflowDraftErrorState.value = null
        replaceHubWorkflowOrigin()
        changeWorkflowRoute(
            c.workflowRouteState.value.copy(
                mode = WorkflowsMode.Directory,
                id = hit.id,
                tab = WorkflowTab.Instructions,
                draftReturn = null,
                sourceReturnRow = null,
                triggerSource = null,
            ),
        )
    }

    fun openSearchConnector(hit: SearchConnectorHit) {
        val c = ctx
        releaseSearchFocus()
        clearHubDetails(keepConnector = true)
        c.connectorDirectory.slug = hit.slug
        c.connectors?.select(hit.slug, hit.entry)
    }

    fun selectArtifactFilter(next: ArtifactFilter) {
        val c = ctx
        val visit = c.hubArtifacts.active
        val artifactPage = visit.page
        if (artifactPage.filter != next) {
            artifactPage.filter = next
            visit.returnFocus.cancel()
            visit.position.requestScrollToItem(0)
            c.artifacts?.query(
                ArtifactQuery(next, currentSearchHost(c).visit.keyword),
                debounce = false,
            )
        }
    }

    fun selectArtifactItem(item: ArtifactItem, visit: ArtifactPreviewVisit?) {
        guardHubEdit {
            val c = ctx
            val activeHubSearch = currentSearchHost(c).visit
            val hubVisit = c.hubArtifacts.active
            val artifactPage = hubVisit.page
            val artifactPosition = hubVisit.position
            activeHubSearch.cancelComposition()
            hubVisit.returnFocus.cancel()
            val previousId =
                c.navigationState.value.artifacts?.searchResultId ?: artifactPage.selectedId
            if (item.id != previousId) {
                removeSavedArtifactPreview(previousId)
            }
            clearHubDetails(keepArtifact = true)
            val row = artifactPosition.layoutInfo.visibleItemsInfo.firstOrNull { it.key == item.id }
            artifactPage.openingRow = row?.let { DirectoryOpeningRow(it.index, it.offset) }
            artifactPage.catalogOpening =
                ArtifactCatalogOpening(
                    ArtifactQuery(artifactPage.filter, activeHubSearch.keyword),
                    item.kind.previewMode(),
                )
            if (c.listWidth == null || c.returnInputMode.inputMode != InputMode.Keyboard) {
                c.focus.clearFocus()
            }
            c.keyboard?.hide()
            c.hubChatReturn.clearPending()
            c.artifacts?.showArtifactVisit(visit)
            artifactPage.selectedId = item.id
            artifactPage.restoreSourceArtifactId = null
            c.artifacts?.select(item.id, item)
        }
    }

    fun selectWorkflowScope(next: WorkflowScope) {
        val c = ctx
        val route = c.workflowRouteState.value
        if (next != route.scope) {
            c.workflowDirectoryPosition.requestScrollToItem(0)
            changeWorkflowRoute(route.copy(scope = next))
        }
    }

    fun selectWorkflowItem(workflowId: String) {
        guardHubEdit {
            val c = ctx
            val activeHubSearch = currentSearchHost(c).visit
            activeHubSearch.cancelComposition()
            c.workflowReturnFocus.cancel()
            clearHubDetails(keepWorkflow = true)
            val row =
                c.workflowDirectoryPosition.layoutInfo.visibleItemsInfo.firstOrNull {
                    it.key == workflowId
                }
            c.workflowOpeningRowState.value = row?.let { DirectoryOpeningRow(it.index, it.offset) }
            if (c.listWidth == null || c.returnInputMode.inputMode != InputMode.Keyboard) {
                c.focus.clearFocus()
            }
            c.keyboard?.hide()
            replaceHubWorkflowOrigin()
            val route = c.workflowRouteState.value
            if (workflowId != route.id) {
                removeSavedWorkflowDetail(route.id)
                c.workflowDraftErrorState.value = null
                changeWorkflowRoute(
                    route.copy(
                        mode = WorkflowsMode.Directory,
                        id = workflowId,
                        tab = WorkflowTab.Instructions,
                        draftReturn = null,
                        sourceReturnRow = null,
                        triggerSource = null,
                    ),
                )
            }
        }
    }

    fun selectConnectorConnectedOnly(next: Boolean) {
        val c = ctx
        if (c.connectorDirectory.connected != next) {
            c.connectorOpeningRowState.value = null
            c.connectorPosition.requestScrollToItem(0)
            c.connectorDirectory.connected = next
        }
    }

    fun selectConnectorCategory(next: String?) {
        val c = ctx
        if (c.connectorDirectory.category != next) {
            c.connectorOpeningRowState.value = null
            c.connectorPosition.requestScrollToItem(0)
            c.connectorDirectory.category = next
        }
    }

    fun selectConnectorItem(entry: ConnectorEntry) {
        guardHubEdit {
            val c = ctx
            val activeHubSearch = currentSearchHost(c).visit
            activeHubSearch.cancelComposition()
            c.connectorReturnFocus.cancel()
            clearHubDetails(keepConnector = true)
            val row =
                c.connectorPosition.layoutInfo.visibleItemsInfo.firstOrNull {
                    it.key == "connector-${entry.slug}"
                }
            c.connectorOpeningRowState.value = row?.let { DirectoryOpeningRow(it.index, it.offset) }
            if (c.listWidth == null || c.returnInputMode.inputMode != InputMode.Keyboard) {
                c.focus.clearFocus()
            }
            c.keyboard?.hide()
            c.connectorDirectory.slug = entry.slug
            c.connectors?.select(entry.slug, entry)
        }
    }
}

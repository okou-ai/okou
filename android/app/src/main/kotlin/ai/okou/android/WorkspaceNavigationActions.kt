package ai.okou.android

import ai.okou.android.artifacts.ArtifactChatSourceRequest
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactPreviewEdge
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.previewMode
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.chat.SearchConnectorHit
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.SearchWorkflowHit
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.rowActions
import ai.okou.android.chat.triggerFocusMessage
import ai.okou.android.connectors.ConnectorAccountTarget
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.state.ArtifactCatalogOpening
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ChatConnectorVisit
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.DirectoryOpeningRow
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
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.inlineArtifactPageKey
import androidx.compose.runtime.Stable
import androidx.compose.ui.input.InputMode
import kotlin.time.Clock

@Stable
internal class WorkspaceNavigationActions(private val state: WorkspaceState) {
    private val models
        get() = state.models

    private val chrome
        get() = state.chrome

    private val platform
        get() = state.platform

    fun dismissComposerOptionsFor(composerKey: String?) {
        state.dismissedComposerOptions =
            appendDismissedComposerOption(
                state.dismissedComposerOptions,
                composerKey,
                SavedStatePolicy.CONVERSATION_STATES,
            )
    }

    fun syncWorkflowDestination(route: WorkflowsRoute, open: Boolean) {
        models.workflows?.let {
            if (open) it.select(route.id, route.tab)
            it.visibilityChanged(
                open,
                retainCurrentVisit = state.workflowConnectionReturn != null,
            )
        }
    }

    fun changeWorkflowRoute(route: WorkflowsRoute) {
        if (route != state.workflowRoute) state.workflowConnectionReturn = null
        val routeOpen =
            isWorkflowDestinationOpen(
                route = route,
                showingDirectConnector = state.showingDirectConnector,
                searchActive = state.hub.searchActive,
                searchType = state.activeHubSearch.type,
                searchOpen = state.navigation.search.isOpen,
                managingChatConnectors = state.managingChatConnectors,
            )
        syncWorkflowDestination(route, routeOpen)
        state.workflowRoute = route
    }

    fun retainWorkflowPage(id: String): Boolean =
        state.workflowRoute.id == id || state.workflowChatReturns.any { it.route.id == id }

    fun retainInlineArtifactPage(stateKey: String): Boolean =
        state.navigation.inlineArtifactPageKey() == stateKey ||
            state.linkReturns.any { it.navigation.inlineArtifactPageKey() == stateKey }

    fun retainResourcesPage(threadId: String): Boolean =
        state.navigation.chatResourcesId == threadId ||
            state.linkReturns.any { it.navigation.chatResourcesId == threadId }

    fun retainHubArtifactPreview(visit: HubArtifactVisit, id: String): Boolean =
        state.hubArtifacts.retainsPreview(visit, id, state.navigation.artifacts?.searchResultId)

    fun removeSavedArtifactPreview(id: String?) {
        if (id != null) state.artifactVisit.previews.removeState(id)
    }

    fun removeSavedWorkflowDetail(id: String?) {
        if (id != null && state.workflowChatReturns.none { it.route.id == id }) {
            chrome.workflowPageState.removeState("workflow:$id")
        }
    }

    fun replaceWorkflowReturns(returns: List<WorkflowChatReturn>, depth: Int = 0) {
        val retired = state.workflowChatReturns
        state.workflowChatReturns = returns
        state.workflowReturnDepth = depth
        for (entry in retired) {
            val id = entry.route.id ?: continue
            if (!retainWorkflowPage(id)) chrome.workflowPageState.removeState("workflow:$id")
        }
    }

    fun retireLinkPages(links: List<ConversationLinkReturn>) {
        val keys =
            collectRetiredLinkPageKeys(
                retired = links,
                currentNavigation = state.navigation,
                remainingReturns = state.linkReturns,
            )
        for (id in keys.resourcesThreadIds) {
            chrome.resourcesPageState.removeState(resourcesPageKey(id))
        }
        for (key in keys.inlineArtifactKeys) {
            chrome.inlineArtifactPageState.removeState(key)
        }
    }

    fun clearConversationLinks() {
        state.recoveryNewChatOrigin = null
        chrome.conversationNavigationErrors.clear()
        chrome.chatDocumentReturn.clearPending()
        if (state.linkReturns.isNotEmpty()) {
            val retired = state.linkReturns
            state.linkReturns = emptyList()
            state.linkDepth = 0
            state.linkGeneration++
            retireLinkPages(retired)
        }
        state.linkPosition = null
        chrome.linkFocusKey = null
    }

    fun openChatArtifact(link: String, focusKey: String?, visit: ArtifactPreviewVisit? = null) {
        platform.cancelNotificationRouting()
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        chrome.chatDocumentReturn.clearPending()
        models.chatArtifacts?.showArtifactVisit(visit)
        state.navigation =
            state.navigation.copy(chatArtifactLink = link, chatArtifactFocusKey = focusKey)
    }

    fun clearChatArtifactFocus() {
        state.navigation =
            state.navigation.copy(chatArtifactLink = null, chatArtifactFocusKey = null)
    }

    fun closeFind(returnToActions: Boolean = false) {
        val find = state.findVisit ?: return
        if (find.inputFocused) {
            platform.focus.clearFocus()
            platform.keyboard?.hide()
        }
        if (returnToActions) chrome.restoreConversationActionsFocus = find.restoreActionsFocus
        state.findHost.visit = null
    }

    fun clearArtifactSelection() {
        val artifactPage = state.artifactPage
        val nav = state.navigation
        removeSavedArtifactPreview(nav.artifacts?.searchResultId ?: artifactPage.selectedId)
        artifactPage.selectedId = null
        artifactPage.openingRow = null
        artifactPage.catalogOpening = null
        artifactPage.restoreSourceArtifactId = null
        chrome.hubChatReturn.clearPending()
        models.artifacts?.showArtifactVisit(null)
        models.artifacts?.select(null)
        if (nav.artifacts != null) {
            state.navigation = nav.copy(artifacts = null)
        }
    }

    fun clearConnectorSelection() {
        chrome.pendingPermissionExit = null
        chrome.connectorOpeningRow = null
        state.connectorDirectory.slug = null
        models.connectors?.select(null)
    }

    fun clearWorkflowDraftReturn(draftReturn: WorkflowDraftReturn?) {
        val route = state.workflowRoute
        if (
            route.mode == WorkflowsMode.Directory &&
                draftReturn?.restoreFocus == true &&
                route.draftReturn == draftReturn
        ) {
            state.workflowRoute = route.copy(draftReturn = null)
        }
    }

    fun cancelWorkflowDraftHandoff() {
        clearWorkflowDraftReturn(models.workflows?.cancelDraftHandoff()?.draftReturn)
    }

    fun clearHubWorkflowSelection() {
        cancelWorkflowDraftHandoff()
        chrome.workflowOpeningRow = null
        val route = state.workflowRoute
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

    fun activeHubConnectorPermissions(): ConnectorUiState? =
        models.connectors?.uiState?.value?.takeIf {
            state.hub.searchActive &&
                state.hub.selectedHubDetail == HubDetailKind.Connector &&
                it.permissionsOpen
        }

    fun guardHubEdit(action: () -> Unit): Boolean {
        val currentConnector = activeHubConnectorPermissions()
        if (currentConnector?.permissionSave == ConnectorPermissionSave.Saving) return false
        if (currentConnector?.permissionSavePlan(Clock.System.now()) != null) {
            chrome.pendingPermissionExit = action
            return false
        }
        val current = models.workflows?.state?.value
        if (current?.writing == true) return false
        if (current?.editing?.draft?.changed == true) {
            state.pendingHubDiscard = action
            return false
        }
        if (current?.editing != null) models.workflows?.edit(null)
        action()
        return true
    }

    fun closeResources(
        returnToActions: Boolean = false,
        returnToCard: Boolean = false,
        preservePage: Boolean = false,
    ) {
        models.composer?.closeDraftPreview(restoreFocus = false)
        val nav = state.navigation
        if (nav.chatArtifactLink != null) {
            val pageKey = nav.inlineArtifactPageKey()
            val savedFocus = nav.chatArtifactFocusKey.takeIf { returnToCard }
            val inlineLinkFocus =
                savedFocus?.takeIf { it.startsWith("link/") }?.removePrefix("link/")
            if (inlineLinkFocus != null) chrome.linkFocusKey = inlineLinkFocus
            state.navigation =
                nav.copy(
                    chatArtifactLink = null,
                    chatArtifactFocusKey = if (inlineLinkFocus != null) null else savedFocus,
                )
            if (!preservePage) {
                chrome.chatDocumentReturn.clearPending()
                models.chatArtifacts?.showArtifactVisit(null)
                models.chatArtifacts?.select(null)
                if (
                    pageKey != null &&
                        state.linkReturns.none { it.navigation.inlineArtifactPageKey() == pageKey }
                ) {
                    chrome.inlineArtifactPageState.removeState(pageKey)
                }
            }
        }
        val updatedNav = state.navigation
        if (!returnToCard && updatedNav.chatArtifactFocusKey != null) {
            state.navigation = updatedNav.copy(chatArtifactFocusKey = null)
        }
        val resourcesThread = state.navigation.chatResourcesId ?: return
        if (!returnToActions) chrome.restoreConversationActionsFocus = false
        state.navigation = state.navigation.copy(chatResourcesId = null)
        if (!preservePage) {
            chrome.chatDocumentReturn.clearPending()
            models.chatArtifacts?.showArtifactVisit(null)
            models.chatArtifacts?.select(null)
            if (state.linkReturns.none { it.navigation.chatResourcesId == resourcesThread }) {
                chrome.resourcesPageState.removeState(resourcesPageKey(resourcesThread))
            }
        }
    }

    fun releaseSearchFocus() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        chrome.focusSearch = false
    }

    fun resetHubWorkflowRoute() {
        val route = state.workflowRoute
        if (route.mode == WorkflowsMode.Directory) {
            removeSavedWorkflowDetail(route.id)
            changeWorkflowRoute(WorkflowsRoute())
        }
    }

    fun resetHubTransientState(
        preserveArtifactPage: Boolean = false,
        artifactId: String? = state.detailHubArtifactId,
    ) {
        cancelWorkflowDraftHandoff()
        state.pendingHubDiscard = null
        chrome.pendingPermissionExit = null
        chrome.previousArtifactQuery = ArtifactQuery()
        chrome.artifactRefreshAnnouncements.retain(emptyList())
        if (!preserveArtifactPage) {
            state.artifactVisit.reset(artifactId)
            chrome.hubChatReturn.clearPending()
        }
        models.artifacts?.showArtifactVisit(null)
        models.artifacts?.select(null)
        chrome.connectorOpeningRow = null
        chrome.connectorReturnFocus.cancel()
        chrome.connectorPosition.requestScrollToItem(0)
        state.connectorDirectory.reset()
        models.connectors?.select(null)
        chrome.workflowOpeningRow = null
        chrome.workflowReturnFocus.cancel()
        chrome.workflowDirectoryPosition.requestScrollToItem(0)
        state.workflowDraftError = null
        resetHubWorkflowRoute()
    }

    fun closeSearchNow() {
        platform.cancelNotificationRouting()
        releaseSearchFocus()
        val artifactId = state.detailHubArtifactId
        val managing = state.managingChatConnectors
        val activeSearchHost = state.searchHost
        resetHubTransientState(artifactId = artifactId)
        activeSearchHost.reset()
        if (managing) {
            state.chatConnectorVisit = null
            state.hubArtifacts.takeConnectorSource()?.let { source ->
                state.navigation = source
                models.artifacts?.previewStore?.finishSourceDetour(restore = true)
            }
        } else {
            chrome.restoreSearchFocus = true
            state.navigation = state.navigation.copy(search = SearchRoute.Closed, artifacts = null)
        }
    }

    fun closeSearch() {
        guardHubEdit { closeSearchNow() }
    }

    fun closeCodeReader() {
        platform.cancelNotificationRouting()
        state.codeReading.close()
        if (state.listWidth == null && state.hub.searchActive) {
            releaseSearchFocus()
            state.navigation = state.navigation.copy(search = SearchRoute.ReturnOnBack)
        }
    }

    fun openSearch() {
        // Capture current target before clearArtifactSelection() removes artifacts.sourceId.
        val preservedTarget = state.target
        val hadArtifactSource = state.navigation.artifacts?.sourceId != null
        platform.cancelNotificationRouting()
        closeResources()
        if (hadArtifactSource) {
            state.linkPosition = null
            clearArtifactSelection()
        }
        chrome.restoreSearchFocus = chrome.searchEntryFocused
        platform.focus.clearFocus()
        chrome.restoreModelAccountsFailureId = null
        resetHubTransientState()
        state.artifactVisit.search.reset()
        chrome.focusSearch = true
        state.navigation =
            state.navigation.copy(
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
        platform.cancelNotificationRouting()
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        val transition =
            buildOpenWorkflowTransition(
                currentRoute = state.workflowRoute,
                currentOrigin = state.workflowOrigin,
                currentNavigation = state.navigation,
                currentReturns = state.workflowChatReturns,
                currentReturnDepth = state.workflowReturnDepth,
                workflowId = id,
                tab = tab,
                sourceRow = sourceRow,
                triggerSource = triggerSource,
            )
        replaceWorkflowReturns(transition.nextReturns, transition.nextReturnDepth)
        state.workflowOrigin = transition.nextOrigin
        state.workflowDraftError = null
        transition.evictedWorkflowId?.let(::removeSavedWorkflowDetail)
        changeWorkflowRoute(transition.nextRoute)
    }

    fun finishWorkflowArtifactSource(restore: Boolean) {
        val selectedId = state.detailHubArtifactId
        if (state.hubArtifacts.finishWorkflowDraft(selectedId, restore)) {
            models.artifacts?.previewStore?.finishSourceDetour(restore)
        }
    }

    fun replaceHubWorkflowOrigin() {
        finishWorkflowArtifactSource(restore = false)
        replaceWorkflowReturns(emptyList())
        state.workflowOrigin = state.navigation
    }

    fun closeWorkflows(restoreSource: Boolean = true) {
        cancelWorkflowDraftHandoff()
        state.workflowConnectionReturn = null
        val transition =
            buildCloseWorkflowTransition(
                currentRoute = state.workflowRoute,
                currentOrigin = state.workflowOrigin,
                currentNavigation = state.navigation,
                currentReturns = state.workflowChatReturns,
                currentReturnDepth = state.workflowReturnDepth,
                restoreSource = restoreSource,
            )
        transition.restoreLinkPosition?.let { state.linkPosition = it }
        transition.restoreLinkFocusKey?.let { chrome.linkFocusKey = it }
        state.workflowOrigin = transition.nextOrigin
        changeWorkflowRoute(transition.nextRoute)
        replaceWorkflowReturns(transition.nextReturns, transition.nextReturnDepth)
        transition.evictClosedId?.let(::removeSavedWorkflowDetail)
        if (transition.finishArtifactSource) finishWorkflowArtifactSource(restore = false)
    }

    fun leaveWorkflowChat(): Boolean {
        if (!state.chatFromWorkflows) return false
        closeWorkflows(restoreSource = false)
        return true
    }

    fun returnToWorkflows() {
        clearConversationLinks()
        models.composer?.closeDraftPreview(restoreFocus = false)
        if (state.workflowOrigin.artifacts?.sourceId != null) {
            finishWorkflowArtifactSource(restore = true)
        }
        state.navigation = state.workflowOrigin
        changeWorkflowRoute(workflowReturnRoute(state.workflowRoute, state.listWidth != null))
    }

    fun openSearchArtifact(searchResultId: String, visit: ArtifactPreviewVisit? = null) {
        platform.cancelNotificationRouting()
        closeResources()
        val artifactPage = state.artifactPage
        val previousId = state.detailHubArtifactId
        if (searchResultId != previousId) {
            removeSavedArtifactPreview(previousId)
        }
        clearHubDetails(keepArtifact = true)
        releaseSearchFocus()
        artifactPage.restoreSourceArtifactId = null
        chrome.hubChatReturn.clearPending()
        models.artifacts?.showArtifactVisit(visit)
        val searchEntry = visit?.entries?.getOrNull(visit.selectedIndex)
        state.navigation =
            state.navigation.copy(
                artifacts =
                    ArtifactsDestination(
                        searchResultId = searchResultId,
                        searchResultMode = searchEntry?.previewMode ?: ArtifactPreviewMode.Standard,
                    ),
            )
    }

    fun closeHubArtifactDetail() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        if (state.navigation.artifacts?.searchResultId != null) {
            clearArtifactSelection()
            return
        }
        val visit = state.artifactVisit
        val artifactPage = visit.page
        val current = artifactPage.selectedId ?: return
        val gallery = models.artifacts?.previewVisit?.takeIf { it.initialLink == current }
        val denied = gallery?.edge == ArtifactPreviewEdge.Denied
        val openingQuery =
            (gallery?.query ?: artifactPage.catalogOpening?.query).takeUnless { denied }
        val activeHubSearch = state.activeHubSearch
        openingQuery?.let {
            chrome.previousArtifactQuery = it
            artifactPage.filter = it.filter
            if (activeHubSearch.keyword != it.keyword) {
                activeHubSearch.restoreQuery(it.keyword)
            }
            models.artifacts?.query(it, debounce = false)
        }
        visit.returnFocus.returningFrom(
            current,
            platform.returnInputMode.inputMode,
            keyboardOnly = false,
            previousIndex = artifactPage.openingRow?.index,
            rowOffset = artifactPage.openingRow?.offset.takeUnless { denied },
        )
        clearArtifactSelection()
    }

    fun closeHubWorkflowDetail() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        val route = state.workflowRoute
        val id = route.id
        if (id != null && !state.handoffPending) {
            if (state.activeHubSearch.type == WorkspaceSearchType.Workflows) {
                chrome.workflowReturnFocus.returningFrom(
                    id,
                    platform.returnInputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = chrome.workflowOpeningRow?.index,
                    rowOffset = chrome.workflowOpeningRow?.offset,
                )
            }
            chrome.workflowOpeningRow = null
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
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        val slug = state.connectorDirectory.slug
        if (slug != null) {
            if (state.activeHubSearch.type == WorkspaceSearchType.Connectors) {
                chrome.connectorReturnFocus.returningFrom(
                    "connector-$slug",
                    platform.returnInputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = chrome.connectorOpeningRow?.index,
                    rowOffset = chrome.connectorOpeningRow?.offset,
                )
                if (state.listWidth == null) {
                    chrome.enteredConnectorDirectory = true
                    chrome.enteredConnectorConnected = state.connectorDirectory.connected
                    models.connectors?.enterDirectoryTab(state.connectorDirectory.connected)
                }
            }
            clearConnectorSelection()
        } else {
            closeSearch()
        }
    }

    fun resetSearchOnExit(next: SearchRoute, leftWorkflowChat: Boolean = false) {
        if (
            shouldResetSearchOnExit(
                currentSearch = state.navigation.search,
                nextSearch = next,
                workflowRouteMode = state.workflowRoute.mode,
                workflowOriginSearchOpen = state.workflowOrigin.search.isOpen,
                chatFromWorkflows = leftWorkflowChat || state.chatFromWorkflows,
            )
        ) {
            state.artifactVisit.search.reset()
        }
    }

    fun returnToList() {
        clearConversationLinks()
        closeResources()
        val search = returnSearchRoute(state.navigation.search, state.listWidth != null)
        resetSearchOnExit(search)
        state.navigation =
            state.navigation.copy(
                target = WorkspaceTarget.List,
                search = search,
                searchMessageAnchor = null,
                forYouReturnThread = null,
            )
    }

    fun finishRenameFocus(request: WorkspaceRenameTarget) {
        models.namePresentation?.finishFocus(request)
    }

    fun leaveConnectorHubSource(keepCurrentArtifact: Boolean = false) {
        if (
            state.hubArtifacts.abandonConnectorSource(
                state.detailHubArtifactId,
                keepCurrentVisit = keepCurrentArtifact,
            )
        ) {
            models.artifacts?.previewStore?.finishSourceDetour(restore = false)
        }
    }

    fun promoteManageConnectorsToOpenSearch(
        adoptSearch: Boolean = true,
        keepCurrentArtifact: Boolean = false,
    ): Boolean {
        val visit = state.chatConnectorVisit?.takeIf { it.slug == null } ?: return false
        leaveConnectorHubSource(keepCurrentArtifact)
        if (adoptSearch) {
            state.artifactVisit.search.visit.adoptFrom(state.manageConnectorsSearch.visit)
        }
        state.chatConnectorVisit = null
        state.manageConnectorsSearch.reset()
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
        leftWorkflowChat: Boolean = false,
    ) {
        platform.cancelNotificationRouting()
        if (!fromLink) clearConversationLinks()
        if (!keepAttachmentVisit) closeResources(preservePage = fromLink)
        // Close Find before clearArtifactSelection() removes artifacts.sourceId from the target.
        closeFind()
        val leavingArtifactSource = state.navigation.artifacts?.sourceId != null && !fromLink
        if (leavingArtifactSource) {
            resetHubTransientState()
            clearArtifactSelection()
        }
        val search =
            resolveConversationSearchRoute(
                currentSearch = state.navigation.search,
                fromSearch = fromSearch,
                fromLink = fromLink,
                leavingArtifactSource = leavingArtifactSource,
                wide = state.listWidth != null,
            )
        if (fromSearch) {
            clearHubDetails()
            if (
                !promoteManageConnectorsToOpenSearch(
                    adoptSearch = search != SearchRoute.Closed,
                ) && state.chatConnectorVisit != null
            ) {
                dismissComposerOptionsFor(state.chatConnectorVisit?.composerKey)
                state.chatConnectorVisit = null
                state.manageConnectorsSearch.reset()
            }
        }
        if (fromSearch) releaseSearchFocus()
        resetSearchOnExit(search, leftWorkflowChat = leftWorkflowChat)
        chrome.conversations.open(threadId)
        if (destination is WorkspaceTarget.NewChat) {
            chrome.conversations.open(ComposerTarget(projectId = destination.projectId).key)
        }
        chrome.restoreModelAccountsFailureId = null
        val currentNav = state.navigation
        state.navigation =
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
        leftWorkflowChat: Boolean = false,
    ) {
        val activeChats = models.listOwner ?: return
        val pending =
            models.composer?.uiState?.value?.pendingNewChat(chat.id).takeIf { models.chats != null }
        val destination =
            if (pending == null) WorkspaceTarget.Chat(chat.id)
            else WorkspaceTarget.NewChat(pending.projectId)
        openConversation(
            threadId = chat.id,
            destination = destination,
            fromSearch = fromSearch,
            fromLink = fromLink,
            keepAttachmentVisit = keepAttachmentVisit,
            leftWorkflowChat = leftWorkflowChat,
        )
        if (models.chats != null && pending == null) models.composer?.acknowledge(chat.id)
        activeChats.history.open(chat, refreshIfSame = refreshIfSame)
    }

    fun returnFromLink(chatUnavailable: Boolean = false): Boolean {
        val pop =
            popLinkReturn(
                current = state.linkReturns,
                currentDepth = state.linkDepth,
                currentNavigation = state.navigation,
            )
        state.linkReturns = pop.remaining
        state.linkDepth = pop.nextDepth
        closeFind()
        closeResources()
        state.linkPosition = pop.restorePosition
        chrome.linkFocusKey = pop.restoreFocusKey
        val returnedToDocument =
            if (pop.source.fromPreview) {
                val preview = pop.source.preview
                if (preview != null) models.chatArtifacts?.showArtifactVisit(preview)
                chrome.chatDocumentReturn.completeReturn(
                    origin = pop.source.documentOrigin,
                    chatUnavailable = chatUnavailable,
                    fallbackArtifactId = pop.fallbackArtifactId,
                )
            } else {
                false
            }
        state.navigation = pop.nextNavigation
        models.listState.value.threads.visibleChat(pop.source.threadId)?.let {
            models.chats?.history?.open(it)
        }
        return returnedToDocument
    }

    fun showConversationNavigationError(threadId: String, message: String) {
        chrome.conversationNavigationErrors.add(ConversationNavigationError(threadId, message))
    }

    fun reportNotificationRunUnavailable(
        chatTarget: WorkspaceTarget.Chat?,
        position: ConversationLinkPosition,
        threadId: String,
    ) {
        if (state.navigation.target == chatTarget && state.linkPosition === position) {
            state.linkPosition = null
            showConversationNavigationError(threadId, platform.strings.missingMessage)
        }
    }

    fun resolveSearchMessage(
        chatTarget: WorkspaceTarget.Chat?,
        anchor: SearchMessageAnchor,
        found: Boolean,
        threadId: String,
    ) {
        val nav = state.navigation
        if (nav.target == chatTarget && nav.searchMessageAnchor == anchor) {
            state.navigation = nav.copy(searchMessageAnchor = null)
            if (!found) {
                showConversationNavigationError(threadId, platform.strings.missingMessage)
            }
        }
    }

    fun reportBrowserUnavailable(threadId: String) {
        showConversationNavigationError(threadId, platform.strings.browserUnavailable)
    }

    fun openConversationWebLink(url: String, threadId: String?) {
        if (!openWebLink(platform.context, url) && threadId != null) {
            reportBrowserUnavailable(threadId)
        }
    }

    fun returnFromUnavailableLink(source: ConversationLinkReturn, confirmed: Boolean = false) {
        if (state.linkReturns.lastOrNull() !== source) return
        resolveUnavailableTriggerLink(
                source = source,
                destination = state.linkPosition?.destination,
                currentTarget = state.navigation.target,
                confirmed = confirmed,
            )
            ?.let { chrome.unavailableTriggerLinks += it }
        val returnedToDocument = returnFromLink(chatUnavailable = source.fromPreview)
        if (source.fromPreview && returnedToDocument) {
            return
        }
        showConversationNavigationError(source.threadId, platform.strings.linkUnavailable)
    }

    fun openMessageLink(
        link: ConversationLink,
        source: ConversationLinkSource,
        fromArtifact: Boolean = false,
        documentOrigin: ArtifactDocumentChatOrigin? = null,
    ) {
        val target = state.target
        val thread = state.liveActiveThread()
        when (link) {
            is ConversationLink.Mail -> {
                val threadId = (target as? WorkspaceTarget.Chat)?.id
                if (!openMailLink(platform.context, link.uri) && threadId != null) {
                    showConversationNavigationError(threadId, platform.strings.mailAppUnavailable)
                }
            }
            is ConversationLink.Workflow -> {
                val current = thread ?: return
                if (
                    link in chrome.unavailableTriggerLinks ||
                        !models.workflows?.state?.value.allowsTriggerLinks
                ) {
                    showConversationNavigationError(current.id, platform.strings.linkUnavailable)
                    return
                }
                chrome.linkFocusKey = null
                openWorkflows(link.workflowId, WorkflowTab.Automations, triggerSource = source)
            }
            is ConversationLink.Web -> {
                val artifactLink =
                    if (
                        !fromArtifact &&
                            state.navigation.chatResourcesId == null &&
                            triggerFocusMessage(source.key) == null
                    ) {
                        models.chatArtifacts?.parseArtifactLink(link)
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
                val destination = models.listState.value.threads.visibleChat(link.threadId)
                if (destination == null) {
                    showConversationNavigationError(current.id, platform.strings.linkUnavailable)
                    return
                }
                if (destination.id == current.id && link.anchor == null && !fromArtifact) return
                val preview = models.chatArtifacts?.previewVisit.takeIf { fromArtifact }
                val entry =
                    ConversationLinkReturn(
                        navigation = state.navigation,
                        threadId = current.id,
                        source = source,
                        fromPreview = fromArtifact,
                        preview = preview,
                        documentOrigin = documentOrigin.takeIf { fromArtifact },
                    )
                val pushed =
                    pushLinkReturn(
                        current = state.linkReturns,
                        currentDepth = state.linkDepth,
                        entry = entry,
                    )
                state.linkReturns = pushed.kept
                state.linkDepth = pushed.nextDepth
                if (fromArtifact) chrome.chatDocumentReturn.clearPending()
                retireLinkPages(pushed.retired)
                state.linkPosition =
                    ConversationLinkPosition(
                        destination =
                            link.anchor?.let { ConversationFindTarget(it.id, null, it.isRun) },
                    )
                chrome.linkFocusKey = null
                platform.focus.clearFocus()
                platform.keyboard?.hide()
                openChat(destination, fromLink = true)
            }
        }
    }

    fun showArtifactSource(request: ArtifactChatSourceRequest) {
        platform.cancelNotificationRouting()
        openMessageLink(
            request.chat,
            ConversationLinkSource("", null),
            fromArtifact = true,
            documentOrigin = request.origin,
        )
    }

    fun openSearchMessage(hit: SearchMessageHit) {
        val activeChats = models.chats ?: return
        val result =
            activeChats.uiState.value.threads.firstOrNull {
                it.id == hit.threadId && it.hidden != true
            } ?: return
        val leftWorkflowChat = leaveWorkflowChat()
        openConversation(
            threadId = result.id,
            destination = WorkspaceTarget.Chat(result.id),
            fromSearch = true,
            searchMessageAnchor = SearchMessageAnchor(hit.seqId, hit.sourceRange),
            leftWorkflowChat = leftWorkflowChat,
        )
        models.composer?.acknowledge(result.id)
        activeChats.history.open(result)
    }

    fun openProvisionalChat(chat: ProvisionalChat) {
        val leftWorkflowChat = leaveWorkflowChat()
        val entry =
            models.composer?.uiState?.value?.journal?.entries?.entries?.firstOrNull {
                it.key.startsWith("new:") && it.value.createdThreadId == chat.threadId
            }
        val pending = models.composer?.uiState?.value?.pendingNewChat(chat.threadId)
        val destination =
            resolveProvisionalChatDestination(
                threadId = chat.threadId,
                pendingNewChatProjectId = pending?.projectId,
                hasPendingNewChat = pending != null,
                journalEntryKey = entry?.key,
            )
        openConversation(
            chat.threadId,
            destination,
            fromSearch = false,
            leftWorkflowChat = leftWorkflowChat,
        )
    }

    fun startNewChat(projectId: String?, resetDestination: Boolean = true) {
        val activeComposer = models.composer ?: return
        platform.cancelNotificationRouting()
        val leftWorkflowChat = leaveWorkflowChat()
        clearConversationLinks()
        closeResources()
        val leavingArtifactSource = state.navigation.artifacts?.sourceId != null
        if (leavingArtifactSource) {
            resetHubTransientState()
            clearArtifactSelection()
        }
        if (resetDestination) activeComposer.beginNew(projectId)
        chrome.conversations.open(ComposerTarget(projectId = projectId).key)
        val search =
            resolveStartNewChatSearchRoute(
                currentSearch = state.navigation.search,
                leavingArtifactSource = leavingArtifactSource,
            )
        resetSearchOnExit(search, leftWorkflowChat = leftWorkflowChat)
        state.navigation =
            state.navigation.copy(
                target = WorkspaceTarget.NewChat(projectId),
                search = search,
                searchMessageAnchor = null,
            )
    }

    fun dismissOverlaysForDeepLink() {
        // Capture current target and connector visit before closing workflows/hub state.
        val shareOriginComposerKey =
            resolveDeepLinkOriginComposerKey(
                chatConnectorVisit = state.chatConnectorVisit,
                target = state.target,
                wide = state.listWidth != null,
            )
        state.deepLinkEpoch++
        platform.dismissHostOverlays()
        if (state.workflowRoute.mode != WorkflowsMode.Closed) {
            closeWorkflows(restoreSource = false)
        }
        resetHubTransientState()
        dismissComposerOptionsFor(shareOriginComposerKey)
        leaveConnectorHubSource()
        state.chatConnectorVisit = null
        state.connectorPermissionsReturnKey = null
        state.workflowConnectorVisit = null
        state.workflowConnectionReturn = null
        models.connectors?.select(null)
        clearConversationLinks()
        closeResources()
        closeFind()
        state.codeReading.close()
        chrome.confirmingProjectDelete = null
        chrome.moveTarget = null
        models.namePresentation?.editor?.let { models.namePresentation?.dismiss(it) }
        models.namePresentation?.projectCreation?.let { editor ->
            models.namePresentation?.dismissProjectCreation(editor, models.chats)
        }
        chrome.focusSearch = false
        state.artifactVisit.search.reset()
        state.manageConnectorsSearch.reset()
        chrome.restoreModelAccountsFailureId = null
        state.restoreForYouEntry = false
        chrome.restoreConversationActionsFocus = false
        chrome.restoreShareFocus = false
        models.chats?.let { owner -> owner.shareVisit.value?.let(owner::closeConversationShare) }
        chrome.restoreSearchFocus = false
        chrome.restoreSettingsFocus = false
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        models.composer?.closeDraftPreview(restoreFocus = false)
        models.composer?.replyFork?.let { models.composer?.closeFork(it) }
        chrome.shareEpoch++
        chrome.composerOverlayDismiss++
        state.navigation = dismissOverlaysNavigation(state.navigation)
    }

    fun workflowDraft(
        prefix: String,
        workflowId: String? = null,
        draftReturn: WorkflowDraftReturn? = null,
    ) {
        val activeComposer = models.composer ?: return
        val activeWorkflows = models.workflows ?: return
        if (!state.workspaceReady) return
        val route = state.workflowRoute
        val useOriginTab = route.tab.takeIf { draftReturn?.action == WorkflowDraftAction.Use }
        val promoteManageConnectors = state.managingChatConnectors
        val nav = state.navigation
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
        platform.cancelNotificationRouting()
        if (draftReturn?.restoreFocus == true) {
            state.workflowRoute = route.copy(draftReturn = draftReturn)
        }
        state.workflowDraftError = null
    }

    fun returnFromArtifactSource(chatUnavailable: Boolean = false) {
        state.linkPosition = null
        closeResources()
        closeFind()
        state.codeReading.close()
        val nav = state.navigation
        chrome.hubChatReturn.completeReturn(
            origin = nav.artifacts?.documentOrigin,
            chatUnavailable = chatUnavailable,
            fallbackArtifactId = state.detailHubArtifactId,
        )
        state.navigation =
            nav.copy(
                artifacts =
                    nav.artifacts
                        ?.takeIf { it.searchResultId != null }
                        ?.copy(sourceId = null, documentOrigin = null),
            )
    }

    fun returnFromUnavailableDocumentLink(sourceId: String) {
        if (state.navigation.artifacts?.sourceId != sourceId) return
        returnFromArtifactSource(chatUnavailable = true)
    }

    fun manageChatConnectors(
        origin: ComposerTarget,
        account: ConnectorAccountTarget?,
        openPermissions: Boolean = false,
    ) {
        val preservedTarget = state.target
        val wideWelcome =
            state.listWidth != null &&
                preservedTarget == WorkspaceTarget.List &&
                models.composer != null
        val hadArtifactSource = state.navigation.artifacts?.sourceId != null
        platform.cancelNotificationRouting()
        state.connectorPermissionsReturnKey = null
        if (wideWelcome) {
            state.navigation = state.navigation.copy(target = WorkspaceTarget.NewChat(null))
        }
        state.dismissedComposerOptions -= origin.key
        if (account == null) {
            if (hadArtifactSource) {
                models.artifacts?.previewStore?.retainSourcePreview()
            }
            resetHubTransientState(preserveArtifactPage = hadArtifactSource)
            if (hadArtifactSource) {
                state.hubArtifacts.suspendForConnectors(state.navigation)
                state.navigation =
                    state.navigation.copy(
                        target = preservedTarget,
                        search = SearchRoute.Closed,
                        artifacts = null,
                        searchMessageAnchor = null,
                        forYouReturnThread = null,
                    )
            }
            state.manageConnectorsSearch.reset()
            chrome.focusSearch = false
        }
        state.chatConnectorVisit =
            ChatConnectorVisit(
                origin.key,
                account?.slug,
                account?.connectionId,
                openPermissions,
            )
    }

    fun back() {
        platform.cancelNotificationRouting()
        val nav = state.navigation
        val target = state.target
        val find = state.findVisit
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
                    hasLinkReturns = state.linkReturns.isNotEmpty(),
                    recoveryNewChatOrigin = state.recoveryNewChatOrigin,
                    target = target,
                    returnsToForYou = returnsToForYou,
                    artifactSource = nav.artifacts?.sourceId,
                    searchOpen = nav.search.isOpen,
                    managingChatConnectors = state.managingChatConnectors,
                    chatFromWorkflows = state.chatFromWorkflows,
                )
        ) {
            WorkspaceBackStep.CloseFind -> closeFind(returnToActions = true)
            WorkspaceBackStep.ReturnFindToResults -> {
                platform.focus.clearFocus()
                find?.returnToResults(platform.returnInputMode.inputMode)
            }
            is WorkspaceBackStep.NavigateSettings -> {
                if (step.clearModelAccountsFailure) {
                    chrome.restoreModelAccountsFailureId = null
                }
                state.navigation =
                    nav.copy(
                        settings = step.next,
                        settingsReturnDirectly =
                            if (step.resetReturnDirectly) false else nav.settingsReturnDirectly,
                    )
            }
            WorkspaceBackStep.ReturnFromLink -> returnFromLink()
            is WorkspaceBackStep.ReturnFromRecoveryNewChat -> {
                state.recoveryNewChatOrigin = null
                state.navigation = step.origin
                val threadId = (step.origin.target as? WorkspaceTarget.Chat)?.id
                threadId?.let(chrome.conversations::open)
                threadId
                    ?.let { models.listState.value.threads.visibleChat(it) }
                    ?.let { models.chats?.history?.open(it) }
            }
            WorkspaceBackStep.ReturnToForYou ->
                state.navigation =
                    nav.copy(target = WorkspaceTarget.ForYou, forYouReturnThread = null)
            WorkspaceBackStep.ExitForYouToList -> {
                state.restoreForYouEntry = true
                returnToList()
            }
            WorkspaceBackStep.ReturnFromArtifactSource -> returnFromArtifactSource()
            WorkspaceBackStep.CloseSearch -> closeSearch()
            WorkspaceBackStep.ReturnToWorkflows -> returnToWorkflows()
            WorkspaceBackStep.ReturnToList -> returnToList()
        }
    }

    fun finishShare() {
        val visit = platform.activeShare ?: return
        if (visit.replyId == null) {
            chrome.restoreConversationActionsFocus = chrome.restoreShareFocus
            chrome.restoreShareFocus = false
        }
        models.chats?.closeConversationShare(visit)
    }

    fun isProjectDraftTargetActive(draft: ComposerTarget): Boolean =
        when (val route = state.navigation.target) {
            is WorkspaceTarget.NewChat -> route.projectId == draft.projectId
            WorkspaceTarget.List ->
                state.listWidth != null &&
                    state.target == WorkspaceTarget.List &&
                    models.composer != null &&
                    draft.projectId == null
            else -> false
        }

    fun handOffRecoveredProjectDraft(recovered: ComposerTarget) {
        val newChat = state.target as? WorkspaceTarget.NewChat
        if (
            newChat?.projectId != null &&
                newChat.projectId == recovered.projectId &&
                state.navigation.target == newChat
        ) {
            chrome.conversations.handOffNewChat(recovered.key)
            state.navigation = state.navigation.copy(target = WorkspaceTarget.NewChat(null))
        }
    }

    fun leaveDirectConnector() {
        if (state.workflowConnectorVisit != null) {
            state.workflowConnectionReturn = state.workflowConnectorVisit
            state.workflowConnectorVisit = null
        } else {
            state.connectorPermissionsReturnKey =
                state.chatConnectorVisit?.takeIf { it.openPermissions }?.composerKey
            state.chatConnectorVisit = null
        }
    }

    fun rowAction(id: String, action: ChatRowAction, fromConversation: Boolean = false): Boolean {
        val nav = state.navigation
        val artifactSource = nav.artifacts?.sourceId
        val chatFromWorkflows = state.chatFromWorkflows
        val feedbackFromConversation = action == ChatRowAction.Delete && fromConversation
        val started =
            models.chats?.performRowAction(
                id,
                action,
                fromConversation,
                feedbackWorkflowId =
                    state.workflowRoute.id.takeIf {
                        feedbackFromConversation && chatFromWorkflows
                    },
                feedbackInSearch =
                    feedbackFromConversation &&
                        !chatFromWorkflows &&
                        artifactSource != id &&
                        returnSearchRoute(nav.search, state.listWidth != null).isOpen,
            ) == true
        if (started && action == ChatRowAction.Delete) {
            when (
                resolveDeleteActiveChatFallback(
                    deletedId = id,
                    activeChatId = state.activeChatId,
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
        if (
            models.chats?.moveThreadToProject(
                from.threadId,
                destination,
                fromConversation = !from.fromList,
            ) == true &&
                state.showChatList &&
                destination != null &&
                platform.returnInputMode.inputMode == InputMode.Keyboard
        ) {
            chrome.moveFocus = ProjectMoveFocus(from.threadId, destination)
        }
    }

    fun requestMove(id: String, fromList: Boolean) {
        val list = models.listState.value
        val chat = list.threads.firstOrNull { it.id == id && it.hidden != true } ?: return
        if (ChatRowAction.MoveProject !in list.rowActions(chat) || id in list.pendingRowActions) {
            return
        }
        chrome.moveTarget = ChatMoveTarget(id, fromList)
    }

    fun openForYou() {
        platform.cancelNotificationRouting()
        val leftWorkflowChat = leaveWorkflowChat()
        clearConversationLinks()
        closeResources()
        closeFind()
        if (state.navigation.artifacts?.sourceId != null) {
            resetHubTransientState()
            clearArtifactSelection()
        }
        resetSearchOnExit(SearchRoute.Closed, leftWorkflowChat = leftWorkflowChat)
        state.navigation =
            state.navigation.copy(
                target = WorkspaceTarget.ForYou,
                search = SearchRoute.Closed,
                forYouReturnThread = null,
                searchMessageAnchor = null,
            )
    }

    fun openArtifactSourceFromHub(request: ArtifactChatSourceRequest) {
        val source = request.chat
        leaveWorkflowChat()
        clearConversationLinks()
        closeResources()
        closeFind()
        state.codeReading.close()
        val promoted = promoteManageConnectorsToOpenSearch(keepCurrentArtifact = true)
        chrome.hubChatReturn.clearPending()
        state.linkPosition =
            source.anchor?.let {
                ConversationLinkPosition(
                    destination = ConversationFindTarget(it.id, null, it.isRun),
                )
            }
        chrome.conversations.open(source.threadId)
        val nav = state.navigation
        state.navigation =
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
        platform.cancelNotificationRouting()
        chrome.restoreSettingsFocus = restoreFocus
        chrome.restoreModelAccountsFailureId = null
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.navigation =
            state.navigation.copy(
                settings = SettingsDestination.Overview,
                settingsReturnDirectly = false,
            )
    }

    fun openSettingsPage(page: SettingsDestination) {
        chrome.restoreModelAccountsFailureId = null
        state.navigation = state.navigation.copy(settings = page, settingsReturnDirectly = false)
    }

    fun openModelAccountsRecovery(failureId: String, restoreFocus: Boolean) {
        chrome.restoreModelAccountsFailureId = failureId.takeIf { restoreFocus }
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.navigation =
            state.navigation.copy(
                settings = SettingsDestination.ModelAccounts,
                settingsReturnDirectly = true,
            )
    }

    fun openCreditsRecovery() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.navigation =
            state.navigation.copy(
                settings = SettingsDestination.CreditBalance,
                settingsReturnDirectly = true,
            )
    }

    fun openRecoveryNewChat(projectId: String?) {
        val origin = state.navigation
        startNewChat(projectId)
        state.recoveryNewChatOrigin = origin
    }

    fun openResources(threadId: String, restoreFocus: Boolean) {
        platform.cancelNotificationRouting()
        chrome.restoreConversationActionsFocus = restoreFocus
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.navigation = state.navigation.copy(chatResourcesId = threadId)
    }

    fun openFind(selected: ConfirmedChat, restoreFocus: Boolean) {
        platform.cancelNotificationRouting()
        val find = state.findVisit
        if (find != null) {
            platform.focus.clearFocus()
            find.returnToResults(platform.returnInputMode.inputMode)
        } else {
            val history = models.chats?.history
            val transcript =
                history?.uiState?.value?.takeIf { it.thread?.id == selected.id }?.transcript
            val rows = history?.checkpoint(selected.id)?.rows.orEmpty()
            state.findHost.visit =
                ConversationFindVisit(
                    transcript,
                    rows,
                    models.chatArtifacts != null,
                    restoreFocus,
                    models.chatArtifacts?.inlineImages?.names(selected.id),
                    threadId = selected.id,
                    actionOrgId = models.actionOrgId,
                    actionUserId = models.actionUserId,
                    awaitingSnapshot = transcript == null,
                )
        }
    }

    fun openShare(threadId: String, restoreFocus: Boolean) {
        platform.cancelNotificationRouting()
        chrome.restoreShareFocus = restoreFocus
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        models.chats?.shareConversation(threadId)
    }

    fun createWorkflow(focused: Boolean) {
        workflowDraft(
            "${platform.strings.workflowCreationPrompt}\n\n",
            draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Create, focused),
        )
    }

    fun changeWorkflowDetailRoute(next: WorkflowsRoute) {
        if (next.id != state.workflowRoute.id && state.workflowDraftError?.workflowId != null) {
            state.workflowDraftError = null
        }
        changeWorkflowRoute(next.copy(draftReturn = null))
    }

    fun clearWorkflowDraftFocus() {
        state.workflowRoute = state.workflowRoute.copy(draftReturn = null)
    }

    fun openWorkflowConnection(slug: String, ruleId: String?) {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.workflowConnectionReturn = null
        state.workflowConnectorVisit = WorkflowConnectorVisit(slug, ruleId)
    }

    fun openListChat(chat: ConfirmedChat) {
        val leftWorkflowChat =
            if (state.target != WorkspaceTarget.Chat(chat.id)) leaveWorkflowChat() else false
        openChat(chat, leftWorkflowChat = leftWorkflowChat)
    }

    fun openHubChat(chat: ConfirmedChat) {
        val leftWorkflowChat = leaveWorkflowChat()
        openChat(chat, fromSearch = true, leftWorkflowChat = leftWorkflowChat)
    }

    fun selectHubSearchType(next: WorkspaceSearchType): Boolean {
        val defersUntilDiscard =
            models.workflows?.state?.value?.editing?.draft?.changed == true ||
                activeHubConnectorPermissions()?.permissionSavePlan(Clock.System.now()) != null
        return guardHubEdit {
            val activeHubSearch = state.activeHubSearch
            val artifactPage = state.artifactPage
            when (next) {
                WorkspaceSearchType.Artifacts -> {
                    clearHubDetails(keepArtifact = true)
                    val searchArtifact = state.navigation.artifacts
                    if (searchArtifact?.searchResultId != null) {
                        if (searchArtifact.sourceId != null) {
                            chrome.hubChatReturn.clearPending()
                        }
                        artifactPage.selectedId = searchArtifact.searchResultId
                        artifactPage.catalogOpening =
                            ArtifactCatalogOpening(
                                ArtifactQuery(artifactPage.filter, activeHubSearch.keyword),
                                searchArtifact.searchResultMode,
                            )
                        state.navigation = state.navigation.copy(artifacts = null)
                    }
                }
                WorkspaceSearchType.Workflows -> clearHubDetails(keepWorkflow = true)
                WorkspaceSearchType.Connectors -> clearHubDetails(keepConnector = true)
                else -> clearHubDetails()
            }
            activeHubSearch.selectType(next)
            if (defersUntilDiscard) {
                if (next == WorkspaceSearchType.Messages && activeHubSearch.keyword.isEmpty()) {
                    chrome.focusSearch = true
                } else {
                    releaseSearchFocus()
                }
            }
        }
    }

    fun openSearchWorkflow(hit: SearchWorkflowHit) {
        releaseSearchFocus()
        val route = state.workflowRoute
        if (hit.id != route.id) {
            removeSavedWorkflowDetail(route.id)
        }
        clearHubDetails(keepWorkflow = true)
        state.workflowDraftError = null
        replaceHubWorkflowOrigin()
        changeWorkflowRoute(
            state.workflowRoute.copy(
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
        releaseSearchFocus()
        clearHubDetails(keepConnector = true)
        state.connectorDirectory.slug = hit.slug
        models.connectors?.select(hit.slug, hit.entry)
    }

    fun selectArtifactFilter(next: ArtifactFilter) {
        val visit = state.artifactVisit
        val artifactPage = visit.page
        if (artifactPage.filter != next) {
            artifactPage.filter = next
            visit.returnFocus.cancel()
            visit.position.requestScrollToItem(0)
            models.artifacts?.query(
                ArtifactQuery(next, state.activeHubSearch.keyword),
                debounce = false,
            )
        }
    }

    fun selectArtifactItem(item: ArtifactItem, visit: ArtifactPreviewVisit?) {
        guardHubEdit {
            val activeHubSearch = state.activeHubSearch
            val hubVisit = state.artifactVisit
            val artifactPage = hubVisit.page
            val artifactPosition = hubVisit.position
            activeHubSearch.cancelComposition()
            hubVisit.returnFocus.cancel()
            val previousId = state.detailHubArtifactId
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
            if (
                state.listWidth == null || platform.returnInputMode.inputMode != InputMode.Keyboard
            ) {
                platform.focus.clearFocus()
            }
            platform.keyboard?.hide()
            chrome.hubChatReturn.clearPending()
            models.artifacts?.showArtifactVisit(visit)
            artifactPage.selectedId = item.id
            artifactPage.restoreSourceArtifactId = null
            models.artifacts?.select(item.id, item)
        }
    }

    fun selectWorkflowScope(next: WorkflowScope) {
        val route = state.workflowRoute
        if (next != route.scope) {
            chrome.workflowDirectoryPosition.requestScrollToItem(0)
            changeWorkflowRoute(route.copy(scope = next))
        }
    }

    fun selectWorkflowItem(workflowId: String) {
        guardHubEdit {
            val activeHubSearch = state.activeHubSearch
            activeHubSearch.cancelComposition()
            chrome.workflowReturnFocus.cancel()
            clearHubDetails(keepWorkflow = true)
            val row =
                chrome.workflowDirectoryPosition.layoutInfo.visibleItemsInfo.firstOrNull {
                    it.key == workflowId
                }
            chrome.workflowOpeningRow = row?.let { DirectoryOpeningRow(it.index, it.offset) }
            if (
                state.listWidth == null || platform.returnInputMode.inputMode != InputMode.Keyboard
            ) {
                platform.focus.clearFocus()
            }
            platform.keyboard?.hide()
            replaceHubWorkflowOrigin()
            val route = state.workflowRoute
            if (workflowId != route.id) {
                removeSavedWorkflowDetail(route.id)
                state.workflowDraftError = null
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
        if (state.connectorDirectory.connected != next) {
            chrome.connectorOpeningRow = null
            chrome.connectorPosition.requestScrollToItem(0)
            state.connectorDirectory.connected = next
        }
    }

    fun selectConnectorCategory(next: String?) {
        if (state.connectorDirectory.category != next) {
            chrome.connectorOpeningRow = null
            chrome.connectorPosition.requestScrollToItem(0)
            state.connectorDirectory.category = next
        }
    }

    fun selectConnectorItem(entry: ConnectorEntry) {
        guardHubEdit {
            val activeHubSearch = state.activeHubSearch
            activeHubSearch.cancelComposition()
            chrome.connectorReturnFocus.cancel()
            clearHubDetails(keepConnector = true)
            val row =
                chrome.connectorPosition.layoutInfo.visibleItemsInfo.firstOrNull {
                    it.key == "connector-${entry.slug}"
                }
            chrome.connectorOpeningRow = row?.let { DirectoryOpeningRow(it.index, it.offset) }
            if (
                state.listWidth == null || platform.returnInputMode.inputMode != InputMode.Keyboard
            ) {
                platform.focus.clearFocus()
            }
            platform.keyboard?.hide()
            state.connectorDirectory.slug = entry.slug
            models.connectors?.select(entry.slug, entry)
        }
    }
}

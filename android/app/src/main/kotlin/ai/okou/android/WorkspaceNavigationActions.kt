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
import ai.okou.android.chat.ComposerFeedbackSelection
import ai.okou.android.chat.ComposerPrefillResult
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.ConversationShareVisit
import ai.okou.android.chat.HistoryMessage
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.chat.SearchComputerHit
import ai.okou.android.chat.SearchConnectorHit
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.SearchWorkflowHit
import ai.okou.android.chat.ThreadResolution
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.startFork
import ai.okou.android.chat.triggerFocusMessage
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.CustomConnectorDefinition
import ai.okou.android.connectors.CustomConnectorEditorState
import ai.okou.android.connectors.toConnectorEntry
import ai.okou.android.remotedevices.activeCloudChatRowKey
import ai.okou.android.remotedevices.computerRowKey
import ai.okou.android.state.ArtifactCatalogOpening
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.state.ConnectorDirectoryScope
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
import ai.okou.android.workflows.WorkflowState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.ui.input.InputMode
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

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
        val retainCurrentVisit =
            state.showingDirectConnector || (open && state.workflowConnectionReturn != null)
        val selectedId = route.id.takeUnless { route.mode == WorkflowsMode.Chat }
        models.workflows?.let {
            if (open) {
                it.select(selectedId, route.tab)
                it.visibilityChanged(true, retainCurrentVisit = retainCurrentVisit)
            } else {
                it.visibilityChanged(false, retainCurrentVisit = retainCurrentVisit)
                if (!retainCurrentVisit && selectedId == null) {
                    it.select(null)
                }
            }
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

    private fun clearConversationReturnFocus() {
        chrome.restoreModelAccountsFailureId = null
        chrome.restoreConversationActionsThreadId = null
    }

    fun closeFind(returnToActions: Boolean = false) {
        val find = state.findVisit ?: return
        if (find.inputFocused) {
            platform.focus.clearFocus()
            platform.keyboard?.hide()
        }
        if (returnToActions && find.restoreActionsFocus) {
            chrome.restoreConversationActionsThreadId = find.threadId.takeIf { it.isNotEmpty() }
        }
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
        chrome.pendingCustomEditorExit = null
        chrome.connectorOpeningRow = null
        state.connectorDirectory.target = null
        models.connectors?.closeCustomEditor()
        models.connectors?.select(null)
    }

    fun clearComputerSelection() {
        chrome.computersOpeningRow = null
        state.computersDirectory.deviceId = null
        models.computers?.select(null)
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
        keepComputer: Boolean = false,
    ) {
        if (!keepWorkflow) clearHubWorkflowSelection()
        if (!keepArtifact) clearArtifactSelection()
        if (!keepConnector) clearConnectorSelection()
        if (!keepComputer) clearComputerSelection()
    }

    fun activeHubConnectorPermissions(): ConnectorUiState? =
        models.connectors?.uiState?.value?.takeIf {
            state.hub.searchActive &&
                state.hub.selectedHubDetail == HubDetailKind.Connector &&
                it.permissionsOpen
        }

    fun activeHubCustomEditor(): CustomConnectorEditorState? =
        models.connectors?.uiState?.value?.customEditor?.takeIf {
            state.hub.searchActive && state.hub.selectedHubDetail == HubDetailKind.Connector
        }

    fun activeHubWorkflowState(): WorkflowState? =
        models.workflows?.state?.value?.takeIf {
            state.hub.searchActive && state.hub.selectedHubDetail == HubDetailKind.Workflow
        }

    fun guardHubEdit(action: () -> Unit): Boolean {
        val currentConnector = activeHubConnectorPermissions()
        if (currentConnector?.permissionSave == ConnectorPermissionSave.Saving) return false
        if (currentConnector != null && models.connectors?.hasPendingPermissionChanges() == true) {
            chrome.pendingPermissionExit = action
            return false
        }
        val currentCustomEditor = activeHubCustomEditor()
        if (currentCustomEditor?.saving == true) return false
        if (currentCustomEditor?.session?.isDirty == true) {
            chrome.pendingCustomEditorExit = action
            return false
        }
        if (currentCustomEditor != null) models.connectors?.closeCustomEditor()
        val current = activeHubWorkflowState()
        if (current?.writing == true) return false
        if (current?.hasUnsavedEdits == true) {
            state.pendingHubDiscard = action
            return false
        }
        if (current?.isEditing == true) models.workflows?.clearEdit()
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
        chrome.restoreConversationActionsThreadId = resourcesThread.takeIf { returnToActions }
        state.navigation = state.navigation.copy(chatResourcesId = null, chatAutomations = false)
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
        chrome.pendingCustomEditorExit = null
        chrome.restoreCreateCustomFocus = false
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
        models.connectors?.closeCustomEditor()
        models.connectors?.select(null)
        chrome.computersOpeningRow = null
        chrome.computersReturnFocus.cancel()
        chrome.computersPosition.requestScrollToItem(0)
        state.computersDirectory.reset()
        models.computers?.closeSession()
        models.computers?.select(null)
        chrome.workflowOpeningRow = null
        chrome.workflowReturnFocus.cancel()
        chrome.workflowDirectoryPosition.requestScrollToItem(0)
        state.workflowDraftError = null
        resetHubWorkflowRoute()
    }

    fun closeSearchNow() {
        if (!state.navigation.search.isOpen) return
        platform.cancelNotificationRouting()
        releaseSearchFocus()
        val artifactId = state.detailHubArtifactId
        val activeSearchHost = state.searchHost
        activeSearchHost.reset()
        resetHubTransientState(artifactId = artifactId)
        chrome.restoreSearchFocus = platform.returnInputMode.inputMode == InputMode.Keyboard
        state.navigation = state.navigation.copy(search = SearchRoute.Closed, artifacts = null)
    }

    fun closeSearch() {
        guardHubEdit { closeSearchNow() }
    }

    /**
     * One step back inside Search: from a category to All with its query, from All to the inbox.
     */
    fun searchBack() {
        val search = state.activeHubSearch
        if (search.type == WorkspaceSearchType.All) {
            closeSearch()
        } else if (
            selectHubSearchType(WorkspaceSearchType.All) &&
                platform.returnInputMode.inputMode == InputMode.Keyboard
        ) {
            search.requestTypeFocus()
        }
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
        clearConversationReturnFocus()
        state.artifactVisit.search.reset()
        resetHubTransientState()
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
        if (!state.chatFromWorkflows) return
        clearConversationLinks()
        clearConversationReturnFocus()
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
        val id = route.id.takeIf { route.mode == WorkflowsMode.Directory }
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
        } else if (id == null) {
            searchBack()
        } else {
            closeSearch()
        }
    }

    fun closeHubConnectorDetail() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        if (models.connectors?.uiState?.value?.customEditor?.session?.isCreate == true) {
            chrome.pendingCustomEditorExit = null
            models.connectors?.closeCustomEditor()
            if (state.activeHubSearch.type == WorkspaceSearchType.Connectors) {
                chrome.restoreCreateCustomFocus = true
                if (state.listWidth == null) {
                    chrome.enteredConnectorDirectory = true
                    chrome.enteredConnectorScope = state.connectorDirectory.scope
                    models.connectors?.enterDirectoryTab(state.connectorDirectory.scope)
                }
            }
            return
        }
        val target = state.connectorDirectory.target
        if (target != null) {
            if (state.activeHubSearch.type == WorkspaceSearchType.Connectors) {
                chrome.connectorReturnFocus.returningFrom(
                    target.rowKey,
                    platform.returnInputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = chrome.connectorOpeningRow?.index,
                    rowOffset = chrome.connectorOpeningRow?.offset,
                )
                if (state.listWidth == null) {
                    chrome.enteredConnectorDirectory = true
                    chrome.enteredConnectorScope = state.connectorDirectory.scope
                    models.connectors?.enterDirectoryTab(state.connectorDirectory.scope)
                }
            }
            clearConnectorSelection()
        } else {
            searchBack()
        }
    }

    fun closeHubComputerDetail() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        val deviceId = state.computersDirectory.deviceId
        if (deviceId != null) {
            if (state.activeHubSearch.type == WorkspaceSearchType.Computers) {
                chrome.computersReturnFocus.returningFrom(
                    computerRowKey(deviceId),
                    platform.returnInputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = chrome.computersOpeningRow?.index,
                    rowOffset = chrome.computersOpeningRow?.offset,
                )
            }
            clearComputerSelection()
        } else {
            searchBack()
        }
    }

    fun handleDeletedHubComputer(deletedId: String) {
        if (state.computersDirectory.deviceId != deletedId) return
        closeHubComputerDetail()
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
        clearConversationReturnFocus()
        val returningThreadId = (state.navigation.target as? WorkspaceTarget.Chat)?.id
        val search = returnSearchRoute(state.navigation.search, state.listWidth != null)
        if (
            returningThreadId != null &&
                state.navigation.search == SearchRoute.ReturnOnBack &&
                search.isOpen &&
                state.activeHubSearch.type == WorkspaceSearchType.Computers &&
                state.computersDirectory.deviceId == null
        ) {
            chrome.computersReturnFocus.returningFrom(
                activeCloudChatRowKey(returningThreadId),
                platform.returnInputMode.inputMode,
                keyboardOnly = false,
                previousIndex = chrome.computersOpeningRow?.index,
                rowOffset = chrome.computersOpeningRow?.offset,
            )
            chrome.computersOpeningRow = null
        }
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
            releaseSearchFocus()
        }
        resetSearchOnExit(search, leftWorkflowChat = leftWorkflowChat)
        chrome.conversations.open(threadId)
        if (destination is WorkspaceTarget.NewChat) {
            chrome.conversations.open(ComposerTarget(projectId = destination.projectId).key)
        }
        clearConversationReturnFocus()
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
        val history = models.history ?: return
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
        history.open(chat, refreshIfSame = refreshIfSame)
    }

    fun returnFromLink(chatUnavailable: Boolean = false): Boolean {
        if (state.linkReturns.isEmpty()) return false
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
        clearConversationReturnFocus()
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
            models.authorizedHistory?.open(it)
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
        val opened = openWebLink(platform.context, url, platform.authenticatedWebOpener)
        if (!opened && threadId != null) {
            reportBrowserUnavailable(threadId)
        }
    }

    fun openConversationBrowser(threadId: String, title: String) {
        val url = conversationBrowserSessionUrl(threadId)
        if (!openWebLink(platform.context, url, platform.authenticatedWebOpener, title)) {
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
                        models.chatArtifacts?.parseArtifact(link)?.previewLink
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
        checkNotNull(models.history).open(result)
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

    suspend fun startComputerChat(deviceId: String, name: String): Boolean {
        val composer = models.composer ?: return false
        val projectId = (state.target as? WorkspaceTarget.NewChat)?.projectId
        if (!state.workspaceReady || state.computersDirectory.deviceId != deviceId) return false
        if (composer.prefillComputer(deviceId, name, projectId) != ComposerPrefillResult.Ready)
            return false
        if (models.composer !== composer || state.computersDirectory.deviceId != deviceId)
            return false
        closeSearchNow()
        startNewChat(projectId, resetDestination = false)
        return true
    }

    fun startNewChat(projectId: String?, resetDestination: Boolean = true) {
        val activeComposer = models.composer ?: return
        platform.cancelNotificationRouting()
        val leftWorkflowChat = leaveWorkflowChat()
        clearConversationLinks()
        closeResources()
        clearConversationReturnFocus()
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
        // Capture current target before closing workflows/hub state.
        val shareOriginComposerKey =
            resolveDeepLinkOriginComposerKey(
                target = state.target,
                wide = state.listWidth != null,
            )
        state.deepLinkEpoch++
        platform.dismissHostOverlays()
        state.artifactVisit.search.reset()
        state.workflowConnectorVisit = null
        state.workflowConnectionReturn = null
        if (state.workflowRoute.mode != WorkflowsMode.Closed) {
            closeWorkflows(restoreSource = false)
        }
        resetHubTransientState()
        dismissComposerOptionsFor(shareOriginComposerKey)
        models.connectors?.select(null)
        clearConversationLinks()
        closeResources()
        closeFind()
        state.codeReading.close()
        chrome.confirmingProjectDelete = null
        models.namePresentation?.editor?.let { models.namePresentation?.dismiss(it) }
        models.namePresentation?.projectCreation?.let { editor ->
            models.namePresentation?.dismissProjectCreation(editor, models.chats)
        }
        chrome.focusSearch = false
        clearConversationReturnFocus()
        state.restoreForYouEntry = false
        chrome.restoreShareFocus = false
        models.sharing?.let { owner -> owner.visit.value?.let(owner::close) }
        chrome.restoreSearchFocus = false
        chrome.restoreSettingsFocus = false
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        models.composer?.closeDraftPreview(restoreFocus = false)
        models.composer?.replyFork?.let { models.composer?.closeFork(it) }
        chrome.shareEpoch++
        chrome.composerOverlayDismiss++
        state.pendingComposerEntry = null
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
        val started =
            activeWorkflows.startDraftHandoff(
                workflowId,
                state.navigation,
                useOriginTab,
                draftReturn,
            ) {
                activeComposer.prefillNew(prefix) == ComposerPrefillResult.Ready
            }
        if (!started) return
        platform.cancelNotificationRouting()
        if (draftReturn?.restoreFocus == true) {
            state.workflowRoute = route.copy(draftReturn = draftReturn)
        }
        state.workflowDraftError = null
    }

    fun returnFromArtifactSource(chatUnavailable: Boolean = false) {
        if (state.navigation.artifacts?.sourceId == null) return
        state.linkPosition = null
        closeResources()
        closeFind()
        clearConversationReturnFocus()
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

    fun back(step: WorkspaceBackStep) {
        platform.cancelNotificationRouting()
        val nav = state.navigation
        when (step) {
            WorkspaceBackStep.CloseFind -> closeFind(returnToActions = true)
            WorkspaceBackStep.ReturnFindToResults -> {
                val find = state.findVisit
                if (find?.target != null) {
                    platform.focus.clearFocus()
                    find.returnToResults(platform.returnInputMode.inputMode)
                }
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
            is WorkspaceBackStep.ReturnFromLink -> {
                if (state.linkDepth == step.expectedDepth) {
                    returnFromLink()
                }
            }
            is WorkspaceBackStep.ReturnFromRecoveryNewChat -> {
                if (state.recoveryNewChatOrigin == null) return
                state.recoveryNewChatOrigin = null
                state.navigation = step.origin
                val threadId = (step.origin.target as? WorkspaceTarget.Chat)?.id
                threadId?.let(chrome.conversations::open)
                threadId
                    ?.let { models.listState.value.threads.visibleChat(it) }
                    ?.let { models.authorizedHistory?.open(it) }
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

    fun finishShare(visit: ConversationShareVisit?) {
        if (visit == null || models.sharing?.close(visit) != true) return
        if (visit.replyId == null) {
            chrome.restoreConversationActionsThreadId =
                visit.threadId.takeIf { chrome.restoreShareFocus }
            chrome.restoreShareFocus = false
        }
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

    fun moveChat(from: WorkspaceRenameTarget.Chat, destination: String?): Boolean {
        if (
            models.chats?.moveThreadToProject(
                from.id,
                destination,
                fromConversation = from.fromConversation,
            ) == true &&
                state.showChatList &&
                destination != null &&
                platform.returnInputMode.inputMode == InputMode.Keyboard
        ) {
            chrome.moveFocus = ProjectMoveFocus(from.id, destination)
            return true
        }
        return false
    }

    fun openForYou() {
        platform.cancelNotificationRouting()
        val leftWorkflowChat = leaveWorkflowChat()
        clearConversationLinks()
        closeResources()
        closeFind()
        clearConversationReturnFocus()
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
        clearConversationReturnFocus()
        state.codeReading.close()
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
        clearConversationReturnFocus()
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.navigation =
            state.navigation.copy(
                settings = SettingsDestination.Overview,
                settingsReturnDirectly = false,
            )
    }

    fun openSettingsPage(page: SettingsDestination) {
        clearConversationReturnFocus()
        val current = state.navigation
        val keepReturnDirectly =
            (current.settings == SettingsDestination.CreditBalance &&
                page == SettingsDestination.MemberCreditBalances) ||
                (current.settings == SettingsDestination.MemberCreditBalances &&
                    page == SettingsDestination.CreditBalance) ||
                (current.settings == SettingsDestination.OpenSourceLicenses &&
                    page == SettingsDestination.OpenSourceLicenseDetail)
        state.navigation =
            current.copy(
                settings = page,
                settingsReturnDirectly = keepReturnDirectly && current.settingsReturnDirectly,
            )
    }

    suspend fun openUsageChat(threadId: String): String? {
        if (models.listOwner == null) return platform.strings.missingChat
        val chat =
            models.threadsState.value.visibleChat(threadId)
                ?: run {
                    val chats = models.chats ?: return platform.strings.missingChat
                    val resolved = chats.resolveThread(threadId)
                    if (
                        models.chats !== chats ||
                            models.listOwner == null ||
                            state.navigation.settings != SettingsDestination.CreditUsage
                    ) {
                        return null
                    }
                    when (resolved) {
                        is ThreadResolution.Found -> resolved.chat
                        ThreadResolution.Missing -> return platform.strings.missingChat
                        ThreadResolution.ReadFailed -> return platform.strings.historyFailed
                    }
                }
        val leftWorkflowChat = leaveWorkflowChat()
        openChat(chat, leftWorkflowChat = leftWorkflowChat)
        return null
    }

    fun openModelAccountsRecovery(failureId: String) {
        chrome.restoreModelAccountsFailureId = failureId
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

    fun openResources(threadId: String, automations: Boolean = false) {
        platform.cancelNotificationRouting()
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.navigation =
            state.navigation.copy(chatResourcesId = threadId, chatAutomations = automations)
    }

    fun openFind(selected: ConfirmedChat) {
        platform.cancelNotificationRouting()
        val find = state.findVisit
        if (find != null) {
            platform.focus.clearFocus()
            find.returnToResults(platform.returnInputMode.inputMode)
        } else {
            val history = models.authorizedHistory
            val transcript =
                history?.uiState?.value?.takeIf { it.thread?.id == selected.id }?.transcript
            val rows = history?.checkpoint(selected.id)?.rows.orEmpty()
            state.findHost.visit =
                ConversationFindVisit(
                    transcript,
                    rows,
                    models.chatArtifacts != null,
                    restoreActionsFocus = true,
                    imageNames = models.chatArtifacts?.inlineImages?.names(selected.id),
                    threadId = selected.id,
                    actionOrgId = models.actionOrgId,
                    actionUserId = models.actionUserId,
                    awaitingSnapshot = transcript == null,
                )
        }
    }

    fun openFork(
        threadId: String,
        reply: HistoryMessage,
        selection: ComposerFeedbackSelection?,
    ): Boolean {
        val thread = state.liveActiveThread() ?: return false
        if (thread.id != threadId || !state.workspaceReady) return false
        if (models.composer?.startFork(thread, reply, selection) != true) return false
        platform.cancelNotificationRouting()
        return true
    }

    fun openShare(threadId: String) {
        if (models.sharing?.open(threadId) != true) return
        platform.cancelNotificationRouting()
        chrome.restoreShareFocus = true
        platform.focus.clearFocus()
        platform.keyboard?.hide()
    }

    fun createWorkflow(focused: Boolean) {
        workflowDraft(
            "${platform.strings.workflowCreationPrompt}\n\n",
            draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Create, focused),
        )
    }

    fun changeWorkflowDetailTab(route: WorkflowsRoute, tab: WorkflowTab) {
        changeWorkflowRoute(route.copy(tab = tab, draftReturn = null))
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

    /** Back from the list to the chat it was opened from, or to New chat without one, as on iOS. */
    fun returnToChat() {
        val last = chrome.conversations.lastId
        val chat = last?.let(models.listState.value.threads::visibleChat)
        if (chat != null) openListChat(chat)
        else
            startNewChat(
                last?.takeIf { it.startsWith("new:") }?.removePrefix("new:")?.ifEmpty { null },
                resetDestination = false,
            )
    }

    fun openHubChat(chat: ConfirmedChat) {
        val leftWorkflowChat = leaveWorkflowChat()
        openChat(chat, fromSearch = true, leftWorkflowChat = leftWorkflowChat)
    }

    fun openCloudActiveChat(chat: ConfirmedChat) {
        val rowKey = activeCloudChatRowKey(chat.id)
        val row =
            chrome.computersPosition.layoutInfo.visibleItemsInfo.firstOrNull {
                it.key == rowKey
            }
        val openingRow = row?.let { DirectoryOpeningRow(it.index, it.offset) }
        openHubChat(chat)
        if (models.listOwner != null) {
            chrome.computersOpeningRow = openingRow
        }
    }

    fun selectHubSearchType(next: WorkspaceSearchType): Boolean {
        val defersUntilDiscard =
            activeHubWorkflowState()?.hasUnsavedEdits == true ||
                (activeHubConnectorPermissions() != null &&
                    models.connectors?.hasPendingPermissionChanges() == true) ||
                activeHubCustomEditor()?.session?.isDirty == true
        return guardHubEdit {
            val activeHubSearch = state.activeHubSearch
            val artifactPage = state.artifactPage
            activeHubSearch.selectType(next)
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
                WorkspaceSearchType.Computers -> clearHubDetails(keepComputer = true)
                else -> clearHubDetails()
            }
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
        state.connectorDirectory.target = hit.target
        models.connectors?.select(hit.target, hit.entry)
    }

    fun openSearchComputer(hit: SearchComputerHit) {
        releaseSearchFocus()
        clearHubDetails(keepComputer = true)
        state.computersDirectory.deviceId = hit.id
        models.computers?.select(hit.id)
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

    private inline fun prepareDirectorySelection(
        returnFocus: DirectoryReturnFocus,
        position: LazyListState,
        rowKey: Any,
        beforeClearDetails: () -> Unit = {},
        clearDetails: () -> Unit,
    ): DirectoryOpeningRow? {
        state.activeHubSearch.cancelComposition()
        returnFocus.cancel()
        beforeClearDetails()
        clearDetails()
        val row = position.layoutInfo.visibleItemsInfo.firstOrNull { it.key == rowKey }
        if (state.listWidth == null || platform.returnInputMode.inputMode != InputMode.Keyboard) {
            platform.focus.clearFocus()
        }
        platform.keyboard?.hide()
        return row?.let { DirectoryOpeningRow(it.index, it.offset) }
    }

    fun selectArtifactItem(item: ArtifactItem, visit: ArtifactPreviewVisit?) {
        guardHubEdit {
            val activeHubSearch = state.activeHubSearch
            val hubVisit = state.artifactVisit
            val artifactPage = hubVisit.page
            artifactPage.openingRow =
                prepareDirectorySelection(
                    returnFocus = hubVisit.returnFocus,
                    position = hubVisit.position,
                    rowKey = item.id,
                    beforeClearDetails = {
                        val previousId = state.detailHubArtifactId
                        if (item.id != previousId) {
                            removeSavedArtifactPreview(previousId)
                        }
                    },
                    clearDetails = { clearHubDetails(keepArtifact = true) },
                )
            artifactPage.catalogOpening =
                ArtifactCatalogOpening(
                    ArtifactQuery(artifactPage.filter, activeHubSearch.keyword),
                    item.kind.previewMode(),
                )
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
            chrome.workflowOpeningRow =
                prepareDirectorySelection(
                    returnFocus = chrome.workflowReturnFocus,
                    position = chrome.workflowDirectoryPosition,
                    rowKey = workflowId,
                    clearDetails = { clearHubDetails(keepWorkflow = true) },
                )
            replaceHubWorkflowOrigin()
            val route = state.workflowRoute
            if (workflowId != route.id || route.mode != WorkflowsMode.Directory) {
                if (workflowId != route.id) removeSavedWorkflowDetail(route.id)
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

    fun selectConnectorScope(next: ConnectorDirectoryScope) {
        val nextCategory =
            if (next == ConnectorDirectoryScope.Custom) null else state.connectorDirectory.category
        if (
            state.connectorDirectory.scope != next ||
                state.connectorDirectory.category != nextCategory
        ) {
            chrome.connectorOpeningRow = null
            chrome.connectorPosition.requestScrollToItem(0)
            state.connectorDirectory.scope = next
            state.connectorDirectory.category = nextCategory
        }
    }

    fun selectConnectorCategory(next: String?) {
        val nextScope =
            if (next != null && state.connectorDirectory.scope == ConnectorDirectoryScope.Custom) {
                ConnectorDirectoryScope.All
            } else {
                state.connectorDirectory.scope
            }
        if (
            state.connectorDirectory.category != next || state.connectorDirectory.scope != nextScope
        ) {
            chrome.connectorOpeningRow = null
            chrome.connectorPosition.requestScrollToItem(0)
            state.connectorDirectory.scope = nextScope
            state.connectorDirectory.category = next
        }
    }

    fun selectConnectorItem(entry: ConnectorEntry) {
        guardHubEdit {
            chrome.connectorOpeningRow =
                prepareDirectorySelection(
                    returnFocus = chrome.connectorReturnFocus,
                    position = chrome.connectorPosition,
                    rowKey = entry.target.rowKey,
                    clearDetails = { clearHubDetails(keepConnector = true) },
                )
            state.connectorDirectory.target = entry.target
            models.connectors?.select(entry.target, entry)
        }
    }

    fun openNewCustomConnector() {
        val connectors = models.connectors ?: return
        if (!state.workspaceReady) return
        if (connectors.uiState.value.customEditor?.session?.isCreate == true) return
        if (!connectors.canOpenCustomCreate()) return
        guardHubEdit {
            if (!connectors.canOpenCustomCreate()) return@guardHubEdit
            state.activeHubSearch.cancelComposition()
            chrome.connectorReturnFocus.cancel()
            clearHubDetails(keepConnector = true)
            chrome.pendingPermissionExit = null
            chrome.pendingCustomEditorExit = null
            chrome.connectorOpeningRow = null
            if (
                state.listWidth == null || platform.returnInputMode.inputMode != InputMode.Keyboard
            ) {
                platform.focus.clearFocus()
            }
            platform.keyboard?.hide()
            state.connectorDirectory.target = null
            connectors.select(null)
            connectors.openCustomCreate()
        }
    }

    fun selectCreatedCustomConnector(created: CustomConnectorDefinition) {
        chrome.pendingCustomEditorExit = null
        chrome.connectorOpeningRow = null
        if (state.activeHubSearch.keyword.isNotEmpty()) {
            state.activeHubSearch.clearQuery()
        }
        state.connectorDirectory.target = created.target
        if (state.connectorDirectory.scope == ConnectorDirectoryScope.Connected) {
            state.connectorDirectory.scope = ConnectorDirectoryScope.Custom
            state.connectorDirectory.category = null
        } else if (state.connectorDirectory.category != null) {
            state.connectorDirectory.category = null
        }
        models.connectors?.select(created.target, created.toConnectorEntry())
    }

    fun selectComputersScope(next: ComputersDirectoryScope) {
        if (state.computersDirectory.scope != next) {
            chrome.computersOpeningRow = null
            chrome.computersPosition.requestScrollToItem(0)
            state.computersDirectory.scope = next
        }
    }

    fun selectComputerItem(routeId: String) {
        guardHubEdit {
            chrome.computersOpeningRow =
                prepareDirectorySelection(
                    returnFocus = chrome.computersReturnFocus,
                    position = chrome.computersPosition,
                    rowKey = computerRowKey(routeId),
                    clearDetails = { clearHubDetails(keepComputer = true) },
                )
            state.computersDirectory.deviceId = routeId
            models.computers?.select(routeId)
        }
    }
}

internal fun conversationBrowserSessionUrl(
    threadId: String,
    webOrigin: String = BuildConfig.WEB_ORIGIN,
): HttpUrl =
    webOrigin.toHttpUrl().newBuilder().addPathSegment("browsers").addPathSegment(threadId).build()

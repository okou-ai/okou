package ai.okou.android

import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactPreviewEdge
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.previewMode
import ai.okou.android.chat.SearchComputerHit
import ai.okou.android.chat.SearchConnectorHit
import ai.okou.android.chat.SearchWorkflowHit
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorPermissionSave
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.CustomConnectorDefinition
import ai.okou.android.connectors.CustomConnectorEditorState
import ai.okou.android.connectors.toConnectorEntry
import ai.okou.android.remotedevices.computerRowKey
import ai.okou.android.state.ArtifactCatalogOpening
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.HubArtifactVisit
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.WorkflowScope
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.workflows.WorkflowState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.ui.input.InputMode

@Stable
internal class WorkspaceHubActions(private val state: WorkspaceState) {
    private val models
        get() = state.models

    private val chrome
        get() = state.chrome

    private val platform
        get() = state.platform

    fun openSearch() {
        // Capture current target before clearArtifactSelection() removes artifacts.sourceId.
        val preservedTarget = state.target
        val hadArtifactSource = state.navigation.artifacts?.sourceId != null
        platform.cancelNotificationRouting()
        state.conversationActions.closeResources()
        if (hadArtifactSource) {
            state.linkPosition = null
            clearArtifactSelection()
        }
        chrome.restoreSearchFocus = true
        platform.focus.clearFocus()
        state.conversationActions.clearConversationReturnFocus()
        state.artifactVisit.search.reset()
        resetDirectories()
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

    /** Back returns to All with the current query before leaving Search. */
    fun searchBack() {
        val search = state.activeHubSearch
        if (search.type == WorkspaceSearchType.All) {
            closeSearch()
        } else if (selectSearchType(WorkspaceSearchType.All)) {
            search.requestTypeFocus()
        }
    }

    fun closeSearch() {
        guardEdit { closeSearchNow() }
    }

    fun closeSearchNow() {
        if (!state.navigation.search.isOpen) return
        platform.cancelNotificationRouting()
        releaseSearchFocus()
        val artifactId = state.detailHubArtifactId
        state.searchHost.reset()
        resetDirectories(artifactId = artifactId)
        chrome.restoreSearchFocus = true
        state.navigation = state.navigation.copy(search = SearchRoute.Closed, artifacts = null)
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

    fun releaseSearchFocus() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        chrome.focusSearch = false
    }

    fun selectSearchType(next: WorkspaceSearchType): Boolean {
        val defersUntilDiscard =
            activeWorkflowState()?.hasUnsavedEdits == true ||
                (activeConnectorPermissions() != null &&
                    models.connectors?.hasPendingPermissionChanges() == true) ||
                activeCustomEditor()?.session?.isDirty == true
        return guardEdit {
            val activeHubSearch = state.activeHubSearch
            val artifactPage = state.artifactPage
            activeHubSearch.selectType(next)
            val retain = next.directoryDetailKind
            clearDetails(retain)
            if (retain == HubDetailKind.Artifact) {
                val searchArtifact = state.navigation.artifacts
                if (searchArtifact?.searchResultId != null) {
                    if (searchArtifact.sourceId != null) chrome.hubChatReturn.clearPending()
                    artifactPage.selectedId = searchArtifact.searchResultId
                    artifactPage.catalogOpening =
                        ArtifactCatalogOpening(
                            ArtifactQuery(artifactPage.filter, activeHubSearch.keyword),
                            searchArtifact.searchResultMode,
                        )
                    state.navigation = state.navigation.copy(artifacts = null)
                }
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

    fun guardEdit(action: () -> Unit): Boolean {
        val currentConnector = activeConnectorPermissions()
        if (currentConnector?.permissionSave == ConnectorPermissionSave.Saving) return false
        if (currentConnector != null && models.connectors?.hasPendingPermissionChanges() == true) {
            chrome.pendingPermissionExit = action
            return false
        }
        val currentCustomEditor = activeCustomEditor()
        if (currentCustomEditor?.saving == true) return false
        if (currentCustomEditor?.session?.isDirty == true) {
            chrome.pendingCustomEditorExit = action
            return false
        }
        if (currentCustomEditor != null) models.connectors?.closeCustomEditor()
        val current = activeWorkflowState()
        if (current?.writing == true) return false
        if (current?.hasUnsavedEdits == true) {
            state.pendingHubDiscard = action
            return false
        }
        if (current?.isEditing == true) models.workflows?.clearEdit()
        action()
        return true
    }

    private fun activeWorkflowState(): WorkflowState? =
        models.workflows?.state?.value?.takeIf {
            state.hub.searchActive && state.hub.selectedHubDetail == HubDetailKind.Workflow
        }

    private fun activeConnectorPermissions(): ConnectorUiState? =
        models.connectors?.uiState?.value?.takeIf {
            state.hub.searchActive &&
                state.hub.selectedHubDetail == HubDetailKind.Connector &&
                it.permissionsOpen
        }

    private fun activeCustomEditor(): CustomConnectorEditorState? =
        models.connectors?.uiState?.value?.customEditor?.takeIf {
            state.hub.searchActive && state.hub.selectedHubDetail == HubDetailKind.Connector
        }

    fun leaveArtifactSource() {
        resetDirectories()
        clearArtifactSelection()
    }

    fun clearDetailsForChat() {
        clearDetails(retain = null)
        releaseSearchFocus()
    }

    fun resetDirectories(artifactId: String? = state.detailHubArtifactId) {
        state.actions.cancelWorkflowDraftHandoff()
        state.pendingHubDiscard = null
        chrome.pendingPermissionExit = null
        chrome.pendingCustomEditorExit = null
        chrome.restoreCreateCustomFocus = false
        chrome.previousArtifactQuery = ArtifactQuery()
        chrome.artifactRefreshAnnouncements.retain(emptyList())
        state.artifactVisit.reset(artifactId)
        chrome.hubChatReturn.clearPending()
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
        resetWorkflowRoute()
    }

    private fun clearDetails(retain: HubDetailKind?) {
        if (retain != HubDetailKind.Workflow) {
            state.actions.cancelWorkflowDraftHandoff()
            clearWorkflowSelection()
        }
        if (retain != HubDetailKind.Artifact) clearArtifactSelection()
        if (retain != HubDetailKind.Connector) clearConnectorSelection()
        if (retain != HubDetailKind.Computer) clearComputerSelection()
    }

    private fun prepareDirectorySelection(
        retain: HubDetailKind,
        returnFocus: DirectoryReturnFocus,
        position: LazyListState,
        rowKey: String,
    ): DirectoryOpeningRow? {
        state.activeHubSearch.cancelComposition()
        returnFocus.cancel()
        clearDetails(retain)
        val row = position.layoutInfo.visibleItemsInfo.firstOrNull { it.key == rowKey }
        dismissDirectoryInput()
        return row?.let { DirectoryOpeningRow(it.index, it.offset) }
    }

    private fun dismissDirectoryInput() {
        if (state.listWidth == null || platform.returnInputMode.inputMode != InputMode.Keyboard) {
            platform.focus.clearFocus()
        }
        platform.keyboard?.hide()
    }

    fun openSearchWorkflow(hit: SearchWorkflowHit) {
        releaseSearchFocus()
        val route = state.workflowRoute
        if (hit.id != route.id) {
            state.actions.removeSavedWorkflowDetail(route.id)
        }
        clearDetails(retain = HubDetailKind.Workflow)
        state.workflowDraftError = null
        replaceWorkflowOrigin()
        showWorkflow(hit.id)
    }

    private fun showWorkflow(id: String) {
        state.actions.changeWorkflowRoute(
            state.workflowRoute.copy(
                mode = WorkflowsMode.Directory,
                id = id,
                tab = WorkflowTab.Instructions,
                draftReturn = null,
                sourceReturnRow = null,
                triggerSource = null,
            ),
        )
    }

    fun selectWorkflowScope(next: WorkflowScope) {
        val route = state.workflowRoute
        if (next != route.scope) {
            chrome.workflowDirectoryPosition.requestScrollToItem(0)
            state.actions.changeWorkflowRoute(route.copy(scope = next))
        }
    }

    fun selectWorkflowItem(workflowId: String) {
        guardEdit {
            chrome.workflowOpeningRow =
                prepareDirectorySelection(
                    retain = HubDetailKind.Workflow,
                    returnFocus = chrome.workflowReturnFocus,
                    position = chrome.workflowDirectoryPosition,
                    rowKey = workflowId,
                )
            replaceWorkflowOrigin()
            val route = state.workflowRoute
            if (workflowId != route.id || route.mode != WorkflowsMode.Directory) {
                if (workflowId != route.id) state.actions.removeSavedWorkflowDetail(route.id)
                state.workflowDraftError = null
                showWorkflow(workflowId)
            }
        }
    }

    private fun replaceWorkflowOrigin() {
        state.actions.finishWorkflowArtifactSource(restore = false)
        state.actions.replaceWorkflowReturns(emptyList())
        state.workflowOrigin = state.navigation
    }

    fun closeWorkflowDetail() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        val route = state.workflowRoute
        val id = route.id.takeIf { route.mode == WorkflowsMode.Directory }
        if (id != null && !state.handoffPending) {
            if (state.activeHubSearch.type == WorkspaceSearchType.Workflows) {
                chrome.workflowReturnFocus.returningFrom(
                    id,
                    previousIndex = chrome.workflowOpeningRow?.index,
                    rowOffset = chrome.workflowOpeningRow?.offset,
                )
            }
            clearWorkflowSelection()
        } else if (id == null) {
            searchBack()
        } else {
            closeSearch()
        }
    }

    private fun clearWorkflowSelection() {
        chrome.workflowOpeningRow = null
        val route = state.workflowRoute
        if (route.mode == WorkflowsMode.Directory && route.id != null) {
            state.actions.removeSavedWorkflowDetail(route.id)
            state.actions.changeWorkflowRoute(
                route.copy(
                    id = null,
                    tab = WorkflowTab.Instructions,
                    draftReturn = null,
                ),
            )
        }
    }

    private fun resetWorkflowRoute() {
        val route = state.workflowRoute
        if (route.mode == WorkflowsMode.Directory) {
            state.actions.removeSavedWorkflowDetail(route.id)
            state.actions.changeWorkflowRoute(WorkflowsRoute())
        }
    }

    fun openSearchArtifact(searchResultId: String, visit: ArtifactPreviewVisit? = null) {
        platform.cancelNotificationRouting()
        state.conversationActions.closeResources()
        val artifactPage = state.artifactPage
        removeReplacedArtifactPreview(searchResultId)
        clearDetails(retain = HubDetailKind.Artifact)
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
        guardEdit {
            val activeHubSearch = state.activeHubSearch
            val hubVisit = state.artifactVisit
            val artifactPage = hubVisit.page
            removeReplacedArtifactPreview(item.id)
            artifactPage.openingRow =
                prepareDirectorySelection(
                    retain = HubDetailKind.Artifact,
                    returnFocus = hubVisit.returnFocus,
                    position = hubVisit.position,
                    rowKey = item.id,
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

    fun retainArtifactPreview(visit: HubArtifactVisit, id: String): Boolean =
        state.hubArtifacts.retainsPreview(visit, id, state.navigation.artifacts?.searchResultId)

    fun closeArtifactDetail() {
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
            previousIndex = artifactPage.openingRow?.index,
            rowOffset = artifactPage.openingRow?.offset.takeUnless { denied },
        )
        clearArtifactSelection()
    }

    private fun clearArtifactSelection() {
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

    private fun removeReplacedArtifactPreview(nextId: String) {
        val previousId = state.detailHubArtifactId
        if (nextId != previousId) removeSavedArtifactPreview(previousId)
    }

    private fun removeSavedArtifactPreview(id: String?) {
        if (id != null) state.artifactVisit.previews.removeState(id)
    }

    fun openSearchConnector(hit: SearchConnectorHit) {
        releaseSearchFocus()
        clearDetails(retain = HubDetailKind.Connector)
        showConnector(hit.entry)
    }

    private fun showConnector(entry: ConnectorEntry) {
        state.connectorDirectory.target = entry.target
        models.connectors?.select(entry.target, entry)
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
        guardEdit {
            chrome.connectorOpeningRow =
                prepareDirectorySelection(
                    retain = HubDetailKind.Connector,
                    returnFocus = chrome.connectorReturnFocus,
                    position = chrome.connectorPosition,
                    rowKey = entry.target.rowKey,
                )
            showConnector(entry)
        }
    }

    fun openNewCustomConnector() {
        val connectors = models.connectors ?: return
        if (!state.workspaceReady) return
        if (connectors.uiState.value.customEditor?.session?.isCreate == true) return
        if (!connectors.canOpenCustomCreate()) return
        guardEdit {
            if (!connectors.canOpenCustomCreate()) return@guardEdit
            state.activeHubSearch.cancelComposition()
            chrome.connectorReturnFocus.cancel()
            clearDetails(retain = HubDetailKind.Connector)
            chrome.pendingPermissionExit = null
            chrome.pendingCustomEditorExit = null
            chrome.connectorOpeningRow = null
            dismissDirectoryInput()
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

    fun closeConnectorDetail() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        if (models.connectors?.uiState?.value?.customEditor?.session?.isCreate == true) {
            chrome.pendingCustomEditorExit = null
            models.connectors?.closeCustomEditor()
            if (state.activeHubSearch.type == WorkspaceSearchType.Connectors) {
                chrome.restoreCreateCustomFocus = true
                restorePhoneConnectorDirectory()
            }
            return
        }
        val target = state.connectorDirectory.target
        if (target != null) {
            if (state.activeHubSearch.type == WorkspaceSearchType.Connectors) {
                chrome.connectorReturnFocus.returningFrom(
                    target.rowKey,
                    previousIndex = chrome.connectorOpeningRow?.index,
                    rowOffset = chrome.connectorOpeningRow?.offset,
                )
                restorePhoneConnectorDirectory()
            }
            clearConnectorSelection()
        } else {
            searchBack()
        }
    }

    private fun restorePhoneConnectorDirectory() {
        if (state.listWidth != null) return
        chrome.enteredConnectorDirectory = true
        chrome.enteredConnectorScope = state.connectorDirectory.scope
        models.connectors?.enterDirectoryTab(state.connectorDirectory.scope)
    }

    private fun clearConnectorSelection() {
        chrome.pendingPermissionExit = null
        chrome.pendingCustomEditorExit = null
        chrome.connectorOpeningRow = null
        state.connectorDirectory.target = null
        models.connectors?.closeCustomEditor()
        models.connectors?.select(null)
    }

    fun openSearchComputer(hit: SearchComputerHit) {
        releaseSearchFocus()
        clearDetails(retain = HubDetailKind.Computer)
        showComputer(hit.id)
    }

    private fun showComputer(id: String) {
        state.computersDirectory.deviceId = id
        models.computers?.select(id)
    }

    fun selectComputersScope(next: ComputersDirectoryScope) {
        if (state.computersDirectory.scope != next) {
            chrome.computersOpeningRow = null
            chrome.computersPosition.requestScrollToItem(0)
            state.computersDirectory.scope = next
        }
    }

    fun selectComputerItem(routeId: String) {
        guardEdit {
            chrome.computersOpeningRow =
                prepareDirectorySelection(
                    retain = HubDetailKind.Computer,
                    returnFocus = chrome.computersReturnFocus,
                    position = chrome.computersPosition,
                    rowKey = computerRowKey(routeId),
                )
            showComputer(routeId)
        }
    }

    fun handleDeletedComputer(deletedId: String) {
        if (state.computersDirectory.deviceId != deletedId) return
        closeComputerDetail()
    }

    fun closeComputerDetail() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        val deviceId = state.computersDirectory.deviceId
        if (deviceId != null) {
            if (state.activeHubSearch.type == WorkspaceSearchType.Computers) {
                chrome.computersReturnFocus.returningFrom(
                    computerRowKey(deviceId),
                    previousIndex = chrome.computersOpeningRow?.index,
                    rowOffset = chrome.computersOpeningRow?.offset,
                )
            }
            clearComputerSelection()
        } else {
            searchBack()
        }
    }

    private fun clearComputerSelection() {
        chrome.computersOpeningRow = null
        state.computersDirectory.deviceId = null
        models.computers?.select(null)
    }
}

package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactChatSourceRequest
import ai.okou.android.artifacts.ArtifactDetailPane
import ai.okou.android.artifacts.ArtifactPreviewEdge
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.previewMode
import ai.okou.android.artifacts.rememberArtifactSaveLauncher
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.WorkspaceSearchHeader
import ai.okou.android.chat.WorkspaceSearchInputFocus
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorDetailHost
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.ConnectorUiState
import ai.okou.android.connectors.CustomConnectorDefinition
import ai.okou.android.connectors.CustomConnectorIconResult
import ai.okou.android.connectors.toConnectorEntry
import ai.okou.android.remotedevices.ComputerDetailHost
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.computerRowKey
import ai.okou.android.state.ArtifactCatalogOpening
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.rememberArtifactPageHolder
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.state.rememberChatSearchHost
import ai.okou.android.state.rememberComputersDirectory
import ai.okou.android.state.rememberConnectorDirectory
import ai.okou.android.state.rememberDirectoryOpeningRow
import ai.okou.android.state.rememberDirectoryReturnFocus
import ai.okou.android.state.rememberWorkflowsRoute
import ai.okou.android.state.rememberWorkspacePageState
import ai.okou.android.workflows.WorkflowDetailHost
import ai.okou.android.workflows.WorkflowModel
import ai.okou.android.workflows.WorkflowUseTarget
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.TimeZone

/** Standalone omnibox hub host used for focused component tests across all tool directories. */
@Composable
internal fun WorkspaceHubStandalone(
    initialType: WorkspaceSearchType,
    listWidth: Int? = null,
    chatsState: ChatListUiState = ChatListUiState(confirmedAt = 1),
    artifacts: ArtifactCatalogModel? = null,
    workflows: WorkflowModel? = null,
    connectors: ConnectorModel? = null,
    computers: RemoteDeviceDirectoryModel? = null,
    initialArtifactId: String? = null,
    initialArtifactMode: ArtifactPreviewMode = ArtifactPreviewMode.Standard,
    initialWorkflowId: String? = null,
    initialConnectorSlug: String? = null,
    initialConnectorTarget: ConnectorTarget? = initialConnectorSlug?.let(ConnectorTarget::Builtin),
    initialComputerId: String? = null,
    currentUserId: String? = null,
    computerLimit: Int? = null,
    isWorkspaceAdmin: Boolean = false,
    actionsEnabled: Boolean = true,
    startupRecovery: (@Composable () -> Unit)? = null,
    timezone: String = TimeZone.getDefault().id,
    onClose: () -> Unit = {},
    onSource: (ArtifactChatSourceRequest) -> Unit = {},
    onCreateWorkflow: (Boolean) -> Unit = {},
    onUseWorkflow: (WorkflowUseTarget, Boolean) -> Unit = { _, _ -> },
    onViewConnection: ((String, String?) -> Unit)? = null,
    onPickCustomIcon: (((Uri?) -> Unit) -> Unit)? = null,
    normalizeCustomIcon: (suspend (Uri) -> CustomConnectorIconResult)? = null,
) {
    val searchState = rememberChatSearchHost(initialType = initialType).visit
    val artifactPage =
        rememberArtifactPageState(initialSelectedId = initialArtifactId) { id ->
            artifacts?.observePreview(id)?.value?.info?.item?.kind
        }
    val artifactPosition = rememberLazyListState()
    val artifactReturnFocus = rememberDirectoryReturnFocus()
    val artifactRefreshAnnouncements = remember(artifacts) { PaneReadAnnouncements() }
    val artifactPageState = rememberArtifactPageHolder()
    val artifactSaveLauncher: ActivityResultLauncher<Intent>? = artifacts?.let {
        rememberArtifactSaveLauncher(it, artifactPage)
    }

    val workflowInput = workflows?.state?.collectAsStateWithLifecycle()
    val workflowPageState = rememberWorkspacePageState()
    var workflowRoute by rememberWorkflowsRoute(initialId = initialWorkflowId)
    val workflowPosition = rememberLazyListState()
    val workflowDetailPositions =
        key(workflowRoute.id) {
            WorkflowTab.entries.map { tab -> key(tab) { rememberLazyListState() } }
        }
    val workflowReturnFocus = rememberDirectoryReturnFocus(searchState.keyword, workflowRoute.scope)
    var workflowOpeningRow by rememberDirectoryOpeningRow(searchState.keyword, workflowRoute.scope)
    val workflowDirectoryAnnouncements = remember(workflows) { PaneReadAnnouncements() }
    val workflowDetailAnnouncements = remember(workflows) { PaneReadAnnouncements() }

    val connectorModelState = connectors?.uiState?.collectAsStateWithLifecycle()
    val connectorState = connectorModelState?.value ?: remember { ConnectorUiState() }
    val connectorDirectory = rememberConnectorDirectory(initialConnectorTarget)
    val connectorPosition = rememberLazyListState()
    val connectorBrowseFilter =
        when (searchState.type) {
            WorkspaceSearchType.Connectors ->
                when (connectorDirectory.scope) {
                    ConnectorDirectoryScope.Custom -> null
                    ConnectorDirectoryScope.Connected ->
                        ConnectorBrowseFilter.of("", connectorDirectory.category)
                    ConnectorDirectoryScope.All ->
                        ConnectorBrowseFilter.of(searchState.keyword, connectorDirectory.category)
                }
            WorkspaceSearchType.All ->
                if (searchState.keyword.isNotEmpty()) {
                    ConnectorBrowseFilter.of(searchState.keyword, null)
                } else null
            else -> null
        }
    val connectorReturnFocus =
        rememberDirectoryReturnFocus(
            connectorDirectory.scope,
            connectorBrowseFilter?.keyword,
            connectorBrowseFilter?.category,
            searchState.keyword,
        )
    var connectorOpeningRow by
        rememberDirectoryOpeningRow(
            connectorDirectory.scope,
            connectorBrowseFilter?.keyword,
            connectorBrowseFilter?.category,
            searchState.keyword,
        )
    val connectorDirectoryAnnouncements = remember(connectors) { PaneReadAnnouncements() }
    val connectorDetailAnnouncements = remember(connectors) { PaneReadAnnouncements() }

    val computersModelState = computers?.uiState?.collectAsStateWithLifecycle()
    val computersState = computersModelState?.value ?: remember { RemoteDeviceDirectoryUiState() }
    val computersDirectory = rememberComputersDirectory(initialComputerId)
    val computersPosition = rememberLazyListState()
    val computersReturnFocus =
        rememberDirectoryReturnFocus(computersDirectory.scope, searchState.keyword)
    var computersOpeningRow by
        rememberDirectoryOpeningRow(computersDirectory.scope, searchState.keyword)
    val computersDirectoryAnnouncements = remember(computers) { PaneReadAnnouncements() }
    val computersDetailAnnouncements = remember(computers) { PaneReadAnnouncements() }

    val wide = listWidth != null
    val focus = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    val artifactsActive =
        searchState.type == WorkspaceSearchType.Artifacts || artifactPage.selectedId != null
    val artifactsQuery = ArtifactQuery(artifactPage.filter, searchState.keyword)
    val currentArtifactsQuery by rememberUpdatedState(artifactsQuery)
    val currentInitialArtifactId by rememberUpdatedState(initialArtifactId)
    LifecycleStartEffect(artifacts, artifactsActive) {
        if (artifactsActive) {
            artifacts?.setActive(
                true,
                currentArtifactsQuery,
                showCatalog = currentInitialArtifactId == null,
            )
        }
        onStopOrDispose { artifacts?.setActive(false) }
    }
    LaunchedEffect(artifacts, artifactsActive, initialArtifactId) {
        if (artifactsActive && artifacts?.active == true) {
            artifacts.setActive(
                true,
                currentArtifactsQuery,
                showCatalog = initialArtifactId == null,
            )
        }
    }
    var previousHubKeyword by remember { mutableStateOf(searchState.keyword) }
    LaunchedEffect(searchState.keyword) {
        if (searchState.keyword != previousHubKeyword) {
            previousHubKeyword = searchState.keyword
            workflowPosition.requestScrollToItem(0)
            connectorPosition.requestScrollToItem(0)
            computersPosition.requestScrollToItem(0)
        }
    }
    val artifactsCatalogOpen =
        searchState.type == WorkspaceSearchType.Artifacts && initialArtifactId == null
    var previousArtifactQuery by remember { mutableStateOf(artifactsQuery) }
    LaunchedEffect(artifactsCatalogOpen, artifactsQuery) {
        if (artifactsCatalogOpen) {
            val changed = artifactsQuery != previousArtifactQuery
            previousArtifactQuery = artifactsQuery
            if (changed) {
                artifactReturnFocus.cancel()
                artifactPosition.requestScrollToItem(0)
                artifacts?.query(artifactsQuery, debounce = artifactsQuery.keyword.isNotEmpty())
            }
        }
    }

    val workflowsOpen =
        searchState.type == WorkspaceSearchType.Workflows || workflowRoute.id != null
    LaunchedEffect(workflows, workflowRoute.id, workflowRoute.tab, workflowsOpen) {
        workflows?.let {
            if (workflowsOpen) it.select(workflowRoute.id, workflowRoute.tab)
            it.visibilityChanged(workflowsOpen)
        }
    }
    DisposableEffect(workflows) { onDispose { workflows?.visibilityChanged(false) } }

    val connectorsAllSearchOpen =
        searchState.type == WorkspaceSearchType.All && searchState.keyword.isNotEmpty()
    val creatingCustomConnector = connectorState.customEditor?.session?.isCreate == true
    val pendingCreatedConnectorTarget = connectorState.createdCustomConnector?.target
    val effectiveConnectorTarget = connectorDirectory.target ?: pendingCreatedConnectorTarget
    val connectorsOpen =
        searchState.type == WorkspaceSearchType.Connectors ||
            effectiveConnectorTarget != null ||
            creatingCustomConnector ||
            connectorsAllSearchOpen
    val connectorsLoadBrowse = searchState.type == WorkspaceSearchType.Connectors
    val connectorsLoadCustom = connectorsLoadBrowse || connectorsAllSearchOpen
    DisposableEffect(connectors, connectorsOpen) {
        if (connectorsOpen) {
            connectors?.setOpen(
                true,
                loadBrowse = connectorsLoadBrowse,
                loadCustom = connectorsLoadCustom,
            )
        }
        onDispose { connectors?.setOpen(false) }
    }
    LaunchedEffect(connectors, connectorsOpen, connectorsLoadBrowse, connectorsLoadCustom) {
        if (connectorsOpen) {
            connectors?.setOpen(
                true,
                loadBrowse = connectorsLoadBrowse,
                loadCustom = connectorsLoadCustom,
            )
        }
    }
    LifecycleStartEffect(connectors, connectorsOpen) {
        if (connectorsOpen) connectors?.resume()
        onStopOrDispose { if (connectorsOpen) connectors?.pause() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (connectorsOpen) connectors?.resume()
    }
    LaunchedEffect(connectors, connectorsOpen, effectiveConnectorTarget) {
        if (connectorsOpen) connectors?.select(effectiveConnectorTarget)
    }
    LaunchedEffect(connectors, connectorsOpen, connectorBrowseFilter) {
        if (connectorsOpen) connectors?.setFilter(connectorBrowseFilter)
    }
    var enteredConnectorDirectory by remember(connectors) { mutableStateOf(false) }
    var enteredConnectorScope by
        remember(connectors) {
            mutableStateOf(connectorDirectory.scope)
        }
    val connectorDirectoryVisible =
        connectorsLoadBrowse &&
            (wide || (effectiveConnectorTarget == null && !creatingCustomConnector))
    LaunchedEffect(connectors, connectorDirectory.scope, connectorDirectoryVisible) {
        if (!connectorDirectoryVisible) {
            enteredConnectorDirectory = false
        } else if (
            !enteredConnectorDirectory || enteredConnectorScope != connectorDirectory.scope
        ) {
            enteredConnectorDirectory = true
            enteredConnectorScope = connectorDirectory.scope
            connectors?.enterDirectoryTab(connectorDirectory.scope)
        }
    }

    val computersCatalogOpen = searchState.type == WorkspaceSearchType.Computers
    val computersAllSearchOpen =
        searchState.type == WorkspaceSearchType.All && searchState.keyword.isNotEmpty()
    val computersOpen =
        computersCatalogOpen || computersAllSearchOpen || computersDirectory.deviceId != null
    DisposableEffect(computers, computersOpen) {
        if (computersOpen) {
            computers?.setOpen(
                open = true,
                catalogOpen = computersCatalogOpen,
                allSearchOpen = computersAllSearchOpen,
            )
        }
        onDispose { computers?.setOpen(false) }
    }
    LaunchedEffect(computers, computersOpen, computersCatalogOpen, computersAllSearchOpen) {
        if (computersOpen) {
            computers?.setOpen(
                open = true,
                catalogOpen = computersCatalogOpen,
                allSearchOpen = computersAllSearchOpen,
            )
        }
    }
    LaunchedEffect(computers, computersOpen, computersDirectory.deviceId) {
        if (computersOpen) computers?.select(computersDirectory.deviceId)
    }

    var pendingDiscard by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingConnectorEditorExit by remember { mutableStateOf<(() -> Unit)?>(null) }
    var restoreCreateCustomFocus by remember { mutableStateOf(false) }
    fun guardWorkflowEdit(action: () -> Unit): Boolean {
        val customEditor = connectorModelState?.value?.customEditor
        if (customEditor?.saving == true) return false
        if (customEditor?.session?.isDirty == true) {
            pendingConnectorEditorExit = action
            return false
        }
        if (customEditor != null) connectors.closeCustomEditor()
        val current = workflowInput?.value
        if (current?.writing == true) return false
        if (current?.hasUnsavedEdits == true) {
            pendingDiscard = action
            return false
        }
        if (current?.isEditing == true) workflows.clearEdit()
        action()
        return true
    }

    fun closeArtifactDetail() {
        focus.clearFocus()
        keyboard?.hide()
        if (initialArtifactId != null) {
            onClose()
            return
        }
        val current = artifactPage.selectedId ?: return
        val gallery = artifacts?.previewVisit?.takeIf { it.initialLink == current }
        val denied = gallery?.edge == ArtifactPreviewEdge.Denied
        val openingQuery =
            (gallery?.query ?: artifactPage.catalogOpening?.query).takeUnless {
                denied
            }
        openingQuery?.let {
            previousArtifactQuery = it
            artifactPage.filter = it.filter
            if (searchState.keyword != it.keyword) {
                searchState.restoreQuery(it.keyword)
            }
            artifacts?.query(it, debounce = false)
        }
        artifactReturnFocus.returningFrom(
            current,
            inputMode.inputMode,
            keyboardOnly = false,
            previousIndex = artifactPage.openingRow?.index,
            rowOffset = artifactPage.openingRow?.offset.takeUnless { denied },
        )
        artifactPageState.removeState("artifacts:$current")
        artifactPage.selectedId = null
        artifactPage.openingRow = null
        artifactPage.catalogOpening = null
        artifactPage.restoreSourceArtifactId = null
        artifacts?.showArtifactVisit(null)
        artifacts?.select(null)
    }

    fun closeWorkflowDetail() {
        focus.clearFocus()
        keyboard?.hide()
        val id = workflowRoute.id
        if (id != null && (!wide || searchState.type == WorkspaceSearchType.All)) {
            if (!wide && searchState.type == WorkspaceSearchType.Workflows) {
                workflowReturnFocus.returningFrom(
                    id,
                    inputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = workflowOpeningRow?.index,
                    rowOffset = workflowOpeningRow?.offset,
                )
            }
            workflowOpeningRow = null
            workflowPageState.removeState("workflow:$id")
            workflowRoute = workflowRoute.copy(id = null, tab = WorkflowTab.Instructions)
        } else {
            onClose()
        }
    }

    fun closeConnectorDetail() {
        focus.clearFocus()
        keyboard?.hide()
        if (connectorModelState?.value?.customEditor?.session?.isCreate == true) {
            pendingConnectorEditorExit = null
            connectors.closeCustomEditor()
            if (searchState.type == WorkspaceSearchType.Connectors) {
                restoreCreateCustomFocus = true
                if (!wide) {
                    enteredConnectorDirectory = true
                    enteredConnectorScope = connectorDirectory.scope
                    connectors.enterDirectoryTab(connectorDirectory.scope)
                }
            }
            return
        }
        val target = connectorDirectory.target
        if (
            target != null &&
                (!wide || searchState.type == WorkspaceSearchType.All) &&
                initialConnectorTarget == null
        ) {
            if (!wide && searchState.type == WorkspaceSearchType.Connectors) {
                connectorReturnFocus.returningFrom(
                    target.rowKey,
                    inputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = connectorOpeningRow?.index,
                    rowOffset = connectorOpeningRow?.offset,
                )
                enteredConnectorDirectory = true
                enteredConnectorScope = connectorDirectory.scope
                connectors?.enterDirectoryTab(connectorDirectory.scope)
            }
            connectorOpeningRow = null
            connectorDirectory.target = null
            connectors?.select(null)
        } else {
            connectorOpeningRow = null
            connectors?.select(null)
            onClose()
        }
    }

    fun openNewCustomConnector() {
        val model = connectors ?: return
        if (!actionsEnabled) return
        if (model.uiState.value.customEditor?.session?.isCreate == true) return
        if (!model.canOpenCustomCreate()) return
        guardWorkflowEdit {
            if (!model.canOpenCustomCreate()) return@guardWorkflowEdit
            searchState.cancelComposition()
            connectorReturnFocus.cancel()
            pendingConnectorEditorExit = null
            connectorOpeningRow = null
            if (!wide || inputMode.inputMode != InputMode.Keyboard) focus.clearFocus()
            keyboard?.hide()
            connectorDirectory.target = null
            model.select(null)
            model.openCustomCreate()
        }
    }

    fun selectCreatedCustomConnector(created: CustomConnectorDefinition) {
        pendingConnectorEditorExit = null
        connectorOpeningRow = null
        if (searchState.keyword.isNotEmpty()) {
            searchState.clearQuery()
        }
        connectorDirectory.target = created.target
        if (connectorDirectory.scope == ConnectorDirectoryScope.Connected) {
            connectorDirectory.scope = ConnectorDirectoryScope.Custom
            connectorDirectory.category = null
        } else if (connectorDirectory.category != null) {
            connectorDirectory.category = null
        }
        connectors?.select(created.target, created.toConnectorEntry())
    }

    fun clearDeletedConnectorDetail() {
        focus.clearFocus()
        keyboard?.hide()
        val target = connectorDirectory.target ?: return
        if (searchState.type == WorkspaceSearchType.Connectors) {
            connectorReturnFocus.returningFrom(
                target.rowKey,
                inputMode.inputMode,
                keyboardOnly = false,
                previousIndex = connectorOpeningRow?.index,
                rowOffset = connectorOpeningRow?.offset,
            )
            if (!wide) {
                enteredConnectorDirectory = true
                enteredConnectorScope = connectorDirectory.scope
                connectors?.enterDirectoryTab(connectorDirectory.scope)
            }
        }
        connectorOpeningRow = null
        connectorDirectory.target = null
        connectors?.select(null)
    }

    fun closeComputerDetail() {
        focus.clearFocus()
        keyboard?.hide()
        val deviceId = computersDirectory.deviceId
        if (
            deviceId != null &&
                (!wide || searchState.type == WorkspaceSearchType.All) &&
                initialComputerId == null
        ) {
            if (!wide && searchState.type == WorkspaceSearchType.Computers) {
                computersReturnFocus.returningFrom(
                    computerRowKey(deviceId),
                    inputMode.inputMode,
                    keyboardOnly = false,
                    previousIndex = computersOpeningRow?.index,
                    rowOffset = computersOpeningRow?.offset,
                )
            }
            computersOpeningRow = null
            computersDirectory.deviceId = null
            computers?.select(null)
        } else {
            computersOpeningRow = null
            computers?.select(null)
            onClose()
        }
    }

    val activeDetail: HubDetailKind? =
        when {
            workflowRoute.id != null -> HubDetailKind.Workflow
            effectiveConnectorTarget != null || creatingCustomConnector -> HubDetailKind.Connector
            artifactPage.selectedId != null -> HubDetailKind.Artifact
            computersDirectory.deviceId != null -> HubDetailKind.Computer
            wide && searchState.type == WorkspaceSearchType.Workflows -> HubDetailKind.Workflow
            wide && searchState.type == WorkspaceSearchType.Connectors -> HubDetailKind.Connector
            wide && searchState.type == WorkspaceSearchType.Artifacts -> HubDetailKind.Artifact
            wide && searchState.type == WorkspaceSearchType.Computers -> HubDetailKind.Computer
            else -> null
        }
    val phoneDetailVisible =
        !wide &&
            (workflowRoute.id != null ||
                effectiveConnectorTarget != null ||
                creatingCustomConnector ||
                artifactPage.selectedId != null ||
                computersDirectory.deviceId != null)
    val connectorEditorOwnsBack =
        connectorState.customEditor?.let { editor ->
            when {
                creatingCustomConnector && editor.session.isCreate ->
                    editor.saving || editor.session.isDirty
                effectiveConnectorTarget is ConnectorTarget.Custom &&
                    editor.session.editingId == effectiveConnectorTarget.id -> true
                else -> false
            }
        } == true

    val workflowHandlesBack =
        activeDetail == HubDetailKind.Workflow &&
            (!wide ||
                searchState.type == WorkspaceSearchType.All ||
                workflowInput?.value?.isEditing == true)
    BackHandler(enabled = !phoneDetailVisible && !workflowHandlesBack && !connectorEditorOwnsBack) {
        if (wide && creatingCustomConnector) {
            closeConnectorDetail()
        } else if (wide && artifactPage.selectedId != null) {
            closeArtifactDetail()
        } else {
            guardWorkflowEdit { onClose() }
        }
    }
    val listState = remember(chatsState) { mutableStateOf(chatsState) }
    WorkspaceTwoPaneLayout(
        listWidth = listWidth,
        showList = !phoneDetailVisible,
        showDetail = activeDetail != null,
        modifier =
            Modifier.background(MaterialTheme.colorScheme.background)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding(),
        list = { listModifier ->
            Column(
                listModifier
                    .observeReturnFocus(
                        searchState.returnFocus,
                        active =
                            artifactPage.selectedId == null &&
                                workflowRoute.id == null &&
                                effectiveConnectorTarget == null &&
                                !creatingCustomConnector &&
                                computersDirectory.deviceId == null,
                    )
                    .testTag("chat_search"),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val searchInputFocus = remember { WorkspaceSearchInputFocus() }
                WorkspaceSearchHeader(
                    searchState,
                    searchInputFocus,
                    onClose = { guardWorkflowEdit { onClose() } },
                    enabled = workflowInput?.value?.let { !it.isEditing && !it.writing } ?: true,
                )
                WorkspaceHubPane(
                    listState = listState,
                    listOwner = null,
                    chats = null,
                    searchState = searchState,
                    workspaceSearch = null,
                    artifacts = artifacts,
                    artifactPage = artifactPage,
                    artifactPosition = artifactPosition,
                    artifactReturnFocus = artifactReturnFocus,
                    artifactRefreshAnnouncements = artifactRefreshAnnouncements,
                    artifactSelectedId = artifactPage.selectedId,
                    workflows = workflows,
                    workflowRoute = workflowRoute,
                    workflowPosition = workflowPosition,
                    workflowReturnFocus = workflowReturnFocus,
                    workflowDirectoryAnnouncements = workflowDirectoryAnnouncements,
                    connectors = connectors,
                    connectorDirectory = connectorDirectory,
                    connectorFilter = connectorBrowseFilter,
                    connectorPosition = connectorPosition,
                    connectorReturnFocus = connectorReturnFocus,
                    connectorAnnouncements = connectorDirectoryAnnouncements,
                    connectorSelectedTarget = connectorDirectory.target,
                    computers = computers,
                    computersDirectory = computersDirectory,
                    computersPosition = computersPosition,
                    computersReturnFocus = computersReturnFocus,
                    computersAnnouncements = computersDirectoryAnnouncements,
                    computerSelectedId = computersDirectory.deviceId,
                    currentUserId = currentUserId,
                    computerLimit = computerLimit,
                    isWorkspaceAdmin = isWorkspaceAdmin,
                    searchInputFocus = searchInputFocus,
                    wide = wide,
                    workspaceReady = actionsEnabled,
                    startupRecovery = startupRecovery,
                    searchWorkflowsAvailable = workflows != null,
                    searchArtifactsAvailable = artifacts != null,
                    searchConnectorsAvailable = connectors != null,
                    searchComputersAvailable = computers != null,
                    handoffPending = false,
                    createError = null,
                    onSelectType = { next ->
                        guardWorkflowEdit {
                            if (next != WorkspaceSearchType.Artifacts)
                                artifactPage.selectedId = null
                            if (next != WorkspaceSearchType.Workflows) {
                                workflowRoute = workflowRoute.copy(id = null)
                            }
                            if (next != WorkspaceSearchType.Connectors) {
                                connectorDirectory.target = null
                            }
                            if (next != WorkspaceSearchType.Computers) {
                                computersDirectory.deviceId = null
                            }
                            searchState.selectType(next)
                        }
                    },
                    guardResultNavigation = { guardWorkflowEdit(it) },
                    onOpenChat = {},
                    onOpenMessage = {},
                    onOpenSearchWorkflow = { hit ->
                        artifactPage.selectedId = null
                        connectorDirectory.target = null
                        computersDirectory.deviceId = null
                        workflowRoute =
                            workflowRoute.copy(id = hit.id, tab = WorkflowTab.Instructions)
                    },
                    onOpenSearchArtifact = { id, visit ->
                        workflowRoute = workflowRoute.copy(id = null)
                        connectorDirectory.target = null
                        computersDirectory.deviceId = null
                        artifacts?.showArtifactVisit(visit)
                        artifactPage.selectedId = id
                    },
                    onOpenSearchConnector = { hit ->
                        workflowRoute = workflowRoute.copy(id = null)
                        artifactPage.selectedId = null
                        computersDirectory.deviceId = null
                        connectorDirectory.target = hit.target
                        connectors?.select(hit.target, hit.entry)
                    },
                    onOpenSearchComputer = { hit ->
                        workflowRoute = workflowRoute.copy(id = null)
                        artifactPage.selectedId = null
                        connectorDirectory.target = null
                        computersDirectory.deviceId = hit.id
                        computers?.select(hit.id)
                    },
                    onSelectArtifactFilter = { next ->
                        if (artifactPage.filter != next) {
                            artifactPage.filter = next
                            artifactReturnFocus.cancel()
                            artifactPosition.requestScrollToItem(0)
                            artifacts?.query(
                                ArtifactQuery(next, searchState.keyword),
                                debounce = false,
                            )
                        }
                    },
                    onSelectArtifactItem = { item, visit ->
                        guardWorkflowEdit {
                            searchState.cancelComposition()
                            artifactReturnFocus.cancel()
                            val previousId = artifactPage.selectedId
                            if (previousId != null && item.id != previousId) {
                                artifactPageState.removeState("artifacts:$previousId")
                            }
                            val row =
                                artifactPosition.layoutInfo.visibleItemsInfo.firstOrNull {
                                    it.key == item.id
                                }
                            artifactPage.openingRow = row?.let {
                                DirectoryOpeningRow(it.index, it.offset)
                            }
                            artifactPage.catalogOpening =
                                ArtifactCatalogOpening(artifactsQuery, item.kind.previewMode())
                            if (!wide || inputMode.inputMode != InputMode.Keyboard)
                                focus.clearFocus()
                            keyboard?.hide()
                            artifacts?.showArtifactVisit(visit)
                            artifactPage.selectedId = item.id
                            artifactPage.restoreSourceArtifactId = null
                            artifacts?.select(item.id, item)
                        }
                    },
                    onSelectWorkflowScope = { next ->
                        if (next != workflowRoute.scope) {
                            workflowPosition.requestScrollToItem(0)
                            workflowRoute = workflowRoute.copy(scope = next)
                        }
                    },
                    onSelectWorkflowItem = { id ->
                        guardWorkflowEdit {
                            searchState.cancelComposition()
                            workflowReturnFocus.cancel()
                            val previousId = workflowRoute.id
                            if (previousId != null && id != previousId) {
                                workflowPageState.removeState("workflow:$previousId")
                            }
                            val row =
                                workflowPosition.layoutInfo.visibleItemsInfo.firstOrNull {
                                    it.key == id
                                }
                            workflowOpeningRow = row?.let {
                                DirectoryOpeningRow(it.index, it.offset)
                            }
                            if (!wide || inputMode.inputMode != InputMode.Keyboard)
                                focus.clearFocus()
                            keyboard?.hide()
                            workflowRoute =
                                workflowRoute.copy(id = id, tab = WorkflowTab.Instructions)
                        }
                    },
                    onCreateWorkflow = onCreateWorkflow,
                    onWorkflowDraftFocusRestored = {
                        workflowRoute = workflowRoute.copy(draftReturn = null)
                    },
                    onSelectConnectorScope = { next ->
                        if (connectorDirectory.scope != next) {
                            connectorOpeningRow = null
                            connectorPosition.requestScrollToItem(0)
                            connectorDirectory.scope = next
                            if (next == ConnectorDirectoryScope.Custom) {
                                connectorDirectory.category = null
                            }
                        }
                    },
                    onSelectConnectorCategory = { next ->
                        if (connectorDirectory.category != next) {
                            connectorOpeningRow = null
                            connectorPosition.requestScrollToItem(0)
                            connectorDirectory.category = next
                            if (
                                next != null &&
                                    connectorDirectory.scope == ConnectorDirectoryScope.Custom
                            ) {
                                connectorDirectory.scope = ConnectorDirectoryScope.All
                            }
                        }
                    },
                    onSelectConnectorItem = { entry ->
                        guardWorkflowEdit {
                            searchState.cancelComposition()
                            connectorReturnFocus.cancel()
                            val row =
                                connectorPosition.layoutInfo.visibleItemsInfo.firstOrNull {
                                    it.key == entry.target.rowKey
                                }
                            connectorOpeningRow = row?.let {
                                DirectoryOpeningRow(it.index, it.offset)
                            }
                            if (!wide || inputMode.inputMode != InputMode.Keyboard)
                                focus.clearFocus()
                            keyboard?.hide()
                            connectorDirectory.target = entry.target
                            connectors?.select(entry.target, entry)
                        }
                    },
                    restoreCreateCustomConnectorFocus = restoreCreateCustomFocus,
                    onCreateCustomConnector = ::openNewCustomConnector,
                    onCreateCustomConnectorFocusRestored = { restoreCreateCustomFocus = false },
                    onSelectComputersScope = { next ->
                        if (computersDirectory.scope != next) {
                            computersOpeningRow = null
                            computersPosition.requestScrollToItem(0)
                            computersDirectory.scope = next
                        }
                    },
                    onSelectComputerItem = { device ->
                        guardWorkflowEdit {
                            searchState.cancelComposition()
                            computersReturnFocus.cancel()
                            val rowKey = computerRowKey(device.id)
                            val row =
                                computersPosition.layoutInfo.visibleItemsInfo.firstOrNull {
                                    it.key == rowKey
                                }
                            computersOpeningRow = row?.let {
                                DirectoryOpeningRow(it.index, it.offset)
                            }
                            if (!wide || inputMode.inputMode != InputMode.Keyboard)
                                focus.clearFocus()
                            keyboard?.hide()
                            computersDirectory.deviceId = device.id
                            computers?.select(device.id)
                        }
                    },
                )
            }
        },
        detail = { detailModifier ->
            when (activeDetail) {
                HubDetailKind.Workflow ->
                    Box(detailModifier) {
                        val workflowId = workflowRoute.id
                        val workflowContent: @Composable () -> Unit = {
                            WorkflowDetailHost(
                                model = workflows,
                                state = workflowInput?.value,
                                actionsEnabled = actionsEnabled,
                                startupRecovery = startupRecovery,
                                workflowId = workflowRoute.id,
                                tab = workflowRoute.tab,
                                draftReturn = workflowRoute.draftReturn,
                                onTab = {
                                    workflowRoute = workflowRoute.copy(tab = it, draftReturn = null)
                                },
                                positions = workflowDetailPositions,
                                wide = wide,
                                timezone = timezone,
                                handoffPending = false,
                                useError = null,
                                detailReadAnnouncements = workflowDetailAnnouncements,
                                detailPaneFeedback = { _, _ -> },
                                onBack = ::closeWorkflowDetail,
                                onUse = onUseWorkflow,
                                onDraftFocusRestored = {
                                    workflowRoute = workflowRoute.copy(draftReturn = null)
                                },
                                onViewConnection = onViewConnection,
                                connectionReturn = null,
                                onConnectionFocusRestored = {},
                                pendingDiscardAction = pendingDiscard,
                                onClearPendingDiscard = { pendingDiscard = null },
                                handleSystemBack = workflowHandlesBack,
                            )
                        }
                        if (workflowId != null) {
                            workflowPageState.Content(
                                "workflow:$workflowId",
                                retain = { workflowRoute.id == workflowId },
                                content = workflowContent,
                            )
                        } else {
                            workflowContent()
                        }
                    }
                HubDetailKind.Connector ->
                    Box(detailModifier) {
                        if (
                            (!wide || searchState.type == WorkspaceSearchType.All) &&
                                !connectorEditorOwnsBack
                        ) {
                            BackHandler(onBack = ::closeConnectorDetail)
                        }
                        ConnectorDetailHost(
                            model = connectors,
                            state = connectorState,
                            selected = effectiveConnectorTarget,
                            filter = connectorBrowseFilter,
                            scope = connectorDirectory.scope,
                            wide = wide,
                            detailAnnouncements = connectorDetailAnnouncements,
                            actionsEnabled = actionsEnabled,
                            startupRecovery = startupRecovery,
                            onBack = ::closeConnectorDetail,
                            pendingEditorExit = pendingConnectorEditorExit,
                            dismissEditorExit = { pendingConnectorEditorExit = null },
                            onCustomCreated = ::selectCreatedCustomConnector,
                            webOrigin = BuildConfig.WEB_ORIGIN,
                            handleCleanCreateBack = false,
                            onPickCustomIcon = onPickCustomIcon,
                            normalizeCustomIcon = normalizeCustomIcon,
                            onDeleted = ::clearDeletedConnectorDetail,
                        )
                    }
                HubDetailKind.Computer ->
                    Box(detailModifier) {
                        if (!wide || searchState.type == WorkspaceSearchType.All) {
                            BackHandler(onBack = ::closeComputerDetail)
                        }
                        ComputerDetailHost(
                            model = computers,
                            state = computersState,
                            selectedId = computersDirectory.deviceId,
                            currentUserId = currentUserId,
                            wide = wide,
                            detailAnnouncements = computersDetailAnnouncements,
                            actionsEnabled = actionsEnabled,
                            startupRecovery = startupRecovery,
                            onBack = ::closeComputerDetail,
                            onDeleted = { deletedId ->
                                if (computersDirectory.deviceId == deletedId) {
                                    closeComputerDetail()
                                }
                            },
                        )
                    }
                HubDetailKind.Artifact ->
                    Box(detailModifier) {
                        if (!wide) BackHandler(onBack = ::closeArtifactDetail)
                        val selectedId = artifactPage.selectedId
                        val artifactContent: @Composable () -> Unit = {
                            ArtifactDetailPane(
                                model = artifacts,
                                page = artifactPage,
                                selectedId = selectedId,
                                fromAllSearch = initialArtifactId != null,
                                openingMode =
                                    if (initialArtifactId != null) initialArtifactMode
                                    else
                                        artifactPage.catalogOpening?.mode
                                            ?: ArtifactPreviewMode.Standard,
                                wide = wide,
                                saveLauncher = artifactSaveLauncher,
                                threads = emptyList(),
                                onBack = ::closeArtifactDetail,
                                onSource = onSource,
                                startupRecovery = startupRecovery,
                            )
                        }
                        if (selectedId != null) {
                            artifactPageState.SaveableStateProvider(
                                "artifacts:$selectedId",
                                artifactContent,
                            )
                        } else {
                            artifactContent()
                        }
                    }
                null -> Unit
            }
        },
    )
}

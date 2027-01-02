package ai.okou.android.connectors

import ai.okou.android.ContentEmpty
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouNavDisplay
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceDetailEmptyPlaceholder
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspaceToolFilterButton
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouButtonDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouDirectoryCard
import ai.okou.android.designsystem.components.listsandrows.OkouDirectoryCardSkeleton
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouListItem
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.listsandrows.okouRowClickable
import ai.okou.android.designsystem.components.statusandfeedback.OkouAttentionLabel
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.directoryReturnRowFocus
import ai.okou.android.feature.connectors.R
import ai.okou.android.pageBottomInset
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.retainLivePageContent
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.visibleSearchRows
import ai.okou.android.workspaceHubListBottomPadding
import ai.okou.android.workspaceSearchEmptyBottomPadding
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlin.time.TimeMark

private const val CONNECTOR_CATALOG_HEADER = "connector-catalog-header"

private enum class ConnectorDetailSubpage {
    Details,
    Permissions,
    EditCustom,
}

/** Rows and the state of just the reads that can change them. */
data class ConnectorCatalog(
    private val matches: ConnectorCatalogSections?,
    private val hasAllData: Boolean,
    val pending: Boolean,
    val failure: ConnectorReadFailure?,
    val startedAt: TimeMark?,
) {
    // Partial rows are useful, but only a full snapshot can establish an empty directory.
    val sections = matches?.takeUnless { it.isEmpty && (!hasAllData || pending) }

    val settled: Boolean
        get() = !pending && failure == null && startedAt == null
}

data class ConnectorCatalogSections(
    val connected: List<ConnectorEntry>,
    val custom: List<ConnectorEntry> = emptyList(),
    val discover: List<ConnectorEntry>,
    @param:StringRes val discoverHeading: Int? = null,
) {
    val isEmpty: Boolean
        get() = connected.isEmpty() && custom.isEmpty() && discover.isEmpty()

    fun containsTarget(target: ConnectorTarget): Boolean =
        connected.any { it.target == target } ||
            custom.any { it.target == target } ||
            discover.any { it.target == target }

    fun containsSlug(slug: String): Boolean = containsTarget(ConnectorTarget.Builtin(slug))
}

internal fun connectorReturnRowPosition(
    sections: ConnectorCatalogSections?,
    key: String,
    hasHeader: Boolean = true,
): RowPosition? {
    if (sections == null || sections.isEmpty) return null
    var offset = if (hasHeader) 1 else 0
    var headerAbsorbsNextHeading = hasHeader
    if (sections.connected.isNotEmpty()) {
        if (!headerAbsorbsNextHeading) offset++ // section-connected heading
        headerAbsorbsNextHeading = false
        val connectedIndex = sections.connected.indexOfFirst { it.target.rowKey == key }
        if (connectedIndex >= 0) return RowPosition(key, offset + connectedIndex)
        offset += sections.connected.size
    }
    if (sections.custom.isNotEmpty()) {
        if (!headerAbsorbsNextHeading) offset++ // section-custom heading
        headerAbsorbsNextHeading = false
        val customIndex = sections.custom.indexOfFirst { it.target.rowKey == key }
        if (customIndex >= 0) return RowPosition(key, offset + customIndex)
        offset += sections.custom.size
    }
    if (sections.discover.isNotEmpty()) {
        if (!headerAbsorbsNextHeading && sections.discoverHeading != null) {
            offset++ // section-discover heading
        }
        val discoverIndex = sections.discover.indexOfFirst { it.target.rowKey == key }
        if (discoverIndex >= 0) return RowPosition(key, offset + discoverIndex)
    }
    return null
}

@Composable
fun ConnectorVisibilityLifecycle(model: ConnectorModel?, open: Boolean) {
    if (!open || model == null || !LocalDestinationInteractive.current) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(model, lifecycle) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) model.pause()
        onDispose {}
    }
    LifecycleResumeEffect(model) {
        if (!model.isForeground) model.resume()
        onPauseOrDispose { model.pause() }
    }
}

@Composable
fun DirectConnectorDetailScreen(
    model: ConnectorModel?,
    slug: String,
    actionsEnabled: Boolean = true,
    ownsVisibility: Boolean = true,
    handleSystemBack: Boolean = true,
    state: ConnectorUiState =
        model?.uiState?.collectAsStateWithLifecycle()?.value ?: remember { ConnectorUiState() },
    close: () -> Unit,
) {
    val detailAnnouncements = remember(model) { PaneReadAnnouncements() }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val activated = rememberDestinationActivated(model, enabled = ownsVisibility)

    val target = ConnectorTarget.Builtin(slug)
    if (ownsVisibility && LocalDestinationInteractive.current && activated) {
        ConnectorVisibilityLifecycle(model, open = true)
        DisposableEffect(model) {
            model?.setFilter(null)
            model?.setOpen(true, loadBrowse = false)
            onDispose { model?.setOpen(false) }
        }
        LaunchedWhenInteractive(model, target) { model?.select(target) }
    }

    fun closeDetail() {
        focus.clearFocus()
        keyboard?.hide()
        model?.select(null)
        close()
    }

    LiveDestinationBackHandler(enabled = handleSystemBack, onBack = ::closeDetail)
    ConnectorDetailHost(
        model = model,
        state = state,
        selected = target,
        filter = null,
        scope = ConnectorDirectoryScope.All,
        wide = false,
        detailAnnouncements = detailAnnouncements,
        actionsEnabled = actionsEnabled,
        onBack = ::closeDetail,
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
fun ConnectorDetailHost(
    model: ConnectorModel?,
    state: ConnectorUiState,
    selected: ConnectorTarget?,
    filter: ConnectorBrowseFilter?,
    scope: ConnectorDirectoryScope,
    wide: Boolean,
    detailAnnouncements: PaneReadAnnouncements,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    actionsEnabled: Boolean = true,
    pendingPermissionExit: (() -> Unit)? = null,
    dismissPermissionExit: () -> Unit = {},
    pendingEditorExit: (() -> Unit)? = null,
    dismissEditorExit: () -> Unit = {},
    onCustomCreated: ((CustomConnectorDefinition) -> Unit)? = null,
    webOrigin: String = TrustedPlatformUrls.defaultWebOrigin,
    handleCleanCreateBack: Boolean = true,
    onPickCustomIcon: (((Uri?) -> Unit) -> Unit)? = null,
    normalizeCustomIcon: (suspend (Uri) -> CustomConnectorIconResult)? = null,
    onDeleted: () -> Unit = onBack,
) {
    val inputMode = LocalInputModeManager.current
    val interactive = LocalDestinationInteractive.current
    val resumed = rememberDestinationResumed()
    SideEffect {
        if (resumed) {
            detailAnnouncements.retain(
                listOfNotNull(
                    state.detail.failureRound,
                    state.accounts.failureRound,
                ),
            )
        }
    }
    val createdCustom = state.createdCustomConnector
    LaunchedWhenInteractive(model, createdCustom?.id, onCustomCreated) {
        if (createdCustom != null && onCustomCreated != null && model != null) {
            model.consumeCreatedCustomConnector(createdCustom.id)
            onCustomCreated(createdCustom)
        }
    }
    val liveCreateEditor =
        if (selected == null) state.customEditor?.takeIf { it.session.isCreate } else null
    val createEditor = retainLivePageContent(interactive || selected != null, liveCreateEditor)
    if (selected != null) {
        key(selected.wireKey) {
            val connectedOnly = scope == ConnectorDirectoryScope.Connected
            val matchingState =
                retainLivePageContent(interactive || state.target == selected, state).takeIf {
                    it.target == selected
                }
            val entry =
                remember(
                    state.browse.data,
                    state.matches,
                    state.connected.data,
                    state.customConnectors.data,
                    connectedOnly,
                    filter,
                    selected,
                ) {
                    when (selected) {
                        is ConnectorTarget.Builtin -> {
                            val catalog = state.builtinCatalogEntry(selected, filter)
                            val connected = state.visibleConnected?.get(selected)?.entry
                            if (connectedOnly && connected != null) {
                                catalog?.withOverviewIcon(connected) ?: connected
                            } else catalog ?: connected
                        }
                        is ConnectorTarget.Custom ->
                            state.userCustomByTarget?.get(selected)?.toConnectorEntry()
                                ?: state.visibleConnected?.get(selected)?.entry
                    }
                }
            var permissionsOpen by key(selected.wireKey) { rememberSavedBoolean() }
            val supportsPermissions = selected is ConnectorTarget.Builtin
            val current = matchingState ?: ConnectorUiState()
            val now =
                if (supportsPermissions && permissionsOpen) {
                    rememberConnectorPermissionTime(current.permissionGrants.data)
                } else null
            val canApply = now?.let(current::permissionSavePlan) != null
            val guardedBack = canApply || current.permissionSave == ConnectorPermissionSave.Saving
            val permissionsFocus = remember { FocusRequester() }
            val moreFocus = remember { FocusRequester() }
            val detailScroll = rememberScrollState()
            var restorePermissionsFocus by remember { mutableStateOf(false) }
            var restoreMoreFocusFromEdit by remember { mutableStateOf(false) }
            fun closePermissions() {
                model?.hidePermissions(selected)
                permissionsOpen = false
                restorePermissionsFocus = true
            }
            val editEditor =
                if (selected is ConnectorTarget.Custom) {
                    current.customEditor?.takeIf { it.session.editingId == selected.id }
                } else null
            val showingCustomEditor = editEditor != null
            val guardedEditorBack = editEditor?.let { it.saving || it.session.isDirty } == true
            fun openCustomEdit() {
                if (
                    selected is ConnectorTarget.Custom && model?.openCustomEdit(selected.id) == true
                ) {
                    restoreMoreFocusFromEdit = true
                }
            }
            fun closeCustomEdit() {
                model?.closeCustomEditor()
            }
            val permissionsActive =
                rememberDestinationActivated(
                    model,
                    selected,
                    enabled = supportsPermissions && permissionsOpen,
                )
            if (
                interactive &&
                    supportsPermissions &&
                    permissionsActive &&
                    permissionsOpen &&
                    model != null &&
                    matchingState != null
            ) {
                DisposableEffect(model, selected) {
                    model.showPermissions()
                    onDispose { model.hidePermissions(selected, discardDraft = false) }
                }
            }
            val detailResolved =
                matchingState?.detail?.data != null || matchingState?.detail?.failure != null
            val showsEntry =
                supportsPermissions && matchingState?.detail?.data?.hasPermissions == true
            val showsMoreAfterEdit =
                (matchingState?.detail?.data?.customDefinition
                        ?: (selected as? ConnectorTarget.Custom)?.let {
                            state.userCustomByTarget?.get(it)
                        })
                    ?.let { (it.canEdit && !it.integrationManaged) || it.access?.owner == true } ==
                    true && matchingState?.detail?.failure != ConnectorReadFailure.Unavailable
            LaunchedWhenInteractive(
                model,
                selected,
                permissionsOpen,
                matchingState?.permissionSave,
            ) {
                if (
                    (!supportsPermissions || !permissionsOpen) &&
                        matchingState != null &&
                        matchingState.permissionSave != ConnectorPermissionSave.Saving
                ) {
                    model?.hidePermissions(selected)
                }
            }
            LaunchedWhenInteractive(
                permissionsOpen,
                showsEntry,
                detailResolved,
                restorePermissionsFocus,
            ) {
                if (!permissionsOpen && restorePermissionsFocus && detailResolved) {
                    if (showsEntry) {
                        withFrameNanos {}
                        permissionsFocus.restoreFocusIfKeyboard(inputMode)
                    }
                    restorePermissionsFocus = false
                }
            }
            LaunchedWhenInteractive(
                showingCustomEditor,
                showsMoreAfterEdit,
                detailResolved,
                restoreMoreFocusFromEdit,
            ) {
                if (!showingCustomEditor && restoreMoreFocusFromEdit && detailResolved) {
                    if (showsMoreAfterEdit) {
                        withFrameNanos {}
                        moreFocus.restoreFocusIfKeyboard(inputMode)
                    }
                    restoreMoreFocusFromEdit = false
                }
            }
            val showingPermissions = supportsPermissions && permissionsOpen
            val backStack =
                when {
                    showingPermissions ->
                        listOf(ConnectorDetailSubpage.Details, ConnectorDetailSubpage.Permissions)
                    showingCustomEditor ->
                        listOf(ConnectorDetailSubpage.Details, ConnectorDetailSubpage.EditCustom)
                    else -> listOf(ConnectorDetailSubpage.Details)
                }
            val navBack: (() -> Unit)? =
                when {
                    showingPermissions && !guardedBack -> ::closePermissions
                    showingCustomEditor && !guardedEditorBack -> ::closeCustomEdit
                    else -> null
                }
            OkouNavDisplay(
                backStack = backStack,
                modifier = modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                onBack = navBack,
            ) { page ->
                when (page) {
                    ConnectorDetailSubpage.Permissions -> {
                        // Discard clears the draft before the slide ends. Access loss still wins.
                        val showLive = showingPermissions || !current.canEditPermissions
                        val displayedTime = retainLivePageContent(showingPermissions, now)
                        ConnectorPermissionsScreen(
                            model,
                            retainLivePageContent(showLive, current),
                            actionsEnabled,
                            now = checkNotNull(displayedTime),
                            canApply = retainLivePageContent(showLive, canApply),
                            onClose = ::closePermissions,
                            pendingExit = pendingPermissionExit,
                            onDismissPendingExit = dismissPermissionExit,
                        )
                    }
                    ConnectorDetailSubpage.EditCustom -> {
                        val displayedEditor = retainLivePageContent(showingCustomEditor, editEditor)
                        if (model != null && displayedEditor != null) {
                            CustomConnectorEditorScreen(
                                model = model,
                                editorState = displayedEditor,
                                wide = wide,
                                actionsEnabled = actionsEnabled,
                                onClose = ::closeCustomEdit,
                                webOrigin = webOrigin,
                                pendingExit = pendingEditorExit,
                                onDismissPendingExit = dismissEditorExit,
                                handleCleanCreateBack = false,
                                onPickIcon = onPickCustomIcon,
                                normalizeIcon = normalizeCustomIcon,
                            )
                        }
                    }
                    ConnectorDetailSubpage.Details -> {
                        ConnectorDetails(
                            model,
                            current,
                            entry ?: current.selectedPreview,
                            wide,
                            detailAnnouncements,
                            actionsEnabled = actionsEnabled,
                            scroll = detailScroll,
                            permissionsFocus = permissionsFocus,
                            moreFocus = moreFocus,
                            onOpenPermissions = { permissionsOpen = true },
                            onEditCustom = ::openCustomEdit,
                            onBack = onBack,
                            onCustomDeleted = onDeleted,
                        )
                    }
                }
            }
        }
    } else if (createEditor != null && model != null) {
        CustomConnectorEditorScreen(
            model = model,
            editorState = createEditor,
            wide = wide,
            actionsEnabled = actionsEnabled,
            onClose = {
                onBack()
                model.closeCustomEditor()
            },
            modifier = modifier,
            webOrigin = webOrigin,
            pendingExit = pendingEditorExit,
            onDismissPendingExit = dismissEditorExit,
            handleCleanCreateBack = handleCleanCreateBack,
            onPickIcon = onPickCustomIcon,
            normalizeIcon = normalizeCustomIcon,
        )
    } else if (wide) {
        WorkspaceDetailEmptyPlaceholder(R.string.connector_choose, modifier)
    }
}

@Composable
private fun ConnectorCatalogHeaderRow(
    @StringRes heading: Int,
    canCreate: Boolean,
    unavailable: Boolean,
    focusRequester: FocusRequester,
    onCreate: () -> Unit,
) {
    val newDescription = stringResource(R.string.connector_custom_create_title)
    Row(
        // The text button's own padding leaves the label 12dp inside it, on the page's 16dp edge.
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OkouSectionHeader(stringResource(heading), Modifier.weight(1f), inset = 0.dp)
        OkouActionButton(
            label = stringResource(R.string.connector_custom_new),
            onClick = onCreate,
            modifier =
                Modifier.focusRequester(focusRequester)
                    .semantics { contentDescription = newDescription }
                    .testTag("connector-new-custom"),
            enabled = canCreate && !unavailable,
            treatment = OkouActionTreatment.Text,
            leadingIcon = {
                Icon(
                    painterResource(UiR.drawable.okou_ic_add),
                    null,
                    Modifier.size(OkouButtonDefaults.IconSize),
                )
            },
        )
    }
}

@Composable
fun rememberConnectorCatalog(
    state: ConnectorUiState,
    scope: ConnectorDirectoryScope,
    filter: ConnectorBrowseFilter?,
    query: String,
    hasPendingInput: Boolean,
    includePartial: Boolean,
): ConnectorCatalog {
    val probeStart = android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")!!.toLong()
    val probeCpu = android.os.Debug.threadCpuTimeNanos()
    // Read progress can change the feedback without changing any of the rows.
    val current =
        state.catalogWithSections(scope, filter, includePartial) { filtered ->
            remember(
                scope,
                filter,
                query,
                state.browse.data,
                filtered?.data,
                // Map equality ignores the source order used to break ties between equal names.
                state.connected.data?.entries?.toList(),
                state.accountDirectory.denied,
                state.awaitingOverview,
                state.customConnectors.data,
            ) {
                state.connectorDirectorySections(scope, filter?.category, filtered, query)
            }
        }
    val probeCost = android.os.Debug.threadCpuTimeNanos() - probeCpu
    val probeBytes =
        android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")!!.toLong() - probeStart
    android.os.Trace.beginSection("dir-cost:$probeCost:$probeBytes")
    android.os.Trace.endSection()
    val displayed =
        key(scope, filter, query, includePartial) {
            retainSearchResultsWhileComposing(current, hasPendingInput)
        }
    if (current == displayed) return current
    return remember(displayed, current) {
        // A late first hit is still deferred. The held preview cannot establish a zero or total.
        current.copy(
            matches = current.sections?.retainVisible(displayed.sections),
            pending = current.pending || (current.settled && !displayed.settled),
        )
    }
}

private fun ConnectorCatalogSections.retainVisible(
    displayed: ConnectorCatalogSections?,
): ConnectorCatalogSections? {
    if (displayed == null) return null
    // A service may move between Connected and Discover when its last account disappears.
    val previous = displayed.connected + displayed.custom + displayed.discover
    val visibleConnected = previous.visibleSearchRows(connected) { it.target }
    return copy(
        connected = visibleConnected,
        custom = previous.visibleSearchRows(custom) { it.target },
        discover = previous.visibleSearchRows(discover) { it.target },
        discoverHeading =
            discoverHeading.takeUnless {
                it == R.string.connector_discover && visibleConnected.isEmpty()
            },
    )
}

@Composable
fun ConnectorCatalogBody(
    scope: ConnectorDirectoryScope,
    category: String?,
    query: String,
    directory: ConnectorUiState,
    hasPendingInput: Boolean,
    filter: ConnectorBrowseFilter?,
    position: LazyListState,
    announcements: PaneReadAnnouncements,
    selected: ConnectorTarget?,
    returnFocus: DirectoryReturnFocus,
    fallbackFocus: FocusRequester,
    rowStillPresent: (ConnectorTarget) -> Boolean,
    waitingForWorkspace: Boolean,
    onClearQuery: () -> Unit,
    setScope: (ConnectorDirectoryScope) -> Unit,
    setCategory: (String?) -> Unit,
    open: (ConnectorEntry) -> Unit,
    filterFocus: FocusRequester,
    modifier: Modifier = Modifier,
    canCreateCustom: Boolean = false,
    onCreateCustom: (() -> Unit)? = null,
    restoreCreateCustomFocus: Boolean = false,
    onCreateCustomFocusRestored: () -> Unit = {},
    measured: ConnectorCatalog? = null,
) {
    val resumed = rememberDestinationResumed()
    SideEffect {
        if (resumed) {
            announcements.retain(
                listOfNotNull(
                    directory.browse.failureRound,
                    directory.connected.failureRound,
                    directory.customConnectors.failureRound,
                    directory.matches?.entries?.failureRound,
                ),
            )
        }
    }
    val restoreRow = returnFocus.pending?.rowKey
    val catalog =
        measured ?: rememberConnectorCatalog(
            directory,
            scope,
            filter,
            query,
            hasPendingInput,
            includePartial = false,
        )
    val sections = catalog.sections
    val connectedOnly = scope == ConnectorDirectoryScope.Connected
    val customOnly = scope == ConnectorDirectoryScope.Custom
    val recommended = scope == ConnectorDirectoryScope.All && filter == null
    val connected = directory.connected.data.takeUnless { directory.awaitingOverview }
    val customData = directory.customConnectors.data
    val needsCustom = directory.needsCustomConnectors(scope, category)
    val filtered = directory.directoryMatchesRead(scope, filter)
    val catalogRead = filtered ?: directory.browse
    val serviceEntries = catalogRead.data?.entries
    val failure = catalog.failure

    val startedAt =
        when {
            sections != null ||
                (failure != null &&
                    catalogRead.startedAt == null &&
                    directory.connected.startedAt == null &&
                    directory.customConnectors.startedAt == null) -> null
            customOnly ->
                listOfNotNull(
                        directory.customConnectors.startedAt.takeIf { customData == null },
                        directory.connected.startedAt.takeIf { connected == null },
                    )
                    .minByOrNull { it.elapsedNow() }
            connectedOnly ->
                when {
                    connected == null && filtered != null && serviceEntries == null ->
                        listOfNotNull(directory.connected.startedAt, filtered.startedAt)
                            .takeIf { it.size == 2 }
                            ?.minByOrNull { it.elapsedNow() }
                    connected != null && needsCustom && customData == null ->
                        directory.customConnectors.startedAt
                    connected != null -> filtered?.startedAt
                    else -> directory.connected.startedAt
                }
            else ->
                listOfNotNull(
                        catalogRead.startedAt.takeIf { serviceEntries == null },
                        directory.connected.startedAt.takeIf { connected == null },
                        directory.customConnectors.startedAt.takeIf {
                            needsCustom && customData == null
                        },
                    )
                    .minByOrNull { it.elapsedNow() }
        }
    val showSkeleton =
        sections == null &&
            (failure == null || startedAt != null) &&
            key(scope, filter) {
                val readScope: Any? =
                    if (
                        startedAt != null &&
                            (connectedOnly && (filtered != null || needsCustom) ||
                                customOnly ||
                                !connectedOnly)
                    )
                        Unit
                    else startedAt
                rememberContentPresentationSkeleton(
                    startedAt,
                    preparing = waitingForWorkspace,
                    readScope = readScope,
                )
            }
    val notices =
        when {
            sections == null -> emptyList()
            customOnly ->
                listOfNotNull(
                    directory.customConnectors.notice(),
                    directory.connected.notice(),
                )
            connectedOnly ->
                listOfNotNull(
                    directory.connected.notice(),
                    filtered?.notice(),
                    directory.customConnectors.notice().takeIf { needsCustom },
                )
            catalogRead.failure == ConnectorReadFailure.Unavailable &&
                directory.connected.failure == ConnectorReadFailure.Unavailable &&
                (category != null ||
                    directory.customConnectors.failure == ConnectorReadFailure.Unavailable) ->
                emptyList()
            else ->
                listOfNotNull(
                    directory.connected.notice(),
                    catalogRead.notice(),
                    directory.customConnectors.notice().takeIf { needsCustom },
                )
        }
    val restoreFocus = remember { FocusRequester() }
    val createCustomFocus = remember { FocusRequester() }
    val createAction = onCreateCustom.takeUnless {
        sections != null && sections.isEmpty && query.isNotEmpty()
    }
    val showCatalogHeader = createAction != null
    val leadingHeading =
        when {
            sections != null && !sections.isEmpty ->
                when {
                    sections.connected.isNotEmpty() -> R.string.connector_connected
                    sections.custom.isNotEmpty() -> R.string.connector_custom
                    sections.discoverHeading != null -> sections.discoverHeading
                    customOnly -> R.string.connector_custom
                    else -> R.string.connector_title
                }
            connectedOnly -> R.string.connector_connected
            customOnly -> R.string.connector_custom
            recommended -> R.string.connector_recommended
            else -> R.string.connector_title
        }
    val createUnavailable =
        when {
            directory.customConnectors.failure == ConnectorReadFailure.Unavailable -> true
            // An account lookup can affect a match without blocking custom connector creation.
            customOnly ->
                customData == null &&
                    directory.connected.failure == ConnectorReadFailure.Unavailable
            else -> failure == ConnectorReadFailure.Unavailable
        }
    val inputMode = LocalInputModeManager.current
    LaunchedWhenInteractive(
        restoreCreateCustomFocus,
        showCatalogHeader,
        canCreateCustom,
        createUnavailable,
    ) {
        if (!restoreCreateCustomFocus) return@LaunchedWhenInteractive
        if (showCatalogHeader && canCreateCustom && !createUnavailable) {
            if (inputMode.inputMode == InputMode.Keyboard) {
                position.scrollToItem(0)
                withFrameNanos {}
            }
            createCustomFocus.restoreFocusIfKeyboard(inputMode)
        } else {
            fallbackFocus.restoreFocusIfKeyboard(inputMode)
        }
        onCreateCustomFocusRestored()
    }
    val headerRow: (@Composable () -> Unit)? = createAction?.let { create ->
        {
            ConnectorCatalogHeaderRow(
                heading = leadingHeading,
                canCreate = canCreateCustom,
                unavailable = createUnavailable,
                focusRequester = createCustomFocus,
                onCreate = create,
            )
        }
    }
    val returnRequest = returnFocus.pending
    val returnRow = restoreRow?.let { key ->
        connectorReturnRowPosition(sections, key, showCatalogHeader)
    }
    val canChooseAlternative =
        returnRequest != null && returnRow == null && sections != null && !sections.isEmpty
    Column(
        modifier
            .fillMaxSize()
            .restoreDirectoryFocus(
                returnFocus,
                sections != null || failure != null,
                position,
                restoreFocus,
                fallbackFocus,
                rowEnabled = returnRow != null,
                requestMissingRowAlternative = { request ->
                    canChooseAlternative &&
                        returnFocus.requestNearestVisibleRow(position, request.previousIndex)
                },
                revealRow = returnRow,
                refreshInProgress = catalog.startedAt != null,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) directoryContent@{
        if (sections == null && failure != null && startedAt == null) {
            headerRow?.invoke()
            val viewport =
                if (failure == ConnectorReadFailure.Unavailable) Modifier else Modifier.weight(1f)
            ConnectorReadFailureContent(
                failure,
                R.string.connector_load_failed,
                viewport
                    .fillMaxWidth()
                    .pageBottomInset()
                    .padding(horizontal = 16.dp)
                    .testTag("connector-directory"),
                failureTitle = R.string.connector_load_failed_title,
            )
            return@directoryContent
        }
        val bottomInset = rememberPageBottomInset()
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().then(bottomInset.modifier)) {
            val bottomPadding =
                if (!showCatalogHeader && sections?.isEmpty == true) {
                    workspaceSearchEmptyBottomPadding
                } else {
                    workspaceHubListBottomPadding
                }
            val bodyHeight =
                (maxHeight -
                        bottomPadding -
                        bottomInset.height -
                        if (showCatalogHeader) 48.dp else 0.dp)
                    .coerceAtLeast(0.dp)
            @Composable
            fun rowModifier(target: ConnectorTarget): Modifier {
                val rowKey = target.rowKey
                return Modifier.directoryReturnRowFocus(
                        returnFocus = returnFocus,
                        rowKey = rowKey,
                        returnRowKey = returnRow?.key,
                        requester = restoreFocus,
                        canChooseAlternative = canChooseAlternative,
                        request = returnRequest,
                        rowStillPresent = { rowStillPresent(target) },
                    )
                    .testTag(rowKey)
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("connector-directory"),
                state = position,
                contentPadding = bottomInset.contentPadding(bottom = bottomPadding),
            ) {
                if (headerRow != null) {
                    item(key = CONNECTOR_CATALOG_HEADER) { headerRow() }
                }
                if (sections == null || sections.isEmpty) {
                    item {
                        when {
                            sections == null ->
                                if (showSkeleton) {
                                    ConnectorDirectorySkeleton(
                                        recommended = recommended,
                                        hasCatalogHeader = showCatalogHeader,
                                    )
                                }
                            query.isNotEmpty() ->
                                ConnectorDirectoryEmpty(
                                    R.string.connector_no_match,
                                    bodyHeight,
                                    action = UiR.string.chat_search_clear,
                                    onAction = onClearQuery,
                                )
                            category != null ->
                                ConnectorDirectoryEmpty(
                                    R.string.connector_empty_category,
                                    bodyHeight,
                                    action = R.string.connector_clear_category,
                                ) {
                                    setCategory(null)
                                    filterFocus.restoreFocusIfKeyboard(inputMode)
                                }
                            customOnly ->
                                ConnectorDirectoryEmpty(
                                    R.string.connector_empty_custom,
                                    bodyHeight,
                                    action = R.string.connector_discover_action,
                                ) {
                                    setScope(ConnectorDirectoryScope.All)
                                    filterFocus.restoreFocusIfKeyboard(inputMode)
                                }
                            connectedOnly ->
                                ConnectorDirectoryEmpty(
                                    R.string.connector_empty_connected,
                                    bodyHeight,
                                    action = R.string.connector_discover_action,
                                ) {
                                    setScope(ConnectorDirectoryScope.All)
                                    filterFocus.restoreFocusIfKeyboard(inputMode)
                                }
                            else ->
                                ConnectorDirectoryEmpty(
                                    R.string.connector_no_recommendations,
                                    bodyHeight,
                                )
                        }
                    }
                } else {
                    if (sections.connected.isNotEmpty()) {
                        if (!showCatalogHeader) {
                            item(key = "section-connected") {
                                ConnectorCatalogSectionHeader(
                                    stringResource(R.string.connector_connected),
                                    topPadding = OkouSpace.sm,
                                )
                            }
                        }
                        itemsIndexed(
                            sections.connected,
                            key = { _, it -> it.target.rowKey },
                        ) { index, entry ->
                            ConnectorDirectoryRow(
                                entry,
                                directory.directoryAccounts(entry.target),
                                showDescription = false,
                                selected == entry.target,
                                rowModifier(entry.target),
                                segmented = SegmentedRowPosition(index, sections.connected.size),
                                topOffset = 0.dp,
                            ) {
                                open(entry)
                            }
                        }
                    }
                    if (sections.custom.isNotEmpty()) {
                        if (!showCatalogHeader || sections.connected.isNotEmpty()) {
                            item(key = "section-custom") {
                                ConnectorCatalogSectionHeader(
                                    stringResource(R.string.connector_custom),
                                    topPadding =
                                        if (sections.connected.isEmpty()) OkouSpace.sm
                                        else OkouSpace.xl,
                                )
                            }
                        }
                        itemsIndexed(
                            sections.custom,
                            key = { _, it -> it.target.rowKey },
                        ) { index, entry ->
                            ConnectorDirectoryRow(
                                entry,
                                directory.directoryAccounts(entry.target),
                                showDescription = true,
                                selected == entry.target,
                                rowModifier(entry.target),
                                segmented = SegmentedRowPosition(index, sections.custom.size),
                                topOffset = 0.dp,
                            ) {
                                open(entry)
                            }
                        }
                    }
                    if (sections.discover.isNotEmpty()) {
                        val showDiscoverHeading =
                            sections.discoverHeading != null &&
                                (!showCatalogHeader ||
                                    sections.connected.isNotEmpty() ||
                                    sections.custom.isNotEmpty())
                        if (showDiscoverHeading) {
                            item(key = "section-discover") {
                                ConnectorCatalogSectionHeader(
                                    stringResource(checkNotNull(sections.discoverHeading)),
                                    topPadding =
                                        if (
                                            sections.connected.isEmpty() &&
                                                sections.custom.isEmpty()
                                        )
                                            OkouSpace.sm
                                        else OkouSpace.xl,
                                )
                            }
                        }
                        itemsIndexed(
                            sections.discover,
                            key = { _, it -> it.target.rowKey },
                        ) { index, entry ->
                            ConnectorDirectoryRow(
                                entry,
                                directory.directoryAccounts(entry.target),
                                showDescription = true,
                                selected == entry.target,
                                rowModifier(entry.target),
                                segmented = SegmentedRowPosition(index, sections.discover.size),
                                topOffset =
                                    if (sections.discoverHeading == null && !showCatalogHeader) {
                                        8.dp
                                    } else 0.dp,
                            ) {
                                open(entry)
                            }
                        }
                    }
                }
            }
            key(scope, filter, query) {
                ConnectorReadFeedbackHost(
                    notices,
                    announcements,
                    Modifier.align(Alignment.BottomCenter).pageBottomInset().padding(bottom = 8.dp),
                )
            }
        }
    }
}

// The saved stream covers built-in accounts only. Custom membership needs the overview.
private val ConnectorUiState.awaitingOverview: Boolean
    get() = !accountDirectory.complete && connected.failure == null

private fun ConnectorEntry.withOverviewIcon(overview: ConnectorEntry?): ConnectorEntry =
    if (overview?.icon == null) this else copy(icon = overview.icon)

// Categories contain only built-in services. Custom accounts cannot change a category result.
private fun ConnectorUiState.needsCustomConnectors(
    scope: ConnectorDirectoryScope,
    category: String?,
): Boolean =
    category == null &&
        (scope != ConnectorDirectoryScope.Connected ||
            connected.data?.keys?.any { it is ConnectorTarget.Custom } == true)

private fun ConnectorUiState.directoryMatchesRead(
    scope: ConnectorDirectoryScope,
    filter: ConnectorBrowseFilter?,
): ConnectorRead<ConnectorBrowse>? {
    if (filter == null || scope == ConnectorDirectoryScope.Custom) return null
    if (
        scope == ConnectorDirectoryScope.Connected &&
            connected.data?.keys?.none { it is ConnectorTarget.Builtin } == true
    )
        return null
    return matches?.takeIf { it.filter == filter }?.entries ?: ConnectorRead()
}

fun ConnectorUiState.connectorCatalog(
    scope: ConnectorDirectoryScope,
    filter: ConnectorBrowseFilter?,
    query: String,
    includePartial: Boolean = false,
): ConnectorCatalog =
    catalogWithSections(scope, filter, includePartial) { filtered ->
        connectorDirectorySections(scope, filter?.category, filtered, query)
    }

private inline fun ConnectorUiState.catalogWithSections(
    scope: ConnectorDirectoryScope,
    filter: ConnectorBrowseFilter?,
    includePartial: Boolean,
    sections: (ConnectorRead<ConnectorBrowse>?) -> ConnectorCatalogSections?,
): ConnectorCatalog {
    val category = filter?.category
    val filtered = directoryMatchesRead(scope, filter)
    val needsOverview =
        scope != ConnectorDirectoryScope.Custom ||
            customConnectors.data?.any { !it.integrationManaged } == true
    val reads =
        buildList<ConnectorRead<*>> {
            if (needsOverview) add(connected)
            if (needsCustomConnectors(scope, category)) add(customConnectors)
            if (filtered != null) add(filtered)
            else if (scope == ConnectorDirectoryScope.All) add(browse)
        }
    val pending = reads.any { it.data == null && it.failure == null }
    // Pending custom definitions cannot change resolved built-ins. Only All needs discovery.
    val builtinsReady =
        filter == null &&
            connected.data != null &&
            (scope == ConnectorDirectoryScope.Connected ||
                (scope == ConnectorDirectoryScope.All && browse.data != null))
    return ConnectorCatalog(
        matches = if (pending && !includePartial && !builtinsReady) null else sections(filtered),
        hasAllData = reads.all { it.data != null } && (!needsOverview || accountDirectory.complete),
        pending = pending || (needsOverview && awaitingOverview),
        failure = reads.mapNotNull { it.failure }.maxOrNull(),
        startedAt = reads.mapNotNull { it.startedAt }.maxByOrNull { it.elapsedNow() },
    )
}

private fun ConnectorUiState.connectorDirectorySections(
    scope: ConnectorDirectoryScope,
    category: String?,
    filtered: ConnectorRead<ConnectorBrowse>?,
    query: String,
): ConnectorCatalogSections? {
    android.os.Trace.beginSection("dir-build")
    android.os.Trace.endSection()
    if (scope == ConnectorDirectoryScope.Custom) {
        val customList = userCustomConnectors ?: return null
        if (customList.isNotEmpty() && awaitingOverview) return null
        val rows =
            customList
                .map(CustomConnectorDefinition::toConnectorEntry)
                .filter { matchesConnectedConnector(it, query) }
                .sortedByName()
        return ConnectorCatalogSections(
            connected = emptyList(),
            custom = emptyList(),
            discover = rows,
            discoverHeading = null,
        )
    }

    val connectedOnly = scope == ConnectorDirectoryScope.Connected
    val recommended = scope == ConnectorDirectoryScope.All && filtered == null
    val catalogRead = filtered ?: browse
    val serviceEntries = catalogRead.data?.entries
    if (connectedOnly && (connected.data == null || (filtered != null && serviceEntries == null)))
        return null
    val bySlug = serviceEntries.orEmpty().associateBy { it.slug }
    val custom = if (category == null) userCustomByTarget else null
    val serverKeywordMatch = !connectedOnly && filtered != null && category == null
    // Discovery matches services. A saved account can match locally using the full catalog's
    // branding.
    val catalog = if (serverKeywordMatch) browse.data?.entries?.associateBy { it.slug } else null
    val connectedRows =
        connected.data
            .orEmpty()
            .mapNotNull { (target, service) ->
                val entry =
                    when (target) {
                        is ConnectorTarget.Builtin ->
                            bySlug[target.slug]?.withOverviewIcon(service.entry)
                                ?: if (category != null || connectedOnly && filtered != null) null
                                else service.entry ?: catalog?.get(target.slug)
                        is ConnectorTarget.Custom -> custom?.get(target)?.toConnectorEntry()
                    } ?: return@mapNotNull null
                val matched =
                    (serverKeywordMatch &&
                        target is ConnectorTarget.Builtin &&
                        target.slug in bySlug) || matchesConnectedConnector(entry, query)
                entry.takeIf { matched }
            }
            .sortedByName()
    if (connectedOnly)
        return ConnectorCatalogSections(connected = connectedRows, discover = emptyList())
    val connectedTargets = connectedRows.mapTo(mutableSetOf()) { it.target }
    val unconnectedCustom =
        if (custom == null || awaitingOverview) emptyList()
        else
            custom
                .mapNotNull { (target, definition) ->
                    if (target in connectedTargets) return@mapNotNull null
                    definition.toConnectorEntry().takeIf { query.isBlank() || it.matches(query) }
                }
                .sortedByName()
    val customRows = if (recommended) unconnectedCustom else emptyList()
    val discoverRows =
        when {
            recommended ->
                serviceEntries
                    ?.let(::recommendedConnectors)
                    ?.filterNot { it.target in connectedTargets }
                    .orEmpty()
            category == null ->
                unconnectedCustom +
                    serviceEntries.orEmpty().filter { it.target !in connectedTargets }
            else ->
                serviceEntries.orEmpty().filter {
                    it.target !in connectedTargets && (query.isEmpty() || it.matches(query))
                }
        }
    val discoverHeading =
        when {
            recommended -> R.string.connector_recommended
            connectedRows.isNotEmpty() -> R.string.connector_discover
            else -> null
        }
    return ConnectorCatalogSections(
        connected = connectedRows,
        custom = customRows,
        discover = discoverRows,
        discoverHeading = discoverHeading,
    )
}

private fun ConnectorUiState.matchesConnectedConnector(
    entry: ConnectorEntry,
    query: String,
): Boolean =
    query.isEmpty() || entry.matches(query) || accountsFor(entry.target).any { it.matches(query) }

// Normalize once per match. Equal names keep their source order.
private fun List<ConnectorEntry>.sortedByName(): List<ConnectorEntry> =
    if (size < 2) this
    else map { it.name.lowercase(Locale.ROOT) to it }.sortedBy { it.first }.map { it.second }

@Composable
fun rememberBaselineCatalog(
    state: ConnectorUiState,
    scope: ConnectorDirectoryScope,
    filter: ConnectorBrowseFilter?,
    query: String,
    hasPendingInput: Boolean,
    includePartial: Boolean,
): ConnectorCatalog {
    val probeStart = android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")!!.toLong()
    val probeCpu = android.os.Debug.threadCpuTimeNanos()
    val current =
        remember(
            scope,
            filter,
            query,
            includePartial,
            state.browse,
            state.accountDirectory,
            state.customConnectors,
            state.matches,
        ) {
            state.baselineConnectorCatalog(scope, filter, query, includePartial)
        }
    val probeCost = android.os.Debug.threadCpuTimeNanos() - probeCpu
    val probeBytes = android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")!!.toLong() - probeStart
    android.os.Trace.beginSection("dir-cost:$probeCost:$probeBytes")
    android.os.Trace.endSection()
    val displayed =
        key(scope, filter, query, includePartial) {
            retainSearchResultsWhileComposing(current, hasPendingInput)
        }
    if (current === displayed) return current
    return remember(displayed, current) {
        // A late first hit is still deferred. The held preview cannot establish a zero or total.
        current.copy(
            matches = current.sections?.retainVisible(displayed.sections),
            pending = current.pending || (current.settled && !displayed.settled),
        )
    }
}

fun ConnectorUiState.baselineConnectorCatalog(
    scope: ConnectorDirectoryScope,
    filter: ConnectorBrowseFilter?,
    query: String,
    includePartial: Boolean = false,
): ConnectorCatalog {
    val category = filter?.category
    val customList = userCustomConnectors
    val filtered = directoryMatchesRead(scope, filter)
    val needsOverview = scope != ConnectorDirectoryScope.Custom || !customList.isNullOrEmpty()
    val reads =
        buildList<ConnectorRead<*>> {
            if (needsOverview) add(connected)
            if (needsCustomConnectors(scope, category)) add(customConnectors)
            if (filtered != null) add(filtered)
            else if (scope == ConnectorDirectoryScope.All) add(browse)
        }
    val pending = reads.any { it.data == null && it.failure == null }
    // Pending custom definitions cannot change resolved built-ins. Only All needs discovery.
    val builtinsReady =
        filter == null &&
            connected.data != null &&
            (scope == ConnectorDirectoryScope.Connected ||
                (scope == ConnectorDirectoryScope.All && browse.data != null))
    return ConnectorCatalog(
        matches =
            if (pending && !includePartial && !builtinsReady) null
            else baselineDirectorySections(this, scope, category, filtered, query, customList),
        hasAllData = reads.all { it.data != null } && (!needsOverview || accountDirectory.complete),
        pending = pending || (needsOverview && awaitingOverview),
        failure = reads.mapNotNull { it.failure }.maxOrNull(),
        startedAt = reads.mapNotNull { it.startedAt }.maxByOrNull { it.elapsedNow() },
    )
}

private fun baselineDirectorySections(
    state: ConnectorUiState,
    scope: ConnectorDirectoryScope,
    category: String?,
    filtered: ConnectorRead<ConnectorBrowse>?,
    query: String,
    customList: List<CustomConnectorDefinition>?,
): ConnectorCatalogSections? {
    android.os.Trace.beginSection("dir-build")
    android.os.Trace.endSection()
    val connected = state.connected.data
    if (scope == ConnectorDirectoryScope.Custom) {
        if (customList == null || (customList.isNotEmpty() && state.awaitingOverview)) return null
        val rows =
            customList
                .map(CustomConnectorDefinition::toConnectorEntry)
                .filter { baselineMatchesConnectedConnector(state, it.target, it, query) }
                .sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
        return ConnectorCatalogSections(
            connected = emptyList(),
            custom = emptyList(),
            discover = rows,
            discoverHeading = null,
        )
    }

    val connectedOnly = scope == ConnectorDirectoryScope.Connected
    val recommended = scope == ConnectorDirectoryScope.All && filtered == null
    val catalogRead = filtered ?: state.browse
    val serviceEntries = catalogRead.data?.entries
    if (connectedOnly && (connected == null || (filtered != null && serviceEntries == null)))
        return null
    val bySlug = serviceEntries.orEmpty().associateBy { it.slug }
    val serverKeywordMatch = !connectedOnly && filtered != null && category == null
    // Discovery matches services. A saved account can match locally using the full catalog's
    // branding.
    val catalog =
        if (serverKeywordMatch) state.browse.data?.entries?.associateBy { it.slug } else null
    val connectedRows =
        state.visibleConnected
            .orEmpty()
            .mapNotNull { (target, service) ->
                val entry =
                    when (target) {
                        is ConnectorTarget.Builtin ->
                            bySlug[target.slug]?.withOverviewIcon(service.entry)
                                ?: if (category != null || connectedOnly && filtered != null) null
                                else service.entry ?: catalog?.get(target.slug)
                        is ConnectorTarget.Custom -> if (category != null) null else service.entry
                    } ?: return@mapNotNull null
                val matched =
                    (serverKeywordMatch &&
                        target is ConnectorTarget.Builtin &&
                        target.slug in bySlug) ||
                        baselineMatchesConnectedConnector(state, target, entry, query)
                entry.takeIf { matched }
            }
            .sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
    if (connectedOnly)
        return ConnectorCatalogSections(connected = connectedRows, discover = emptyList())
    val connectedTargets = connectedRows.mapTo(mutableSetOf()) { it.target }
    val unconnectedCustom =
        if (category != null || state.awaitingOverview) emptyList()
        else
            customList
                .orEmpty()
                .map(CustomConnectorDefinition::toConnectorEntry)
                .filter {
                    it.target !in connectedTargets && (query.isBlank() || it.matches(query))
                }
                .sortedWith(compareBy { it.name.lowercase(Locale.ROOT) })
    val customRows = if (recommended) unconnectedCustom else emptyList()
    val discoverRows =
        when {
            recommended ->
                serviceEntries
                    ?.let(::recommendedConnectors)
                    ?.filterNot { it.target in connectedTargets }
                    .orEmpty()
            category == null ->
                unconnectedCustom +
                    serviceEntries.orEmpty().filter { it.target !in connectedTargets }
            else ->
                serviceEntries.orEmpty().filter {
                    it.matches(query) && it.target !in connectedTargets
                }
        }
    val discoverHeading =
        when {
            recommended -> R.string.connector_recommended
            connectedRows.isNotEmpty() -> R.string.connector_discover
            else -> null
        }
    return ConnectorCatalogSections(
        connected = connectedRows,
        custom = customRows,
        discover = discoverRows,
        discoverHeading = discoverHeading,
    )
}

private fun baselineMatchesConnectedConnector(
    state: ConnectorUiState,
    target: ConnectorTarget,
    entry: ConnectorEntry,
    query: String,
): Boolean = entry.matches(query) || state.accountsFor(target).any { it.matches(query) }

@Composable
fun ConnectorFilterButton(
    scope: ConnectorDirectoryScope,
    category: String?,
    categories: Set<String>,
    setScope: (ConnectorDirectoryScope) -> Unit,
    setCategory: (String?) -> Unit,
    onMenuOpened: () -> Unit,
    focusRequester: FocusRequester = remember { FocusRequester() },
    enabled: Boolean = true,
) {
    val allLabel = stringResource(UiR.string.chat_search_all)
    val connectedOnlyLabel = stringResource(R.string.connector_connected_only)
    val customLabel = stringResource(R.string.connector_custom)
    val categoryLabel = category?.let { connectorCategory(it) }
    val filterStateLabel =
        when {
            scope == ConnectorDirectoryScope.Connected && categoryLabel != null ->
                stringResource(UiR.string.okou_metadata, connectedOnlyLabel, categoryLabel)
            scope == ConnectorDirectoryScope.Connected -> connectedOnlyLabel
            scope == ConnectorDirectoryScope.Custom -> customLabel
            categoryLabel != null -> categoryLabel
            else -> allLabel
        }
    WorkspaceToolFilterButton(
        active = scope != ConnectorDirectoryScope.All || category != null,
        stateDescription = filterStateLabel,
        contentDescription = R.string.connector_filter,
        testTag = "connector_filter",
        onMenuOpened = onMenuOpened,
        focusRequester = focusRequester,
        enabled = enabled,
        separatorBefore = 3,
    ) { close ->
        val entries = categories.map { it to connectorCategory(it) }.sortedBy { it.second }
        listOf(
            WorkspaceMenuItem(allLabel, selected = scope == ConnectorDirectoryScope.All) {
                setScope(ConnectorDirectoryScope.All)
                close()
            },
            WorkspaceMenuItem(
                connectedOnlyLabel,
                selected = scope == ConnectorDirectoryScope.Connected,
            ) {
                setScope(ConnectorDirectoryScope.Connected)
                close()
            },
            WorkspaceMenuItem(customLabel, selected = scope == ConnectorDirectoryScope.Custom) {
                setScope(ConnectorDirectoryScope.Custom)
                close()
            },
            WorkspaceMenuItem(
                stringResource(R.string.connector_any_category),
                selected = category == null,
            ) {
                setCategory(null)
                close()
            },
        ) +
            entries.map { (value, title) ->
                WorkspaceMenuItem(title, selected = category == value) {
                    setCategory(value)
                    close()
                }
            }
    }
}

/** A chevron opens details. A plus also indicates that another account can be added. */
@Composable
fun ConnectorDirectoryRow(
    entry: ConnectorEntry,
    accounts: List<ConnectorSavedAccount>?,
    showDescription: Boolean,
    selected: Boolean,
    modifier: Modifier,
    enabled: Boolean = true,
    segmented: SegmentedRowPosition? = null,
    topOffset: Dp = 0.dp,
    open: () -> Unit,
) {
    val showAdd = accounts != null && accounts.isEmpty()
    val supportingText =
        when {
            entry.isCustom -> customConnectorSubtitle(entry).takeIf { accounts.isNullOrEmpty() }
            (showDescription || accounts.isNullOrEmpty()) && entry.description.isNotBlank() ->
                entry.description
            else -> null
        }
    OkouDirectoryCard(
        title = entry.name,
        selected = selected,
        onClick = open,
        modifier = modifier,
        enabled = enabled,
        position = segmented,
        topOffset = topOffset,
        isAdded = !showAdd,
        mark = { ConnectorVisualMark(entry.visual, OkouIconSize.partnerLogo) },
    ) {
        if (supportingText != null)
            Text(supportingText, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (!accounts.isNullOrEmpty()) ConnectorDirectoryStatus(accounts, accounts.size)
    }
}

/** A catalog group's title on the page edge: iOS `okouSectionHeader()`, 8dp above its cards. */
@Composable
private fun ConnectorCatalogSectionHeader(text: String, topPadding: Dp) {
    OkouSectionHeader(
        text,
        Modifier.padding(top = topPadding, bottom = OkouSpace.sm),
        inset = OkouControl.pageInset,
    )
}

@Composable
fun customConnectorSubtitle(entry: ConnectorEntry): String? {
    val kind = entry.customKind ?: return null
    val kindLabel =
        stringResource(
            when (kind) {
                CustomConnectorKind.Http -> R.string.connector_custom_kind_http
                CustomConnectorKind.Mcp -> R.string.connector_custom_kind_mcp
            },
        )
    val primary = entry.primaryCustomTarget?.let(::formatCustomTargetDisplay) ?: return kindLabel
    val targetText =
        if (entry.additionalCustomTargetCount > 0) {
            stringResource(
                R.string.connector_custom_target_more,
                primary,
                entry.additionalCustomTargetCount,
            )
        } else {
            primary
        }
    return stringResource(UiR.string.okou_metadata, kindLabel, targetText)
}

internal fun formatCustomTargetDisplay(raw: String): String =
    raw.trim().removePrefix("https://").removePrefix("http://").trimEnd('/').ifEmpty { raw.trim() }

@Composable
fun ConnectorDirectoryStatus(accounts: List<ConnectorSavedAccount>, accountCount: Int) {
    val available = accounts.count { it.status == ConnectorAccountStatus.Connected }
    val attention = accounts.any { it.status.needsAttention }
    val message =
        when {
            attention && accountCount == 1 -> connectorAccountStatus(accounts.single())
            attention && available > 0 ->
                stringResource(
                    R.string.connector_ready_attention,
                    pluralStringResource(R.plurals.connector_ready_count, available, available),
                )
            attention -> stringResource(R.string.connector_needs_attention)
            available == accountCount ->
                pluralStringResource(R.plurals.connector_connected_count, available, available)
            else ->
                pluralStringResource(
                    R.plurals.connector_accounts_count,
                    accountCount,
                    accountCount,
                )
        }
    if (attention) OkouAttentionLabel(message) else Text(message)
}

@Composable
fun ConnectorNavigationRow(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingContent: @Composable (() -> Unit)? = null,
    supportingContent: @Composable (() -> Unit)? = null,
    trailingContent: @Composable (() -> Unit)? = { OkouRowChevron() },
    segmented: SegmentedRowPosition? = null,
    content: @Composable () -> Unit,
) {
    if (segmented != null) {
        OkouSegmentedItem(
            position = segmented,
            onClick = onClick,
            modifier = modifier,
            selected = false,
            enabled = enabled,
            applyRowPadding = false,
            leadingContent = leadingContent,
            supportingContent = supportingContent,
            trailingContent = trailingContent,
            content = content,
        )
        return
    }
    val disabled = OkouListDefaults.disabledContentColor()
    val colors = MaterialTheme.colorScheme
    OkouListItem(
        modifier = modifier.fillMaxWidth().okouRowClickable(enabled, onClick = onClick),
        leadingContent = leadingContent,
        supportingContent = supportingContent,
        trailingContent = trailingContent,
        contentColor = if (enabled) colors.onSurface else disabled,
        supportingColor = if (enabled) colors.onSurfaceVariant else disabled,
        content = content,
    )
}

@Composable
fun ConnectorDirectorySkeleton(
    recommended: Boolean,
    hasCatalogHeader: Boolean = false,
) {
    val label = stringResource(R.string.connector_loading)
    val count = 3
    val showHeading = recommended && !hasCatalogHeader
    val rowTopOffset = if (recommended || hasCatalogHeader) 0.dp else OkouSpace.sm
    Column(Modifier.fillMaxWidth().semantics { contentDescription = label }) {
        if (showHeading)
            ConnectorCatalogSectionHeader(
                stringResource(R.string.connector_recommended),
                topPadding = OkouSpace.sm,
            )
        repeat(count) { index ->
            OkouDirectoryCardSkeleton(
                Modifier.testTag("connector-directory-skeleton-row"),
                SegmentedRowPosition(index, count),
                rowTopOffset,
            )
        }
    }
}

@Composable
fun ConnectorSkeleton(label: String, rows: Int, visible: Boolean) {
    if (!visible) return
    Column(Modifier.fillMaxWidth().semantics { contentDescription = label }) {
        repeat(rows) {
            // Accounts and permissions are rows of text alone, so nothing stands before the lines.
            Column(
                Modifier.fillMaxWidth()
                    .heightIn(min = 72.dp)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement =
                    Arrangement.spacedBy(OkouSpace.sm, Alignment.CenterVertically),
            ) {
                OkouSkeletonBlock(Modifier.widthIn(max = 144.dp).fillMaxWidth().height(14.dp))
                OkouSkeletonBlock(Modifier.widthIn(max = 220.dp).fillMaxWidth().height(14.dp))
            }
        }
    }
}

@Composable
private fun ConnectorDirectoryEmpty(
    title: Int,
    viewportHeight: Dp,
    action: Int? = null,
    onAction: () -> Unit = {},
) {
    val recovery: (@Composable () -> Unit)? =
        if (action == null) null
        else {
            {
                OkouActionButton(
                    stringResource(action),
                    onAction,
                    treatment = OkouActionTreatment.Outline,
                )
            }
        }
    ContentEmpty(
        title,
        viewportHeight,
        modifier = Modifier.padding(horizontal = 16.dp),
        action = recovery,
    )
}

/**
 * An in-flow status line, iOS `OkouBanner`: a `tonalFill` card at the chat corner around one
 * sentence. A status is supporting text; [error] is only for a change the reader started that
 * failed, never for a failed read.
 */
@Composable
internal fun ConnectorStatusBanner(message: Int, error: Boolean = false) {
    Text(
        stringResource(message),
        Modifier.fillMaxWidth()
            .padding(bottom = OkouSpace.sm, top = OkouSpace.xs)
            .background(LocalOkouColors.current.tonalFill, RoundedCornerShape(OkouRadius.chat))
            .padding(horizontal = OkouSpace.md, vertical = OkouSpace.sm)
            .semantics { liveRegion = LiveRegionMode.Polite },
        color =
            if (error) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        style = connectorFeedbackType(),
    )
}

@Composable fun connectorBodyType() = MaterialTheme.typography.bodyLarge

@Composable fun connectorFeedbackType() = MaterialTheme.typography.bodyMedium

@Composable
fun connectorAccountStatus(account: ConnectorSavedAccount): String =
    stringResource(
        when (account.status) {
            ConnectorAccountStatus.Reauthorize -> R.string.connector_needs_auth
            ConnectorAccountStatus.UpdatePermissions -> R.string.connector_needs_permissions
            ConnectorAccountStatus.SetupIncomplete -> R.string.connector_needs_setup
            ConnectorAccountStatus.SetupUnavailable -> R.string.connector_setup_unavailable
            ConnectorAccountStatus.Connected -> R.string.connector_account_connected
            ConnectorAccountStatus.Unknown -> R.string.connector_account_unknown
        },
    )

val ConnectorAccountStatus.needsAttention: Boolean
    get() =
        this == ConnectorAccountStatus.Reauthorize ||
            this == ConnectorAccountStatus.UpdatePermissions ||
            this == ConnectorAccountStatus.SetupIncomplete ||
            this == ConnectorAccountStatus.SetupUnavailable

/**
 * The web's category names, as iOS `ConnectorCategoryName`: the short ones where categories are
 * listed to filter by, the [full] ones on a connector's page. The catalog sends stable English ids;
 * one the app does not know yet falls back to a readable title.
 */
@Composable
internal fun connectorCategory(category: String, full: Boolean = false): String {
    val (short, long) =
        connectorCategoryNames[category]
            ?: return category.replace('-', ' ').replaceFirstChar { it.titlecase() }
    return stringResource(if (full) long else short)
}

private fun oneName(name: Int) = name to name

private val connectorCategoryNames: Map<String, Pair<Int, Int>> =
    mapOf(
        "ai" to oneName(R.string.connector_category_ai),
        "ai-agent-apps" to
            (R.string.connector_category_agents to R.string.connector_category_agents_full),
        "ai-general-models" to
            (R.string.connector_category_models to R.string.connector_category_models_full),
        "ai-image-video" to
            (R.string.connector_category_media to R.string.connector_category_media_full),
        "ai-memory-tracing-eval" to
            (R.string.connector_category_memory to R.string.connector_category_memory_full),
        "ai-voice-audio" to oneName(R.string.connector_category_voice),
        "communication-collaboration" to
            (R.string.connector_category_collaboration to
                R.string.connector_category_collaboration_full),
        "data-automation-infrastructure" to
            (R.string.connector_category_data to R.string.connector_category_data_full),
        "docs-files-knowledge" to
            (R.string.connector_category_docs to R.string.connector_category_docs_full),
        "email" to oneName(R.string.connector_category_email),
        "engineering-team-execution" to
            (R.string.connector_category_developer to R.string.connector_category_developer_full),
        "finance" to oneName(R.string.connector_category_finance),
        "marketing-content-growth" to oneName(R.string.connector_category_marketing),
        "meetings-scheduling" to
            (R.string.connector_category_meetings to R.string.connector_category_meetings_full),
        "other" to oneName(R.string.connector_category_other),
        "productivity" to oneName(R.string.connector_category_productivity),
        "sales-crm-business-operations" to
            (R.string.connector_category_sales to R.string.connector_category_sales_full),
    )

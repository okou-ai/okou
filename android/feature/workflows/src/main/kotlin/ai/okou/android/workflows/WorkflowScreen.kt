package ai.okou.android.workflows

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentEmptyIcon
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.DirectoryReturnFocus.RowPosition
import ai.okou.android.GeistFontFamily
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionSurface
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouNavDisplay
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceDetailEmptyPlaceholder
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.WorkspaceFormPaneLayout
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceToolFilterButton
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import ai.okou.android.contentFade
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouButtonDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouDirectoryCard
import ai.okou.android.designsystem.components.listsandrows.OkouInsetDivider
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.okouSurfaceCardSlice
import ai.okou.android.designsystem.components.statusandfeedback.OkouAttentionLabel
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.designsystem.foundations.okouTitle3
import ai.okou.android.directoryReturnRowFocus
import ai.okou.android.feature.workflows.R
import ai.okou.android.pageBottomInset
import ai.okou.android.pageGround
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.restoreDirectoryFocus
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.retainLivePageContent
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowScope
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.rememberSavedBoolean
import ai.okou.android.state.rememberSavedKey
import ai.okou.android.visibleSearchRows
import ai.okou.android.workflowLabel
import ai.okou.android.workspaceDetailHorizontalInset
import ai.okou.android.workspaceDetailTopPadding
import ai.okou.android.workspaceHubListBottomPadding
import ai.okou.android.workspaceSearchEmptyBottomPadding
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private const val SECTION_EDITOR_FOCUS = "section"
private const val RULE_EDITOR_FOCUS_PREFIX = "rule:"
private const val WORKFLOW_CATALOG_HEADER = "workflow_catalog_header"
private const val WORKFLOW_CREATE_ERROR = "workflow_create_error"
private const val WORKFLOW_GROUP_SHARED = "workflow_group_shared"

@Composable
fun WorkflowScopeFilterButton(
    scope: WorkflowScope,
    onScope: (WorkflowScope) -> Unit,
    onMenuOpened: () -> Unit,
    focusRequester: FocusRequester = remember { FocusRequester() },
    enabled: Boolean = true,
) {
    WorkspaceToolFilterButton(
        active = scope != WorkflowScope.All,
        stateDescription = stringResource(scope.label),
        contentDescription =
            workflowLabel(R.string.workflow_scope_filter, R.string.skill_scope_filter),
        testTag = "workflow_scope_filter",
        onMenuOpened = onMenuOpened,
        focusRequester = focusRequester,
        enabled = enabled,
    ) { close ->
        WorkflowScope.entries.map { option ->
            WorkspaceMenuItem(stringResource(option.label), selected = scope == option) {
                onScope(option)
                close()
            }
        }
    }
}

@Composable
fun WorkflowDetailHost(
    model: WorkflowModel?,
    state: WorkflowState?,
    workflowId: String?,
    tab: WorkflowTab,
    draftReturn: WorkflowDraftAction?,
    onTab: (WorkflowTab) -> Unit,
    positions: List<LazyListState>,
    wide: Boolean,
    timezone: String,
    handoffPending: Boolean,
    useError: Int?,
    detailReadAnnouncements: PaneReadAnnouncements,
    detailPaneFeedback: @Composable (List<PaneFeedbackError>, SnackbarHostState) -> Unit,
    onBack: () -> Unit,
    onUse: (WorkflowUseTarget) -> Unit,
    onDraftFocusRestored: () -> Unit,
    onViewConnection: ((slug: String, ruleId: String?) -> Unit)?,
    connectionReturn: WorkflowConnectorVisit?,
    onConnectionFocusRestored: () -> Unit,
    modifier: Modifier = Modifier,
    initialRuleId: String? = null,
    actionsEnabled: Boolean = true,
    startupRecovery: (@Composable () -> Unit)? = null,
    pendingDiscardAction: (() -> Unit)? = null,
    onClearPendingDiscard: () -> Unit = {},
    onDeleted: (String) -> Unit = {},
    handleSystemBack: Boolean = true,
    handleRootBack: Boolean = handleSystemBack,
) {
    val interactive = LocalDestinationInteractive.current
    val rawState = state ?: remember { WorkflowState() }
    val deletedId = rawState.deletedId?.takeIf { it == workflowId }
    val state =
        retainLivePageContent(
            deletedId == null &&
                (interactive ||
                    rawState.detail?.id == workflowId ||
                    rawState.detailFailure == WorkflowReadFailure.Unavailable),
            rawState,
        )
    LaunchedWhenInteractive(deletedId, rawState.writing) {
        if (deletedId != null && !rawState.writing) {
            onDeleted(deletedId)
            onBack()
        }
    }
    val editing = state.editing
    val detail = state.detail?.takeIf { it.id == workflowId }
    val waitingForDetail = detail == null || model == null
    val showDetailSkeleton =
        workflowId != null &&
            waitingForDetail &&
            state.detailFailure == null &&
            startupRecovery == null &&
            key(workflowId) {
                rememberContentPresentationSkeleton(
                    state.detailReadStart?.takeIf { it.workflowId == workflowId }?.startedAt,
                    preparing = model == null,
                    readScope = Unit,
                )
            }
    val resumed = rememberDestinationResumed()
    SideEffect {
        if (resumed) {
            detailReadAnnouncements.retainWorkflowReads(
                state.detailFailure,
                state.connectionsFailure,
            )
        }
    }
    val connectionReadApplies =
        when {
            detail == null -> false
            editing != null ->
                (editing.draft as? WorkflowEdit.Rule)?.value?.trigger?.source?.connector != null
            else ->
                tab == WorkflowTab.Automations &&
                    detail.automations.any { it.source.connector != null }
        }
    val connectionNotice = if (connectionReadApplies) state.connectionReadNotice() else null
    val detailNotices =
        if (detail == null) emptyList() else listOfNotNull(state.detailFailure.notice())
    val detailSnackbar = remember(workflowId) { SnackbarHostState() }
    if (workflowId != null) {
        key(workflowId) {
            detailReadAnnouncements.RetireOnExit(detailNotices.map { it.order })
            if (connectionReadApplies) {
                detailReadAnnouncements.RetireOnExit(listOfNotNull(connectionNotice?.order))
            }
        }
        val notices =
            if (connectionNotice == null) detailNotices else detailNotices + connectionNotice
        val readErrors = workflowReadErrors(notices, detailReadAnnouncements, detailSnackbar)
        // A refresh after a failed delete can retire the dialog that showed its error.
        val failedDelete =
            state.issue?.failedDeletion?.takeIf {
                detail != null && state.deleteTarget !== it.value
            }
        val errors =
            if (failedDelete == null || model == null) readErrors
            else
                readErrors +
                    PaneFeedbackError(failedDelete.order) {
                        PaneFeedbackFailure(
                            detailSnackbar,
                            failedDelete,
                            stringResource(R.string.workflow_change_failed),
                        ) {
                            model.dismissDeleteFailure(failedDelete)
                        }
                    }
        detailPaneFeedback(errors, detailSnackbar)
        WorkspaceFeedbackTimeout(detailSnackbar)
    }
    val detailFeedback: @Composable () -> Unit = {
        WorkflowSnackbarHost(detailSnackbar, manageTimeout = false)
    }
    var editorReturnFocus by
        key(workflowId) { rememberSavedKey(initialRuleId?.let(::ruleEditorFocusKey)) }
    val savedRuleId =
        state.savedRuleId?.takeIf { id ->
            editing == null &&
                !state.writing &&
                tab == WorkflowTab.Automations &&
                detail?.automations?.any { it.id == id } == true
        }
    var discard by key(workflowId, editing != null) { rememberSavedBoolean() }
    fun exitEditor() {
        val current = model?.state?.value ?: return
        if (handoffPending || current.writing || current.editing !== editing) return
        if (current.hasUnsavedEdits) discard = true else model.edit(null)
    }
    fun back() {
        when {
            editing != null -> exitEditor()
            state.writing -> Unit
            !handoffPending -> onBack()
        }
    }
    val cleanEditorBack =
        handleSystemBack &&
            editing != null &&
            !waitingForDetail &&
            !state.hasUnsavedEdits &&
            !state.writing &&
            !handoffPending
    LiveDestinationBackHandler(
        enabled =
            handleSystemBack &&
                !cleanEditorBack &&
                (editing != null ||
                    state.writing ||
                    handoffPending ||
                    (handleRootBack && (!wide || workflowId != null))),
        onBack = ::back,
    )
    val discardRequested = discard || pendingDiscardAction != null
    val showDiscardDialog =
        discardRequested && editing != null && detail != null && state.hasUnsavedEdits
    LaunchedWhenInteractive(discardRequested, showDiscardDialog) {
        if (discardRequested && !showDiscardDialog) {
            discard = false
            onClearPendingDiscard()
        }
    }
    if (interactive && showDiscardDialog) {
        OkouConfirmationDialog(
            title = stringResource(UiR.string.workflow_discard_title),
            confirm = stringResource(UiR.string.workflow_discard),
            destructive = true,
            dismissLabel = stringResource(UiR.string.workflow_keep_editing),
            onDismiss = {
                discard = false
                onClearPendingDiscard()
            },
            onConfirm = {
                val followUp = pendingDiscardAction
                discard = false
                onClearPendingDiscard()
                val current = model?.state?.value ?: return@OkouConfirmationDialog
                if (current.editing === editing && current.hasUnsavedEdits && !current.writing) {
                    model.edit(null)
                    followUp?.invoke()
                }
            },
        ) {
            Text(
                stringResource(
                    UiR.string.workflow_discard_detail,
                    workflowDisplayTitle(detail.name, detail.displayName),
                ),
            )
        }
    }
    val activeEditor = editing.takeUnless { waitingForDetail }
    val activeEditorKey = activeEditor?.draft?.pageKey
    val backStack =
        if (activeEditorKey != null) {
            listOf(WorkflowPage(workflowId, null), WorkflowPage(workflowId, activeEditorKey))
        } else {
            listOf(WorkflowPage(workflowId, null))
        }
    OkouNavDisplay(
        backStack = backStack,
        modifier = modifier.fillMaxSize(),
        onBack = if (cleanEditorBack) ::exitEditor else null,
    ) { page ->
        val editor =
            if (page.editorPageKey != null) {
                retainLivePageContent(
                    activeEditorKey == page.editorPageKey && workflowId == page.workflowId,
                    activeEditor,
                )
            } else {
                null
            }
        Column(Modifier.fillMaxSize().pageGround(MaterialTheme.colorScheme.background)) {
            if (!wide || editor != null) {
                WorkspaceDetailTopBar(
                    title =
                        if (editor != null && state.viewingFile)
                            stringResource(R.string.workflow_files)
                        else if (editor != null) stringResource(UiR.string.okou_action_edit)
                        else
                            stringResource(
                                workflowLabel(
                                    R.string.workspace_workflows,
                                    R.string.workspace_skills,
                                ),
                            ),
                    onBack = ::back,
                    backEnabled = !state.writing,
                )
            }
            when {
                workflowId == null ->
                    WorkflowPlaceholder(
                        workflowLabel(R.string.workflow_select, R.string.skill_select),
                    )
                detail == null || model == null ->
                    key(workflowId) {
                        WorkflowPendingDetail(
                            wide,
                            state.detailFailure,
                            showSkeleton = showDetailSkeleton,
                            startupRecovery = startupRecovery.takeUnless { wide },
                            feedback = detailFeedback,
                        )
                    }
                editor != null ->
                    WorkflowEditor(
                        editor,
                        state,
                        model,
                        wide,
                        feedback = detailFeedback,
                        discarding = showDiscardDialog,
                        onCancel = ::exitEditor,
                        onViewConnection =
                            onViewConnection?.let { open -> { slug -> open(slug, null) } },
                        restoreConnectionFocus =
                            connectionReturn != null && connectionReturn.ruleId == null,
                        onConnectionFocusRestored = onConnectionFocusRestored,
                    )
                else ->
                    WorkflowDetailPane(
                        model = model,
                        detail = detail,
                        state = state,
                        tab = tab,
                        position = positions[tab.ordinal],
                        wide = wide,
                        timezone = timezone,
                        feedback = detailFeedback,
                        onTab = {
                            if (it != tab) {
                                editorReturnFocus = null
                                onTab(it)
                            }
                        },
                        editorReturnFocus =
                            (savedRuleId?.let(::ruleEditorFocusKey) ?: editorReturnFocus).takeIf {
                                editing == null
                            },
                        savedRuleId = savedRuleId,
                        onEditorFocusRestored = {
                            editorReturnFocus = null
                            savedRuleId?.let(model::ruleSaveFocusRestored)
                        },
                        onEdit = { edit ->
                            model.edit(edit)
                            editorReturnFocus =
                                edit.focusKey.takeIf { model.state.value.editing != null }
                        },
                        onToggle = model::toggle,
                        onViewConnection = onViewConnection,
                        connectionReturn = connectionReturn,
                        onConnectionFocusRestored = onConnectionFocusRestored,
                        handoffPending = handoffPending,
                        actionsEnabled = actionsEnabled,
                        useError = useError,
                        onUse = onUse,
                        restoreUseFocus = !handoffPending && draftReturn == WorkflowDraftAction.Use,
                        keepUseFocus = handoffPending && draftReturn == WorkflowDraftAction.Use,
                        onUseFocusRestored = onDraftFocusRestored,
                    )
            }
        }
    }
}

private data class WorkflowPage(val workflowId: String?, val editorPageKey: String?)

private val WorkflowEdit.pageKey: String
    get() =
        when (this) {
            is WorkflowEdit.File -> "file"
            is WorkflowEdit.Instructions -> "instructions"
            is WorkflowEdit.Rule -> id?.let { "rule:$it" } ?: "rule-new"
        }
private val WorkflowEdit.focusKey: String
    get() = (this as? WorkflowEdit.Rule)?.id?.let(::ruleEditorFocusKey) ?: SECTION_EDITOR_FOCUS

private fun ruleEditorFocusKey(ruleId: String) = "$RULE_EDITOR_FOCUS_PREFIX$ruleId"

private fun String.ruleIdFromEditorFocusKey(): String? = takeIf {
    it.startsWith(RULE_EDITOR_FOCUS_PREFIX)
}
    ?.removePrefix(RULE_EDITOR_FOCUS_PREFIX)

@Composable
private fun WorkflowCatalogHeaderRow(
    onImport: () -> Unit,
    @StringRes heading: Int,
    canCreate: Boolean,
    canNavigate: Boolean,
    keepCreateFocus: Boolean,
    unavailable: Boolean,
    restoreCreateFocus: Boolean,
    onCreateFocusRestored: () -> Unit,
    onCreate: () -> Unit,
) {
    val actionEnabled = canCreate && canNavigate && !keepCreateFocus && !unavailable
    val pending = canCreate && keepCreateFocus && !unavailable
    val actionFocus =
        rememberWorkflowReturnFocus(
            restoreCreateFocus,
            actionEnabled || pending,
            onCreateFocusRestored,
        )
    FlowRow(
        Modifier.fillMaxWidth()
            .heightIn(min = 48.dp) // The text button's own 12dp completes the page's 16dp edge.
            .padding(start = OkouSpace.lg, end = OkouSpace.xs),
        horizontalArrangement = Arrangement.End,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        WorkspaceSearchGroupHeading(
            stringResource(heading),
            Modifier,
            topPadding = 0.dp,
            bottomPadding = 0.dp,
        )
        // Keep the heading at the start and trailing actions at the end, even on a wrapped line.
        Spacer(Modifier.weight(1f))
        OkouActionButton(
            label = stringResource(R.string.workflow_import),
            onClick = onImport,
            enabled = actionEnabled,
            treatment = OkouActionTreatment.Text,
        )
        OkouActionButton(
            label = stringResource(R.string.workflow_new),
            onClick = onCreate,
            modifier = Modifier.focusRequester(actionFocus).testTag("workflow_create"),
            enabled = actionEnabled,
            treatment = OkouActionTreatment.Text,
            pending = pending,
            announcePending = false,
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

internal fun workflowReturnRowPosition(
    privateRows: List<WorkflowCatalogItem>,
    sharedRows: List<WorkflowCatalogItem>,
    scope: WorkflowScope,
    hasCreateError: Boolean,
    hasAccessFeedback: Boolean,
    key: String,
): RowPosition? {
    var offset = 1 // Fixed header row at index 0.
    if (hasCreateError) offset++
    if (hasAccessFeedback) offset++
    return when (scope) {
        WorkflowScope.Private -> {
            val index = privateRows.indexOfFirst { it.id == key }
            if (index < 0) null else RowPosition(key, offset + index)
        }
        WorkflowScope.Shared -> {
            val index = sharedRows.indexOfFirst { it.id == key }
            if (index < 0) null else RowPosition(key, offset + index)
        }
        WorkflowScope.All -> {
            val privateIndex = privateRows.indexOfFirst { it.id == key }
            if (privateIndex >= 0) return RowPosition(key, offset + privateIndex)
            val sharedOffset =
                offset +
                    privateRows.size +
                    if (privateRows.isNotEmpty() && sharedRows.isNotEmpty()) 1 else 0
            val sharedIndex = sharedRows.indexOfFirst { it.id == key }
            if (sharedIndex < 0) null else RowPosition(key, sharedOffset + sharedIndex)
        }
    }
}

@Composable
fun rememberWorkflowCatalogState(
    state: WorkflowState,
    scope: WorkflowScope,
    keyword: String,
    hasPendingInput: Boolean,
): WorkflowState {
    if (state.catalogFailure == WorkflowReadFailure.Unavailable) return state
    val displayed =
        key(keyword, scope) { retainSearchResultsWhileComposing(state, hasPendingInput) }
    if (displayed === state) return state
    return remember(displayed, state) {
        val catalog =
            state.catalog?.let { current ->
                displayed.catalog?.visibleSearchRows(current) { it.id }
            }
        state.copy(
            membership = WorkflowMembership(catalog),
            rules = displayed.rules.takeIf { state.rules != null },
            connections = displayed.connections.takeIf { state.connections != null },
        )
    }
}

@Composable
fun WorkflowCatalogBody(
    model: WorkflowModel?,
    state: WorkflowState,
    scope: WorkflowScope,
    selectedId: String?,
    keyword: String,
    hasPendingInput: Boolean,
    position: LazyListState,
    announced: PaneReadAnnouncements,
    canNavigate: Boolean,
    canCreate: Boolean,
    waitingForWorkspace: Boolean,
    startupRecovery: (@Composable () -> Unit)?,
    keepCreateFocus: Boolean,
    createError: Int?,
    onCreate: () -> Unit,
    restoreCreateFocus: Boolean,
    onCreateFocusRestored: () -> Unit,
    onScope: (WorkflowScope) -> Unit,
    onClearQuery: () -> Unit,
    onSelect: (String) -> Unit,
    rowStillPresent: (String) -> Boolean,
    returnFocus: DirectoryReturnFocus,
    fallbackFocus: FocusRequester,
    filterFocus: FocusRequester,
    modifier: Modifier = Modifier,
) {
    if (model != null) key(model) { WorkflowImportDialog(model.imports) }
    val inputEnabled = state.editing == null
    val restoreRow = returnFocus.pending?.rowKey
    val resumed = rememberDestinationResumed()
    SideEffect {
        if (resumed) {
            announced.retainWorkflowReads(
                state.catalogFailure,
                state.rulesFailure,
                state.connectionsFailure,
            )
        }
    }
    val displayed = rememberWorkflowCatalogState(state, scope, keyword, hasPendingInput)
    val catalog = displayed.catalog
    val rules = displayed.rules
    val connections = displayed.connections
    val rows =
        remember(catalog, scope, keyword) {
            catalog?.filter { it.matches(scope, keyword) }.orEmpty()
        }
    val privateRows =
        remember(rows) {
            rows.filter { it.visibility == WorkflowVisibility.Private }
        }
    val sharedRows =
        remember(rows) {
            rows.filter { it.visibility == WorkflowVisibility.Public }
        }
    val leadingHeading =
        when (scope) {
            WorkflowScope.Private -> UiR.string.okou_access_only_me
            WorkflowScope.Shared -> R.string.workflow_shared
            WorkflowScope.All ->
                when {
                    privateRows.isNotEmpty() -> UiR.string.okou_access_only_me
                    sharedRows.isNotEmpty() -> R.string.workflow_shared
                    else -> workflowLabel(R.string.workspace_workflows, R.string.workspace_skills)
                }
        }
    val accessFeedback =
        if (catalog == null) null
        else if (state.rulesFailure == WorkflowReadFailure.Unavailable)
            R.string.workflow_rules_load_failed
        else state.connectionAccessFeedback()
    val readNotices =
        if (catalog == null) emptyList()
        else
            listOfNotNull(
                state.catalogFailure.notice(
                    workflowLabel(
                        R.string.workflow_catalog_refresh_failed,
                        R.string.skill_catalog_refresh_failed,
                    ),
                ),
                state.rulesFailure.notice(
                    if (state.rules == null) R.string.workflow_rules_load_failed
                    else R.string.workflow_refresh_failed,
                ),
                state.connectionReadNotice(),
            )
    KeepWorkflowReadStart(position, accessFeedback != null)
    val unavailable = state.catalogFailure == WorkflowReadFailure.Unavailable
    val hideCatalogHeader =
        !unavailable &&
            catalog != null &&
            keyword.isNotEmpty() &&
            rows.isEmpty() &&
            !keepCreateFocus
    val inputMode = LocalInputModeManager.current
    LaunchedWhenInteractive(restoreCreateFocus, hideCatalogHeader, canNavigate) {
        if (!restoreCreateFocus) return@LaunchedWhenInteractive
        if (hideCatalogHeader) {
            if (canNavigate && fallbackFocus.restoreFocusIfKeyboard(inputMode)) {
                onCreateFocusRestored()
            }
        } else {
            position.scrollToItem(0)
        }
    }
    val rowFocus = remember { FocusRequester() }
    val readyToRestoreFocus = if (catalog == null) state.catalogFailure != null else true
    val returnRequest = returnFocus.pending
    val returnRow =
        restoreRow
            ?.takeIf { canNavigate && state.catalogFailure != WorkflowReadFailure.Unavailable }
            ?.let { key ->
                workflowReturnRowPosition(
                    privateRows = privateRows,
                    sharedRows = sharedRows,
                    scope = scope,
                    hasCreateError = createError != null,
                    hasAccessFeedback = accessFeedback != null && rows.isNotEmpty(),
                    key = key,
                )
            }
    val canChooseAlternative =
        returnRequest != null &&
            returnRow == null &&
            canNavigate &&
            state.catalogFailure != WorkflowReadFailure.Unavailable &&
            rows.isNotEmpty()
    val headerRow: @Composable () -> Unit = {
        WorkflowCatalogHeaderRow(
            onImport = { model?.imports?.open() },
            heading = leadingHeading,
            canCreate = canCreate,
            canNavigate = canNavigate,
            keepCreateFocus = keepCreateFocus,
            unavailable = unavailable,
            restoreCreateFocus = restoreCreateFocus,
            onCreateFocusRestored = onCreateFocusRestored,
            onCreate = onCreate,
        )
    }
    Column(
        modifier
            .fillMaxSize()
            .restoreDirectoryFocus(
                returnFocus,
                readyToRestoreFocus,
                position,
                rowFocus,
                fallbackFocus,
                rowEnabled = returnRow != null,
                requestMissingRowAlternative = { request ->
                    canChooseAlternative &&
                        returnFocus.requestNearestVisibleRow(position, request.previousIndex)
                },
                revealRow = returnRow,
                refreshInProgress = state.catalogRefreshing,
            )
            .testTag("workflow_directory"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (unavailable) {
            headerRow()
            Box(Modifier.fillMaxWidth()) {
                WorkflowInitialReadError(
                    workflowLabel(R.string.workflow_unavailable, R.string.skill_unavailable),
                )
            }
            return@Column
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                catalog == null && state.catalogFailure != null ->
                    Column(Modifier.fillMaxSize()) {
                        headerRow()
                        if (createError != null) {
                            WorkflowNotice(
                                createError,
                                PaddingValues(start = 16.dp, end = 16.dp, bottom = 8.dp),
                            )
                        }
                        WorkflowReadFailureContent(
                            Modifier.weight(1f)
                                .fillMaxWidth()
                                .pageBottomInset()
                                .padding(horizontal = 16.dp),
                        )
                    }
                catalog == null && startupRecovery != null ->
                    Column(Modifier.fillMaxSize()) {
                        headerRow()
                        Box(Modifier.padding(horizontal = 16.dp)) { startupRecovery() }
                    }
                catalog == null ->
                    Column(Modifier.fillMaxSize()) {
                        headerRow()
                        if (createError != null) {
                            WorkflowNotice(
                                createError,
                                PaddingValues(start = 16.dp, end = 16.dp, bottom = 8.dp),
                            )
                        }
                        if (
                            rememberContentPresentationSkeleton(
                                state.catalogStartedAt,
                                preparing = waitingForWorkspace,
                            )
                        ) {
                            WorkflowDirectorySkeleton()
                        }
                    }
                else -> {
                    val bottomInset = rememberPageBottomInset()
                    BoxWithConstraints(Modifier.fillMaxSize().then(bottomInset.modifier)) {
                        val bottomPadding =
                            if (hideCatalogHeader) workspaceSearchEmptyBottomPadding
                            else workspaceHubListBottomPadding
                        val viewport =
                            (maxHeight -
                                    bottomPadding -
                                    bottomInset.height -
                                    if (hideCatalogHeader) 0.dp else 48.dp)
                                .coerceAtLeast(0.dp)
                        @Composable
                        fun rowModifier(id: String): Modifier =
                            Modifier.directoryReturnRowFocus(
                                returnFocus = returnFocus,
                                rowKey = id,
                                returnRowKey = returnRow?.key,
                                requester = rowFocus,
                                canChooseAlternative = canChooseAlternative,
                                request = returnRequest,
                                rowStillPresent = { rowStillPresent(id) },
                            )
                        LazyColumn(
                            Modifier.fillMaxSize(),
                            state = position,
                            contentPadding = bottomInset.contentPadding(bottom = bottomPadding),
                            userScrollEnabled = inputEnabled,
                        ) {
                            if (!hideCatalogHeader) {
                                item(key = WORKFLOW_CATALOG_HEADER) { headerRow() }
                                if (createError != null) {
                                    item(key = WORKFLOW_CREATE_ERROR) {
                                        WorkflowNotice(
                                            createError,
                                            PaddingValues(
                                                start = 16.dp,
                                                end = 16.dp,
                                                bottom = 8.dp,
                                            ),
                                        )
                                    }
                                }
                            }
                            if (accessFeedback != null && rows.isNotEmpty()) {
                                item(key = DIRECTORY_READ_FEEDBACK) {
                                    WorkflowNotice(
                                        accessFeedback,
                                        PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
                                    )
                                }
                            }
                            if (rows.isEmpty()) {
                                item(
                                    key =
                                        if (accessFeedback == null) "workflow_directory_empty"
                                        else DIRECTORY_READ_FEEDBACK,
                                ) {
                                    WorkflowEmpty(
                                        scope,
                                        keyword,
                                        onClearQuery,
                                        { next ->
                                            onScope(next)
                                            filterFocus.restoreFocusIfKeyboard(inputMode)
                                        },
                                        enabled = inputEnabled,
                                        viewportHeight = viewport,
                                        accessFeedback = accessFeedback,
                                    )
                                }
                            } else {
                                if (scope == WorkflowScope.All) {
                                    if (privateRows.isNotEmpty()) {
                                        itemsIndexed(privateRows, key = { _, it -> it.id }) {
                                            index,
                                            row ->
                                            WorkflowRow(
                                                row,
                                                rules?.let { it[row.id].orEmpty() },
                                                connections,
                                                row.id == selectedId,
                                                canNavigate,
                                                SegmentedRowPosition(index, privateRows.size),
                                                modifier = rowModifier(row.id),
                                                onSelect = { onSelect(row.id) },
                                            )
                                        }
                                    }
                                    if (privateRows.isNotEmpty() && sharedRows.isNotEmpty()) {
                                        item(key = WORKFLOW_GROUP_SHARED) {
                                            WorkspaceSearchGroupHeading(
                                                stringResource(R.string.workflow_shared),
                                                Modifier.padding(horizontal = 16.dp),
                                                topPadding = 12.dp,
                                            )
                                        }
                                    }
                                    if (sharedRows.isNotEmpty()) {
                                        itemsIndexed(sharedRows, key = { _, it -> it.id }) {
                                            index,
                                            row ->
                                            WorkflowRow(
                                                row,
                                                rules?.let { it[row.id].orEmpty() },
                                                connections,
                                                row.id == selectedId,
                                                canNavigate,
                                                SegmentedRowPosition(index, sharedRows.size),
                                                modifier = rowModifier(row.id),
                                                onSelect = { onSelect(row.id) },
                                            )
                                        }
                                    }
                                } else {
                                    itemsIndexed(rows, key = { _, it -> it.id }) { index, row ->
                                        WorkflowRow(
                                            row,
                                            rules?.let { it[row.id].orEmpty() },
                                            connections,
                                            row.id == selectedId,
                                            canNavigate,
                                            SegmentedRowPosition(index, rows.size),
                                            modifier = rowModifier(row.id),
                                            onSelect = { onSelect(row.id) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            key(scope, keyword) {
                WorkflowReadFeedbackHost(
                    readNotices,
                    announced,
                    Modifier.align(Alignment.BottomCenter).pageBottomInset(),
                )
            }
        }
    }
}

fun WorkflowCatalogItem.matches(scope: WorkflowScope, query: String): Boolean {
    val visible =
        when (scope) {
            WorkflowScope.All -> true
            WorkflowScope.Private -> visibility == WorkflowVisibility.Private
            WorkflowScope.Shared -> visibility == WorkflowVisibility.Public
        }
    return visible &&
        (displayName?.contains(query, ignoreCase = true) == true ||
            description?.contains(query, ignoreCase = true) == true ||
            "/$name".contains(query, ignoreCase = true))
}

private val WorkflowScope.label: Int
    get() =
        when (this) {
            WorkflowScope.All -> UiR.string.chat_search_all
            WorkflowScope.Private -> UiR.string.okou_access_only_me
            WorkflowScope.Shared -> R.string.workflow_shared
        }

@Composable
private fun WorkflowEmpty(
    scope: WorkflowScope,
    text: String,
    reset: () -> Unit,
    onScope: (WorkflowScope) -> Unit,
    enabled: Boolean,
    viewportHeight: Dp,
    @StringRes accessFeedback: Int?,
) {
    val hasQuery = text.isNotEmpty()
    val scoped = scope != WorkflowScope.All
    val title =
        when {
            hasQuery -> workflowLabel(R.string.workflow_no_matches, R.string.skill_no_matches)
            scoped -> workflowLabel(R.string.workflow_empty_scope, R.string.skill_empty_scope)
            else -> workflowLabel(R.string.workflow_empty, R.string.skill_empty)
        }
    val recovery: (@Composable () -> Unit)? =
        if (!hasQuery && !scoped) null
        else {
            {
                OkouActionButton(
                    label =
                        stringResource(
                            if (hasQuery) UiR.string.chat_search_clear
                            else R.string.workflow_show_all,
                        ),
                    onClick = { if (hasQuery) reset() else onScope(WorkflowScope.All) },
                    enabled = enabled,
                    treatment = OkouActionTreatment.Outline,
                )
            }
        }
    ContentEmpty(
        title,
        viewportHeight,
        modifier = Modifier.padding(horizontal = 16.dp),
        leadingContent =
            if (accessFeedback == null) null
            else {
                { WorkflowNotice(accessFeedback, PaddingValues(bottom = 12.dp)) }
            },
        icon = if (hasQuery || scoped) ContentEmptyIcon else UiR.drawable.okou_ic_account_tree,
        action = recovery,
    )
}

@Composable
private fun WorkflowRow(
    item: WorkflowCatalogItem,
    rules: List<WorkflowAutomation>?,
    connections: Set<String>?,
    selected: Boolean,
    enabled: Boolean,
    position: SegmentedRowPosition,
    modifier: Modifier,
    onSelect: () -> Unit,
) {
    val okouColors = LocalOkouColors.current
    val sources = remember(rules) { rules.orEmpty().map { it.source }.distinct() }
    val glyph = sources.singleOrNull()?.icon ?: UiR.drawable.okou_ic_account_tree
    val scope =
        stringResource(
            if (item.visibility == WorkflowVisibility.Private) UiR.string.okou_access_only_me
            else R.string.workflow_shared,
        )
    val trigger =
        when {
            rules == null -> null
            sources.isEmpty() -> stringResource(R.string.workflow_manual)
            else -> sources.map { stringResource(it.label) }.joinToString(" · ")
        }
    OkouDirectoryCard(
        title = workflowDisplayTitle(item.name, item.displayName),
        selected = selected,
        onClick = onSelect,
        modifier = modifier.testTag("workflow_row_${item.id}"),
        enabled = enabled,
        position = position,
        mark = { Icon(painterResource(glyph), null, Modifier.size(OkouIconSize.standard)) },
    ) {
        item.description
            ?.takeIf { it.isNotBlank() }
            ?.let {
                Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        val enabledCount = rules.orEmpty().count { it.enabled }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
            Text(listOfNotNull(scope, trigger).joinToString(" · "))
            when {
                rules.orEmpty().any { it.needsConnection(connections) } ->
                    OkouAttentionLabel(stringResource(R.string.workflow_needs_connection))
                // Amber is kept for a primary commit; a live state is status green.
                enabledCount > 0 ->
                    WorkflowStatus(
                        pluralStringResource(
                            R.plurals.workflow_enabled_count,
                            enabledCount,
                            enabledCount,
                        ),
                        okouColors.success,
                    )
                !rules.isNullOrEmpty() ->
                    WorkflowStatus(stringResource(R.string.workflow_paused), okouColors.quietMark)
            }
        }
    }
}

private fun workflowDetailPadding(wide: Boolean): PaddingValues {
    val horizontal = workspaceDetailHorizontalInset(wide)
    return PaddingValues(
        start = horizontal,
        end = horizontal,
        top = workspaceDetailTopPadding(wide),
        bottom = 24.dp,
    )
}

@Composable
private fun WorkflowDetailPane(
    model: WorkflowModel,
    detail: WorkflowDetail,
    state: WorkflowState,
    tab: WorkflowTab,
    position: LazyListState,
    wide: Boolean,
    timezone: String,
    feedback: @Composable () -> Unit,
    onTab: (WorkflowTab) -> Unit,
    editorReturnFocus: String?,
    savedRuleId: String?,
    onEditorFocusRestored: () -> Unit,
    onEdit: (WorkflowEdit) -> Unit,
    onToggle: (WorkflowAutomation) -> Unit,
    onViewConnection: ((slug: String, ruleId: String?) -> Unit)?,
    connectionReturn: WorkflowConnectorVisit?,
    onConnectionFocusRestored: () -> Unit,
    handoffPending: Boolean,
    actionsEnabled: Boolean,
    useError: Int?,
    onUse: (WorkflowUseTarget) -> Unit,
    restoreUseFocus: Boolean,
    keepUseFocus: Boolean,
    onUseFocusRestored: () -> Unit,
) {
    val directory = key(model) { model.repository.state.collectAsStateWithLifecycle().value }
    val command = remember(directory, detail) { directory.commandFor(detail) }
    val listPadding = workflowDetailPadding(wide)
    val bodyFade = Modifier.contentFade(tab)
    val minimumBodyHeight = 48.dp + listPadding.calculateBottomPadding()
    var listHeight by remember { mutableIntStateOf(0) }
    var tabsHeight by remember { mutableIntStateOf(0) }
    val pinTabs =
        with(LocalDensity.current) {
            // Compose the tabs even when a restored list starts below them.
            listHeight == 0 || listHeight - tabsHeight >= minimumBodyHeight.roundToPx()
        }
    val topClearance = if (pinTabs) tabsHeight else 0
    val editEnabled = actionsEnabled && !state.writing && !handoffPending
    val namedSources = remember(detail.automations) { workflowEventSources(detail.automations) }
    val connectionFeedback =
        state.connectionAccessFeedback().takeIf {
            tab == WorkflowTab.Automations && detail.automations.any { it.source.connector != null }
        }
    val targetRuleId =
        if (tab == WorkflowTab.Automations)
            savedRuleId ?: editorReturnFocus?.ruleIdFromEditorFocusKey()
        else null
    val targetRuleIndex =
        targetRuleId?.let { id -> detail.automations.indexOfFirst { it.id == id } } ?: -1
    var ruleRevealed by remember(targetRuleId, targetRuleIndex) { mutableStateOf(false) }
    var sectionRevealed by remember(editorReturnFocus, tab) { mutableStateOf(false) }
    val restoreSectionAction =
        editorReturnFocus == SECTION_EDITOR_FOCUS ||
            (tab == WorkflowTab.Automations &&
                targetRuleId != null &&
                targetRuleIndex <
                    0 && // A newly bound rule can be missing from the cached workflow until
                // refresh.
                state.detailReadStart == null &&
                detail.canAddAutomation)
    LaunchedWhenInteractive(
        targetRuleId,
        targetRuleIndex,
        connectionFeedback,
        position,
        tabsHeight,
        topClearance,
    ) {
        if (targetRuleId == null) {
            ruleRevealed = false
            return@LaunchedWhenInteractive
        }
        if (tabsHeight == 0) return@LaunchedWhenInteractive
        if (targetRuleIndex < 0) {
            if (!detail.canAddAutomation) onEditorFocusRestored()
            return@LaunchedWhenInteractive
        }
        val layout = position.layoutInfo
        val visible = layout.visibleItemsInfo.firstOrNull { it.key == targetRuleId }
        if (
            visible == null ||
                (topClearance > 0 && visible.offset < topClearance) ||
                visible.offset + visible.size > layout.viewportEndOffset
        ) {
            // The workflow header, the tabs and the section heading precede the automations.
            val rulesStart = if (connectionFeedback == null) 3 else 4
            position.scrollToItem(rulesStart + targetRuleIndex, scrollOffset = -topClearance)
        }
        if (detail.automations[targetRuleIndex].editableRule(timezone) == null) {
            onEditorFocusRestored()
        } else {
            ruleRevealed = true
        }
    }
    LaunchedWhenInteractive(restoreSectionAction, tab, position, tabsHeight, topClearance) {
        if (!restoreSectionAction) {
            sectionRevealed = false
            return@LaunchedWhenInteractive
        }
        if (tabsHeight == 0) return@LaunchedWhenInteractive
        val sectionKey =
            when (tab) {
                WorkflowTab.Instructions -> "workflow_instructions_section"
                WorkflowTab.Automations -> "workflow_trigger_rules_heading"
            }
        val visible = position.layoutInfo.visibleItemsInfo.firstOrNull { it.key == sectionKey }
        if (visible == null || (topClearance > 0 && visible.offset < topClearance)) {
            position.scrollToItem(2, scrollOffset = -topClearance)
        }
        sectionRevealed = true
    }
    WorkspaceFormPaneLayout(
        modifier = Modifier.testTag("workflow_detail"),
        minimumBodyHeight = minimumBodyHeight,
        feedback = feedback,
        body = {
            val tabs: @Composable () -> Unit = {
                WorkflowTabs(tab, onTab, Modifier.onSizeChanged { tabsHeight = it.height })
            }
            LazyColumn(
                Modifier.fillMaxSize().onSizeChanged { listHeight = it.height },
                state = position,
                contentPadding = listPadding,
            ) {
                item(key = "header") { WorkflowDetailHeader(detail, model, state, editEnabled) }
                // Keep an action clear of the tabs even when the detail viewport is short.
                if (pinTabs) stickyHeader(key = "tabs") { tabs() }
                else item(key = "tabs") { tabs() }
                when (tab) {
                    WorkflowTab.Instructions -> {
                        item(key = "workflow_instructions_section") {
                            Column(bodyFade) {
                                WorkflowSectionHeader(
                                    workflowLabel(
                                        R.string.workflow_instructions_heading,
                                        R.string.skill_instructions_heading,
                                    ),
                                ) {
                                    if (state.contentEditable) {
                                        WorkflowEditorAction(
                                            R.string.workflow_edit_instructions,
                                            enabled = editEnabled,
                                            restoreFocus = sectionRevealed && restoreSectionAction,
                                            onFocusRestored = onEditorFocusRestored,
                                        ) {
                                            onEdit(detail.editableInstructions())
                                        }
                                    }
                                }
                                Text(
                                    detail.instruction?.takeIf { it.isNotBlank() }
                                        ?: stringResource(R.string.workflow_no_instructions),
                                    style = workflowBodyStyle(),
                                )
                            }
                        }
                        val complete = state.filesComplete
                        if (state.contentEditable || !detail.files.isNullOrEmpty()) {
                            item(key = "workflow_files_heading") {
                                Column(bodyFade.padding(top = 20.dp)) {
                                    WorkflowSectionHeader(R.string.workflow_files) {
                                        if (state.contentEditable)
                                            WorkflowUpload(
                                                detail,
                                                model,
                                                enabled = editEnabled && complete,
                                            )
                                    }
                                    if (!complete && state.detailReadStart == null)
                                        WorkflowNotice(
                                            workflowLabel(
                                                R.string.workflow_files_missing,
                                                R.string.skill_files_missing,
                                            ),
                                        )
                                }
                            }
                            items(detail.files.orEmpty(), key = { "file:" + it.path }) { file ->
                                Box(bodyFade) {
                                    WorkflowFileRow(
                                        model,
                                        state,
                                        detail,
                                        file.path,
                                        editEnabled && complete,
                                    )
                                }
                            }
                        }
                    }
                    WorkflowTab.Automations -> {
                        item(key = "workflow_trigger_rules_heading") {
                            Column(bodyFade) {
                                WorkflowSectionHeader(R.string.workflow_trigger_rules) {
                                    if (detail.canAddAutomation) {
                                        WorkflowEditorAction(
                                            R.string.workflow_add_automation,
                                            enabled = editEnabled,
                                            restoreFocus = sectionRevealed && restoreSectionAction,
                                            onFocusRestored = onEditorFocusRestored,
                                        ) {
                                            onEdit(
                                                WorkflowEdit.Rule(
                                                    null,
                                                    RuleFields(ScheduleFields(timezone)),
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (connectionFeedback != null)
                            item(key = "workflow_connections_read_feedback") {
                                Box(bodyFade) {
                                    WorkflowNotice(
                                        connectionFeedback,
                                        PaddingValues(bottom = 12.dp),
                                    )
                                }
                            }
                        if (detail.automations.isEmpty())
                            item(key = "workflow_no_rules") {
                                Box(bodyFade) {
                                    WorkflowSecondary(stringResource(R.string.workflow_no_rules))
                                }
                            }
                        itemsIndexed(detail.automations, key = { _, rule -> rule.id }) { index, rule
                            ->
                            // One card for all of them, each still its own list item.
                            Column(bodyFade.okouSurfaceCardSlice(index, detail.automations.size)) {
                                if (index > 0)
                                    OkouInsetDivider(startInset = OkouListDefaults.DividerInset)
                                Box(Modifier.padding(horizontal = OkouListDefaults.RowEdge)) {
                                    WorkflowRuleRow(
                                        workflowId = detail.id,
                                        rule = rule,
                                        namedSource = namedSources[rule.id],
                                        state = state,
                                        actionsEnabled = actionsEnabled && !handoffPending,
                                        timezone = timezone,
                                        onEdit = onEdit,
                                        restoreEditorFocus =
                                            ruleRevealed && targetRuleId == rule.id,
                                        onEditorFocusRestored = onEditorFocusRestored,
                                        onToggle = onToggle,
                                        onDelete = model::deleteAutomation,
                                        onViewConnection = onViewConnection,
                                        restoreConnectionFocus =
                                            connectionReturn?.ruleId == rule.id,
                                        onConnectionFocusRestored = onConnectionFocusRestored,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
    ) {
        WorkflowUseBar(
            wide = wide,
            enabled =
                actionsEnabled &&
                    command != null &&
                    (!handoffPending || keepUseFocus) &&
                    !state.writing,
            pending = keepUseFocus,
            notice =
                when {
                    command != null -> useError
                    detail.shadowedBy != null ->
                        workflowLabel(R.string.workflow_shadowed, R.string.skill_shadowed)
                    else -> R.string.workflow_command_unavailable
                },
            onUse = {
                command?.let(model::useTarget)?.let(onUse)
            },
            restoreFocus = restoreUseFocus,
            onFocusRestored = onUseFocusRestored,
        )
    }
}

@Composable
private fun WorkflowPendingDetail(
    wide: Boolean,
    failure: WorkflowReadFailure?,
    showSkeleton: Boolean,
    startupRecovery: (@Composable () -> Unit)?,
    feedback: @Composable () -> Unit,
) {
    val listPadding = workflowDetailPadding(wide)
    WorkspaceFormPaneLayout(
        minimumBodyHeight = 48.dp + listPadding.calculateBottomPadding(),
        feedback = feedback,
        body = {
            when (failure) {
                null -> {
                    if (startupRecovery != null) {
                        Box(Modifier.padding(horizontal = workspaceDetailHorizontalInset(wide))) {
                            startupRecovery()
                        }
                    } else if (showSkeleton) {
                        WorkflowDetailSkeleton(Modifier.padding(listPadding))
                    }
                }
                WorkflowReadFailure.Unavailable ->
                    WorkflowInitialReadError(
                        workflowLabel(R.string.workflow_unavailable, R.string.skill_unavailable),
                    )
                is WorkflowReadFailure.Failed ->
                    WorkflowReadFailureContent(
                        Modifier.fillMaxSize()
                            .padding(horizontal = workspaceDetailHorizontalInset(wide)),
                    )
            }
        },
    ) {
        WorkflowUseBar(wide = wide, enabled = false, onUse = {})
    }
}

@Composable
private fun WorkflowUseBar(
    wide: Boolean,
    enabled: Boolean,
    notice: Int? = null,
    restoreFocus: Boolean = false,
    pending: Boolean = false,
    onFocusRestored: () -> Unit = {},
    onUse: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = workspaceDetailHorizontalInset(wide), vertical = OkouSpace.sm),
        horizontalAlignment = Alignment.End,
    ) {
        if (notice != null) WorkflowNotice(notice, PaddingValues(bottom = 8.dp))
        val actionFocus = rememberWorkflowReturnFocus(restoreFocus, enabled, onFocusRestored)
        OkouActionButton(
            stringResource(R.string.workflow_use_in_chat),
            onUse,
            enabled = enabled && !pending,
            pending = enabled && pending,
            modifier = Modifier.focusRequester(actionFocus).testTag("workflow_use"),
        )
    }
}

@Composable
private fun WorkflowDetailHeader(
    detail: WorkflowDetail,
    model: WorkflowModel,
    state: WorkflowState,
    enabled: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(bottom = OkouSpace.xl)) {
        Row(Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                // The page's subject, as iOS titles a detail (Title 3, semibold).
                Text(
                    workflowDisplayTitle(detail.name, detail.displayName),
                    Modifier.semantics { heading() }.testTag("workflow_detail_title"),
                    style = workflowDetailTitleStyle(),
                )
                detail.description
                    ?.takeIf { it.isNotBlank() }
                    ?.let {
                        Text(
                            it,
                            Modifier.padding(top = OkouSpace.sm),
                            color = colors.onSurfaceVariant,
                            style = workflowBodyStyle(),
                        )
                    }
            }
            if (detail.canManage) WorkflowOwnerActions(model, state, detail, enabled)
        }
        FlowRow(
            Modifier.padding(top = OkouSpace.md),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            // A neutral fill on white, never a tonal tint.
            Text(
                "/${detail.name}",
                Modifier.background(colors.surfaceContainerHigh, MaterialTheme.shapes.small)
                    .padding(horizontal = OkouSpace.sm, vertical = OkouSpace.xs),
                color = colors.onSurface,
                style = MaterialTheme.typography.bodySmall,
            )
            WorkflowSecondary(
                stringResource(
                    when {
                        detail.visibility == WorkflowDetailVisibility.PRIVATE ->
                            UiR.string.okou_access_only_me
                        detail.canManage -> R.string.workflow_shared_manageable
                        state.contentEditable -> R.string.workflow_shared_editable
                        else -> R.string.workflow_shared_usable
                    },
                ),
                small = true,
            )
        }
    }
}

@Composable
private fun WorkflowSectionHeader(label: Int, action: (@Composable () -> Unit)? = null) {
    FlowRow(
        Modifier.fillMaxWidth().padding(bottom = OkouSpace.sm),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        // iOS `okouSectionHeader()`: subheadline medium in the text colour.
        Text(
            stringResource(label),
            Modifier.weight(1f).semantics { heading() },
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.titleSmall,
        )
        action?.invoke()
    }
}

@Composable
internal fun rememberWorkflowReturnFocus(
    restoreFocus: Boolean,
    enabled: Boolean,
    onFocusRestored: () -> Unit,
): FocusRequester {
    val input = LocalInputModeManager.current
    val focus = remember { FocusRequester() }
    LaunchedWhenInteractive(restoreFocus, enabled) {
        if (restoreFocus && enabled && focus.restoreFocusIfKeyboard(input)) {
            onFocusRestored()
        }
    }
    return focus
}

@Composable
internal fun WorkflowAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    @StringRes pendingStatus: Int? = null,
    showPendingProgress: Boolean = true,
) {
    val isPending = pendingStatus != null
    val showProgress = isPending && showPendingProgress
    val pendingSemantics =
        if (pendingStatus != null) {
            val status = stringResource(pendingStatus)
            Modifier.semantics {
                contentDescription = label
                stateDescription = status
                if (showProgress) liveRegion = LiveRegionMode.Polite
                disabled()
            }
        } else Modifier
    // Keep the initiating keyboard target while the model confirms the change.
    OkouActionSurface(
        onClick = onClick,
        modifier = modifier.then(pendingSemantics),
        enabled = enabled && !isPending,
        treatment = OkouActionTreatment.Outline,
        pending = enabled && isPending,
        announcePending = false,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                label,
                modifier = if (isPending) Modifier.clearAndSetSemantics {} else Modifier,
                color = if (showProgress) Color.Transparent else Color.Unspecified,
                textAlign = TextAlign.Center,
            )
            if (showProgress) {
                // Keep button measurement tied to the label while the request is pending.
                Box(Modifier.matchParentSize().wrapContentSize(unbounded = true)) {
                    OkouCircularProgressIndicator(
                        Modifier.size(16.dp).clearAndSetSemantics {},
                        color = LocalContentColor.current,
                        strokeWidth = 2.dp,
                    )
                }
            }
        }
    }
}

@Composable
internal fun WorkflowSecondary(text: String, small: Boolean = false) {
    Text(
        text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style =
            if (small) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun WorkflowPlaceholder(label: Int) {
    WorkspaceDetailEmptyPlaceholder(label)
}

private const val DIRECTORY_READ_FEEDBACK = "workflow_directory_read_feedback"

@Composable
private fun KeepWorkflowReadStart(position: LazyListState, hasFeedback: Boolean) {
    val previous = remember(position) { mutableStateOf(hasFeedback) }
    SideEffect {
        if (previous.value != hasFeedback) {
            // Rows keep their keyed offset mid-list. A reader at the top sees new feedback.
            if (!position.canScrollBackward) position.requestScrollToItem(0)
            previous.value = hasFeedback
        }
    }
}

@Composable
internal fun WorkflowInitialReadError(label: Int) {
    WorkflowNotice(label, PaddingValues(start = 16.dp, top = 24.dp, end = 16.dp))
}

@Composable
internal fun WorkflowReadFailureContent(modifier: Modifier) {
    ContentReadFailure(
        UiR.string.chat_list_first_load_failed,
        modifier.fillMaxWidth().testTag("workflow_read_failure"),
    )
}

@Composable
internal fun WorkflowNotice(label: Int, padding: PaddingValues = PaddingValues(vertical = 4.dp)) {
    ContentReadFeedback(label, Modifier.padding(padding))
}

@Composable
internal fun WorkflowStatus(
    label: String,
    color: Color,
    textColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    // iOS `ComputerStatus`: a 6 dp status dot beside a footnote that names the state.
    Row(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(OkouSpace.six).background(color, CircleShape))
        Text(label, style = MaterialTheme.typography.bodySmall, color = textColor)
    }
}

@Composable internal fun workflowBodyStyle() = MaterialTheme.typography.bodyLarge

/** iOS Title 3: the subject of a detail or an editor page. */
internal fun workflowDetailTitleStyle() = okouTitle3(GeistFontFamily)

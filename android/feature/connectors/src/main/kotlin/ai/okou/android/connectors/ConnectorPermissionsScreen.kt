package ai.okou.android.connectors

import ai.okou.android.CommittedSearchInput
import ai.okou.android.ContentEmpty
import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PaneReadSnackbarHost
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.okouFoldTurn
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.connectors.R
import ai.okou.android.formatRemainingDuration
import ai.okou.android.isShortWindowHeight
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.pageBottomInset
import ai.okou.android.pageGround
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberExpiryClock
import ai.okou.android.rememberPageBottomInset
import ai.okou.android.rememberPaneReadFeedback
import ai.okou.android.searchClearAction
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.time.Instant

@Composable
internal fun ConnectorPermissionsScreen(
    model: ConnectorModel?,
    state: ConnectorUiState,
    actionsEnabled: Boolean,
    now: Instant,
    canApply: Boolean,
    onClose: () -> Unit,
    pendingExit: (() -> Unit)? = null,
    onDismissPendingExit: () -> Unit = {},
) {
    val catalog = state.permissions.data
    val grants = state.permissionGrants.data
    val access = state.permissionAccess
    val readOnly = access != ConnectorPermissionAccess.Editable
    val saving = state.permissionSave == ConnectorPermissionSave.Saving
    val accountsKnown = access != ConnectorPermissionAccess.Pending
    val ready = catalog != null && accountsKnown && (readOnly || grants != null)
    val draft = state.permissionDraft
    val editable = actionsEnabled && model != null && ready && !readOnly
    val canReset = editable && draft.canReset(catalog, state.confirmedPermissionGrants)
    var confirmDiscard by remember { mutableStateOf(false) }
    LaunchedEffect(canApply) { if (!canApply) confirmDiscard = false }
    LaunchedWhenInteractive(pendingExit, catalog, canApply) {
        if (pendingExit != null && (catalog == null || !canApply)) onDismissPendingExit()
    }
    val announcements = remember(model) { PaneReadAnnouncements() }
    val notices =
        listOfNotNull(
            state.permissions.notice().takeIf { ready },
            state.permissionGrants.notice().takeIf { ready && !readOnly },
        )
    val snackbar = rememberPaneReadFeedback(announcements, notices)
    fun close() {
        if (saving) return
        if (canApply) confirmDiscard = true else onClose()
    }
    LiveDestinationBackHandler(enabled = canApply || saving, onBack = ::close)
    val read =
        when {
            catalog == null -> state.permissions
            !accountsKnown -> state.accounts
            else -> state.permissionGrants
        }
    val search = remember { CommittedSearchInput() }
    val list = rememberLazyListState()
    val searchFocus = remember { FocusRequester() }
    val clearSearch =
        searchClearAction(searchFocus) {
            if (search.clear()) list.requestScrollToItem(0)
        }
    ObserveCommittedSearchInput(search.state, search::onComposingChange) {
        if (search.commit(it)) list.requestScrollToItem(0)
    }
    Column(
        Modifier.fillMaxSize()
            .pageGround(LocalOkouColors.current.groupedBackground)
            .testTag("connector-permissions-screen"),
    ) {
        WorkspaceDetailTopBar(
            stringResource(R.string.connector_permissions),
            modifier = Modifier.testTag("connector-permissions-top-bar"),
            onBack = ::close,
            backEnabled = !saving,
            wrapTitle = true,
            containerColor = LocalOkouColors.current.groupedBackground,
        )
        if (ready || read.failure == null) {
            WorkspaceSearchInput(
                search.state,
                stringResource(R.string.connector_permissions_search),
                onClear = clearSearch,
                enabled = ready,
                modifier =
                    Modifier.align(Alignment.CenterHorizontally)
                        .widthIn(max = 720.dp)
                        .fillMaxWidth()
                        .padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 8.dp)
                        .focusRequester(searchFocus),
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            if (ready) {
                ConnectorPermissionList(
                    catalog,
                    draft,
                    if (readOnly) emptyMap() else grants.orEmpty(),
                    now,
                    readOnly,
                    list = list,
                    query = search.committedText.trim(),
                    clearSearch = clearSearch,
                    grantAccessLost = access == ConnectorPermissionAccess.Denied,
                    editingEnabled = editable && !saving,
                    change = { permissions, choice ->
                        model?.editPermissions(permissions, choice)
                    },
                    reset = if (editable) model::resetPermissions else null,
                    resetEnabled = canReset && !saving,
                    readFeedback = { PaneReadSnackbarHost(snackbar) },
                    footer =
                        if (!editable) null
                        else
                            ({
                                ConnectorPermissionFooter(
                                    state.permissionSave,
                                    canApply,
                                    ::close,
                                    { model.savePermissions() },
                                )
                            }),
                )
            } else {
                val failure = read.failure
                if (failure != null) {
                    val unavailable = failure == ConnectorReadFailure.Unavailable
                    ConnectorReadFailureContent(
                        failure,
                        R.string.connector_permissions_failed,
                        Modifier.widthIn(max = 720.dp)
                            .fillMaxWidth()
                            .let { if (unavailable) it else it.fillMaxSize() }
                            .pageBottomInset()
                            .padding(horizontal = 16.dp),
                    )
                } else if (rememberContentReadSkeleton(read.startedAt)) {
                    PermissionListSkeleton()
                }
                PaneReadSnackbarHost(
                    snackbar,
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                )
            }
        }
    }
    if (
        LocalDestinationInteractive.current &&
            (confirmDiscard || pendingExit != null) &&
            canApply &&
            catalog != null
    ) {
        OkouConfirmationDialog(
            title = stringResource(UiR.string.workflow_discard_title),
            confirm = stringResource(UiR.string.workflow_discard),
            dismissLabel = stringResource(UiR.string.workflow_keep_editing),
            onDismiss = {
                confirmDiscard = false
                onDismissPendingExit()
            },
            onConfirm = {
                confirmDiscard = false
                onDismissPendingExit()
                val current = model?.uiState?.value ?: return@OkouConfirmationDialog
                if (
                    current.target == state.target &&
                        current.permissionSave != ConnectorPermissionSave.Saving &&
                        model.hasPendingPermissionChanges()
                ) {
                    onClose()
                    pendingExit?.invoke()
                }
            },
            destructive = true,
        ) {
            Text(stringResource(UiR.string.workflow_discard_detail, catalog.label))
        }
    }
}

@Composable
private fun PermissionScopeRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = OkouControl.minimumTarget)
            .padding(start = OkouSpace.lg, end = OkouSpace.xs),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun PermissionListSkeleton() {
    val label = stringResource(R.string.connector_loading_permissions)
    val type = MaterialTheme.typography
    Column(
        Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = OkouSpace.lg).semantics {
            contentDescription = label
        },
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        PermissionScopeRow {
            OkouSkeletonLine(
                type.bodySmall.lineHeight,
                Modifier.weight(1f),
                Modifier.fillMaxWidth(.85f),
            )
            OkouSkeletonLine(
                type.labelLarge.lineHeight,
                Modifier.size(64.dp, OkouControl.minimumTarget),
            )
        }
        repeat(3) { index ->
            OkouSegmentedItem(
                position = SegmentedRowPosition(index, 3),
                applyRowPadding = false,
                supportingContent = {
                    OkouSkeletonLine(type.bodyMedium.lineHeight, Modifier.fillMaxWidth(.8f))
                },
                trailingContent = { OkouSkeletonBlock(Modifier.size(OkouIconSize.inline)) },
            ) {
                OkouSkeletonLine(type.bodyLarge.lineHeight, Modifier.fillMaxWidth(.5f))
            }
        }
    }
}

@Composable
private fun ConnectorPermissionList(
    catalog: ConnectorPermissionCatalog,
    draft: ConnectorFirewallDraft,
    grants: Map<String, ConnectorPermissionGrant>,
    now: Instant,
    readOnly: Boolean,
    list: LazyListState,
    query: String,
    clearSearch: () -> Unit,
    grantAccessLost: Boolean,
    editingEnabled: Boolean,
    change: (List<String>, ConnectorFirewallChoice) -> Unit,
    reset: (() -> Unit)?,
    resetEnabled: Boolean,
    readFeedback: @Composable () -> Unit,
    footer: (@Composable () -> Unit)?,
) {
    val groups = catalog.groups
    val expanded = remember { mutableStateMapOf<String?, Boolean>() }
    val otherEndpoints =
        ConnectorPermission(
            OTHER_CONNECTOR_ENDPOINTS,
            stringResource(R.string.connector_permissions_other_endpoints_copy),
        )
    val otherLabel = stringResource(R.string.connector_permissions_other_endpoints)
    val filtered =
        remember(catalog, query) {
            if (query.isEmpty()) catalog.permissions
            else
                catalog.permissions.filter {
                    it.name.contains(query, ignoreCase = true) ||
                        it.description?.contains(query, ignoreCase = true) == true
                }
        }
    val showOther =
        catalog.supports(OTHER_CONNECTOR_ENDPOINTS) &&
            (query.isEmpty() ||
                otherLabel.contains(query, ignoreCase = true) ||
                otherEndpoints.description?.contains(query, ignoreCase = true) == true)
    val rules =
        remember(catalog, draft, grants, now) {
            (catalog.permissions.map { it.name } + OTHER_CONNECTOR_ENDPOINTS).associateWith {
                draft.rule(catalog, grants, it, now)
            }
        }
    Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
        val bottomInset = rememberPageBottomInset()
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).then(bottomInset.modifier)) {
            val viewport = maxHeight - bottomInset.height
            val inlineFooter = isShortWindowHeight() || viewport < 240.dp
            val pinnedFooter = footer.takeUnless { inlineFooter }
            Column( // A pinned footer keeps the gesture bar clear; otherwise the list runs under
                // it.
                if (pinnedFooter != null) Modifier.fillMaxSize().pageBottomInset()
                else Modifier.fillMaxSize(),
            ) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = list,
                        modifier = Modifier.fillMaxSize().testTag("connector-permissions-list"),
                        contentPadding =
                            if (pinnedFooter != null)
                                PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp)
                            else bottomInset.contentPadding(bottom = 12.dp, horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                    ) {
                        item("permission-scope") {
                            // As iOS's first row: what the policies cover on the row text's edge,
                            // and Reset at the end of the same line.
                            PermissionScopeRow {
                                Text(
                                    stringResource(
                                        when {
                                            grantAccessLost -> R.string.connector_permissions_failed
                                            readOnly -> R.string.connector_permissions_read_only
                                            else -> R.string.connector_permissions_scope
                                        },
                                    ),
                                    Modifier.weight(1f).let { modifier ->
                                        if (grantAccessLost) {
                                            modifier.semantics {
                                                liveRegion = LiveRegionMode.Polite
                                            }
                                        } else modifier
                                    },
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (reset != null)
                                    OkouActionButton(
                                        stringResource(R.string.connector_permissions_reset),
                                        reset,
                                        enabled = resetEnabled,
                                        treatment = OkouActionTreatment.Text,
                                    )
                            }
                        }
                        when {
                            query.isNotEmpty() && filtered.isEmpty() && !showOther ->
                                item("permission-empty") {
                                    ContentEmpty(
                                        UiR.string.chat_search_no_results,
                                        viewport,
                                        Modifier.fillMaxWidth(),
                                        illustrationLayout = ContentIllustrationLayout.Section,
                                        action = {
                                            OkouActionButton(
                                                label =
                                                    stringResource(UiR.string.chat_search_clear),
                                                onClick = clearSearch,
                                                treatment = OkouActionTreatment.Outline,
                                            )
                                        },
                                    )
                                }
                            query.isNotEmpty() ->
                                permissionRows(
                                    filtered,
                                    rules,
                                    now,
                                    readOnly,
                                    editingEnabled,
                                    change,
                                )
                            groups != null -> {
                                groups.forEachIndexed { index, group ->
                                    val category = group.category
                                    val isExpanded = expanded[category] ?: (groups.size == 1)
                                    item(
                                        category?.let { "permission-group:$it" }
                                            ?: "permission-group-other",
                                    ) {
                                        val title =
                                            category
                                                ?: stringResource(
                                                    R.string.connector_permissions_other,
                                                )
                                        val names = group.permissions.map { it.name }
                                        PermissionGroupHeader(
                                            title,
                                            policySummary(names, rules),
                                            isExpanded,
                                            editingEnabled,
                                            readOnly,
                                            toggle = { expanded[category] = !isExpanded },
                                            batch = { change(names, it) },
                                            topPadding =
                                                if (index == 0) 0.dp
                                                else 12.dp - ListItemDefaults.SegmentedGap,
                                        )
                                    }
                                    if (isExpanded) {
                                        permissionRows(
                                            group.permissions,
                                            rules,
                                            now,
                                            readOnly,
                                            editingEnabled,
                                            change,
                                        )
                                    }
                                }
                            }
                            else -> {
                                if (!readOnly && filtered.size > 1) {
                                    item("permission-bulk") {
                                        val names = filtered.map { it.name }
                                        ConnectorPolicyMenuRow(
                                            enabled = editingEnabled,
                                            supportingContent = {
                                                Text(stringResource(policySummary(names, rules)))
                                            },
                                            separatorBefore = ConnectorFirewallChoice.Deny.ordinal,
                                            items = { dismiss ->
                                                permissionMenuItems(dismiss, null) {
                                                    change(names, it)
                                                }
                                            },
                                            segmented = SegmentedRowPosition(0, 1),
                                        ) {
                                            Text(stringResource(R.string.connector_permissions_all))
                                        }
                                    }
                                }
                                permissionRows(
                                    filtered,
                                    rules,
                                    now,
                                    readOnly,
                                    editingEnabled,
                                    change,
                                )
                            }
                        }
                        if (showOther) {
                            item("permission-other") {
                                Box(Modifier.padding(top = 12.dp)) {
                                    PermissionRow(
                                        otherLabel,
                                        otherEndpoints,
                                        rules.getValue(OTHER_CONNECTOR_ENDPOINTS),
                                        now,
                                        readOnly,
                                        editingEnabled,
                                        SegmentedRowPosition(0, 1),
                                        change,
                                    )
                                }
                            }
                        }
                        if (inlineFooter && footer != null) item("permission-actions") { footer() }
                    }
                    Box(
                        Modifier.align(Alignment.BottomCenter)
                            .pageBottomInset()
                            .padding(bottom = 8.dp),
                    ) {
                        readFeedback()
                    }
                }
                pinnedFooter?.invoke()
            }
        }
    }
}

private fun LazyListScope.permissionRows(
    permissions: List<ConnectorPermission>,
    rules: Map<String, ConnectorFirewallRule>,
    now: Instant,
    readOnly: Boolean,
    editingEnabled: Boolean,
    change: (List<String>, ConnectorFirewallChoice) -> Unit,
) {
    itemsIndexed(permissions, key = { _, item -> "permission:${item.name}" }) { index, permission ->
        PermissionRow(
            permission.name,
            permission,
            rules.getValue(permission.name),
            now,
            readOnly,
            editingEnabled,
            SegmentedRowPosition(index, permissions.size),
            change,
        )
    }
}

@Composable
private fun PermissionGroupHeader(
    title: String,
    @StringRes summary: Int,
    expanded: Boolean,
    editingEnabled: Boolean,
    readOnly: Boolean,
    toggle: () -> Unit,
    batch: (ConnectorFirewallChoice) -> Unit,
    topPadding: Dp,
) {
    val expansion =
        stringResource(if (expanded) UiR.string.okou_expanded else UiR.string.okou_collapsed)
    Row(Modifier.padding(top = topPadding), verticalAlignment = Alignment.CenterVertically) {
        ConnectorNavigationRow(
            onClick = toggle,
            modifier =
                Modifier.weight(1f).semantics {
                    heading()
                    stateDescription = expansion
                },
            supportingContent = { Text(stringResource(summary)) },
            trailingContent = {
                // iOS's fold chevron: 16dp in the quiet mark grey.
                Icon(
                    painterResource(UiR.drawable.okou_ic_expand_more),
                    null,
                    modifier = Modifier.size(OkouIconSize.inline).okouFoldTurn(expanded, 180f),
                    tint = LocalOkouColors.current.quietMark,
                )
            },
        ) {
            Text(title)
        }
        if (!readOnly) {
            Box {
                SettingsMenuTrigger(
                    enabled = editingEnabled,
                    menu = { menuExpanded, dismiss ->
                        WorkspaceMenu(
                            expanded = menuExpanded,
                            items =
                                if (menuExpanded) permissionMenuItems(dismiss, null, batch)
                                else emptyList(),
                            close = dismiss,
                            separatorBefore = ConnectorFirewallChoice.Deny.ordinal,
                        )
                    },
                ) { trigger, open ->
                    IconButton(open, modifier = trigger, enabled = editingEnabled) {
                        Icon(
                            painterResource(UiR.drawable.okou_ic_more_vert),
                            stringResource(R.string.connector_permissions_group_actions, title),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    permission: ConnectorPermission,
    rule: ConnectorFirewallRule,
    now: Instant,
    readOnly: Boolean,
    editingEnabled: Boolean,
    position: SegmentedRowPosition,
    change: (List<String>, ConnectorFirewallChoice) -> Unit,
) {
    val label =
        when {
            rule.choice != null -> stringResource(rule.choice.label)
            rule.expiresAt != null && rule.policy == ConnectorFirewallPolicy.Allow ->
                stringResource(
                    UiR.string.okou_access_timed,
                    formatRemainingDuration(
                        LocalConfiguration.current.locales[0],
                        rule.expiresAt - now,
                    ),
                )
            else ->
                stringResource(
                    when (rule.policy) {
                        ConnectorFirewallPolicy.Allow -> UiR.string.okou_access_allow_always
                        ConnectorFirewallPolicy.Deny -> UiR.string.access_deny
                        ConnectorFirewallPolicy.Ask -> UiR.string.okou_access_ask_each_time
                    },
                )
        }
    val selected =
        rule.choice
            ?: when {
                rule.expiresAt != null -> null
                rule.policy == ConnectorFirewallPolicy.Allow -> ConnectorFirewallChoice.AllowAlways
                rule.policy == ConnectorFirewallPolicy.Deny -> ConnectorFirewallChoice.Deny
                else -> null
            }
    val supporting: @Composable () -> Unit = {
        Column {
            if (!permission.description.isNullOrBlank()) Text(permission.description)
            Text(label)
        }
    }
    if (readOnly) {
        OkouSegmentedItem(
            position = position,
            applyRowPadding = false,
            supportingContent = supporting,
            content = { PermissionTitle(title) },
        )
    } else {
        ConnectorPolicyMenuRow(
            enabled = editingEnabled,
            supportingContent = supporting,
            separatorBefore = ConnectorFirewallChoice.Deny.ordinal,
            items = { dismiss ->
                permissionMenuItems(dismiss, selected) { change(listOf(permission.name), it) }
            },
            segmented = position,
        ) {
            PermissionTitle(title)
        }
    }
}

@Composable
private fun PermissionTitle(title: String) {
    Text(title, style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Simple))
}

@Composable
private fun ConnectorPermissionFooter(
    status: ConnectorPermissionSave,
    canApply: Boolean,
    cancel: () -> Unit,
    apply: () -> Unit,
) {
    // iOS `ComposerConnectorPermissions`' bottom bar: Cancel and Apply on the page colour with
    // 16dp × 8dp padding and no rule above.
    val applyLabel = stringResource(R.string.connector_permissions_apply)
    val savingLabel = stringResource(UiR.string.settings_saving)
    val saving = status == ConnectorPermissionSave.Saving
    val error =
        when (status) {
            ConnectorPermissionSave.Failed -> R.string.connector_permissions_save_failed
            ConnectorPermissionSave.CatalogChanged -> R.string.connector_permissions_catalog_changed
            else -> null
        }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Box(Modifier.fillMaxWidth().okouAnimateContentSize()) {
            if (error != null) {
                Text(
                    stringResource(error),
                    modifier =
                        Modifier.padding(bottom = 8.dp).semantics {
                            liveRegion = LiveRegionMode.Polite
                        },
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        OkouFormActions(
            cancelLabel = stringResource(UiR.string.settings_cancel),
            confirmLabel = if (saving) savingLabel else applyLabel,
            cancel = cancel,
            confirm = apply,
            confirmEnabled = canApply,
            cancelEnabled = !saving,
            confirmLayoutLabels = listOf(applyLabel, savingLabel),
            confirmPending = saving,
        )
    }
}

@Composable
private fun permissionMenuItems(
    dismiss: () -> Unit,
    selected: ConnectorFirewallChoice?,
    change: (ConnectorFirewallChoice) -> Unit,
): List<WorkspaceMenuItem> =
    ConnectorFirewallChoice.entries.map { choice ->
        WorkspaceMenuItem(
            stringResource(choice.label),
            selected = selected?.let { it == choice },
            key = choice,
        ) {
            dismiss()
            change(choice)
        }
    }

private val ConnectorFirewallChoice.label: Int
    @StringRes
    get() =
        when (this) {
            ConnectorFirewallChoice.AllowAlways -> UiR.string.okou_access_allow_always
            ConnectorFirewallChoice.AllowHour -> UiR.string.okou_access_allow_hour
            ConnectorFirewallChoice.AllowDay -> UiR.string.okou_access_allow_day
            ConnectorFirewallChoice.AllowWeek -> UiR.string.okou_access_allow_week
            ConnectorFirewallChoice.Deny -> UiR.string.access_deny
        }

@StringRes
private fun policySummary(names: List<String>, rules: Map<String, ConnectorFirewallRule>): Int =
    when (names.map { rules.getValue(it).policy }.distinct().singleOrNull()) {
        ConnectorFirewallPolicy.Allow -> R.string.connector_permissions_allowed
        ConnectorFirewallPolicy.Deny -> R.string.connector_permissions_denied
        ConnectorFirewallPolicy.Ask -> UiR.string.okou_access_ask_each_time
        null -> R.string.connector_permissions_mixed
    }

@Composable
fun rememberConnectorPermissionTime(grants: Map<String, ConnectorPermissionGrant>?): Instant {
    val expiries = remember(grants) { grants.orEmpty().values.mapNotNull { it.expiresAt } }
    return rememberExpiryClock(expiries)
}

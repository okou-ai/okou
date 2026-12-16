package ai.okou.android.connectors

import ai.okou.android.CommittedSearchInput
import ai.okou.android.ContentEmpty
import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouMotion
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R
import ai.okou.android.isShortWindowHeight
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberReducedMotion
import ai.okou.android.searchClearAction
import ai.okou.android.workspaceSegmentedListItemColors
import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.delay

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
    val canReset = editable && draft.canReset(catalog, state.confirmedPermissionGrants, now)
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
    val resumed = rememberDestinationResumed()
    SideEffect { if (resumed) announcements.retain(notices.map { it.round }) }

    fun close() {
        if (saving) return
        if (canApply) confirmDiscard = true else onClose()
    }

    LiveDestinationBackHandler(enabled = canApply || saving, onBack = ::close)
    Column(Modifier.fillMaxSize().testTag("connector-permissions-screen")) {
        WorkspaceDetailTopBar(
            stringResource(R.string.connector_permissions),
            onBack = ::close,
            backEnabled = !saving,
            wrapTitle = true,
            actions =
                if (!editable) null
                else
                    ({
                        Box {
                            SettingsMenuTrigger(
                                enabled = !saving,
                                menu = { menuExpanded, dismiss ->
                                    WorkspaceMenu(
                                        expanded = menuExpanded,
                                        items =
                                            if (!menuExpanded) emptyList()
                                            else
                                                listOf(
                                                    WorkspaceMenuItem(
                                                        stringResource(
                                                            R.string.connector_permissions_reset,
                                                        ),
                                                        enabled = canReset,
                                                    ) {
                                                        dismiss()
                                                        model.resetPermissions()
                                                    },
                                                ),
                                        close = dismiss,
                                    )
                                },
                            ) { trigger, open ->
                                IconButton(open, modifier = trigger, enabled = !saving) {
                                    Icon(
                                        painterResource(UiR.drawable.okou_ic_more_horiz),
                                        stringResource(UiR.string.chat_more_actions),
                                    )
                                }
                            }
                        }
                    }),
        )
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            if (ready) {
                ConnectorPermissionList(
                    catalog,
                    draft,
                    if (readOnly) emptyMap() else grants.orEmpty(),
                    now,
                    readOnly,
                    grantAccessLost = access == ConnectorPermissionAccess.Denied,
                    editingEnabled = editable && !saving,
                    change = { permissions, choice ->
                        model?.editPermissions(permissions, choice)
                    },
                    readFeedback = { ConnectorReadFeedbackHost(notices, announcements) },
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
                val read =
                    when {
                        catalog == null -> state.permissions
                        !accountsKnown -> state.accounts
                        else -> state.permissionGrants
                    }
                val failure = read.failure
                if (failure != null) {
                    val unavailable = failure == ConnectorReadFailure.Unavailable
                    ConnectorReadFailureContent(
                        failure,
                        R.string.connector_permissions_failed,
                        Modifier.widthIn(max = 720.dp)
                            .fillMaxWidth()
                            .let { if (unavailable) it else it.fillMaxSize() }
                            .padding(horizontal = 16.dp),
                    )
                } else {
                    Box(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(16.dp)) {
                        ConnectorSkeleton(
                            stringResource(R.string.connector_loading_permissions),
                            rows = 3,
                            visible = rememberContentReadSkeleton(read.startedAt),
                        )
                    }
                }
            }
        }
    }
    if (
        LocalDestinationInteractive.current &&
            (confirmDiscard || pendingExit != null) &&
            catalog != null
    ) {
        OkouConfirmationDialog(
            title = stringResource(UiR.string.workflow_discard_title),
            confirm = stringResource(UiR.string.workflow_discard),
            onDismiss = {
                confirmDiscard = false
                onDismissPendingExit()
            },
            onConfirm = {
                confirmDiscard = false
                onDismissPendingExit()
                onClose()
                pendingExit?.invoke()
            },
            destructive = true,
        ) {
            Text(stringResource(UiR.string.workflow_discard_detail, catalog.label))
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
    grantAccessLost: Boolean,
    editingEnabled: Boolean,
    change: (List<String>, ConnectorFirewallChoice) -> Unit,
    readFeedback: @Composable () -> Unit,
    footer: (@Composable () -> Unit)?,
) {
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
    val query = search.committedText.trim()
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
        query.isEmpty() ||
            otherLabel.contains(query, ignoreCase = true) ||
            otherEndpoints.description?.contains(query, ignoreCase = true) == true
    val rules =
        remember(catalog, draft, grants, now) {
            (catalog.permissions.map { it.name } + OTHER_CONNECTOR_ENDPOINTS).associateWith {
                draft.rule(catalog, grants, it, now)
            }
        }
    Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
        WorkspaceSearchInput(
            search.state,
            stringResource(R.string.connector_permissions_search),
            onClear = clearSearch,
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .focusRequester(searchFocus),
        )
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val viewport = maxHeight
            val inlineFooter = isShortWindowHeight() || viewport < 240.dp
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = list,
                        modifier = Modifier.fillMaxSize().testTag("connector-permissions-list"),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                    ) {
                        item("permission-scope") {
                            Text(
                                stringResource(
                                    when {
                                        grantAccessLost -> R.string.connector_permissions_failed
                                        readOnly -> R.string.connector_permissions_read_only
                                        else -> R.string.connector_permissions_scope
                                    },
                                ),
                                Modifier.padding(bottom = 12.dp).let { modifier ->
                                    if (grantAccessLost) {
                                        modifier.semantics { liveRegion = LiveRegionMode.Polite }
                                    } else modifier
                                },
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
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
                                            TextButton(onClick = clearSearch) {
                                                Text(stringResource(R.string.connector_clear))
                                            }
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
                    Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)) {
                        readFeedback()
                    }
                }
                if (!inlineFooter && footer != null) footer()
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
        stringResource(
            if (expanded) R.string.connector_permissions_expanded
            else R.string.connector_permissions_collapsed,
        )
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
                Icon(
                    painterResource(UiR.drawable.okou_ic_expand_more),
                    null,
                    modifier = Modifier.rotate(if (expanded) 180f else 0f),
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
                            painterResource(UiR.drawable.okou_ic_more_horiz),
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
                    R.string.connector_access_timed,
                    formatConnectorPolicyDuration(
                        LocalConfiguration.current.locales[0],
                        rule.expiresAt - now,
                    ),
                )
            else ->
                stringResource(
                    when (rule.policy) {
                        ConnectorFirewallPolicy.Allow -> R.string.connector_access_allow_always
                        ConnectorFirewallPolicy.Deny -> R.string.connector_access_deny
                        ConnectorFirewallPolicy.Ask -> R.string.connector_permissions_ask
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
        SegmentedListItem(
            shapes = ListItemDefaults.segmentedShapes(position.index, position.count),
            modifier = Modifier.fillMaxWidth(),
            colors = workspaceSegmentedListItemColors(),
            supportingContent = supporting,
            content = { PermissionTitle(title) },
        )
    } else {
        ConnectorPolicyMenuRow(
            enabled = editingEnabled,
            showExpandIcon = true,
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
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    val applyLabel = stringResource(R.string.connector_permissions_apply)
    val savingLabel = stringResource(UiR.string.settings_saving)
    val saving = status == ConnectorPermissionSave.Saving
    val error =
        when (status) {
            ConnectorPermissionSave.Failed -> R.string.connector_permissions_save_failed
            ConnectorPermissionSave.CatalogChanged -> R.string.connector_permissions_catalog_changed
            else -> null
        }
    val statusMotion =
        if (rememberReducedMotion()) Modifier
        else Modifier.animateContentSize(OkouMotion.ContentSize)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Box(Modifier.fillMaxWidth().then(statusMotion)) {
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
            confirmEnabled = canApply && !saving,
            cancelEnabled = !saving,
            confirmLayoutLabels = listOf(applyLabel, savingLabel),
            keepConfirmFocusWhilePending = true,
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
            ConnectorFirewallChoice.AllowAlways -> R.string.connector_access_allow_always
            ConnectorFirewallChoice.AllowHour -> R.string.connector_access_allow_hour
            ConnectorFirewallChoice.AllowDay -> R.string.connector_access_allow_day
            ConnectorFirewallChoice.AllowWeek -> R.string.connector_access_allow_week
            ConnectorFirewallChoice.Deny -> R.string.connector_access_deny
        }

@StringRes
private fun policySummary(
    names: List<String>,
    rules: Map<String, ConnectorFirewallRule>,
): Int =
    when (names.map { rules.getValue(it).policy }.distinct().singleOrNull()) {
        ConnectorFirewallPolicy.Allow -> R.string.connector_permissions_allowed
        ConnectorFirewallPolicy.Deny -> R.string.connector_permissions_denied
        ConnectorFirewallPolicy.Ask -> R.string.connector_permissions_ask
        null -> R.string.connector_permissions_mixed
    }

@Composable
fun rememberConnectorPermissionTime(
    grants: Map<String, ConnectorPermissionGrant>?,
): Instant {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val now by
        produceState(Clock.System.now(), grants, lifecycle) {
            val expiries = grants.orEmpty().values.mapNotNull { it.expiresAt }
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                value = Clock.System.now()
                while (true) {
                    val expiry = expiries.filter { it > value }.minOrNull() ?: break
                    delay(minOf(1.minutes, expiry - value))
                    value = Clock.System.now()
                }
            }
        }
    return now
}

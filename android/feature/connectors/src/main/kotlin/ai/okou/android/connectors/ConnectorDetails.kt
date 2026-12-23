package ai.okou.android.connectors

import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PaneReadFeedback
import ai.okou.android.PaneReadSnackbarHost
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.ShareLinkChoice
import ai.okou.android.ShareLinkNote
import ai.okou.android.ShareLinkScopeChoices
import ai.okou.android.WorkspaceDetailMaxContentWidth
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R
import ai.okou.android.isShortWindowHeight
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.workspaceDetailHorizontalInset
import ai.okou.android.workspaceDetailTopPadding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private enum class ConnectorPanel {
    Account,
    Authorize,
    NameAccount,
    Share,
}

private data class CustomShareSession(
    val connectorId: String,
    val connectorName: String,
    val initialMode: CustomConnectorAccessMode,
)

@Composable
fun ConnectorDetails(
    model: ConnectorModel?,
    state: ConnectorUiState,
    preview: ConnectorEntry?,
    wide: Boolean,
    announcements: PaneReadAnnouncements,
    actionsEnabled: Boolean = true,
    startupRecovery: (@Composable () -> Unit)? = null,
    scroll: ScrollState = rememberScrollState(),
    permissionsFocus: FocusRequester = remember { FocusRequester() },
    moreFocus: FocusRequester = remember { FocusRequester() },
    onOpenPermissions: () -> Unit = {},
    onEditCustom: () -> Unit = {},
    onBack: (() -> Unit)? = null,
    onCustomDeleted: (() -> Unit)? = null,
) {
    val inputMode = LocalInputModeManager.current
    val detail = state.detail.data
    val detailFailure = state.detail.failure
    val detailUnavailable = detailFailure == ConnectorReadFailure.Unavailable
    val entry = detail?.entry ?: preview
    val inset = workspaceDetailHorizontalInset(wide)
    val topPadding = workspaceDetailTopPadding(wide)
    val detailSnackbar = remember { SnackbarHostState() }
    WorkspaceFeedbackTimeout(detailSnackbar)
    val showSkeleton =
        entry == null &&
            detailFailure == null &&
            startupRecovery == null &&
            rememberContentPresentationSkeleton(state.detail.startedAt, preparing = model == null)
    if (model == null) {
        Column(Modifier.fillMaxSize()) {
            if (!wide && onBack != null) {
                WorkspaceDetailTopBar(
                    title = stringResource(R.string.connector_title),
                    onBack = onBack,
                )
            }
            ConnectorDetailEmptyBody(
                snackbar = detailSnackbar,
                detailFailure = detailFailure,
                detailUnavailable = detailUnavailable,
                wide = wide,
                inset = inset,
                topPadding = topPadding,
                startupRecovery = startupRecovery,
                showSkeleton = showSkeleton,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
        return
    }
    val accountContent = state.selectedAccountContent
    val accounts = accountContent.orEmpty()
    val hasAccountContent = accountContent != null
    val showsAddAccount =
        hasAccountContent &&
            (detail?.customDefinition != null || detail?.methods?.isNotEmpty() == true)
    val policyState by model.memberPolicies.state.collectAsStateWithLifecycle()
    val policyFailure = policyState.policyFailures.firstOrNull { it.value.target == state.target }
    val policyFailureErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?> =
        { snackbar ->
            val shown = rememberShownPolicyFailures(model.memberPolicies::dismissPolicyFailure)
            listOf(connectorPolicyFailureError(policyFailure, snackbar, shown))
        }
    val renameEditor = model.renameEditor?.takeIf { it.target.target == state.target }
    val manualRenameEditor = renameEditor?.takeIf { !it.postConnect }
    val postConnectNamingEditor = renameEditor?.takeIf { it.postConnect }
    val customAuthState by model.customAuthorization.state.collectAsStateWithLifecycle()
    val activeCustomAuth = customAuthState?.takeIf {
        ConnectorTarget.Custom(it.connector.id) == state.target
    }
    var panel by remember {
        mutableStateOf(
            when {
                postConnectNamingEditor != null -> ConnectorPanel.NameAccount
                manualRenameEditor != null -> ConnectorPanel.Account
                activeCustomAuth != null -> ConnectorPanel.Authorize
                else -> null
            },
        )
    }
    var accountId by remember {
        mutableStateOf(renameEditor?.accountId ?: activeCustomAuth?.connectionId)
    }
    var awaitingCustomAuth by remember { mutableStateOf(false) }
    var shareSession by remember { mutableStateOf<CustomShareSession?>(null) }
    var shareDraftMode by
        remember(shareSession) { mutableStateOf<CustomConnectorAccessMode?>(null) }
    var deleteSessionName by remember { mutableStateOf<String?>(null) }
    var menuDismissToken by remember { mutableIntStateOf(0) }
    var restoreAccountFocus by remember { mutableStateOf(false) }
    var restoreMoreFocus by remember { mutableStateOf(false) }
    var restoreActionFocus by remember { mutableStateOf<FocusRequester?>(null) }
    val accountFocus = remember { FocusRequester() }
    val addFocus = remember { FocusRequester() }
    val renameFocus = remember { FocusRequester() }
    val primaryAccountFocus = remember { FocusRequester() }
    val disconnectFocus = remember { FocusRequester() }
    val account = accounts.find { it.id == accountId }
    val displayedAccount = account?.let { saved ->
        val target = state.target ?: return@let saved
        saved.copy(policy = policyState.displayedPolicy(target, saved.id, saved.policy))
    }
    val disconnectImpact = state.impact?.takeIf { it.accountId == accountId }
    val action = state.action?.takeIf { it.target.target == state.target }
    val busy =
        action?.busy == true ||
            activeCustomAuth?.busy == true ||
            activeCustomAuth?.reconciling == true ||
            activeCustomAuth?.authorizedConnectionId != null
    val canModify = actionsEnabled && state.canChangeAccounts
    val customDefinition =
        detail?.customDefinition
            ?: (state.target as? ConnectorTarget.Custom)?.let { state.userCustomByTarget?.get(it) }
    val canEditCustom =
        customDefinition?.canEdit == true &&
            !customDefinition.integrationManaged &&
            !detailUnavailable
    val canManageCustom = customDefinition?.access?.owner == true && !detailUnavailable
    val showsMoreCustom = canEditCustom || canManageCustom
    val confirmingDelete = deleteSessionName != null
    val showsProactiveReconnect =
        displayedAccount != null &&
            displayedAccount.status == ConnectorAccountStatus.Connected &&
            (customDefinition != null ||
                detail?.methods?.any { it.id == displayedAccount.authMethod } == true)
    val color = MaterialTheme.colorScheme
    val unnamedAccount = stringResource(R.string.connector_account)

    fun dismissPanel() {
        if (busy || !model.customAuthorization.canDismiss) return
        val previous = panel
        awaitingCustomAuth = false
        shareSession = null
        if (disconnectImpact != null) model.clearImpact()
        model.dismissAction()
        model.closeCustomAuthorization()
        panel =
            if (previous == ConnectorPanel.Authorize && account != null) ConnectorPanel.Account
            else null
        if (panel == ConnectorPanel.Account) restoreActionFocus = primaryAccountFocus
        if (panel == null) {
            when {
                previous == ConnectorPanel.Share -> restoreMoreFocus = true
                account != null -> restoreAccountFocus = true
                showsAddAccount && state.accounts.data != null ->
                    addFocus.restoreFocusIfKeyboard(inputMode)
            }
        }
    }

    fun openEditCustom() {
        val definition = customDefinition ?: return
        if (!definition.canEdit || definition.integrationManaged || !actionsEnabled || busy) return
        menuDismissToken++
        model.dismissAction()
        onEditCustom()
    }

    fun openShareSheet() {
        val definition = customDefinition ?: return
        val mode = definition.access?.takeIf { it.owner }?.mode ?: return
        if (!actionsEnabled || busy) return
        menuDismissToken++
        model.dismissAction()
        shareSession = CustomShareSession(definition.id, definition.displayName, mode)
        shareDraftMode = null
        panel = ConnectorPanel.Share
    }

    fun openDeleteDialog() {
        val definition = customDefinition ?: return
        if (definition.access?.owner != true || !actionsEnabled || busy) return
        menuDismissToken++
        model.dismissAction()
        deleteSessionName = definition.displayName
    }

    fun returnFromRename(editor: ConnectorRenameEditor) {
        model.closeRename(editor)
        model.dismissAction()
        restoreActionFocus = renameFocus
    }

    fun closePostConnectNaming(editor: ConnectorRenameEditor) {
        model.closeRename(editor)
        model.dismissAction()
        panel = null
        if (account != null) {
            restoreAccountFocus = true
        } else if (showsAddAccount && state.accounts.data != null) {
            addFocus.restoreFocusIfKeyboard(inputMode)
        }
    }

    val confirmingDisconnect = disconnectImpact != null
    val accountNotice = state.accounts.notice().takeIf { hasAccountContent }
    val detailNotice =
        state.detail
            .notice(
                if (detail == null) R.string.connector_load_failed
                else R.string.connector_refresh_failed,
            )
            .takeUnless { detailUnavailable }
    val serviceNotices = listOfNotNull(detailNotice, accountNotice)

    val authorization = action?.authorization
    LaunchedEffect(authorization) {
        if (
            panel == null &&
                action != null &&
                authorization != null &&
                (!action.reconciling ||
                    authorization is ConnectorAuthorization.Receipt &&
                        authorization.externalCodeSessionId != null)
        ) {
            accountId = action.target.connectionId
            panel = ConnectorPanel.Authorize
        }
    }
    LaunchedEffect(activeCustomAuth?.connector?.id, activeCustomAuth?.connectionId) {
        if (activeCustomAuth != null) {
            awaitingCustomAuth = false
            if (panel == null) {
                accountId = activeCustomAuth.connectionId
                panel = ConnectorPanel.Authorize
            }
        }
    }
    LaunchedWhenInteractive(awaitingCustomAuth, customDefinition, accountId, account) {
        if (awaitingCustomAuth && customDefinition != null) {
            awaitingCustomAuth = false
            if (accountId == null || account != null) {
                model.openCustomAuthorization(
                    connectionId = accountId,
                    addingAccount = accountId == null && accounts.isNotEmpty(),
                    proactiveReconnect =
                        accountId != null &&
                            displayedAccount?.status != ConnectorAccountStatus.Reauthorize,
                )
            }
        }
    }
    LaunchedWhenInteractive(restoreMoreFocus, panel, confirmingDelete, showsMoreCustom) {
        if (!restoreMoreFocus || panel != null || confirmingDelete) return@LaunchedWhenInteractive
        restoreMoreFocus = false
        if (showsMoreCustom) moreFocus.restoreFocusIfKeyboard(inputMode)
    }

    LaunchedWhenInteractive(panel, postConnectNamingEditor, busy) {
        if (panel == ConnectorPanel.NameAccount && postConnectNamingEditor == null) {
            if (!busy) model.dismissAction()
            panel = null
            accountId = null
            if (showsAddAccount && state.accounts.data != null) {
                addFocus.restoreFocusIfKeyboard(inputMode)
            }
        }
    }

    val confirmedAccount = account?.takeIf { state.accounts.data != null }
    val confirmedAccountLabel = confirmedAccount?.label()
    val confirmedAccountDisplayName = confirmedAccount?.let { it.displayName.orEmpty() }
    LaunchedWhenInteractive(
        action?.result,
        action?.busy,
        confirmedAccountLabel,
        confirmedAccountDisplayName,
    ) {
        if (action == null || action.busy) return@LaunchedWhenInteractive
        when (action.result) {
            ConnectorResult.Disconnected -> {
                if (panel == ConnectorPanel.Account && accountId == action.target.connectionId) {
                    panel = null
                    accountId = null
                    if (showsAddAccount) addFocus.restoreFocusIfKeyboard(inputMode)
                }
                model.clearImpact()
                model.dismissAction()
            }
            ConnectorResult.Renamed -> {
                if (renameEditor != null && renameEditor.target == action.target) {
                    if (renameEditor.matchesSubmitted) {
                        if (renameEditor.postConnect) {
                            closePostConnectNaming(renameEditor)
                        } else {
                            returnFromRename(renameEditor)
                        }
                    } else {
                        // A newer edit typed during the write can match the prior baseline.
                        val baseline =
                            if (renameEditor.postConnect) {
                                confirmedAccountDisplayName
                            } else {
                                confirmedAccountLabel
                            }
                        baseline?.let { renameEditor.receive(it, readOnly = true) }
                        renameEditor.submitted = null
                        model.dismissAction()
                    }
                } else {
                    model.dismissAction()
                }
            }
            ConnectorResult.Authorized -> {
                awaitingCustomAuth = false
                if (panel == ConnectorPanel.Authorize) {
                    if (account != null) {
                        panel = ConnectorPanel.Account
                        restoreActionFocus = primaryAccountFocus
                    } else {
                        val newConnectionId = action.target.connectionId
                        if (
                            action.addedAccount &&
                                newConnectionId != null &&
                                model.openPostConnectNaming(newConnectionId)
                        ) {
                            accountId = newConnectionId
                            panel = ConnectorPanel.NameAccount
                        } else {
                            panel = null
                            if (showsAddAccount) addFocus.restoreFocusIfKeyboard(inputMode)
                        }
                    }
                }
                model.dismissAction()
            }
            ConnectorResult.CustomShared -> {
                if (panel == ConnectorPanel.Share) {
                    panel = null
                    shareSession = null
                    restoreMoreFocus = true
                }
                model.dismissAction()
            }
            ConnectorResult.CustomDeleted -> {
                deleteSessionName = null
                if (panel == ConnectorPanel.Share) {
                    panel = null
                    shareSession = null
                }
                model.dismissAction()
                (onCustomDeleted ?: onBack)?.invoke()
            }
            null -> Unit
        }
    }

    val earlyEmptyBody =
        entry == null &&
            panel != ConnectorPanel.Share &&
            !confirmingDelete &&
            (detailFailure != null || startupRecovery != null)
    val paneSnackbar = detailSnackbar.takeIf {
        panel == null && renameEditor == null && !confirmingDelete
    }
    if (paneSnackbar != null && entry != null) {
        PaneReadFeedback(paneSnackbar, announcements, serviceNotices, policyFailureErrors)
    }

    Column(Modifier.fillMaxSize()) {
        if (!wide && onBack != null) {
            WorkspaceDetailTopBar(
                title = stringResource(R.string.connector_title),
                onBack = onBack,
                backEnabled = !busy,
                actions =
                    if (!showsMoreCustom || earlyEmptyBody) null
                    else
                        ({
                            CustomConnectorOverflowMenu(
                                enabled = actionsEnabled && !busy && state.canChangeDefinition,
                                dismissToken = menuDismissToken,
                                focusRequester = moreFocus,
                                canEdit = canEditCustom,
                                canManage = canManageCustom,
                                onEdit = ::openEditCustom,
                                onShare = ::openShareSheet,
                                onDelete = ::openDeleteDialog,
                            )
                        }),
            )
        }
        if (earlyEmptyBody) {
            ConnectorDetailEmptyBody(
                snackbar = paneSnackbar,
                detailFailure = detailFailure,
                detailUnavailable = detailUnavailable,
                wide = wide,
                inset = inset,
                topPadding = topPadding,
                startupRecovery = startupRecovery,
                showSkeleton = showSkeleton,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            Box(
                Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    Modifier.widthIn(max = WorkspaceDetailMaxContentWidth)
                        .fillMaxWidth()
                        .verticalScroll(scroll)
                        .padding(horizontal = inset)
                        .padding(top = topPadding, bottom = 24.dp)
                        .testTag("connector-detail"),
                ) {
                    if (entry != null) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            ConnectorVisualIcon(entry.visual)
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    entry.name,
                                    style =
                                        MaterialTheme.typography.headlineSmall.copy(
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                    modifier = Modifier.semantics { heading() },
                                )
                                if (entry.isCustom) {
                                    customConnectorSubtitle(entry)?.let { subtitle ->
                                        Text(
                                            subtitle,
                                            style = connectorBodyType(),
                                            color = color.onSurfaceVariant,
                                        )
                                    }
                                    entry.customAccess?.let { access ->
                                        Text(
                                            customConnectorAccessLabel(access),
                                            style = connectorFeedbackType(),
                                            color = color.onSurfaceVariant,
                                        )
                                    }
                                } else if (entry.description.isNotBlank()) {
                                    Text(
                                        entry.description,
                                        style = connectorBodyType(),
                                        color = color.onSurfaceVariant,
                                    )
                                }
                            }
                            if (wide && showsMoreCustom) {
                                CustomConnectorOverflowMenu(
                                    enabled = actionsEnabled && !busy && state.canChangeDefinition,
                                    dismissToken = menuDismissToken,
                                    focusRequester = moreFocus,
                                    canEdit = canEditCustom,
                                    canManage = canManageCustom,
                                    onEdit = ::openEditCustom,
                                    onShare = ::openShareSheet,
                                    onDelete = ::openDeleteDialog,
                                )
                            }
                        }
                        ConnectorSectionDivider()
                        Text(
                            stringResource(R.string.connector_accounts),
                            style = connectorBodyType().copy(fontWeight = FontWeight.SemiBold),
                            modifier = Modifier.semantics { heading() },
                        )
                        Spacer(Modifier.height(8.dp))
                        for (saved in accounts) {
                            val target = saved.id == accountId
                            ConnectorAccountRow(
                                saved,
                                if (target) Modifier.focusRequester(accountFocus) else Modifier,
                            ) {
                                model.dismissAction()
                                accountId = saved.id
                                panel = ConnectorPanel.Account
                            }
                        }
                        LaunchedWhenInteractive(restoreAccountFocus, account?.id) {
                            if (restoreAccountFocus && account != null) {
                                restoreAccountFocus = false
                                accountFocus.restoreFocusIfKeyboard(inputMode)
                            }
                        }

                        if (detailUnavailable) {
                            ContentReadFeedback(R.string.connector_load_failed)
                        } else if (!hasAccountContent) {
                            when (state.accounts.failure) {
                                ConnectorReadFailure.Unavailable ->
                                    ContentReadFeedback(
                                        UiR.string.connector_accounts_failed,
                                        Modifier.fillMaxWidth(),
                                    )
                                else -> {
                                    val bodyHeight = if (isShortWindowHeight()) 160.dp else 208.dp
                                    Box(
                                        Modifier.fillMaxWidth().heightIn(min = bodyHeight),
                                        propagateMinConstraints = true,
                                    ) {
                                        if (state.accounts.failure == null) {
                                            ConnectorSkeleton(
                                                stringResource(R.string.connector_loading_accounts),
                                                rows = 1,
                                                visible =
                                                    rememberContentReadSkeleton(
                                                        state.accounts.startedAt,
                                                    ),
                                            )
                                        } else {
                                            ContentReadFailure(
                                                UiR.string.chat_list_first_load_failed,
                                                Modifier.fillMaxWidth(),
                                                failureLayout = ContentIllustrationLayout.Section,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (detail != null && hasAccountContent) {
                            if (accounts.isNotEmpty() || !showsAddAccount)
                                Spacer(Modifier.height(8.dp))
                            if (showsAddAccount) {
                                val label =
                                    if (accounts.isEmpty()) R.string.connector_connect
                                    else R.string.connector_add
                                OkouActionButton(
                                    stringResource(label),
                                    onClick = {
                                        model.dismissAction()
                                        accountId = null
                                        if (entry.isCustom) {
                                            if (customDefinition != null) {
                                                model.openCustomAuthorization(
                                                    connectionId = null,
                                                    addingAccount = accounts.isNotEmpty(),
                                                    proactiveReconnect = false,
                                                )
                                            } else {
                                                awaitingCustomAuth = true
                                            }
                                        }
                                        panel = ConnectorPanel.Authorize
                                    },
                                    modifier = Modifier.focusRequester(addFocus),
                                    enabled = canModify,
                                    treatment =
                                        if (accounts.isEmpty()) OkouActionTreatment.Primary
                                        else OkouActionTreatment.Outline,
                                )
                            } else if (accounts.isEmpty()) {
                                Text(
                                    stringResource(R.string.connector_no_method),
                                    style = connectorFeedbackType(),
                                    color = color.onSurfaceVariant,
                                )
                            }
                        }
                        if (detail?.hasPermissions == true) {
                            ConnectorSectionDivider()
                            ConnectorNavigationRow(
                                onClick = onOpenPermissions,
                                modifier = Modifier.focusRequester(permissionsFocus),
                                enabled = actionsEnabled,
                            ) {
                                Text(stringResource(R.string.connector_permissions))
                            }
                        }
                        if (panel == null && !confirmingDelete) ConnectorActionFeedback(action)
                    } else if (showSkeleton) {
                        ConnectorDetailSkeleton()
                    }
                }
                if (paneSnackbar != null) {
                    PaneReadSnackbarHost(
                        paneSnackbar,
                        Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                    )
                }
            }
        }
    }

    if (manualRenameEditor != null) {
        ConnectorRenameSheet(
            manualRenameEditor,
            confirmedLabel = confirmedAccountLabel,
            canModify = canModify && confirmedAccount != null,
            action = action?.takeIf { it.target == manualRenameEditor.target },
            save = { model.submitRename(manualRenameEditor, it) },
            cancel = { if (!busy) returnFromRename(manualRenameEditor) },
            readFeedback =
                rememberConnectorReadFeedback(accountNotice, announcements, policyFailureErrors),
        )
    } else if (panel == ConnectorPanel.Share && shareSession != null) {
        val session = checkNotNull(shareSession)
        val confirmedMode = customDefinition?.access?.mode ?: session.initialMode
        val selectedMode = shareDraftMode ?: confirmedMode
        CustomConnectorShareSheet(
            connectorName = customDefinition?.displayName ?: session.connectorName,
            confirmedMode = confirmedMode,
            selectedMode = selectedMode,
            canManage = canManageCustom,
            canSubmit = actionsEnabled && state.canChangeDefinition,
            unavailable = detailUnavailable,
            action = action?.takeIf { it.target.connectionId == null },
            readFeedback =
                rememberConnectorReadFeedback(
                    if (detail == null) listOfNotNull(accountNotice) else serviceNotices,
                    announcements,
                    policyFailureErrors,
                ),
            onSelectMode = { next ->
                if (
                    action?.problem != null &&
                        action.problem != ConnectorProblem.ConnectorUnavailable
                ) {
                    model.dismissAction()
                }
                shareDraftMode = next
            },
            onSave = { model.shareCustomConnector(session.connectorId, selectedMode) },
            onCancel = ::dismissPanel,
        )
    } else if (panel != null && entry != null) {
        if (panel != ConnectorPanel.NameAccount && accountId != null && account == null) {
            SettingsSheet(
                entry.name,
                ::dismissPanel,
                modifier = Modifier.testTag("connector-sheet"),
                pinActions = true,
                animateSize = true,
                fullScreenInShortWindow = true,
                dismissible = !busy,
                actions = { ConnectorCloseAction(::dismissPanel, enabled = !busy) },
                feedback =
                    SettingsSheetFeedback(
                        rememberConnectorReadFeedback(
                            accountNotice,
                            announcements,
                            policyFailureErrors,
                        ),
                        SettingsSheetFeedbackPlacement.OutsidePanel,
                        manageTimeout = false,
                    ),
            ) {
                ConnectorStatusBanner(R.string.connector_account_unavailable)
                ConnectorActionFeedback(action)
            }
        } else {
            when (panel) {
                ConnectorPanel.Account ->
                    if (displayedAccount != null) {
                        SettingsSheet(
                            displayedAccount.label(),
                            ::dismissPanel,
                            modifier = Modifier.testTag("connector-sheet"),
                            pinActions = true,
                            animateSize = true,
                            fullScreenInShortWindow = true,
                            dismissible = !busy,
                            feedback =
                                if (confirmingDisconnect) null
                                else
                                    SettingsSheetFeedback(
                                        rememberConnectorReadFeedback(
                                            accountNotice,
                                            announcements,
                                            policyFailureErrors,
                                        ),
                                        SettingsSheetFeedbackPlacement.OutsidePanel,
                                        manageTimeout = false,
                                    ),
                        ) {
                            ConnectorAccountActions(
                                displayedAccount,
                                canModify,
                                showProactiveReconnect = showsProactiveReconnect,
                                action?.takeIf {
                                    !confirmingDisconnect &&
                                        it.target.connectionId == displayedAccount.id
                                },
                                onPolicy = { model.setMemberPolicy(displayedAccount.id, it) },
                                renameFocus = renameFocus,
                                primaryAccountFocus = primaryAccountFocus,
                                disconnectFocus = disconnectFocus,
                                rename = {
                                    model.dismissAction()
                                    model.openRename(displayedAccount.id, unnamedAccount)
                                },
                                reauthorize = {
                                    model.dismissAction()
                                    if (entry.isCustom) {
                                        if (customDefinition != null) {
                                            model.openCustomAuthorization(
                                                connectionId = displayedAccount.id,
                                                addingAccount = false,
                                                proactiveReconnect =
                                                    displayedAccount.status !=
                                                        ConnectorAccountStatus.Reauthorize,
                                            )
                                        } else {
                                            awaitingCustomAuth = true
                                        }
                                    }
                                    panel = ConnectorPanel.Authorize
                                },
                                disconnect = {
                                    model.dismissAction()
                                    model.prepareDisconnect(displayedAccount.id)
                                },
                            )
                            LaunchedWhenInteractive(
                                restoreActionFocus,
                                confirmingDisconnect,
                                canModify,
                            ) {
                                val target = restoreActionFocus ?: return@LaunchedWhenInteractive
                                if (confirmingDisconnect || !canModify)
                                    return@LaunchedWhenInteractive
                                restoreActionFocus = null
                                if (
                                    target === primaryAccountFocus &&
                                        !displayedAccount.status.needsAttention &&
                                        !showsProactiveReconnect
                                ) {
                                    renameFocus.restoreFocusIfKeyboard(inputMode)
                                } else {
                                    target.restoreFocusIfKeyboard(inputMode)
                                }
                            }
                        }
                    }
                ConnectorPanel.Authorize,
                ConnectorPanel.NameAccount -> {
                    val sheetNotices =
                        if (panel == ConnectorPanel.NameAccount || detail == null) {
                            listOfNotNull(accountNotice)
                        } else {
                            serviceNotices
                        }
                    val sheetReadFeedback =
                        rememberConnectorReadFeedback(
                            sheetNotices,
                            announcements,
                            policyFailureErrors,
                        )
                    val spec =
                        when {
                            panel == ConnectorPanel.NameAccount -> {
                                val editor = postConnectNamingEditor
                                if (editor != null) {
                                    rememberConnectorAccountNamingSheetSpec(
                                        editor = editor,
                                        connectorName = entry.name,
                                        identity = account?.identity,
                                        confirmedDisplayName = confirmedAccountDisplayName,
                                        canModify = canModify && confirmedAccount != null,
                                        action = action?.takeIf { it.target == editor.target },
                                        save = { model.submitRename(editor, it) },
                                        skip = { if (!busy) closePostConnectNaming(editor) },
                                        onRemoteNamed = { closePostConnectNaming(editor) },
                                        readFeedback = sheetReadFeedback,
                                    )
                                } else null
                            }
                            entry.isCustom && activeCustomAuth != null ->
                                rememberCustomConnectorAuthorizationSheetSpec(
                                    authorization = model.customAuthorization,
                                    state = activeCustomAuth,
                                    cancel = ::dismissPanel,
                                    readFeedback = sheetReadFeedback,
                                )
                            entry.isCustom -> {
                                val completingCustomAuth =
                                    action?.result == ConnectorResult.Authorized
                                val loadingDismissible = !busy && !completingCustomAuth
                                val titleAction =
                                    when {
                                        account == null && accounts.isNotEmpty() ->
                                            R.string.connector_add
                                        account == null -> R.string.connector_connect
                                        account.status == ConnectorAccountStatus.Reauthorize ->
                                            R.string.connector_reauthorize
                                        else -> UiR.string.okou_action_reconnect
                                    }
                                ConnectorSheetSpec(
                                    title =
                                        stringResource(
                                            UiR.string.okou_metadata,
                                            stringResource(titleAction),
                                            entry.name,
                                        ),
                                    onDismiss = ::dismissPanel,
                                    contentKey = "custom-loading:${entry.target.wireKey}",
                                    dismissible = loadingDismissible,
                                    feedback =
                                        SettingsSheetFeedback(
                                            sheetReadFeedback,
                                            SettingsSheetFeedbackPlacement.OutsidePanel,
                                            manageTimeout = false,
                                        ),
                                    actions = {
                                        OkouActionButton(
                                            stringResource(UiR.string.settings_cancel),
                                            ::dismissPanel,
                                            enabled = loadingDismissible,
                                            treatment = OkouActionTreatment.Outline,
                                        )
                                    },
                                ) {
                                    ConnectorAuthorizationAccount(account?.label())
                                    if (detailFailure != null) {
                                        ConnectorStatusBanner(
                                            R.string.connector_load_failed,
                                            error = true,
                                        )
                                    } else if (
                                        !completingCustomAuth &&
                                            rememberContentReadSkeleton(state.detail.startedAt)
                                    ) {
                                        ConnectorSkeleton(
                                            stringResource(R.string.connector_loading),
                                            rows = 1,
                                            visible = true,
                                        )
                                    }
                                }
                            }
                            else ->
                                rememberBuiltinConnectorAuthorizationSheetSpec(
                                    model = model,
                                    service = entry.name,
                                    detail = state.detail,
                                    account = account,
                                    addingAccount = accounts.isNotEmpty(),
                                    canModify = canModify,
                                    action = action,
                                    cancel = ::dismissPanel,
                                    readFeedback = sheetReadFeedback,
                                )
                        }
                    if (spec != null) {
                        ConnectorSheetHost(spec)
                    }
                }
                ConnectorPanel.Share,
                null -> Unit
            }
        }
    }

    if (deleteSessionName != null) {
        val connectorName = customDefinition?.displayName ?: checkNotNull(deleteSessionName)
        CustomConnectorDeleteDialog(
            connectorName = connectorName,
            canDelete = actionsEnabled && canManageCustom && state.canChangeDefinition,
            unavailable = detailUnavailable,
            action = action?.takeIf { it.target.connectionId == null },
            confirm = { customDefinition?.let { model.deleteCustomConnector(it.id) } },
            cancel = {
                if (!busy) {
                    deleteSessionName = null
                    model.dismissAction()
                    restoreMoreFocus = true
                }
            },
        )
    }

    if (disconnectImpact != null && account != null) {
        ConnectorDisconnectDialog(
            account,
            disconnectImpact.read,
            canModify,
            action?.takeIf { it.target.connectionId == account.id },
            confirm = { model.disconnect(account.id) },
            cancel = {
                if (!busy) {
                    restoreActionFocus = disconnectFocus
                    model.clearImpact()
                    model.dismissAction()
                }
            },
        )
    }
}

@Composable
private fun ConnectorDetailEmptyBody(
    snackbar: SnackbarHostState?,
    detailFailure: ConnectorReadFailure?,
    detailUnavailable: Boolean,
    wide: Boolean,
    inset: androidx.compose.ui.unit.Dp,
    topPadding: androidx.compose.ui.unit.Dp,
    startupRecovery: (@Composable () -> Unit)?,
    showSkeleton: Boolean,
    modifier: Modifier = Modifier,
) {
    val pane = Modifier.widthIn(max = WorkspaceDetailMaxContentWidth)
    Box(
        modifier.testTag("connector-detail"),
        contentAlignment = Alignment.TopCenter,
    ) {
        val body = pane.fillMaxWidth().padding(horizontal = inset)
        when {
            detailFailure != null ->
                ConnectorReadFailureContent(
                    detailFailure,
                    R.string.connector_load_failed,
                    if (detailUnavailable) body
                    else pane.fillMaxHeight().padding(horizontal = inset),
                    failureTitle = R.string.connector_load_failed_title,
                )
            startupRecovery != null && !wide -> Box(body) { startupRecovery() }
            showSkeleton -> ConnectorDetailSkeleton(body.padding(top = topPadding))
        }
        if (snackbar != null) {
            PaneReadSnackbarHost(
                snackbar,
                Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
            )
        }
    }
}

@Composable
private fun CustomConnectorOverflowMenu(
    enabled: Boolean,
    dismissToken: Int,
    focusRequester: FocusRequester,
    canEdit: Boolean,
    canManage: Boolean,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    Box {
        SettingsMenuTrigger(
            enabled = enabled,
            dismissToken = dismissToken,
            menu = { expanded, dismiss ->
                WorkspaceMenu(
                    expanded = expanded,
                    items =
                        if (!expanded) emptyList()
                        else
                            buildList {
                                if (canEdit) {
                                    add(
                                        WorkspaceMenuItem(
                                            label = stringResource(UiR.string.okou_action_edit),
                                            onClick = {
                                                dismiss()
                                                onEdit()
                                            },
                                        ),
                                    )
                                }
                                if (canManage) {
                                    add(
                                        WorkspaceMenuItem(
                                            label = stringResource(R.string.connector_custom_share),
                                            onClick = {
                                                dismiss()
                                                onShare()
                                            },
                                        ),
                                    )
                                    add(
                                        WorkspaceMenuItem(
                                            label = stringResource(UiR.string.okou_action_delete),
                                            destructive = true,
                                            onClick = {
                                                dismiss()
                                                onDelete()
                                            },
                                        ),
                                    )
                                }
                            },
                    close = dismiss,
                )
            },
        ) { trigger, open ->
            IconButton(
                onClick = open,
                modifier = trigger.focusRequester(focusRequester).testTag("connector-more-actions"),
                enabled = enabled,
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_more_horiz),
                    stringResource(UiR.string.chat_more_actions),
                )
            }
        }
    }
}

@Composable
private fun CustomConnectorShareSheet(
    connectorName: String,
    confirmedMode: CustomConnectorAccessMode,
    selectedMode: CustomConnectorAccessMode,
    canManage: Boolean,
    canSubmit: Boolean,
    unavailable: Boolean,
    action: ConnectorAction?,
    readFeedback: SnackbarHostState,
    onSelectMode: (CustomConnectorAccessMode) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    val saving = action?.busy == true
    val saveLabel = stringResource(UiR.string.instructions_save)
    val savingLabel = stringResource(UiR.string.settings_saving)
    val showRevokeNotice =
        confirmedMode != CustomConnectorAccessMode.Private &&
            selectedMode == CustomConnectorAccessMode.Private
    val problem = action?.problem?.takeUnless { saving }
    val errorMessage =
        when {
            problem == ConnectorProblem.ConnectorUnavailable || (!saving && unavailable) ->
                stringResource(R.string.connector_custom_unavailable)
            problem == ConnectorProblem.Network -> stringResource(R.string.connector_network_failed)
            problem != null -> stringResource(R.string.connector_custom_share_failed)
            else -> null
        }
    SettingsSheet(
        title = stringResource(R.string.connector_custom_share_title, connectorName),
        onDismiss = onCancel,
        modifier = Modifier.testTag("connector-share-sheet"),
        actionStatusHeight = okouFormFooterAllowance(),
        pinActions = true,
        animateSize = true,
        fullScreenInShortWindow = true,
        dismissible = !saving,
        feedback =
            SettingsSheetFeedback(
                readFeedback,
                SettingsSheetFeedbackPlacement.OutsidePanel,
                manageTimeout = false,
            ),
        actions = {
            OkouFormFooter(
                statusLabels =
                    listOf(
                        R.string.connector_custom_unavailable,
                        R.string.connector_network_failed,
                        R.string.connector_custom_share_failed,
                    ),
                status = {
                    if (errorMessage != null) {
                        Text(
                            errorMessage,
                            modifier =
                                Modifier.padding(top = 8.dp).semantics {
                                    liveRegion = LiveRegionMode.Polite
                                },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel = if (saving) savingLabel else saveLabel,
                    cancel = onCancel,
                    confirm = onSave,
                    confirmEnabled =
                        canManage && canSubmit && !saving && selectedMode != confirmedMode,
                    cancelEnabled = !saving,
                    confirmLayoutLabels = listOf(saveLabel, savingLabel),
                    confirmPending = saving,
                )
            }
        },
    ) {
        ShareLinkNote(stringResource(R.string.connector_custom_share_help))
        ShareLinkScopeChoices(
            heading = UiR.string.okou_access_who_can_access,
            choices =
                listOf(
                    ShareLinkChoice(
                        CustomConnectorAccessMode.Private,
                        UiR.string.okou_access_only_me,
                        stringResource(R.string.connector_custom_share_private_description),
                    ),
                    ShareLinkChoice(
                        CustomConnectorAccessMode.Viewer,
                        R.string.connector_custom_access_viewer,
                        stringResource(R.string.connector_custom_share_viewer_description),
                    ),
                    ShareLinkChoice(
                        CustomConnectorAccessMode.Editor,
                        R.string.connector_custom_access_editor,
                        stringResource(R.string.connector_custom_share_editor_description),
                    ),
                ),
            selected = selectedMode,
            enabled = canManage && !saving,
            onSelect = onSelectMode,
        )
        if (showRevokeNotice) {
            ShareLinkNote(
                stringResource(R.string.connector_custom_share_revoke),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
private fun CustomConnectorDeleteDialog(
    connectorName: String,
    canDelete: Boolean,
    unavailable: Boolean,
    action: ConnectorAction?,
    confirm: () -> Unit,
    cancel: () -> Unit,
) {
    val deleting = action?.busy == true
    val problem = action?.problem?.takeUnless { deleting }
    OkouConfirmationDialog(
        title = stringResource(R.string.connector_custom_delete_title, connectorName),
        confirm = stringResource(UiR.string.okou_action_delete),
        onDismiss = cancel,
        onConfirm = confirm,
        confirmEnabled = canDelete && !deleting,
        dismissEnabled = !deleting,
        destructive = true,
        pendingConfirmLabel = stringResource(UiR.string.okou_action_deleting),
        confirmPending = deleting,
        actionStatus = {
            val statusRes =
                when {
                    problem == ConnectorProblem.ConnectorUnavailable ||
                        (!deleting && unavailable) -> R.string.connector_custom_unavailable
                    problem == ConnectorProblem.Network -> R.string.connector_network_failed
                    problem != null -> R.string.connector_custom_delete_failed
                    else -> null
                }
            if (statusRes != null) {
                ConnectorStatusBanner(statusRes, error = true)
            }
        },
    ) {
        Text(stringResource(R.string.connector_custom_delete_copy))
    }
}

@Composable
private fun ConnectorDetailSkeleton(modifier: Modifier = Modifier) {
    val label = stringResource(R.string.connector_loading)
    Row(
        modifier.fillMaxWidth().semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OkouSkeletonBlock(Modifier.size(48.dp), cornerRadius = 12.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OkouSkeletonBlock(Modifier.widthIn(max = 220.dp).fillMaxWidth().height(24.dp))
            OkouSkeletonBlock(Modifier.widthIn(max = 300.dp).fillMaxWidth().height(14.dp))
        }
    }
}

@Composable
private fun ConnectorAccountRow(
    account: ConnectorSavedAccount,
    modifier: Modifier,
    open: () -> Unit,
) {
    val label = account.label()
    val identity = account.identity?.takeIf { it != label }
    ConnectorNavigationRow(
        onClick = open,
        modifier = modifier.testTag("connector-account-${account.id}"),
        supportingContent = {
            Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (identity != null) {
                    Text(
                        identity,
                        style = connectorFeedbackType(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ConnectorAccountStatusText(account)
            }
        },
    ) {
        Text(label)
    }
}

@Composable
private fun ConnectorAccountStatusText(account: ConnectorSavedAccount) {
    Text(
        connectorAccountStatus(account),
        style = connectorFeedbackType(),
        color =
            if (account.status.needsAttention) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ConnectorSectionDivider() {
    Spacer(Modifier.height(16.dp))
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Spacer(Modifier.height(16.dp))
}

@Composable
private fun customConnectorAccessLabel(access: CustomConnectorAccess): String =
    stringResource(
        when (access.mode) {
            CustomConnectorAccessMode.Private -> UiR.string.okou_access_only_me
            CustomConnectorAccessMode.Viewer -> R.string.connector_custom_access_viewer
            CustomConnectorAccessMode.Editor -> R.string.connector_custom_access_editor
        },
    )

@Composable
private fun ConnectorAccountActions(
    account: ConnectorSavedAccount,
    canModify: Boolean,
    showProactiveReconnect: Boolean,
    action: ConnectorAction?,
    onPolicy: (ConnectorAccountPolicyChoice) -> Unit,
    renameFocus: FocusRequester,
    primaryAccountFocus: FocusRequester,
    disconnectFocus: FocusRequester,
    rename: () -> Unit,
    reauthorize: () -> Unit,
    disconnect: () -> Unit,
) {
    val identity = account.identity?.takeIf { it != account.label() }
    Column(
        Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (identity != null) {
            Text(
                identity,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = connectorFeedbackType(),
            )
        }
        ConnectorAccountStatusText(account)
    }
    Column(Modifier.fillMaxWidth()) {
        if (account.status.needsAttention) {
            ConnectorAccountAction(
                stringResource(
                    when (account.status) {
                        ConnectorAccountStatus.UpdatePermissions ->
                            R.string.connector_update_permissions
                        ConnectorAccountStatus.SetupIncomplete,
                        ConnectorAccountStatus.SetupUnavailable -> UiR.string.okou_action_reconnect
                        else -> R.string.connector_reauthorize
                    },
                ),
                enabled = canModify,
                modifier = Modifier.focusRequester(primaryAccountFocus),
                onClick = reauthorize,
            )
        }
        account.policy?.let { policy ->
            Text(
                stringResource(R.string.connector_access_scope),
                modifier = Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = connectorFeedbackType(),
            )
            ConnectorAccountPolicyRow(
                title = stringResource(R.string.connector_access_policy),
                policy = policy,
                enabled = canModify,
                update = onPolicy,
            )
        }
        if (account.policy != null || account.status.needsAttention) {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
        if (showProactiveReconnect) {
            ConnectorAccountAction(
                stringResource(UiR.string.okou_action_reconnect),
                modifier = Modifier.focusRequester(primaryAccountFocus),
                enabled = canModify,
                onClick = reauthorize,
            )
        }
        ConnectorAccountAction(
            stringResource(R.string.connector_rename),
            modifier = Modifier.focusRequester(renameFocus),
            enabled = canModify,
            onClick = rename,
        )
        ConnectorAccountAction(
            stringResource(R.string.connector_disconnect),
            modifier = Modifier.focusRequester(disconnectFocus),
            enabled = canModify,
            destructive = true,
            onClick = disconnect,
        )
    }
    ConnectorActionFeedback(action)
}

@Composable
fun ConnectorCloseAction(close: () -> Unit, enabled: Boolean = true) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        OkouActionButton(
            stringResource(UiR.string.updates_close),
            close,
            enabled = enabled,
            treatment = OkouActionTreatment.Text,
        )
    }
}

@Composable
private fun ConnectorAccountAction(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    ConnectorNavigationRow(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        trailingContent = {},
    ) {
        Text(
            label,
            color =
                if (destructive && enabled) MaterialTheme.colorScheme.error else Color.Unspecified,
        )
    }
}

@Composable
private fun ConnectorDisconnectDialog(
    account: ConnectorSavedAccount,
    impact: ConnectorRead<Long>,
    canModify: Boolean,
    action: ConnectorAction?,
    confirm: () -> Unit,
    cancel: () -> Unit,
) {
    val count = impact.data
    OkouConfirmationDialog(
        title = stringResource(R.string.connector_disconnect_title),
        confirm = stringResource(R.string.connector_disconnect),
        onDismiss = cancel,
        onConfirm = confirm,
        confirmEnabled = canModify && count != null,
        dismissEnabled = action?.busy != true,
        destructive = true,
        pendingConfirmLabel = stringResource(UiR.string.okou_action_submitting),
        confirmPending = action?.busy == true,
        actionStatus = { ConnectorActionFeedback(action?.takeUnless { it.busy }) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(account.label(), fontWeight = FontWeight.SemiBold)
            if (
                account.displayName != null &&
                    account.identity != null &&
                    account.displayName != account.identity
            ) {
                Text(account.identity)
            }
            Text(stringResource(R.string.connector_disconnect_copy))
            when {
                count != null && count > 0 -> {
                    val displayed = count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    Text(
                        pluralStringResource(
                            R.plurals.connector_impact_count,
                            displayed,
                            displayed,
                        ),
                    )
                }
                count == null && impact.failure == ConnectorReadFailure.Network ->
                    ConnectorStatusBanner(R.string.connector_network_failed)
                count == null && impact.failure != null ->
                    ConnectorStatusBanner(R.string.connector_impact_failed)
                count == null -> ConnectorProgress(R.string.connector_loading_impact)
            }
        }
    }
}

@Composable
internal fun ConnectorActionFeedback(action: ConnectorAction?) {
    if (action?.busy == true)
        ConnectorProgress(
            if (
                action.reconciling ||
                    action.authorization is ConnectorAuthorization.Browser ||
                    action.authorization is ConnectorAuthorization.NativeApp ||
                    action.authorization is ConnectorAuthorization.GoogleNativeVerification ||
                    action.authorization is ConnectorAuthorization.DeviceVerification
            )
                R.string.connector_working
            else UiR.string.okou_action_submitting,
        )
    else if (action?.problem != null)
        ConnectorStatusBanner(
            connectorActionProblemMessage(action.problem),
            error = action.problem.isError,
        )
}

internal fun connectorActionProblemMessage(problem: ConnectorProblem) =
    when (problem) {
        ConnectorProblem.Failed -> R.string.connector_change_failed
        ConnectorProblem.Network -> R.string.connector_network_failed
        ConnectorProblem.ConnectorUnavailable -> R.string.connector_custom_unavailable
        ConnectorProblem.BrowserUnavailable -> UiR.string.browser_unavailable
        ConnectorProblem.AuthorizationIncomplete -> R.string.connector_incomplete
        ConnectorProblem.DeviceAuthorizationDenied -> R.string.connector_device_denied
        ConnectorProblem.DeviceCodeExpired -> R.string.connector_device_expired
        ConnectorProblem.DeviceAuthorizationFailed -> R.string.connector_device_failed
        ConnectorProblem.AuthorizationUnconfirmed -> R.string.connector_authorization_unconfirmed
        ConnectorProblem.VerificationPending -> R.string.connector_verify_pending
        ConnectorProblem.VerificationNetwork -> R.string.connector_verify_network
        ConnectorProblem.AutomaticOAuthAuthenticationResponseInvalid ->
            R.string.connector_custom_automatic_oauth_auth_response_invalid
        ConnectorProblem.AutomaticOAuthDiscoveryInvalid ->
            R.string.connector_custom_automatic_oauth_discovery_invalid
        ConnectorProblem.AutomaticOAuthAuthorizationUnsupported ->
            R.string.connector_custom_automatic_oauth_authorization_unsupported
        ConnectorProblem.AutomaticOAuthClientRegistrationUnavailable ->
            R.string.connector_custom_automatic_oauth_registration_unavailable
        ConnectorProblem.AutomaticOAuthClientRegistrationRejected ->
            R.string.connector_custom_automatic_oauth_registration_rejected
        ConnectorProblem.AutomaticOAuthClientRegistrationInvalid ->
            R.string.connector_custom_automatic_oauth_registration_invalid
        ConnectorProblem.AutomaticOAuthClientRegistrationConflict ->
            R.string.connector_custom_automatic_oauth_registration_conflict
        ConnectorProblem.AutomaticOAuthUnsafeUrl ->
            R.string.connector_custom_automatic_oauth_unsafe_url
        ConnectorProblem.AutomaticOAuthProviderUnavailable ->
            R.string.connector_custom_automatic_oauth_provider_unavailable
        ConnectorProblem.AutomaticOAuthBindingChanged ->
            R.string.connector_custom_automatic_oauth_binding_changed
    }

@Composable
internal fun ConnectorProgress(label: Int) {
    Row(
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OkouCircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Text(
            stringResource(label),
            style = connectorFeedbackType(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun ConnectorSavedAccount.label() =
    displayName ?: identity ?: stringResource(R.string.connector_account)

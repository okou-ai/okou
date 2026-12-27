package ai.okou.android.connectors

import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.GeistFontFamily
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionSurface
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.PaneReadFeedback
import ai.okou.android.PaneReadSnackbarHost
import ai.okou.android.RestoreModalFocus
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.ShareLinkChoice
import ai.okou.android.ShareLinkNote
import ai.okou.android.ShareLinkScopeChoices
import ai.okou.android.SingleChoiceSharingForm
import ai.okou.android.WorkspaceDetailColumn
import ai.okou.android.WorkspaceDetailMaxContentWidth
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouButtonDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouInsetDivider
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.listsandrows.OkouSectionNote
import ai.okou.android.designsystem.components.listsandrows.OkouSurfaceCard
import ai.okou.android.designsystem.components.statusandfeedback.OkouAttentionLabel
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.designsystem.foundations.okouTitle3
import ai.okou.android.feature.connectors.R
import ai.okou.android.isShortWindowHeight
import ai.okou.android.okouActionSkeleton
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.pageBottomInset
import ai.okou.android.pageGround
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberSingleChoiceSharingDraft
import ai.okou.android.workspaceDetailHorizontalInset
import ai.okou.android.workspaceDetailTopPadding
import androidx.annotation.DrawableRes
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private enum class ConnectorPanel {
    Account,
    Authorize,
    NameAccount,
    Share,
}

private data class CustomShareSession(val connectorId: String, val connectorName: String)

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
        Column(Modifier.fillMaxSize().pageGround(MaterialTheme.colorScheme.background)) {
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
                modifier = Modifier.weight(1f).fillMaxWidth().pageBottomInset(),
            )
        }
        return
    }
    val accountContent = state.selectedAccountContent
    val accounts = accountContent.orEmpty()
    val hasAccountContent = accountContent != null
    val hasMethod = detail?.customDefinition != null || detail?.methods?.isNotEmpty() == true
    val showsAddAccount = hasAccountContent && hasMethod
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
    var deleteSessionName by remember { mutableStateOf<String?>(null) }
    var restoreDetailFocus by remember(state.target) { mutableStateOf<FocusRequester?>(null) }
    var restoreActionFocus by remember(state.target) { mutableStateOf<FocusRequester?>(null) }
    val accountFocus = remember { FocusRequester() }
    val addFocus = remember { FocusRequester() }
    val renameFocus = remember { FocusRequester() }
    val primaryAccountFocus = remember { FocusRequester() }
    val disconnectFocus = remember { FocusRequester() }
    val account = accounts.find { it.id == accountId }
    val accountOrAddFocus = if (account != null) accountFocus else addFocus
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
        if (panel == ConnectorPanel.Account) {
            restoreActionFocus = primaryAccountFocus
        } else if (previous != ConnectorPanel.Share) {
            restoreActionFocus = null
            restoreDetailFocus = accountOrAddFocus
        }
    }
    fun openEditCustom() {
        val definition = customDefinition ?: return
        if (!definition.canEdit || definition.integrationManaged || !actionsEnabled || busy) return
        model.dismissAction()
        onEditCustom()
    }
    fun openShareSheet() {
        val definition = customDefinition ?: return
        if (definition.access?.owner != true) return
        if (!actionsEnabled || busy) return
        model.dismissAction()
        shareSession = CustomShareSession(definition.id, definition.displayName)
        panel = ConnectorPanel.Share
    }
    fun openDeleteDialog() {
        val definition = customDefinition ?: return
        if (definition.access?.owner != true || !actionsEnabled || busy) return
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
        restoreDetailFocus = accountOrAddFocus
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
    LaunchedWhenInteractive(panel, postConnectNamingEditor, busy) {
        if (panel == ConnectorPanel.NameAccount && postConnectNamingEditor == null) {
            if (!busy) model.dismissAction()
            panel = null
            accountId = null
            restoreDetailFocus = addFocus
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
                    restoreDetailFocus = addFocus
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
                            restoreDetailFocus = addFocus
                        }
                    }
                }
                model.dismissAction()
            }
            ConnectorResult.CustomShared -> {
                if (panel == ConnectorPanel.Share) {
                    panel = null
                    shareSession = null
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
    val holdMenuFocus = panel != null || confirmingDelete
    if (paneSnackbar != null && entry != null) {
        PaneReadFeedback(paneSnackbar, announcements, serviceNotices, policyFailureErrors)
    }
    WorkspaceDetailColumn(
        scroll,
        Modifier.fillMaxSize().pageGround(MaterialTheme.colorScheme.background),
    ) { body ->
        val returnTarget =
            when (restoreDetailFocus) {
                accountFocus -> accountFocus.takeIf { entry != null && account != null }
                addFocus -> addFocus.takeIf { showsAddAccount }
                else -> null
            }
        RestoreModalFocus(
            pending = restoreDetailFocus != null,
            target = returnTarget.takeIf { panel == null },
            targetEnabled = returnTarget !== addFocus || canModify,
        ) {
            restoreDetailFocus = null
        }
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
                                holdFocusReturn = holdMenuFocus,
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
                modifier = Modifier.weight(1f).fillMaxWidth().pageBottomInset(),
            )
        } else {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Column(
                    body
                        .padding(horizontal = inset)
                        .padding(top = topPadding, bottom = 24.dp)
                        .testTag("connector-detail"),
                ) {
                    if (entry != null) {
                        val addAccount = {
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
                        }
                        val accountsLoaded = detail != null && hasAccountContent
                        val showsPermissions = detail?.hasPermissions == true
                        val awaitingAction =
                            if (detail == null) detailFailure == null && startupRecovery == null
                            else hasMethod && !hasAccountContent && state.accounts.failure == null
                        // iOS `ComposerConnectorDetail`'s hero card: the logo tile, the name and
                        // what the connector does, then Connect (or Add account) and Permissions.
                        OkouSurfaceCard {
                            Box(Modifier.fillMaxWidth()) {
                                ConnectorHeroContent {
                                    ConnectorVisualIcon(entry.visual)
                                    Column(
                                        Modifier.fillMaxWidth(),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
                                    ) {
                                        Text(
                                            entry.name,
                                            style = okouTitle3(GeistFontFamily),
                                            color = color.onSurface,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.semantics { heading() },
                                        )
                                        val description: List<Pair<String, TextStyle>> =
                                            if (entry.isCustom) {
                                                listOfNotNull(
                                                    customConnectorSubtitle(entry)?.let {
                                                        it to connectorFeedbackType()
                                                    },
                                                    entry.customAccess?.let {
                                                        customConnectorAccessLabel(it) to
                                                            MaterialTheme.typography.bodySmall
                                                    },
                                                )
                                            } else {
                                                listOfNotNull(
                                                    entry.description
                                                        .takeIf { it.isNotBlank() }
                                                        ?.let { it to connectorFeedbackType() },
                                                )
                                            }
                                        for ((text, style) in description) {
                                            Text(
                                                text,
                                                style = style,
                                                color = color.onSurfaceVariant,
                                                textAlign = TextAlign.Center,
                                            )
                                        }
                                    }
                                    if (accountsLoaded && !showsAddAccount && accounts.isEmpty()) {
                                        Text(
                                            stringResource(R.string.connector_no_method),
                                            style = connectorFeedbackType(),
                                            color = color.onSurfaceVariant,
                                            textAlign = TextAlign.Center,
                                        )
                                    }
                                    val showsAccountAction = accountsLoaded && showsAddAccount
                                    if (showsAccountAction || showsPermissions || awaitingAction) {
                                        ConnectorHeroActions { buttonModifier ->
                                            if (awaitingAction) {
                                                val startedAt =
                                                    if (detail == null) state.detail.startedAt
                                                    else state.accounts.startedAt
                                                ConnectorActionSkeleton(
                                                    buttonModifier,
                                                    visible =
                                                        rememberContentPresentationSkeleton(
                                                            startedAt,
                                                            readScope = state.target,
                                                        ),
                                                )
                                            } else if (showsAccountAction) {
                                                ConnectorHeroAccountButton(
                                                    first = accounts.isEmpty(),
                                                    onClick = addAccount,
                                                    modifier =
                                                        buttonModifier.focusRequester(addFocus),
                                                    enabled = canModify,
                                                )
                                            }
                                            if (showsPermissions) {
                                                OkouActionButton(
                                                    stringResource(R.string.connector_permissions),
                                                    onClick = onOpenPermissions,
                                                    modifier =
                                                        buttonModifier.focusRequester(
                                                            permissionsFocus,
                                                        ),
                                                    enabled = actionsEnabled,
                                                    treatment = OkouActionTreatment.Outline,
                                                    leadingIcon = {
                                                        ConnectorButtonIcon(
                                                            UiR.drawable.okou_ic_shield_check,
                                                        )
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                                if (wide && showsMoreCustom) {
                                    Box(Modifier.align(Alignment.TopEnd).padding(OkouSpace.xs)) {
                                        CustomConnectorOverflowMenu(
                                            enabled =
                                                actionsEnabled &&
                                                    !busy &&
                                                    state.canChangeDefinition,
                                            holdFocusReturn = holdMenuFocus,
                                            focusRequester = moreFocus,
                                            canEdit = canEditCustom,
                                            canManage = canManageCustom,
                                            onEdit = ::openEditCustom,
                                            onShare = ::openShareSheet,
                                            onDelete = ::openDeleteDialog,
                                        )
                                    }
                                }
                            }
                        }
                        // The accounts take iOS's grouped card under a section header; with no
                        // account yet the hero's Connect stands alone, as on iOS.
                        if (accounts.isNotEmpty() || detailUnavailable || !hasAccountContent) {
                            Spacer(Modifier.height(OkouSpace.lg))
                            OkouSectionHeader(
                                stringResource(R.string.connector_accounts),
                                inset = 0.dp,
                            )
                            Spacer(Modifier.height(OkouSpace.sm))
                        }
                        if (accounts.isNotEmpty()) {
                            OkouSurfaceCard {
                                accounts.forEachIndexed { index, saved ->
                                    if (index > 0)
                                        OkouInsetDivider(startInset = OkouListDefaults.DividerInset)
                                    val target = saved.id == accountId
                                    ConnectorAccountRow(
                                        saved,
                                        if (target) Modifier.focusRequester(accountFocus)
                                        else Modifier,
                                    ) {
                                        model.dismissAction()
                                        accountId = saved.id
                                        panel = ConnectorPanel.Account
                                    }
                                }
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
                                            if (
                                                rememberContentReadSkeleton(
                                                    state.accounts.startedAt,
                                                )
                                            ) {
                                                Column {
                                                    OkouSurfaceCard {
                                                        ConnectorSkeleton(
                                                            stringResource(
                                                                R.string.connector_loading_accounts,
                                                            ),
                                                            rows = 1,
                                                            visible = true,
                                                        )
                                                    }
                                                }
                                            }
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
                        if (accountsLoaded) {
                            Spacer(Modifier.height(OkouSpace.lg))
                            ConnectorFacts(entry, accounts, detail.methods)
                        }
                        if (panel == null && !confirmingDelete) ConnectorActionFeedback(action)
                    } else if (showSkeleton) {
                        ConnectorDetailSkeleton()
                    }
                }
                if (paneSnackbar != null) {
                    PaneReadSnackbarHost(
                        paneSnackbar,
                        Modifier.align(Alignment.BottomCenter)
                            .pageBottomInset()
                            .padding(bottom = 8.dp),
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
        val confirmedMode = customDefinition?.access?.mode
        val shareAction = action?.takeIf { it.target.connectionId == null }
        val saving = shareAction?.busy == true
        val shareDraft =
            rememberSingleChoiceSharingDraft(
                key = session.connectorId,
                privateChoice = CustomConnectorAccessMode.Private,
                confirmed = confirmedMode,
            )
        val shareForm =
            shareDraft.form(
                confirmed = confirmedMode,
                canSubmit =
                    canManageCustom && actionsEnabled && state.canChangeDefinition && !saving,
            )
        CustomConnectorShareSheet(
            connectorName = customDefinition?.displayName ?: session.connectorName,
            form = shareForm,
            canSelect = canManageCustom && confirmedMode != null && !saving,
            unavailable = detailUnavailable,
            action = shareAction,
            readFeedback =
                rememberConnectorReadFeedback(
                    if (detail == null) listOfNotNull(accountNotice) else serviceNotices,
                    announcements,
                    policyFailureErrors,
                ),
            onSelectMode = { next ->
                if (
                    shareAction?.problem != null &&
                        shareAction.problem != ConnectorProblem.ConnectorUnavailable
                ) {
                    model.dismissAction()
                }
                shareDraft.select(next, confirmedMode)
            },
            onSave = {
                val choice = shareDraft.choiceToSave(shareForm)
                if (confirmedMode != null && choice != null) {
                    model.shareCustomConnector(session.connectorId, confirmedMode, choice)
                }
            },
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
                            val actionTarget =
                                if (
                                    restoreActionFocus === primaryAccountFocus &&
                                        !displayedAccount.status.needsAttention &&
                                        !showsProactiveReconnect
                                )
                                    renameFocus
                                else restoreActionFocus
                            RestoreModalFocus(
                                pending = actionTarget != null && !confirmingDisconnect,
                                target = actionTarget,
                                targetEnabled = canModify,
                            ) {
                                restoreActionFocus = null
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
                                        ConnectorStatusBanner(R.string.connector_load_failed)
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
    Box(modifier.testTag("connector-detail"), contentAlignment = Alignment.TopCenter) {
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
    holdFocusReturn: Boolean,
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
            holdFocusReturn = holdFocusReturn,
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
                                                dismiss.withoutFocusReturn()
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
                    painterResource(UiR.drawable.okou_ic_more_vert),
                    stringResource(UiR.string.chat_more_actions),
                    Modifier.size(OkouIconSize.standard),
                )
            }
        }
    }
}

@Composable
private fun CustomConnectorShareSheet(
    connectorName: String,
    form: SingleChoiceSharingForm<CustomConnectorAccessMode>,
    canSelect: Boolean,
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
                    confirmEnabled = form.canSave,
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
            selected = form.selected,
            enabled = canSelect,
            onSelect = onSelectMode,
        )
        if (form.revoking) {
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
private fun ConnectorHeroContent(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(OkouSpace.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
    ) {
        content()
    }
}

@Composable
private fun ConnectorActionSkeleton(modifier: Modifier, visible: Boolean = true) {
    Box(modifier.clearAndSetSemantics {}, propagateMinConstraints = true) {
        ConnectorHeroAccountButton(
            first = true,
            onClick = {},
            enabled = false,
            modifier = if (visible) Modifier.okouActionSkeleton() else Modifier.drawWithContent {},
        )
    }
}

@Composable
private fun ConnectorHeroAccountButton(
    first: Boolean,
    onClick: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    OkouActionSurface(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        treatment = if (first) OkouActionTreatment.Primary else OkouActionTreatment.Outline,
    ) {
        // Reserve both localized labels, keeping each icon centered with its own text.
        Box(contentAlignment = Alignment.Center) {
            ConnectorAccountLabel(!first, Modifier.clearAndSetSemantics {}.drawWithContent {})
            ConnectorAccountLabel(first)
        }
    }
}

@Composable
private fun ConnectorAccountLabel(first: Boolean, modifier: Modifier = Modifier) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(OkouButtonDefaults.IconSpacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ConnectorButtonIcon(if (first) UiR.drawable.okou_ic_plug else UiR.drawable.okou_ic_add)
        Text(
            stringResource(
                if (first) R.string.connector_connect_button else R.string.connector_add,
            ),
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ConnectorDetailSkeleton(modifier: Modifier = Modifier) {
    val label = stringResource(R.string.connector_loading)
    val tile = OkouControl.logoTileLarge
    OkouSurfaceCard(modifier.semantics { contentDescription = label }) {
        ConnectorHeroContent {
            OkouSkeletonBlock(Modifier.size(tile), cornerRadius = tile * 0.27f)
            Column(
                Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
            ) {
                OkouSkeletonLine(okouTitle3(GeistFontFamily).lineHeight, Modifier.width(160.dp))
                OkouSkeletonLine(connectorFeedbackType().lineHeight, Modifier.width(240.dp))
            }
            ConnectorHeroActions { ConnectorActionSkeleton(it) }
        }
    }
}

/**
 * The hero card's actions: iOS lays its compact buttons side by side at equal widths, 8dp apart and
 * 8dp under the text; at large font sizes they stack so each label keeps one whole line.
 */
@Composable
private fun ConnectorHeroActions(content: @Composable (Modifier) -> Unit) {
    if (LocalDensity.current.fontScale > 1.3f) {
        Column(
            Modifier.fillMaxWidth().padding(top = OkouSpace.sm),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            content(Modifier.fillMaxWidth())
        }
    } else {
        Row(
            Modifier.fillMaxWidth().padding(top = OkouSpace.sm),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            content(Modifier.weight(1f))
        }
    }
}

@Composable
private fun ConnectorButtonIcon(@DrawableRes icon: Int) {
    Icon(painterResource(icon), null, Modifier.size(OkouIconSize.inline))
}

/**
 * The connector's facts, iOS `ComposerConnectorDetail.facts`: whether it is connected, the web's
 * category, and how it signs in.
 */
@Composable
private fun ConnectorFacts(
    entry: ConnectorEntry,
    accounts: List<ConnectorSavedAccount>,
    methods: List<ConnectorAuthMethod>,
) {
    val status =
        when {
            accounts.isEmpty() -> stringResource(R.string.connector_not_connected)
            accounts.any { it.status == ConnectorAccountStatus.Connected } ->
                stringResource(R.string.connector_account_connected)
            else -> connectorAccountStatus(accounts.first())
        }
    val facts = buildList {
        add(stringResource(R.string.connector_status) to status)
        entry.category?.let {
            add(stringResource(R.string.connector_category) to connectorCategory(it, full = true))
        }
        if (methods.isNotEmpty())
            add(
                stringResource(R.string.connector_sign_in_with) to
                    methods.joinToString { it.label },
            )
    }
    OkouSurfaceCard(Modifier.testTag("connector-facts")) {
        facts.forEachIndexed { index, (label, value) ->
            if (index > 0) OkouInsetDivider(startInset = OkouListDefaults.DividerInset)
            SettingsDetailRow(label, value, Modifier.padding(OkouListDefaults.RowContentPadding))
        }
    }
}

/**
 * An account in the accounts card: a Material 3 list item with iOS's content, its name on one line,
 * then the email or username and its state in footnote supporting text, and the chevron.
 */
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
            Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.two)) {
                if (identity != null) {
                    Text(
                        identity,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                ConnectorAccountStatusText(account)
            }
        },
    ) {
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * An account's state in footnote: supporting text while it works, iOS's "Reconnect required" label
 * when it needs a repair. The text always names the state.
 */
@Composable
private fun ConnectorAccountStatusText(account: ConnectorSavedAccount) {
    val status = connectorAccountStatus(account)
    if (account.status.needsAttention) OkouAttentionLabel(status)
    else
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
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
    // As the iOS account row: the email or username, then the state, both in footnote.
    Column(
        Modifier.padding(horizontal = OkouSpace.lg),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
    ) {
        if (identity != null) {
            Text(
                identity,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        ConnectorAccountStatusText(account)
    }
    val attentionAction =
        if (!account.status.needsAttention) null
        else if (account.status == ConnectorAccountStatus.UpdatePermissions)
            R.string.connector_update_permissions
        else UiR.string.okou_action_reconnect
    Column(
        Modifier.fillMaxWidth().padding(vertical = OkouSpace.sm),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.lg),
    ) {
        if (attentionAction != null) {
            SettingsGroup {
                ConnectorAccountAction(
                    stringResource(attentionAction),
                    enabled = canModify,
                    modifier = Modifier.focusRequester(primaryAccountFocus),
                    onClick = reauthorize,
                )
            }
        }
        account.policy?.let { policy ->
            Column(verticalArrangement = Arrangement.spacedBy(OkouListDefaults.NoteSpacing)) {
                SettingsGroup {
                    ConnectorAccountPolicyRow(
                        title = stringResource(R.string.connector_access_policy),
                        policy = policy,
                        enabled = canModify,
                        update = onPolicy,
                    )
                }
                // The scope of the choice above it, as an iOS section note.
                OkouSectionNote(stringResource(R.string.connector_access_scope))
            }
        }
        SettingsGroup {
            if (showProactiveReconnect) {
                ConnectorAccountAction(
                    stringResource(UiR.string.okou_action_reconnect),
                    modifier = Modifier.focusRequester(primaryAccountFocus),
                    enabled = canModify,
                    onClick = reauthorize,
                )
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
            }
            ConnectorAccountAction(
                stringResource(R.string.connector_rename),
                modifier = Modifier.focusRequester(renameFocus),
                enabled = canModify,
                onClick = rename,
            )
            SettingsDivider(startInset = OkouListDefaults.DividerInset)
            ConnectorAccountAction(
                stringResource(R.string.connector_disconnect),
                modifier = Modifier.focusRequester(disconnectFocus),
                enabled = canModify,
                destructive = true,
                onClick = disconnect,
            )
        }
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

/** A row of the account panel's action card, red for a destructive verb. */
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
        trailingContent = null,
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
        OkouCircularProgressIndicator(
            Modifier.size(OkouIconSize.inline),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            strokeWidth = 2.dp,
        )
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

package ai.okou.android.auth

import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.EntryHeading
import ai.okou.android.EntryPage
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouProviderButton
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyStateMark
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadingMark
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.workspaceselection.R
import ai.okou.android.pageGround
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.restoreOrClearFocus
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

private data class EntryRowFocus(val rowKey: String, val pageGeneration: Long)

@Composable
fun SessionEntryScreen(
    state: SessionEntryState,
    retry: () -> Unit,
    chooseWorkspace: (String) -> Unit,
    signOut: () -> Unit,
    acceptInvitation: (String) -> Unit = {},
    createWorkspace: () -> Unit = {},
) {
    if (state.stage == SessionStage.Restoring && !state.signingOut) {
        SessionRestoring()
        return
    }
    val (memberships, invitations, canCreateWorkspace) = state.choices
    val choosing = !state.signingOut && state.stage == SessionStage.ChooseWorkspace
    val hasWorkspaces = memberships.isNotEmpty()
    val hasInvitations = invitations.isNotEmpty()
    val noWorkspace = choosing && !hasWorkspaces && !hasInvitations
    val accessRemoved = !state.signingOut && state.stage == SessionStage.AccessRemoved
    val showCreateWorkspace = choosing && canCreateWorkspace
    var activatedRow by remember { mutableStateOf<EntryRowFocus?>(null) }
    val rowFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var confirmSignOut by remember(state.entryPageGeneration) { mutableStateOf(false) }
    val signOutFocus = remember(state.entryPageGeneration) { FocusRequester() }
    var signOutFocused by remember(state.entryPageGeneration) { mutableStateOf(false) }
    var restoreSignOutFocus by remember(state.entryPageGeneration) { mutableStateOf(false) }
    val unavailable = !state.signingOut && state.stage == SessionStage.Unavailable
    val title =
        when {
            state.signingOut -> R.string.auth_signing_out
            state.stage == SessionStage.LoadingWorkspace -> R.string.auth_preparing_workspace
            choosing ->
                if (noWorkspace) R.string.auth_no_workspace else R.string.auth_choose_workspace
            accessRemoved -> R.string.auth_access_removed
            state.stage == SessionStage.UpdateRequired -> UiR.string.updates_required
            else -> R.string.auth_unavailable
        }
    val detail =
        when {
            noWorkspace -> R.string.auth_no_workspace_detail
            choosing -> R.string.auth_choose_workspace_detail
            accessRemoved -> R.string.auth_access_removed_detail
            unavailable && state.retrying -> R.string.auth_unavailable_detail
            else -> null
        }
    val canCheckWorkspace =
        !state.signingOut &&
            !state.working &&
            !state.entryReadFailed &&
            (accessRemoved || noWorkspace)
    val canSignOut =
        choosing || accessRemoved || (!state.signingOut && state.stage == SessionStage.Unavailable)
    val restoredRow = activatedRow?.takeIf { target ->
        choosing &&
            target.pageGeneration == state.entryPageGeneration &&
            ((state.entryFailure == SessionEntryFailure.Selection &&
                memberships.any { it.id == target.rowKey }) ||
                (state.entryFailure == SessionEntryFailure.Join &&
                    invitations.any {
                        invitationTargetKey(it.id) == target.rowKey
                    }))
    }
    val retireActivatedRow =
        activatedRow != null &&
            (state.signingOut ||
                (state.stage != SessionStage.ChooseWorkspace &&
                    state.stage != SessionStage.LoadingWorkspace) ||
                (choosing &&
                    (activatedRow?.pageGeneration != state.entryPageGeneration ||
                        (state.entryFailure != null && restoredRow == null))))
    LaunchedEffect(restoredRow, retireActivatedRow, windowFocused) {
        if (retireActivatedRow) {
            activatedRow = null
        } else if (restoredRow != null && windowFocused) {
            activatedRow = null
            rowFocus.restoreFocusIfKeyboard(inputMode)
        }
    }
    LaunchedEffect(confirmSignOut, canSignOut, windowFocused, restoreSignOutFocus) {
        if (!canSignOut) {
            confirmSignOut = false
            restoreSignOutFocus = false
        } else if (!confirmSignOut && windowFocused && restoreSignOutFocus) {
            restoreSignOutFocus = false
            signOutFocus.restoreOrClearFocus(inputMode, focusManager, signOutFocused)
        }
    }
    // The shorter loading page would clamp the picker's scroll offset before a failed return.
    val entryScroll = rememberScrollState()
    val scroll =
        if (state.stage == SessionStage.LoadingWorkspace) rememberScrollState() else entryScroll
    EntryPage(scroll = scroll) {
        if (unavailable) OkouEmptyStateMark(R.drawable.okou_ic_user_round_x)
        SessionEntryHeading(title, detail, waiting = state.signingOut || state.working)
        // As iOS's workspace sign-in: one stack in which each invitation, then each workspace, is
        // its own neutral tonal button (`OkouProviderButtonStyle`), the same shape as the
        // sign-in providers. An invitation says "Join", so neither needs a group title.
        if (choosing && (hasInvitations || hasWorkspaces)) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
            ) {
                fun rowModifier(rowKey: String) =
                    if (rowKey == restoredRow?.rowKey) Modifier.focusRequester(rowFocus)
                    else Modifier
                fun activate(rowKey: String) {
                    activatedRow = EntryRowFocus(rowKey, state.entryPageGeneration)
                }
                invitations.forEach { invitation ->
                    val rowKey = invitationTargetKey(invitation.id)
                    key(rowKey) {
                        SessionInvitationRow(invitation, rowModifier(rowKey)) {
                            activate(rowKey)
                            acceptInvitation(invitation.id)
                        }
                    }
                }
                memberships.forEach { workspace ->
                    key(workspace.id) {
                        SessionWorkspaceRow(workspace, rowModifier(workspace.id)) {
                            activate(workspace.id)
                            chooseWorkspace(workspace.id)
                        }
                    }
                }
            }
        }
        if (state.stage == SessionStage.InitializationFailed) {
            SessionAction(UiR.string.okou_retry, retry, treatment = OkouActionTreatment.Primary)
        } else if (unavailable || canCheckWorkspace || canSignOut || showCreateWorkspace) {
            // As iOS sign-in: one full-width stack, the filled amber button only for the
            // commit (creating a workspace) and neutral tonal buttons for the rest.
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
            ) {
                if (unavailable) {
                    SessionAction(
                        UiR.string.okou_retry,
                        retry,
                        treatment = OkouActionTreatment.Primary,
                    )
                }
                if (noWorkspace && showCreateWorkspace) {
                    SessionAction(
                        R.string.auth_create_workspace,
                        createWorkspace,
                        enabled = !state.checkingWorkspace,
                        treatment = OkouActionTreatment.Primary,
                    )
                }
                if (canCheckWorkspace) {
                    SessionAction(
                        if (accessRemoved) R.string.auth_check_access
                        else R.string.auth_check_workspace,
                        retry,
                        enabled = !state.checkingWorkspace,
                    )
                }
                if (!noWorkspace && showCreateWorkspace) {
                    SessionAction(
                        R.string.auth_create_workspace,
                        createWorkspace,
                        enabled = !state.checkingWorkspace,
                    )
                }
                if (canSignOut) {
                    SessionAction(
                        if (accessRemoved) R.string.auth_sign_in_again else R.string.auth_sign_out,
                        onClick = {
                            if (signOutFocused) focusManager.clearFocus()
                            restoreSignOutFocus = true
                            confirmSignOut = true
                        },
                        modifier =
                            Modifier.focusRequester(signOutFocus).onFocusChanged {
                                signOutFocused = it.isFocused
                            },
                    )
                }
                val feedback =
                    when (state.entryFailure) {
                        SessionEntryFailure.Check -> R.string.auth_check_failed
                        SessionEntryFailure.Selection -> R.string.auth_selection_failed
                        SessionEntryFailure.Join -> R.string.auth_join_workspace_failed
                        SessionEntryFailure.Create -> R.string.auth_create_workspace_failed
                        SessionEntryFailure.SignOut -> R.string.auth_sign_out_failed
                        null ->
                            R.string.auth_checking_workspace.takeIf {
                                state.checkingWorkspace
                            }
                    }
                // Its line is kept while empty: the page stands in the middle of its room,
                // and a line arriving must not move the buttons above it.
                SessionEntryFeedback(feedback)
            }
        }
    }
    if (confirmSignOut && canSignOut) {
        SignOutConfirmation(
            dismiss = { confirmSignOut = false },
            signOut = {
                restoreSignOutFocus = false
                signOut()
            },
        )
    }
}

/** iOS `OkouWorkspaceLogo`'s default size in workspace sign-in. */
private val SessionLogoSize = OkouAvatarSize.workspace

/** The rows of one list, each its own button, `12dp` apart as on iOS sign-in. */
/** An [OkouProviderButton] with the workspace's own logo and name. */
@Composable
private fun SessionProviderRow(
    modifier: Modifier,
    onClick: () -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    val focusManager = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    OkouProviderButton(
        onClick = {
            if (focused) focusManager.clearFocus()
            onClick()
        },
        modifier = modifier.onFocusChanged { focused = it.isFocused },
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
private fun SessionInvitationRow(
    invitation: WorkspaceInvitation,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    SessionProviderRow(modifier, onClick) {
        WorkspaceLogo(
            invitation.workspaceId,
            invitation.workspaceName,
            invitation.uploadedImageUrl,
            SessionLogoSize,
        )
        Text(
            stringResource(R.string.auth_join_workspace_named, invitation.workspaceName),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
fun SignOutConfirmation(dismiss: () -> Unit, signOut: () -> Unit) {
    OkouConfirmationDialog(
        title = stringResource(R.string.settings_sign_out_title),
        confirm = stringResource(R.string.auth_sign_out),
        onDismiss = dismiss,
        onConfirm = {
            dismiss()
            signOut()
        },
        destructive = true,
    ) {
        Text(stringResource(R.string.settings_sign_out_body))
    }
}

@Composable
private fun SessionWorkspaceRow(
    workspace: WorkspaceMembership,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    SessionProviderRow(modifier, onClick) {
        WorkspaceLogo(workspace.id, workspace.name, workspace.uploadedImageUrl, SessionLogoSize)
        Text(workspace.name, modifier = Modifier.weight(1f))
        OkouRowChevron()
    }
}

/**
 * The line under the actions, as iOS `OkouLoadErrorRow` and `OkouLoadingRow` read: Subheadline in
 * the muted grey, leading, a polite live region. The page's own buttons above it are the retry.
 * Without a message it keeps its one line empty and silent.
 */
@Composable
private fun SessionEntryFeedback(@StringRes message: Int?) {
    Text(
        if (message != null) stringResource(message) else "",
        Modifier.fillMaxWidth()
            .then(
                if (message != null) Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                else Modifier.clearAndSetSemantics {},
            ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * The page's heading. While the page waits, a small spinner follows the title in a slot kept from
 * the start, so the title never moves when it appears.
 */
@Composable
private fun SessionEntryHeading(@StringRes title: Int, @StringRes detail: Int?, waiting: Boolean) {
    EntryHeading(
        stringResource(title),
        detail?.let { stringResource(it) },
        trailing = if (waiting) ({ SessionEntryProgress() }) else null,
    )
}

/**
 * The launch screen goes on while a session is restored: the same mark, size and place on the same
 * ground.
 */
@Composable
private fun SessionRestoring() {
    val restoring = stringResource(R.string.auth_restoring_session)
    Box(
        Modifier.fillMaxSize().pageGround(MaterialTheme.colorScheme.background).semantics {
            contentDescription = restoring
            liveRegion = LiveRegionMode.Polite
        },
        contentAlignment = Alignment.Center,
    ) {
        OkouLoadingMark()
    }
}

@Composable
private fun SessionEntryProgress() {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(ContentReadFeedbackDelayMillis)
        visible = true
    }
    Box(Modifier.size(20.dp).clearAndSetSemantics {}) {
        if (visible) OkouCircularProgressIndicator(Modifier.fillMaxSize(), strokeWidth = 2.dp)
    }
}

/**
 * A full-width entry action, Material's button at iOS `OkouButtonStyle`'s large height (`52 dp`):
 * neutral tonal unless it is the page's one commit.
 */
@Composable
private fun SessionAction(
    @StringRes label: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    treatment: OkouActionTreatment = OkouActionTreatment.Outline,
) {
    OkouActionButton(
        label = stringResource(label),
        onClick = onClick,
        modifier = modifier.fillMaxWidth().heightIn(min = OkouControl.largeHeight),
        enabled = enabled,
        treatment = treatment,
        pending = !enabled,
        announcePending = false,
    )
}

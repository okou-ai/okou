package ai.okou.android.artifacts

import ai.okou.android.ConfirmedShareLink
import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LatestCopyJob
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.ShareLinkAccess
import ai.okou.android.ShareLinkChoice
import ai.okou.android.ShareLinkChoiceGroup
import ai.okou.android.ShareLinkNote
import ai.okou.android.ShareLinkPanelActions
import ai.okou.android.ShareLinkScopeChoices
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.ArtifactVisibilityAudienceRole
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.shareLinkScopeLabel
import ai.okou.android.updateFocusOutline
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal class ArtifactLinkActions(
    val state: ArtifactLinkState,
    val panelOpen: Boolean,
    val refresh: () -> Unit,
    val copy: () -> Unit,
    val share: () -> Unit,
    val manage: () -> Unit,
    val openWebsiteLink: (() -> Unit)?,
)

private enum class LinkPanel {
    Share,
    Manage,
}

@Composable
internal fun ArtifactLinkControls(
    previewId: String,
    source: ArtifactLinkSource?,
    title: String,
    model: ArtifactCatalogModel,
    onLinkCopyFeedback: (CopyFeedbackNotice) -> Unit,
    content: @Composable (ArtifactLinkActions?) -> Unit,
) {
    val editor = remember(model, source) { source?.let(model::linkEditor) }
    val state = editor?.state?.collectAsStateWithLifecycle()?.value
    var panel by remember(previewId, editor) { mutableStateOf<LinkPanel?>(null) }
    val scope = key(previewId, editor) { rememberCoroutineScope() }
    val copyJob = remember(previewId, editor) { LatestCopyJob() }
    var visitPrefetchConsumed by remember(previewId, editor) { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val reportCopyFeedback by rememberUpdatedState(onLinkCopyFeedback)
    if (editor != null) {
        LaunchedWhenInteractive(previewId, editor) { editor.refresh() }
        LifecycleResumeEffect(previewId, editor) {
            onPauseOrDispose { visitPrefetchConsumed = true }
        }
    }
    fun copy(link: ArtifactLink) {
        copyJob.launch(scope) {
            val notice = clipboard.copyArtifactLink(link)
            ensureActive()
            notice?.let(reportCopyFeedback)
        }
    }

    content(
        if (editor == null || state == null) null
        else
            ArtifactLinkActions(
                state,
                panelOpen = panel != null,
                refresh = {
                    if (!visitPrefetchConsumed && editor.state.value.usable != null) {
                        visitPrefetchConsumed = true
                    } else {
                        visitPrefetchConsumed = true
                        editor.refresh()
                    }
                },
                copy = { editor.state.value.usable?.let(::copy) },
                share = {
                    copyJob.cancel()
                    panel = LinkPanel.Share
                },
                manage = {
                    copyJob.cancel()
                    editor.resetDraft()
                    panel = LinkPanel.Manage
                },
                openWebsiteLink =
                    if (source is ArtifactLinkSource.File) null
                    else {
                        {
                            copyJob.cancel()
                            if (editor.state.value.usable == null) editor.refresh()
                            panel = LinkPanel.Share
                        }
                    },
            ),
    )
    val activePanel = panel
    if (activePanel != null && editor != null && state != null) {
        LifecycleResumeEffect(previewId, editor, activePanel) {
            if (editor.state.value.phase == ArtifactLinkPhase.ReadFailed) editor.refresh()
            onPauseOrDispose {}
        }
        key(previewId, editor, activePanel) {
            ArtifactLinkPanel(
                activePanel,
                title,
                state,
                select = editor::select,
                selectRole = editor::selectRole,
                save = editor::save,
                onLinkCopyFeedback = { reportCopyFeedback(it) },
                dismiss = {
                    if (activePanel == LinkPanel.Manage) editor.resetDraft()
                    panel = null
                },
            )
        }
    }
}

private suspend fun Clipboard.copyArtifactLink(link: ArtifactLink): CopyFeedbackNotice? =
    copyPlainTextWithFeedback(
        link.address.toString(),
        if (link.audience == ArtifactAudience.PRIVATE) R.string.artifact_private_link_copied
        else R.string.artifact_link_copied,
        R.string.artifact_link_copy_failed,
    )

@Composable
internal fun ArtifactOverflowMenu(
    @StringRes label: Int,
    links: ArtifactLinkActions?,
    modifier: Modifier = Modifier,
    focus: FocusRequester = remember { FocusRequester() },
    previewItems: List<WorkspaceMenuItem> = emptyList(),
    iconColor: Color = Color.Unspecified,
) {
    var expanded by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
    val panelOpen = links?.panelOpen == true
    LaunchedWhenInteractive(expanded, panelOpen, restoreFocus) {
        if (!expanded && !panelOpen && restoreFocus) {
            restoreFocus = false
            focus.requestFocus()
        }
    }
    Box(modifier) {
        IconButton(
            colors = IconButtonDefaults.iconButtonColors(contentColor = iconColor),
            onClick = {
                restoreFocus = focused
                links?.refresh?.invoke()
                expanded = true
            },
            modifier =
                Modifier.focusRequester(focus)
                    .onFocusChanged { focused = it.isFocused }
                    .updateFocusOutline(
                        CircleShape,
                        MaterialTheme.colorScheme.onSurface,
                        keyboardOnly = true,
                    ),
        ) {
            Icon(
                painterResource(R.drawable.ic_more_vert),
                stringResource(label),
                Modifier.size(24.dp),
            )
        }
        val items =
            if (!expanded) emptyList() else previewItems + (links?.menuItems() ?: emptyList())
        WorkspaceMenu(
            expanded = expanded,
            items =
                items.map { item ->
                    item.copy(
                        onClick = {
                            expanded = false
                            item.onClick()
                        },
                    )
                },
            close = { expanded = false },
        )
    }
}

@Composable
private fun ArtifactLinkActions.menuItems(): List<WorkspaceMenuItem> {
    val link = state.usable
    if (link != null)
        return buildList {
            add(
                WorkspaceMenuItem(
                    stringResource(R.string.artifact_copy_link),
                    R.drawable.ic_content_copy,
                    onClick = copy,
                ),
            )
            if (link.audience != ArtifactAudience.PRIVATE || openWebsiteLink != null)
                add(
                    WorkspaceMenuItem(
                        stringResource(R.string.artifact_share_link),
                        UiR.drawable.okou_ic_share,
                        onClick = openWebsiteLink ?: share,
                    ),
                )
            if (link.canManage)
                add(
                    WorkspaceMenuItem(
                        stringResource(R.string.artifact_manage_access),
                        R.drawable.ic_settings,
                        onClick = manage,
                    ),
                )
        }
    val feedback =
        when (state.phase) {
            ArtifactLinkPhase.Idle,
            ArtifactLinkPhase.Loading -> R.string.artifact_link_loading
            ArtifactLinkPhase.Unavailable -> R.string.artifact_link_unavailable
            ArtifactLinkPhase.ReadFailed -> R.string.artifact_link_load_failed
            else -> UiR.string.settings_saving
        }
    return buildList {
        if (openWebsiteLink != null)
            add(
                WorkspaceMenuItem(
                    stringResource(R.string.artifact_share_link),
                    UiR.drawable.okou_ic_share,
                    onClick = openWebsiteLink,
                ),
            )
        add(WorkspaceMenuItem(stringResource(feedback), enabled = false, onClick = {}))
    }
}

@Composable
private fun ArtifactLinkPanel(
    panel: LinkPanel,
    artifactTitle: String,
    state: ArtifactLinkState,
    select: (ArtifactAudience) -> Unit,
    selectRole: (ArtifactVisibilityAudienceRole) -> Unit,
    save: () -> Unit,
    onLinkCopyFeedback: (CopyFeedbackNotice) -> Unit,
    dismiss: () -> Unit,
) {
    val confirmed = state.confirmed
    val usable = state.usable
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val copyScope = key(usable?.address, usable?.audience) { rememberCoroutineScope() }
    var copying by remember(usable?.address, usable?.audience) { mutableStateOf(false) }
    var actionFailure by remember(usable?.address, usable?.audience) { mutableStateOf<Int?>(null) }
    val manage = panel == LinkPanel.Manage
    val privateLink = usable?.audience == ArtifactAudience.PRIVATE
    val normalAction =
        if (manage) UiR.string.instructions_save
        else if (privateLink) R.string.artifact_copy_link else R.string.artifact_share_link
    val action =
        when (state.phase) {
            ArtifactLinkPhase.Unavailable -> null
            ArtifactLinkPhase.Loading -> R.string.artifact_link_loading
            ArtifactLinkPhase.Saving -> UiR.string.settings_saving
            else -> normalAction
        }
    val shareTitle = usable?.accessLabel()
    val message =
        when {
            state.phase == ArtifactLinkPhase.Unavailable -> R.string.artifact_link_unavailable
            state.phase == ArtifactLinkPhase.ReadFailed -> R.string.artifact_link_load_failed
            state.phase == ArtifactLinkPhase.SaveFailed -> R.string.artifact_link_save_failed
            state.phase == ArtifactLinkPhase.AccessChanged -> R.string.artifact_access_changed
            else -> actionFailure
        }
    fun submit() {
        if (manage) {
            save()
        } else if (usable != null) {
            if (privateLink) {
                if (copying) return
                copying = true
                actionFailure = null
                copyScope.launch {
                    try {
                        val notice = clipboard.copyArtifactLink(usable)
                        ensureActive()
                        if (notice?.isError == true) {
                            actionFailure = notice.message
                        } else {
                            notice?.let(onLinkCopyFeedback)
                            dismiss()
                        }
                    } finally {
                        copying = false
                    }
                }
                return
            }
            val intent =
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, usable.address.toString())
                    putExtra(Intent.EXTRA_TITLE, shareTitle)
                }
            try {
                context.startActivity(Intent.createChooser(intent, null))
                dismiss()
            } catch (_: ActivityNotFoundException) {
                actionFailure = R.string.artifact_link_handoff_failed
            } catch (_: SecurityException) {
                actionFailure = R.string.artifact_link_handoff_failed
            }
        }
    }
    SettingsSheet(
        title =
            stringResource(
                if (manage) R.string.artifact_manage_access else R.string.artifact_share_link,
            ),
        onDismiss = dismiss,
        modifier =
            Modifier.testTag(
                if (manage) "artifact_manage_access_panel" else "artifact_share_link_panel",
            ),
        fullScreenInShortWindow = true,
        showBack = true,
        dismissible = !state.busy,
        pinActions = true,
        actions = {
            ShareLinkPanelActions(
                action = action,
                actionLabels =
                    listOf(R.string.artifact_link_loading) +
                        if (manage) listOf(UiR.string.instructions_save, UiR.string.settings_saving)
                        else listOf(R.string.artifact_copy_link, R.string.artifact_share_link),
                enabled = if (manage) state.canSave else usable != null && !copying,
                pending = state.busy || state.phase == ArtifactLinkPhase.Loading || copying,
                status = message,
                statusIsError =
                    state.phase != ArtifactLinkPhase.SaveFailed || !state.accessUnconfirmed,
                statusLabels =
                    listOf(
                        R.string.artifact_link_unavailable,
                        R.string.artifact_link_load_failed,
                        R.string.artifact_link_save_failed,
                        R.string.artifact_access_changed,
                        R.string.artifact_link_handoff_failed,
                        R.string.artifact_link_copy_failed,
                    ),
                onClick = ::submit,
            )
        },
    ) {
        val version =
            when (val selected = confirmed?.version) {
                ArtifactLinkVersion.CurrentSite ->
                    stringResource(R.string.artifact_link_current_version)
                is ArtifactLinkVersion.Deployment ->
                    selected.number?.let { stringResource(R.string.artifact_link_version, it) }
                        ?: stringResource(R.string.artifact_link_selected_version)
                null -> null
            }
        ShareLinkNote(
            if (version == null) artifactTitle
            else stringResource(UiR.string.artifact_metadata, artifactTitle, version),
        )
        if (confirmed != null) {
            ShareLinkAccess(confirmed.accessLabel(), confirmed = !state.accessUnconfirmed)
            if (manage && confirmed.canManage) {
                ArtifactAccessChoices(confirmed, state, select, selectRole)
            }
            if (!manage && usable != null) {
                ConfirmedShareLink(usable.address.toString())
                if (privateLink) ShareLinkNote(stringResource(R.string.artifact_private_link_hint))
            }
        }
    }
}

@Composable
private fun ArtifactAccessChoices(
    confirmed: ArtifactLink,
    state: ArtifactLinkState,
    select: (ArtifactAudience) -> Unit,
    selectRole: (ArtifactVisibilityAudienceRole) -> Unit,
) {
    val draft = state.draft ?: return
    val privateHint =
        if (
            confirmed.audience == ArtifactAudience.PUBLIC &&
                confirmed.audienceRole == ArtifactVisibilityAudienceRole.VIEWER
        )
            R.string.artifact_private_from_public_viewer_hint
        else R.string.artifact_private_link_hint
    val workspaceHint =
        if (confirmed.organization.isNullOrBlank())
            stringResource(R.string.artifact_workspace_unnamed_hint)
        else stringResource(R.string.artifact_workspace_link_hint, confirmed.organization)
    val workspaceNotice =
        when {
            confirmed.audience == ArtifactAudience.ORGANIZATION -> null
            confirmed.audienceRole == null -> R.string.artifact_workspace_legacy_hint
            else -> R.string.artifact_workspace_role_hint
        }
    val enteringPublic =
        confirmed.audience != ArtifactAudience.PUBLIC && confirmed.audienceRole != null
    ShareLinkScopeChoices(
        heading = R.string.artifact_link_who_can_access,
        choices =
            listOf(
                ShareLinkChoice(
                    ArtifactAudience.PRIVATE,
                    R.string.artifact_link_private,
                    stringResource(privateHint),
                ),
                ShareLinkChoice(
                    ArtifactAudience.ORGANIZATION,
                    R.string.artifact_link_workspace,
                    if (workspaceNotice == null) workspaceHint
                    else "$workspaceHint ${stringResource(workspaceNotice)}",
                ),
                ShareLinkChoice(
                    ArtifactAudience.PUBLIC,
                    R.string.artifact_link_public,
                    stringResource(
                        if (enteringPublic) R.string.artifact_public_first_hint
                        else R.string.artifact_public_link_hint,
                    ),
                ),
            ),
        selected = draft.audience,
        enabled = state.canEdit,
        onSelect = select,
    )
    if (state.offersRoles) {
        ShareLinkChoiceGroup(
            title = draft.audience.roleHeading(),
            choices =
                listOf(
                    ShareLinkChoice(
                        ArtifactVisibilityAudienceRole.VIEWER,
                        R.string.artifact_role_viewer,
                        stringResource(
                            if (draft.audience == ArtifactAudience.ORGANIZATION)
                                R.string.artifact_workspace_viewer_hint
                            else R.string.artifact_role_viewer_hint,
                        ),
                    ),
                    ShareLinkChoice(
                        ArtifactVisibilityAudienceRole.EDITOR,
                        R.string.artifact_role_editor,
                        stringResource(R.string.artifact_role_editor_hint),
                    ),
                ),
            selected = draft.role,
            enabled = state.canEdit,
            onSelect = selectRole,
        )
    }
}

@Composable
private fun ArtifactLink.accessLabel(): String {
    val scope =
        shareLinkScopeLabel(
            audience.label(),
            organization.takeIf { audience == ArtifactAudience.ORGANIZATION },
        )
    if (audience == ArtifactAudience.PRIVATE || audienceRole == null) return scope
    val role =
        when (audienceRole) {
            ArtifactVisibilityAudienceRole.VIEWER -> R.string.artifact_role_viewer
            ArtifactVisibilityAudienceRole.EDITOR -> R.string.artifact_role_editor
        }
    val roleLabel =
        stringResource(
            UiR.string.artifact_metadata,
            stringResource(audience.roleHeading()),
            stringResource(role),
        )
    return stringResource(UiR.string.artifact_metadata, scope, roleLabel)
}

@StringRes
private fun ArtifactAudience.roleHeading() =
    if (this == ArtifactAudience.ORGANIZATION) R.string.artifact_workspace_role
    else R.string.artifact_public_role

@StringRes
private fun ArtifactAudience.label() =
    when (this) {
        ArtifactAudience.PRIVATE -> R.string.artifact_link_private
        ArtifactAudience.ORGANIZATION -> R.string.artifact_link_workspace
        ArtifactAudience.PUBLIC -> R.string.artifact_link_public
    }

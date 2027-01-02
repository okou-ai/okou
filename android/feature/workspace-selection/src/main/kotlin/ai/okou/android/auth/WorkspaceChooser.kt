package ai.okou.android.auth

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.feature.workspaceselection.R
import ai.okou.android.state.rememberSavedKey
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * The workspace switcher: the iOS header's anchored menu, each workspace behind its 28 dp logo with
 * a check on the current one, then pending invitations and Create workspace in their own groups. It
 * stays open while a switch settles, so a failure keeps its place under the list. It opens from its
 * parent layout: give it the trigger's own Box.
 */
@Composable
fun WorkspaceChooser(
    currentId: String,
    choices: EntryWorkspaces,
    workspaceSwitch: WorkspaceSwitch?,
    canSwitch: Boolean,
    chooseWorkspace: (String) -> Unit,
    dismiss: () -> Unit,
    acceptInvitation: (WorkspaceInvitation) -> Unit = {},
    createWorkspace: () -> Unit = {},
    onOpen: () -> Unit = {},
    expanded: Boolean = true,
) {
    val (memberships, invitations, canCreateWorkspace) = choices
    val pending = workspaceSwitch?.failed == false
    var items = emptyList<WorkspaceMenuItem>()
    var failure: Int? = null
    if (expanded) {
        val currentOnOpen by rememberUpdatedState(onOpen)
        LaunchedWhenInteractive(canSwitch) { if (canSwitch) currentOnOpen() }
        // Scoped to one opening, so an old failure is not shown again on the next.
        var attemptedTarget by rememberSavedKey()
        val target = workspaceSwitch?.target?.takeIf { pending }
        failure = workspaceSwitch?.takeIf { it.failed && it.target == attemptedTarget }?.message()
        items = buildList {
            for (workspace in memberships) {
                val current = workspace.id == currentId
                add(
                    WorkspaceMenuItem(
                        workspace.name,
                        selected = current,
                        enabled = !pending && (current || canSwitch),
                        key = workspace.id,
                        leading = {
                            WorkspaceLogo(
                                workspace.id,
                                workspace.name,
                                workspace.uploadedImageUrl,
                                OkouAvatarSize.glassControl,
                            )
                        },
                        trailing =
                            if (target == workspace.id) {
                                { SwitchProgress(R.string.auth_switch_workspace_pending) }
                            } else if (current)
                                null // The check's place, so a name keeps its width while it is
                            // opening.
                            else {
                                { Spacer(Modifier.size(menuTrailingSlot)) }
                            },
                    ) {
                        if (current) dismiss()
                        else {
                            attemptedTarget = workspace.id
                            chooseWorkspace(workspace.id)
                        }
                    },
                )
            }
            for (invitation in invitations) {
                val key = invitationTargetKey(invitation.id)
                val enabled = !pending && canSwitch
                add(
                    WorkspaceMenuItem(
                        invitation.workspaceName,
                        enabled = enabled,
                        key = key,
                        leading = {
                            WorkspaceLogo(
                                invitation.workspaceId,
                                invitation.workspaceName,
                                invitation.uploadedImageUrl,
                                OkouAvatarSize.glassControl,
                            )
                        },
                        trailing = {
                            if (target == key) SwitchProgress(R.string.auth_join_workspace_pending)
                            else JoinLabel(enabled)
                        },
                    ) {
                        attemptedTarget = key
                        acceptInvitation(invitation)
                    },
                )
            }
            if (canCreateWorkspace) {
                add(
                    WorkspaceMenuItem(
                        stringResource(R.string.auth_create_workspace),
                        enabled = !pending && canSwitch,
                        key = CREATE_WORKSPACE_TARGET,
                        leading = {
                            // The plus on the logos' axis.
                            Box(
                                Modifier.size(OkouAvatarSize.glassControl),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painterResource(UiR.drawable.okou_ic_add),
                                    contentDescription = null,
                                    modifier = Modifier.size(OkouIconSize.menu),
                                )
                            }
                        },
                        trailing =
                            if (target == CREATE_WORKSPACE_TARGET) {
                                { SwitchProgress(R.string.auth_create_workspace_pending) }
                            } else null,
                    ) {
                        attemptedTarget = CREATE_WORKSPACE_TARGET
                        createWorkspace()
                    },
                )
            }
        }
    }
    WorkspaceMenu(
        expanded = expanded,
        items = items,
        close = { if (!pending) dismiss() },
        separatorsBefore =
            setOfNotNull(
                memberships.size.takeIf { it > 0 && invitations.isNotEmpty() },
                (memberships.size + invitations.size).takeIf { it > 0 && canCreateWorkspace },
            ),
        showSelectedOnOpen = true,
        footer = failure?.let { { SwitchFailure(it) } },
        alignment = Alignment.Start,
    )
}

private val menuTrailingSlot = 24.dp

private fun WorkspaceSwitch.message(): Int =
    when (kind) {
        WorkspaceSwitchKind.Switch -> R.string.auth_switch_workspace_failed
        WorkspaceSwitchKind.Join -> R.string.auth_join_workspace_failed
        WorkspaceSwitchKind.Create -> R.string.auth_create_workspace_failed
    }

@Composable
private fun SwitchProgress(@StringRes label: Int) {
    val description = stringResource(label)
    Box(Modifier.size(menuTrailingSlot), contentAlignment = Alignment.Center) {
        OkouCircularProgressIndicator(
            Modifier.size(OkouIconSize.menu).semantics {
                contentDescription = description
                liveRegion = LiveRegionMode.Polite
            },
            strokeWidth = 2.dp,
        )
    }
}

@Composable
private fun JoinLabel(enabled: Boolean) {
    Text(
        stringResource(R.string.auth_join_workspace),
        style = MaterialTheme.typography.labelLarge,
        color =
            if (enabled) LocalOkouColors.current.menuAction
            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
    )
}

@Composable
private fun SwitchFailure(@StringRes message: Int) {
    Text(
        stringResource(message),
        Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp).semantics {
            liveRegion = LiveRegionMode.Polite
        },
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
}

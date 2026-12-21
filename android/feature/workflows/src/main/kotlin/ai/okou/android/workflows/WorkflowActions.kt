package ai.okou.android.workflows

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequestOrganizationRole
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequestVisibility
import ai.okou.android.api.generated.workflows.WorkflowAccessOrganizationRole
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.workflows.R
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun WorkflowOverflow(
    enabled: Boolean,
    description: String,
    items: @Composable (() -> Unit) -> List<WorkspaceMenuItem>,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(enabled = enabled, onClick = { open = true }) {
            Icon(painterResource(UiR.drawable.okou_ic_more_horiz), description)
        }
        WorkspaceMenu(
            expanded = open && enabled,
            items = if (open) items { open = false } else emptyList(),
            close = { open = false },
        )
    }
}

@Composable
internal fun WorkflowChangeDialog(
    state: WorkflowState,
    title: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    enabled: Boolean = true,
    destructive: Boolean = true,
    body: @Composable () -> Unit,
) {
    var submitted by remember { mutableStateOf(false) }
    val finished = submitted && !state.writing && state.issue == null
    LaunchedWhenInteractive(finished) { if (finished) onDismiss() }
    OkouConfirmationDialog(
        title = title,
        confirm =
            stringResource(
                if (destructive) UiR.string.okou_action_delete else UiR.string.instructions_save,
            ),
        pendingConfirmLabel =
            stringResource(
                if (destructive) UiR.string.okou_action_deleting else UiR.string.settings_saving,
            ),
        confirmPending = state.writing,
        confirmEnabled = enabled && !state.writing,
        dismissEnabled = !state.writing,
        destructive = destructive,
        onDismiss = onDismiss,
        onConfirm = {
            submitted = true
            onConfirm()
        },
    ) {
        Column {
            body()
            if (submitted && state.issue != null) WorkflowNotice(R.string.workflow_change_failed)
        }
    }
}

private enum class Audience(val label: Int) {
    Private(UiR.string.okou_access_only_me),
    Viewers(R.string.workflow_workspace_viewers),
    Editors(R.string.workflow_workspace_editors);

    fun request() =
        UpdateWorkflowAccessRequest(
            if (this == Private) UpdateWorkflowAccessRequestVisibility.PRIVATE
            else UpdateWorkflowAccessRequestVisibility.ORGANIZATION,
            if (this == Editors) UpdateWorkflowAccessRequestOrganizationRole.EDITOR
            else UpdateWorkflowAccessRequestOrganizationRole.VIEWER,
        )
}

@Composable
internal fun WorkflowOwnerActions(
    model: WorkflowModel,
    state: WorkflowState,
    detail: WorkflowDetail,
    enabled: Boolean,
) {
    val name = workflowDisplayTitle(detail.name, detail.displayName)
    val current =
        when {
            detail.visibility == WorkflowDetailVisibility.PRIVATE -> Audience.Private
            state.access == null -> null
            state.access.organizationRole == WorkflowAccessOrganizationRole.EDITOR ->
                Audience.Editors
            else -> Audience.Viewers
        }
    var sharing by remember(detail.id) { mutableStateOf(false) }
    var deleting by remember(detail.id) { mutableStateOf(false) }
    WorkflowOverflow(enabled, stringResource(R.string.workflow_actions, name)) { dismiss ->
        listOf(
            WorkspaceMenuItem(
                stringResource(R.string.workflow_sharing),
                enabled = current != null,
            ) {
                dismiss()
                sharing = true
            },
            WorkspaceMenuItem(
                stringResource(R.string.workflow_delete_workflow),
                destructive = true,
            ) {
                dismiss()
                deleting = true
            },
        )
    }
    if (sharing && current != null) {
        var selected by remember(current) { mutableStateOf(current) }
        WorkflowChangeDialog(
            state,
            stringResource(R.string.workflow_sharing),
            { sharing = false },
            { model.share(detail.id, selected.request()) },
            enabled = enabled && selected != current,
            destructive = false,
        ) {
            Text(name)
            Column(Modifier.selectableGroup()) {
                for (option in Audience.entries) {
                    Row(
                        Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(
                                selected == option,
                                enabled = enabled,
                                role = Role.RadioButton,
                                onClick = { selected = option },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selected == option,
                            onClick = null,
                            enabled = enabled,
                        )
                        Text(stringResource(option.label))
                    }
                }
            }
            Text(
                stringResource(
                    if (selected == Audience.Private && current != Audience.Private)
                        R.string.workflow_unshare_note
                    else R.string.workflow_sharing_note,
                ),
            )
        }
    }
    if (deleting)
        WorkflowChangeDialog(
            state,
            stringResource(R.string.workflow_delete_workflow),
            { deleting = false },
            { model.deleteWorkflow(detail.id) },
            enabled = enabled,
        ) {
            Text(stringResource(R.string.workflow_delete_impact, name))
        }
}

package ai.okou.android.workflows

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFieldRadio
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequestOrganizationRole
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequestVisibility
import ai.okou.android.api.generated.workflows.WorkflowAccessOrganizationRole
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.workflows.R
import ai.okou.android.rememberSingleChoiceSharingDraft
import ai.okou.android.workflowLabel
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics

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
    onConfirm: () -> Boolean,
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
        onConfirm = { if (onConfirm()) submitted = true },
        actionStatus = {
            if (submitted && state.issue != null) {
                Text(
                    stringResource(R.string.workflow_change_failed),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium,
                    color =
                        if (state.issue.confirmedFailure) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) {
        Column { body() }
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
        when (val sharing = state.sharing) {
            null -> null
            WorkflowSharing.Private -> Audience.Private
            is WorkflowSharing.Shared ->
                if (sharing.access.organizationRole == WorkflowAccessOrganizationRole.EDITOR)
                    Audience.Editors
                else Audience.Viewers
        }
    var sharing by remember(detail.id) { mutableStateOf(false) }
    val deleteTarget = state.deleteTarget
    var deleting by remember(deleteTarget) { mutableStateOf(false) }
    fun showDeleteDialog(show: Boolean) {
        state.issue?.failedDeletion?.let(model::dismissDeleteFailure)
        deleting = show
    }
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
                stringResource(
                    workflowLabel(R.string.workflow_delete_workflow, R.string.skill_delete_skill),
                ),
                destructive = true,
            ) {
                dismiss()
                showDeleteDialog(true)
            },
        )
    }
    if (sharing) {
        val shareDraft =
            rememberSingleChoiceSharingDraft(
                key = detail.id,
                privateChoice = Audience.Private,
                confirmed = current,
            )
        val canChange = enabled && !state.writing && current != null
        val shareForm = shareDraft.form(confirmed = current, canSubmit = canChange)
        val reviewed = state.sharing
        WorkflowChangeDialog(
            state,
            stringResource(R.string.workflow_sharing),
            { sharing = false },
            {
                val choice = shareDraft.choiceToSave(shareForm)
                reviewed != null &&
                    choice != null &&
                    model.share(detail.id, reviewed, choice.request())
            },
            enabled = shareForm.canSave,
            destructive = false,
        ) {
            Text(name)
            Column(Modifier.selectableGroup()) {
                for (option in Audience.entries) {
                    OkouFieldRadio(
                        label = stringResource(option.label),
                        selected = shareForm.selected == option,
                        enabled = canChange,
                    ) {
                        shareDraft.select(option, current)
                    }
                }
            }
            Text(
                stringResource(
                    if (shareForm.revoking)
                        workflowLabel(R.string.workflow_unshare_note, R.string.skill_unshare_note)
                    else workflowLabel(R.string.workflow_sharing_note, R.string.skill_sharing_note),
                ),
            )
            if (current == null && state.detailFailure != null)
                WorkflowNotice(R.string.workflow_refresh_failed)
        }
    }
    if (deleting && deleteTarget != null)
        WorkflowChangeDialog(
            state,
            stringResource(
                workflowLabel(R.string.workflow_delete_workflow, R.string.skill_delete_skill),
            ),
            { showDeleteDialog(false) },
            { model.deleteWorkflow(deleteTarget) },
            enabled = enabled,
        ) {
            Text(stringResource(R.string.workflow_delete_impact, deleteTarget.title))
        }
}

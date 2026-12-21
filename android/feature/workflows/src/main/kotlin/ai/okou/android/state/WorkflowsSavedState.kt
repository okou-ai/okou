package ai.okou.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable

enum class WorkflowTab {
    Instructions,
    Automations,
}

enum class WorkflowScope {
    All,
    Private,
    Shared,
}

enum class WorkflowDraftAction {
    Create,
    Use,
}

data class WorkflowDraftReturn(val action: WorkflowDraftAction, val restoreFocus: Boolean)

data class WorkflowConnectorVisit(val slug: String, val ruleId: String?)

@Composable
fun rememberWorkflowConnectorVisit(): MutableState<WorkflowConnectorVisit?> =
    rememberSaveable(
        stateSaver =
            listSaver<WorkflowConnectorVisit?, String>(
                save = { visit ->
                    if (visit == null) emptyList() else listOf(visit.slug, visit.ruleId.orEmpty())
                },
                restore = { values ->
                    values.firstOrNull()?.let {
                        WorkflowConnectorVisit(it, values[1].ifEmpty { null })
                    }
                },
            ),
    ) {
        mutableStateOf(null)
    }

@Composable
internal fun rememberWorkflowEditorReturnFocus(
    workflowId: String?,
    initialFocus: String?,
): MutableState<String?> = rememberSaveable(workflowId) { mutableStateOf(initialFocus) }

@Composable
internal fun rememberWorkflowDiscardConfirmation(
    workflowId: String?,
    editing: Boolean,
): MutableState<Boolean> = rememberSaveable(workflowId, editing) { mutableStateOf(false) }

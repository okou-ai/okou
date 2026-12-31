package ai.okou.android.workflows

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionSurface
import ai.okou.android.OkouActionTreatment
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.workflows.R
import ai.okou.android.share.isAllowedSharedUri
import ai.okou.android.workflowLabel
import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun readWorkflowDocument(context: Context, uri: Uri): WorkflowEdit.File {
    require(isAllowedSharedUri(context, uri))
    val resolver = context.contentResolver
    val name =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    val text = requireNotNull(resolver.openInputStream(uri)).use { it.readWorkflowText() }
    return WorkflowEdit.File(name.orEmpty(), text)
}

@Composable
internal fun WorkflowUpload(detail: WorkflowDetail, model: WorkflowModel, enabled: Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var choosing by remember(detail.id) { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            reading = true
            failed = false
            scope.launch {
                try {
                    val file = withContext(Dispatchers.IO) { readWorkflowDocument(context, uri) }
                    val state = model.state.value
                    if (state.detail?.id == detail.id && state.contentEditable && !state.isEditing)
                        model.edit(file)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                } finally {
                    reading = false
                }
            }
        }
    Box {
        OkouActionButton(
            stringResource(R.string.workflow_upload),
            { choosing = true },
            enabled = enabled && !reading,
            pending = reading,
            treatment = OkouActionTreatment.Outline,
        )
        WorkspaceMenu(
            expanded = choosing && enabled,
            items =
                listOf(
                    WorkspaceMenuItem(stringResource(R.string.workflow_new)) {
                        choosing = false
                        model.edit(WorkflowEdit.File("", ""))
                    },
                    WorkspaceMenuItem(stringResource(UiR.string.okou_action_choose_file)) {
                        choosing = false
                        try {
                            launcher.launch(arrayOf("*/*"))
                        } catch (_: ActivityNotFoundException) {
                            failed = true
                        }
                    },
                ),
            close = { choosing = false },
        )
    }
    if (failed) WorkflowNotice(R.string.workflow_file_failed)
}

@Composable
internal fun WorkflowFileRow(
    model: WorkflowModel,
    state: WorkflowState,
    detail: WorkflowDetail,
    path: String,
    enabled: Boolean,
) {
    val file = detail.fileContents?.firstOrNull { it.path == path }
    val ready = enabled && file != null
    var deleting by remember(detail.id, file) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        OkouActionSurface(
            enabled = ready,
            modifier = Modifier.weight(1f),
            treatment = OkouActionTreatment.Text,
            onClick = { if (file != null) model.edit(WorkflowEdit.File(file)) },
        ) {
            Text(path, Modifier.fillMaxWidth())
        }
        if (state.contentEditable) {
            WorkflowOverflow(ready, stringResource(R.string.workflow_actions, path)) { dismiss ->
                listOf(
                    WorkspaceMenuItem(
                        stringResource(UiR.string.okou_action_delete),
                        destructive = true,
                    ) {
                        dismiss()
                        deleting = true
                    },
                )
            }
            if (deleting && file != null)
                WorkflowChangeDialog(
                    state,
                    stringResource(R.string.workflow_delete_file),
                    { deleting = false },
                    { model.deleteFile(detail.id, path, file.content) },
                    enabled = enabled,
                ) {
                    Text(
                        stringResource(
                            workflowLabel(
                                R.string.workflow_delete_file_note,
                                R.string.skill_delete_file_note,
                            ),
                            path,
                        ),
                    )
                }
        }
    }
}

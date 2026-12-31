package ai.okou.android.workflows

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFilterChip
import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequestProvider as Provider
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.workflows.R
import ai.okou.android.workflowLabel
import android.content.ClipData
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

@Composable
internal fun WorkflowImportDialog(imports: WorkflowImports) {
    val progress by imports.progress.collectAsStateWithLifecycle()
    val state = progress ?: return
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var retry by remember(imports, state.sessionId) { mutableIntStateOf(0) }
    state.sessionId?.let { id ->
        LaunchedWhileInteractive(imports, id) { imports.expire() }
        LaunchedWhileInteractive(imports, id, retry) { imports.observe(id) }
    }
    OkouConfirmationDialog(
        title = stringResource(R.string.workflow_import),
        onDismiss = imports::close,
        dismissLabel = stringResource(UiR.string.updates_close),
        confirm =
            stringResource(
                if (state.copied && !state.expired) R.string.workflow_copy_again
                else R.string.workflow_copy_prompt,
            ),
        confirmEnabled = !state.copying,
        confirmPending = state.copying,
        onConfirm = {
            scope.launch {
                imports.copy { text ->
                    val clip = ClipData.newPlainText(null, text)
                    // ClipDescription.EXTRA_IS_SENSITIVE was named in API 33. Set it on older
                    // devices as well.
                    clip.description.extras =
                        PersistableBundle().apply {
                            putBoolean("android.content.extra.IS_SENSITIVE", true)
                        }
                    clipboard.setClipEntry(ClipEntry(clip))
                }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (provider in Provider.entries) {
                    OkouFilterChip(
                        selected = provider == state.provider,
                        enabled = !state.copying,
                        onClick = { if (provider != state.provider) imports.open(provider) },
                        label = {
                            Text(if (provider == Provider.CODEX) "Codex" else "Claude Code")
                        },
                    )
                }
            }
            Text(stringResource(R.string.workflow_import_help))
            if (state.copyFailed) WorkflowNotice(R.string.workflow_copy_failed)
            if (state.expired) WorkflowNotice(R.string.workflow_session_expired)
            else if (state.copied && !state.resultsFailed && state.imported.isEmpty())
                Text(stringResource(R.string.workflow_waiting))
            if (state.resultsFailed) {
                WorkflowNotice(R.string.workflow_import_results_failed)
                OkouActionButton(
                    label = stringResource(UiR.string.okou_retry),
                    onClick = { retry++ },
                    treatment = OkouActionTreatment.Text,
                )
            }
            if (state.imported.isNotEmpty()) {
                Text(
                    stringResource(
                        workflowLabel(R.string.workflow_imported, R.string.skill_imported),
                    ),
                )
                for (name in state.imported.values) Text(name)
            }
        }
    }
}

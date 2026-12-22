package ai.okou.android.remotedevices

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouFormActions
import ai.okou.android.SettingsSheet
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ComputerUsageAction(
    device: RemoteDeviceItem,
    state: RemoteDeviceDirectoryUiState,
    model: RemoteDeviceDirectoryModel,
    enabled: Boolean,
    resumed: Boolean,
) {
    val host = state.resourceHost(device)
    val interactive = enabled && LocalDestinationInteractive.current
    var open by remember(device.id, model, host, interactive) { mutableStateOf(false) }
    OkouActionButton(
        stringResource(R.string.computer_usage),
        onClick = { open = true },
        enabled = enabled && host != null,
        interactive = resumed,
        treatment = OkouActionTreatment.Outline,
    )
    if (!open || host == null) return
    val context = LocalContext.current.applicationContext
    ComputerUsageSheet(onDismiss = { open = false }) { publish ->
        withContext(Dispatchers.IO) { NodeTransport.install(context) }
        model.observeResources(device.id, publish)
    }
}

@Composable
internal fun ComputerUsageSheet(
    onDismiss: () -> Unit,
    observe: suspend ((ComputerUsage) -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var retry by remember { mutableIntStateOf(0) }
    var sample by remember { mutableStateOf<ComputerUsage?>(null) }
    var failure by remember { mutableStateOf<ViewerFailure?>(null) }
    LifecycleResumeEffect(retry) {
        failure = null
        val job = scope.launch {
            try {
                observe { sample = it }
            } catch (error: SessionException) {
                sample = null
                failure = error.failure
            } catch (_: LinkageError) {
                failure = ViewerFailure.Unsupported
            }
        }
        onPauseOrDispose {
            job.cancel()
            sample = null
        }
    }
    SettingsSheet(
        title = stringResource(R.string.computer_usage),
        onDismiss = onDismiss,
        actions = { MetricActions(onDismiss, if (failure != null) ({ retry++ }) else null) },
    ) {
        val error = failure
        val current = sample
        when {
            error != null ->
                Text(
                    stringResource(error.label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            current != null -> ComputerUsageRows(current)
            else -> OkouCircularProgressIndicator()
        }
    }
}

@Composable
internal fun MetricActions(dismiss: () -> Unit, retry: (() -> Unit)? = null) {
    OkouFormActions(
        cancelLabel = stringResource(UiR.string.updates_close),
        confirmLabel = if (retry == null) null else stringResource(UiR.string.okou_retry),
        cancel = dismiss,
        confirm = { retry?.invoke() },
        confirmEnabled = retry != null,
    )
}

@Composable
internal fun ComputerUsageRows(usage: ComputerUsage) {
    val locale = LocalConfiguration.current.locales[0]
    val percent = remember(locale) { NumberFormat.getPercentInstance(locale) }
    val context = LocalContext.current
    fun capacity(value: Capacity?) = value?.let {
        Formatter.formatShortFileSize(context, it.used) +
            " / " +
            Formatter.formatShortFileSize(context, it.total)
    }
    MetricRow(
        stringResource(R.string.computer_cpu),
        usage.cpuPercent?.let { percent.format(it / 100) },
    )
    MetricRow(stringResource(R.string.computer_memory), capacity(usage.memory))
    MetricRow(stringResource(R.string.computer_disk), capacity(usage.disk))
    TrafficRows(usage.download, usage.upload)
}

@Composable
internal fun TrafficRows(download: Long?, upload: Long?) {
    val context = LocalContext.current
    val resources = LocalResources.current
    fun rate(bytes: Long?) = bytes?.let {
        resources.getString(R.string.computer_rate, Formatter.formatShortFileSize(context, it))
    }
    MetricRow(stringResource(R.string.computer_download), rate(download))
    MetricRow(stringResource(R.string.computer_upload), rate(upload))
}

@Composable
internal fun MetricRow(label: String, value: String?) {
    Column(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value ?: "—",
            style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
        )
    }
}

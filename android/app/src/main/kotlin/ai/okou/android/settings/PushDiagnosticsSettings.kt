package ai.okou.android.settings

import ai.okou.android.R
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSection
import ai.okou.android.push.NotificationPostResult
import ai.okou.android.push.PushDiagnosticSnapshot
import ai.okou.android.push.PushDiagnostics
import ai.okou.android.push.PushNotificationRenderer
import ai.okou.android.push.PushRegistrationOutcome
import ai.okou.android.push.isPlayServicesAvailable
import ai.okou.android.settingsDetailsStacked
import android.app.NotificationManager
import android.os.Build
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class DevicePushStatus(
    val playServices: Boolean,
    val appNotifications: Boolean,
    val channel: Int,
)

@Composable
internal fun PushDiagnosticsSettings(diagnostics: PushDiagnostics, foregroundRevision: Int) {
    val context = LocalContext.current
    val events by diagnostics.snapshots.collectAsStateWithLifecycle(PushDiagnosticSnapshot())
    val device by
        produceState<DevicePushStatus?>(null, foregroundRevision, context) {
            value =
                withContext(Dispatchers.IO) {
                    val channel =
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                            R.string.settings_push_diagnostics_not_applicable
                        } else {
                            val manager = context.getSystemService(NotificationManager::class.java)
                            val importance =
                                manager
                                    ?.getNotificationChannel(
                                        PushNotificationRenderer.CHANNEL_ID_CHAT_RUNS,
                                    )
                                    ?.importance
                            when {
                                importance == null ->
                                    R.string.settings_push_diagnostics_channel_missing
                                importance == NotificationManager.IMPORTANCE_NONE ->
                                    R.string.settings_notifications_off
                                else -> R.string.settings_notifications_on
                            }
                        }
                    DevicePushStatus(
                        isPlayServicesAvailable(context),
                        NotificationManagerCompat.from(context).areNotificationsEnabled(),
                        channel,
                    )
                }
        }
    PushDiagnosticsContent(device, events)
}

@Composable
internal fun PushDiagnosticsContent(device: DevicePushStatus?, events: PushDiagnosticSnapshot) {
    val checking = stringResource(R.string.settings_push_diagnostics_checking)
    SettingsSection(stringResource(R.string.settings_push_diagnostics)) {
        SettingsGroup {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsDetailRow(
                    stringResource(R.string.settings_push_diagnostics_play_services),
                    device?.let {
                        stringResource(
                            if (it.playServices) R.string.settings_push_diagnostics_available
                            else R.string.settings_notifications_unavailable,
                        )
                    } ?: checking,
                )
                SettingsDetailRow(
                    stringResource(R.string.settings_push_diagnostics_app_permission),
                    device?.let {
                        stringResource(
                            if (it.appNotifications) R.string.settings_notifications_on
                            else R.string.settings_notifications_off,
                        )
                    } ?: checking,
                )
                SettingsDetailRow(
                    stringResource(R.string.settings_push_diagnostics_channel),
                    device?.let { stringResource(it.channel) } ?: checking,
                )
            }
        }
    }
    SettingsSection(stringResource(R.string.settings_push_diagnostics_recent)) {
        SettingsGroup {
            DiagnosticEventRow(
                stringResource(R.string.settings_push_diagnostics_registration),
                events.registration?.timeMillis,
                events.registration?.outcome?.label(),
            )
            HorizontalDivider()
            DiagnosticEventRow(
                stringResource(R.string.settings_push_diagnostics_receipt),
                events.receipt?.timeMillis,
                events.receipt?.outcome?.label(),
            )
        }
    }
    SettingsDetailStatus(stringResource(R.string.settings_push_diagnostics_scope))
}

@Composable
private fun DiagnosticEventRow(title: String, timeMillis: Long?, label: Int?) {
    val typography = MaterialTheme.typography
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val time = timeMillis?.let {
        DateUtils.formatDateTime(
            LocalContext.current,
            it,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
        )
    }
    val stacked = settingsDetailsStacked()
    Column(
        Modifier.fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .heightIn(min = 72.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (stacked || time == null) {
            Text(title, Modifier.fillMaxWidth(), style = typography.bodyLarge)
            if (time != null) {
                Text(
                    time,
                    Modifier.fillMaxWidth(),
                    color = muted,
                    style = typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                )
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, Modifier.weight(1f), style = typography.bodyLarge)
                Text(
                    time,
                    Modifier.weight(1f),
                    color = muted,
                    style = typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    textAlign = TextAlign.End,
                )
            }
        }
        Text(
            stringResource(label ?: R.string.settings_push_diagnostics_no_event),
            Modifier.fillMaxWidth(),
            color = muted,
            style = typography.bodyMedium,
        )
    }
}

private fun PushRegistrationOutcome.label(): Int =
    when (this) {
        PushRegistrationOutcome.Registered -> R.string.settings_push_diagnostics_registered
        PushRegistrationOutcome.NotRegistered -> R.string.settings_push_diagnostics_not_registered
        PushRegistrationOutcome.PermissionDenied -> R.string.settings_push_diagnostics_blocked
        PushRegistrationOutcome.Unavailable -> R.string.settings_notifications_unavailable
        PushRegistrationOutcome.Failed -> R.string.settings_push_diagnostics_sync_failed
    }

private fun NotificationPostResult.label(): Int =
    when (this) {
        NotificationPostResult.Posted -> R.string.settings_push_diagnostics_posted
        NotificationPostResult.Blocked -> R.string.settings_push_diagnostics_blocked
        NotificationPostResult.SessionRejected ->
            R.string.settings_push_diagnostics_session_rejected
        NotificationPostResult.ForegroundSuppressed -> R.string.settings_push_diagnostics_foreground
    }

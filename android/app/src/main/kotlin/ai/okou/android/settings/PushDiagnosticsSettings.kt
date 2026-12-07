package ai.okou.android.settings

import ai.okou.android.R
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSection
import ai.okou.android.push.NotificationPostResult
import ai.okou.android.push.PushDiagnosticSnapshot
import ai.okou.android.push.PushDiagnostics
import ai.okou.android.push.PushNotificationRenderer
import ai.okou.android.push.PushRegistrationOutcome
import ai.okou.android.push.isPlayServicesAvailable
import android.app.NotificationManager
import android.os.Build
import android.text.format.DateUtils
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class DevicePushStatus(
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
    val currentDevice = device
    val deviceDetail =
        if (currentDevice == null) {
            stringResource(R.string.settings_push_diagnostics_checking)
        } else {
            listOf(
                    stringResource(
                        R.string.settings_push_diagnostics_play_services,
                        stringResource(
                            if (currentDevice.playServices)
                                R.string.settings_push_diagnostics_available
                            else R.string.settings_notifications_unavailable,
                        ),
                    ),
                    stringResource(
                        R.string.settings_push_diagnostics_app_permission,
                        stringResource(
                            if (currentDevice.appNotifications) R.string.settings_notifications_on
                            else R.string.settings_notifications_off,
                        ),
                    ),
                    stringResource(
                        R.string.settings_push_diagnostics_channel,
                        stringResource(currentDevice.channel),
                    ),
                )
                .joinToString("\n")
        }
    SettingsSection(stringResource(R.string.settings_push_diagnostics)) {
        SettingsGroup {
            DiagnosticRow(R.string.settings_push_diagnostics_device, deviceDetail)
            HorizontalDivider()
            DiagnosticRow(
                R.string.settings_push_diagnostics_registration,
                diagnosticEventText(
                    events.registration?.timeMillis,
                    events.registration?.outcome?.label(),
                ),
            )
            HorizontalDivider()
            DiagnosticRow(
                R.string.settings_push_diagnostics_receipt,
                diagnosticEventText(events.receipt?.timeMillis, events.receipt?.outcome?.label()),
            )
        }
    }
}

@Composable
private fun DiagnosticRow(title: Int, detail: String) {
    SettingsRow(
        stringResource(title),
        leading = { SettingsIcon(R.drawable.ic_notifications) },
        supportingText = detail,
    )
}

@Composable
private fun diagnosticEventText(timeMillis: Long?, label: Int?): String {
    if (timeMillis == null || label == null) {
        return stringResource(R.string.settings_push_diagnostics_no_event)
    }
    return stringResource(label) +
        "\n" +
        DateUtils.formatDateTime(
            LocalContext.current,
            timeMillis,
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME,
        )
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

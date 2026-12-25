package ai.okou.android.remotedevices

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormActions
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.remotedevices.R
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

@Composable
internal fun PhoneUiState.backgroundRestricted(): Boolean {
    if (status != AndroidNodeHostStatus.Online || !phone.inBackgroundMode) return false
    val context = LocalContext.current
    var restricted by remember(phone) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        restricted =
            context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
    }
    return restricted
}

private fun Context.openAppInfo(): Boolean =
    try {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()),
        )
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

@Composable
internal fun PhoneBackgroundWarning(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var manual by remember { mutableStateOf(false) }
    SettingsGroup {
        SettingsRow(
            title = stringResource(R.string.phone_restriction_title),
            leading = { SettingsIcon(R.drawable.okou_ic_battery_medium) },
            supportingText =
                stringResource(
                    if (manual) R.string.phone_battery_path else R.string.phone_restriction_body,
                ),
            supportingTextStyle = MaterialTheme.typography.bodyMedium,
        )
        FlowRow(
            Modifier.fillMaxWidth()
                .padding(horizontal = OkouListDefaults.RowEdge)
                .padding(bottom = OkouSpace.sm),
            horizontalArrangement = Arrangement.End,
        ) {
            OkouActionButton(
                stringResource(R.string.phone_not_now),
                onDismiss,
                treatment = OkouActionTreatment.Text,
            )
            if (!manual)
                OkouActionButton(
                    stringResource(R.string.phone_open_settings),
                    { manual = !context.openAppInfo() },
                    treatment = OkouActionTreatment.Text,
                )
        }
    }
}

@Composable
internal fun PhoneBackgroundRow() {
    val title = stringResource(R.string.phone_background_activity)
    var open by remember { mutableStateOf(false) }
    SettingsRow(
        title = title,
        leading = { SettingsIcon(R.drawable.okou_ic_battery_medium) },
        value = stringResource(R.string.phone_restricted),
        onClick = { open = true },
    )
    if (!open) return
    val context = LocalContext.current
    var manual by remember { mutableStateOf(false) }
    SettingsSheet(
        title = title,
        onDismiss = { open = false },
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(UiR.string.updates_close),
                confirmLabel = if (manual) null else stringResource(R.string.phone_open_settings),
                cancel = { open = false },
                confirm = { if (context.openAppInfo()) open = false else manual = true },
                confirmEnabled = true,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
            if (manual) SettingsSheetDescription(stringResource(R.string.phone_battery_path))
            SettingsSheetDescription(stringResource(R.string.phone_battery_help))
            SettingsSheetDescription(stringResource(R.string.phone_battery_cost))
        }
    }
}

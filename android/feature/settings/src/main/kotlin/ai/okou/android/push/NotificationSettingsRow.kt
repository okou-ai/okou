package ai.okou.android.push

import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

enum class NotificationSettingStatus(@StringRes val labelRes: Int) {
    On(R.string.settings_notifications_on),
    Off(R.string.settings_notifications_off),
    Unavailable(R.string.settings_notifications_unavailable),
}

fun resolveNotificationSettingStatus(
    pushAvailable: Boolean,
    registrationState: PushRegistrationState,
    notificationsEnabled: Boolean,
): NotificationSettingStatus =
    when {
        !pushAvailable || registrationState is PushRegistrationState.Unavailable ->
            NotificationSettingStatus.Unavailable
        notificationsEnabled -> NotificationSettingStatus.On
        else -> NotificationSettingStatus.Off
    }

@Composable
fun NotificationsSettings(
    status: NotificationSettingStatus,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val available = status != NotificationSettingStatus.Unavailable
    SettingsRow(
        title = stringResource(R.string.settings_notifications),
        leading = { SettingsIcon(UiR.drawable.okou_ic_notifications) },
        modifier = modifier,
        value = stringResource(status.labelRes),
        onClick = onClick,
        enabled = available,
        showChevron = available,
        supportingText =
            if (available) null
            else stringResource(R.string.settings_notifications_unavailable_detail),
        valueMaxLines = 1,
        reserveValueSpace = true,
    )
}

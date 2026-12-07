package ai.okou.android.push

import ai.okou.android.R
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource

internal enum class NotificationSettingStatus(@StringRes val labelRes: Int) {
    On(R.string.settings_notifications_on),
    Off(R.string.settings_notifications_off),
    Unavailable(R.string.settings_notifications_unavailable),
}

internal fun resolveNotificationSettingStatus(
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
internal fun NotificationsSettings(
    status: NotificationSettingStatus,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val available = status != NotificationSettingStatus.Unavailable
    SettingsRow(
        title = stringResource(R.string.settings_notifications),
        leading = { SettingsIcon(R.drawable.ic_notifications) },
        modifier = if (available) modifier else modifier.alpha(0.38f),
        value = stringResource(status.labelRes),
        onClick = if (available) onClick else ({}),
        enabled = available,
        showChevron = available,
        supportingText =
            if (available) null
            else stringResource(R.string.settings_notifications_unavailable_detail),
        valueMaxLines = 1,
        reserveValueSpace = true,
    )
}

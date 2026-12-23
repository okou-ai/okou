package ai.okou.android.preferences

import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsChoiceSheet
import ai.okou.android.core.ui.R as UiR
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource

@Composable
fun TimezoneSelectionSheet(
    current: String,
    title: String,
    dismiss: () -> Unit,
    onSelect: (String) -> Unit,
    atMillis: Long? = null,
) {
    val locale = LocalConfiguration.current.locales[0]
    val utcName = stringResource(UiR.string.settings_timezone_utc)
    val referenceTime = remember(atMillis) { atMillis ?: System.currentTimeMillis() }
    val options =
        remember(current, locale, utcName, referenceTime) {
            timezoneOptions(current, locale, utcName, atMillis = referenceTime)
        }
    SettingsChoiceSheet(
        title,
        dismiss,
        options,
        options.indexOfFirst { it.id == current },
        { it.id },
    ) { zone, position ->
        SettingsChoiceRow(
            timezoneLabel(zone),
            selected = zone.id == current,
            enabled = true,
            onClick = {
                dismiss()
                onSelect(zone.id)
            },
            modifier = position,
        )
    }
}

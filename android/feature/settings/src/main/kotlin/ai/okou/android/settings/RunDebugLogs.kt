package ai.okou.android.settings

import ai.okou.android.OkouActionSurface
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSection
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R
import ai.okou.android.preferences.DebugRunDuration
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberSystemTimeFormatRevision
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import kotlin.time.Instant

@Composable
internal fun RunDebugLogs(model: MemberPreferencesModel?) {
    val state = model?.uiState?.collectAsStateWithLifecycle()?.value
    if (model != null && rememberDestinationResumed()) {
        DisposableEffect(model) {
            model.refreshDebugRun()
            onDispose { model.stopDebugRunRefresh() }
        }
    }
    SettingsSection(stringResource(R.string.settings_debug_run_title)) {
        SettingsGroup {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.settings_debug_run_warning),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    stringResource(R.string.settings_debug_run_reset),
                    style = MaterialTheme.typography.bodyMedium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (duration in DebugRunDuration.entries) {
                        val saving = state?.savingDebugRun == duration
                        OkouActionSurface(
                            onClick = { model?.enableDebugRun(duration) },
                            enabled = state?.busy == false,
                            pending = saving,
                            treatment = OkouActionTreatment.Outline,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(duration.label, Modifier.alpha(if (saving) 0f else 1f))
                                if (saving)
                                    OkouCircularProgressIndicator(
                                        Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                            }
                        }
                    }
                }
                val confirmed = state?.confirmed
                SettingsDetailStatus(
                    when {
                        confirmed == null -> stringResource(UiR.string.chat_project_checking)
                        confirmed.debugRunUntil == null ->
                            stringResource(R.string.settings_debug_run_no_cutoff)
                        else ->
                            stringResource(
                                R.string.settings_debug_run_cutoff,
                                rememberCutoff(
                                    confirmed.debugRunUntil,
                                    checkNotNull(confirmed.timezone),
                                ),
                            )
                    },
                    inset = 0.dp,
                )
            }
        }
    }
}

@Composable
private fun rememberCutoff(until: Instant, timezone: String): String {
    val locale = LocalConfiguration.current.locales[0]
    val context = LocalContext.current
    return remember(until, timezone, locale, rememberSystemTimeFormatRevision()) {
        val time = if (DateFormat.is24HourFormat(context)) "Hms" else "hms"
        val pattern = DateFormat.getBestDateTimePattern(locale, "yMMMd${time}z")
        SimpleDateFormat(pattern, locale)
            .apply { timeZone = TimeZone.getTimeZone(timezone) }
            .format(Date(until.toEpochMilliseconds()))
    }
}

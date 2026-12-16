package ai.okou.android.connectors

import ai.okou.android.R
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.ConnectorAccountPolicyRequestPolicy
import ai.okou.android.core.ui.R as UiR
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.delay

@Composable
internal fun ConnectorAccountPolicyRow(
    title: String,
    policy: ConnectorMemberPolicy?,
    enabled: Boolean,
    update: (ConnectorAccountPolicyRequestPolicy) -> Unit,
    modifier: Modifier = Modifier,
    identity: String? = null,
) {
    val remaining =
        policy?.expiresAt?.let { expiration ->
            // A server-confirmed expiry takes precedence over the device clock.
            if (policy.enabled) policyRemaining(expiration) else Duration.ZERO
        }
    val colors = MaterialTheme.colorScheme
    val canChange = enabled && policy != null
    val summary =
        when {
            policy == null -> null
            !policy.allowed -> stringResource(R.string.connector_access_deny)
            remaining == null -> stringResource(R.string.connector_access_allow_always)
            remaining <= Duration.ZERO -> stringResource(R.string.access_expired)
            else ->
                stringResource(
                    R.string.connector_access_timed,
                    formatConnectorPolicyDuration(LocalConfiguration.current.locales[0], remaining),
                )
        }

    // A timed grant's expiry contains no record of the original duration choice.
    val selected =
        if (policy == null || policy.expiresAt != null) null
        else if (policy.allowed) ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS
        else ConnectorAccountPolicyRequestPolicy.DENY
    ConnectorPolicyMenuRow(
        enabled = canChange,
        modifier = modifier,
        showExpandIcon = policy != null,
        separatorBefore = policyChoices.lastIndex,
        supportingContent = {
            Column {
                if (identity != null) {
                    Text(
                        identity,
                        color = if (policy == null) colors.onSurfaceVariant else Color.Unspecified,
                    )
                }
                if (summary != null) Text(summary)
                else {
                    // Retain a text baseline so M3 computes the same line count while reading.
                    Text("\u00A0", Modifier.clearAndSetSemantics {})
                }
            }
        },
        items = { close ->
            policyChoices.map { (choice, label) ->
                WorkspaceMenuItem(
                    stringResource(label),
                    selected = selected?.let { it == choice },
                    key = choice,
                ) {
                    close()
                    update(choice)
                }
            }
        },
    ) {
        Text(title, color = if (policy == null) colors.onSurface else Color.Unspecified)
    }
}

@Composable
internal fun ConnectorPolicyMenuRow(
    enabled: Boolean,
    supportingContent: @Composable () -> Unit,
    items: @Composable (close: () -> Unit) -> List<WorkspaceMenuItem>,
    modifier: Modifier = Modifier,
    showExpandIcon: Boolean = true,
    separatorBefore: Int? = null,
    segmented: SegmentedRowPosition? = null,
    title: @Composable () -> Unit,
) {
    Box {
        SettingsMenuTrigger(
            enabled = enabled,
            menu = { expanded, close ->
                WorkspaceMenu(
                    expanded = expanded,
                    items = if (expanded) items(close) else emptyList(),
                    close = close,
                    separatorBefore = separatorBefore,
                    showSelectedOnOpen = true,
                )
            },
        ) { trigger, open ->
            ConnectorNavigationRow(
                onClick = open,
                modifier = modifier.then(trigger),
                enabled = enabled,
                segmented = segmented,
                supportingContent = supportingContent,
                trailingContent = {
                    if (showExpandIcon)
                        Icon(painterResource(UiR.drawable.okou_ic_expand_more), null)
                    else Spacer(Modifier.size(24.dp))
                },
                content = title,
            )
        }
    }
}

@Composable
private fun policyRemaining(expiration: Instant): Duration =
    key(expiration) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val now by
            produceState(Clock.System.now(), lifecycle) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    value = Clock.System.now()
                    while (value < expiration) {
                        delay(minOf(1.minutes, expiration - value))
                        value = Clock.System.now()
                    }
                }
            }
        expiration - now
    }

internal fun formatConnectorPolicyDuration(locale: Locale, remaining: Duration): String {
    val wholeMinutes = remaining.inWholeMinutes
    val minutes = wholeMinutes + if (remaining > wholeMinutes.minutes) 1 else 0
    val hours = minutes / 60
    val days = hours / 24
    val measures =
        when {
            days > 0 ->
                listOfNotNull(
                    Measure(days, MeasureUnit.DAY),
                    (hours % 24).takeIf { it > 0 }?.let { Measure(it, MeasureUnit.HOUR) },
                )
            hours > 0 ->
                listOfNotNull(
                    Measure(hours, MeasureUnit.HOUR),
                    (minutes % 60).takeIf { it > 0 }?.let { Measure(it, MeasureUnit.MINUTE) },
                )
            else -> listOf(Measure(minutes, MeasureUnit.MINUTE))
        }
    return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE)
        .formatMeasures(*measures.toTypedArray())
}

private val policyChoices =
    listOf(
        ConnectorAccountPolicyRequestPolicy.ALLOW_ALWAYS to R.string.connector_access_allow_always,
        ConnectorAccountPolicyRequestPolicy.ALLOW_1H to R.string.connector_access_allow_hour,
        ConnectorAccountPolicyRequestPolicy.ALLOW_24H to R.string.connector_access_allow_day,
        ConnectorAccountPolicyRequestPolicy.ALLOW_7D to R.string.connector_access_allow_week,
        ConnectorAccountPolicyRequestPolicy.DENY to R.string.connector_access_deny,
    )

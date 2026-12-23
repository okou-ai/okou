package ai.okou.android.connectors

import ai.okou.android.SegmentedRowPosition
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.feature.connectors.R
import ai.okou.android.formatRemainingDuration
import ai.okou.android.rememberExpiryClock
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import kotlin.time.Duration
import kotlin.time.Instant

@Composable
fun ConnectorAccountPolicyRow(
    title: String,
    policy: ConnectorMemberPolicy,
    enabled: Boolean,
    update: (ConnectorAccountPolicyChoice) -> Unit,
    modifier: Modifier = Modifier,
) {
    val remaining =
        policy.expiresAt?.let { expiration ->
            // A server-confirmed expiry takes precedence over the device clock.
            if (policy.enabled) policyRemaining(expiration) else Duration.ZERO
        }
    val summary =
        when {
            !policy.allowed -> stringResource(UiR.string.access_deny)
            remaining == null -> stringResource(R.string.connector_access_allow_always)
            remaining <= Duration.ZERO -> stringResource(UiR.string.access_expired)
            else ->
                stringResource(
                    R.string.connector_access_timed,
                    formatRemainingDuration(LocalConfiguration.current.locales[0], remaining),
                )
        }

    // A timed grant's expiry contains no record of the original duration choice.
    val selected =
        if (policy.expiresAt != null) null
        else if (policy.allowed) ConnectorAccountPolicyChoice.AllowAlways
        else ConnectorAccountPolicyChoice.Deny
    ConnectorPolicyMenuRow(
        enabled = enabled,
        modifier = modifier,
        separatorBefore = policyChoices.lastIndex,
        supportingContent = { Text(summary) },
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
        Text(title)
    }
}

@Composable
fun ConnectorPolicyMenuRow(
    enabled: Boolean,
    supportingContent: @Composable () -> Unit,
    items: @Composable (close: () -> Unit) -> List<WorkspaceMenuItem>,
    modifier: Modifier = Modifier,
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
                // iOS `ConnectorAccountPolicyMenu`'s `chevron-down`.
                trailingContent = { OkouRowChevron(icon = UiR.drawable.okou_ic_expand_more) },
                content = title,
            )
        }
    }
}

@Composable
private fun policyRemaining(expiration: Instant): Duration =
    key(expiration) {
        val expiries = remember(expiration) { listOf(expiration) }
        expiration - rememberExpiryClock(expiries)
    }

private val policyChoices =
    listOf(
        ConnectorAccountPolicyChoice.AllowHour to R.string.connector_access_allow_hour,
        ConnectorAccountPolicyChoice.AllowDay to R.string.connector_access_allow_day,
        ConnectorAccountPolicyChoice.AllowWeek to R.string.connector_access_allow_week,
        ConnectorAccountPolicyChoice.AllowAlways to R.string.connector_access_allow_always,
        ConnectorAccountPolicyChoice.Deny to UiR.string.access_deny,
    )

package ai.okou.android.remotedevices

import ai.okou.android.GeistFontFamily
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSheet
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.listsandrows.OkouValueRow
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.designsystem.foundations.okouTitle3
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.restoreFocusIfKeyboard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

private data class AccessPage(val duration: RemoteDeviceDuration? = null)

/**
 * iOS `ComputerAccessSheet`: how the agent may use the computer. Asking and blocking take less than
 * the agent has, so they apply at once. Every choice that lets it in first says how far that
 * reaches, and only Confirm access grants it.
 */
@Composable
internal fun ComputerAccessSheet(
    device: RemoteDeviceItem,
    active: Boolean,
    enabled: Boolean,
    onChoose: (RemoteDevicePolicyChoice) -> Unit,
    onDismiss: () -> Unit,
    allowGrants: Boolean,
) {
    var page by remember(device.id, allowGrants) { mutableStateOf(AccessPage()) }
    var returnTo by remember(device.id, allowGrants) { mutableStateOf<RemoteDeviceDuration?>(null) }
    val reviewed = page.duration
    val back: () -> Unit = {
        returnTo = reviewed
        page = AccessPage()
    }
    SettingsSheet(
        page = page,
        pageDepth = { if (it.duration == null) 0 else 1 },
        title =
            stringResource(
                if (reviewed == null) R.string.computers_agent_access
                else R.string.computers_access_title,
            ),
        onDismiss = onDismiss,
        modifier = Modifier.testTag("computer-access-sheet"),
        pinActions = true,
        animateSize = true,
        showBack = reviewed != null,
        onBack = if (reviewed == null) null else back,
        actions =
            if (reviewed == null) null
            else {
                {
                    Column(
                        Modifier.fillMaxWidth().padding(top = OkouSpace.lg),
                        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
                    ) {
                        OkouActionButton(
                            stringResource(R.string.computers_access_confirm),
                            onClick = { onChoose(RemoteDevicePolicyChoice.Allow(reviewed)) },
                            modifier = Modifier.fillMaxWidth().testTag("computer-access-confirm"),
                            // The computer can stop offering a duration while it is being read.
                            enabled = enabled && reviewed in device.availableDurations,
                        )
                        OkouActionButton(
                            stringResource(R.string.computers_access_other_duration),
                            onClick = back,
                            modifier = Modifier.fillMaxWidth(),
                            treatment = OkouActionTreatment.Outline,
                        )
                    }
                }
            },
    ) { shown ->
        if (shown.duration == null) {
            val durations = device.availableDurations.takeIf { allowGrants }.orEmpty()
            val origin = returnTo
            val focus = remember { FocusRequester() }
            val input = LocalInputModeManager.current
            LaunchedWhenInteractive(origin, enabled = origin != null) {
                if (enabled) focus.restoreFocusIfKeyboard(input)
                returnTo = null
            }
            OkouSectionHeader(
                device.displayName,
                Modifier.padding(bottom = OkouListDefaults.HeaderSpacing),
            )
            SettingsGroup {
                OkouValueRow(
                    stringResource(
                        if (active) R.string.computers_policy_stop_and_ask
                        else UiR.string.okou_access_ask_each_time,
                    ),
                    value = null,
                    modifier =
                        if (origin != null && origin !in durations) Modifier.focusRequester(focus)
                        else Modifier,
                    onClick = { onChoose(RemoteDevicePolicyChoice.Ask) },
                    enabled = enabled,
                    showChevron = false,
                )
                for (duration in durations) {
                    SettingsDivider(startInset = OkouListDefaults.DividerInset)
                    OkouValueRow(
                        stringResource(remoteDeviceDurationLabel(duration)),
                        value = null,
                        modifier =
                            if (duration == origin) Modifier.focusRequester(focus) else Modifier,
                        onClick = { page = AccessPage(duration) },
                        enabled = enabled,
                    )
                }
                SettingsDivider(startInset = OkouListDefaults.DividerInset)
                OkouValueRow(
                    stringResource(R.string.computers_policy_block),
                    value = null,
                    onClick = { onChoose(RemoteDevicePolicyChoice.Deny) },
                    enabled = enabled,
                    showChevron = false,
                )
            }
        } else {
            Column(
                Modifier.padding(horizontal = OkouListDefaults.RowEdge),
                verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
            ) {
                Text(
                    device.displayName,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    stringResource(remoteDeviceDurationLabel(shown.duration)),
                    Modifier.semantics { heading() },
                    color = MaterialTheme.colorScheme.onSurface,
                    style = okouTitle3(GeistFontFamily),
                )
                Text(
                    stringResource(R.string.computers_access_scope),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

package ai.okou.android.preferences

import ai.okou.android.LocalSystemTimeFormatRevision
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouListItem
import ai.okou.android.isShortWindowHeight
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.settingsChoiceListContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.unit.dp

@Composable
fun TimezoneSelectionSheet(
    current: String,
    title: String,
    dismiss: () -> Unit,
    onSelect: (String) -> Unit,
    atMillis: Long? = null,
) {
    val store = LocalTimezoneOptionStore.current
    val locale = LocalConfiguration.current.locales[0]
    val utcName = stringResource(UiR.string.settings_timezone_utc)
    val systemTimeRevision =
        if (atMillis == null) LocalSystemTimeFormatRevision.current?.intValue ?: 0 else 0
    val referenceTime =
        remember(atMillis, systemTimeRevision) { atMillis ?: System.currentTimeMillis() }
    val cached = store.getIfValid(current, locale, utcName, referenceTime)
    var prepared by
        remember(store, current, locale, utcName, referenceTime) {
            mutableStateOf<List<TimezoneOption>?>(null)
        }
    val options = cached ?: prepared
    if (options == null) {
        LaunchedEffect(store, current, locale, utcName, referenceTime) {
            prepared = store.prepare(current, locale, utcName, referenceTime)
        }
    }
    val body: @Composable () -> Unit =
        if (options != null) {
            val selectedIndex =
                remember(options, current) { options.indexOfFirst { it.id == current } }
            settingsChoiceListContent(options, selectedIndex, { it.id }) { zone, position ->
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
        } else {
            { TimezoneSelectionPendingContent() }
        }
    SettingsSheet(title, dismiss, scroll = SettingsSheetScroll.None, dismissible = true) { body() }
}

@Composable
private fun TimezoneSelectionPendingContent() {
    val topPadding = if (isShortWindowHeight()) 8.dp else 0.dp
    val visible = rememberPreparationSkeleton(preparing = true)
    Box(Modifier.fillMaxSize().padding(top = topPadding)) {
        if (visible) {
            Box(Modifier.clearAndSetSemantics { hideFromAccessibility() }) {
                SettingsGroup {
                    repeat(4) { index ->
                        if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                        OkouListItem(Modifier.fillMaxWidth()) {
                            OkouSkeletonLine(
                                MaterialTheme.typography.bodyLarge.lineHeight,
                                barModifier =
                                    Modifier.fillMaxWidth(if (index % 2 == 0) 0.55f else 0.42f),
                            )
                        }
                    }
                }
            }
        }
    }
}

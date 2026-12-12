package ai.okou.android

import ai.okou.android.state.rememberSettingsChoiceFocus
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal val ShareLinkTextInset = 16.dp

internal data class ShareLinkChoice<T>(
    val value: T,
    @param:StringRes val label: Int,
    val hint: String,
)

@Composable
internal fun <T : Enum<T>> ShareLinkScopeChoices(
    @StringRes heading: Int,
    choices: List<ShareLinkChoice<T>>,
    selected: T?,
    enabled: Boolean,
    onSelect: (T) -> Unit,
    content: @Composable (scopeChoices: @Composable () -> Unit) -> Unit = { it() },
) {
    SettingsChoiceFocus(
        rememberSettingsChoiceFocus(),
        initialKey = selected?.name,
        isAvailable = { key -> choices.any { it.value.name == key } },
        // An opening sheet can consume bringIntoView's scroll before the body sees it.
        selectionPending = !LocalSettingsSheetExpanded.current,
        revealOnOpen = true,
    ) { position ->
        content {
            ShareLinkChoiceGroup(heading, choices, selected, enabled, onSelect) {
                position(it.name)
            }
        }
    }
}

@Composable
internal fun <T> ShareLinkChoiceGroup(
    @StringRes title: Int,
    choices: List<ShareLinkChoice<T>>,
    selected: T?,
    enabled: Boolean,
    onSelect: (T) -> Unit,
    rowModifier: (T) -> Modifier = { Modifier },
) {
    Text(
        stringResource(title),
        Modifier.padding(horizontal = ShareLinkTextInset, vertical = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
    )
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        choices.forEach { (value, label, hint) ->
            SettingsRadioRow(
                stringResource(label),
                selected = selected == value,
                enabled = enabled,
                supportingText = hint,
                modifier = rowModifier(value),
                onClick = { onSelect(value) },
            )
        }
    }
}

@Composable
internal fun ConfirmedShareLink(url: String) {
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = ShareLinkTextInset),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            url,
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
internal fun ShareLinkNote(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.padding(horizontal = ShareLinkTextInset),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun ShareLinkAccess(scope: String, confirmed: Boolean) {
    val label =
        if (confirmed) R.string.artifact_link_current_access
        else R.string.artifact_link_last_confirmed_access
    ShareLinkNote(
        stringResource(label, scope),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
internal fun shareLinkScopeLabel(@StringRes label: Int, workspaceName: String?): String {
    val scope = stringResource(label)
    return if (workspaceName.isNullOrBlank()) scope
    else stringResource(R.string.artifact_metadata, scope, workspaceName)
}

@Composable
internal fun ShareLinkPanelActions(
    @StringRes action: Int?,
    actionLabels: List<Int>,
    enabled: Boolean,
    pending: Boolean,
    @StringRes status: Int?,
    statusLabels: List<Int>,
    onClick: () -> Unit,
    statusIsError: Boolean = true,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val statusScrolls = constraints.hasBoundedHeight
        val statusStyle = MaterialTheme.typography.bodyMedium
        val statusHeight =
            if (statusScrolls) {
                val twoLines = with(LocalDensity.current) { statusStyle.lineHeight.toDp() * 2 }
                minOf(twoLines, maxHeight / 3)
            } else maxHeight
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(horizontal = ShareLinkTextInset)
                    .heightIn(max = statusHeight),
            ) {
                for (label in statusLabels) {
                    Text(
                        stringResource(label),
                        Modifier.clearAndSetSemantics {}.alpha(0f),
                        style = statusStyle,
                    )
                }
                if (status != null) {
                    val scroll =
                        if (statusScrolls) Modifier.verticalScroll(rememberScrollState())
                        else Modifier
                    Text(
                        stringResource(status),
                        scroll.semantics { liveRegion = LiveRegionMode.Polite },
                        style = statusStyle,
                        color =
                            if (statusIsError) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (action != null) {
                OkouActionButton(
                    stringResource(action),
                    onClick = onClick,
                    modifier = Modifier.widthIn(min = 88.dp),
                    enabled = enabled,
                    layoutLabels = actionLabels.map { stringResource(it) },
                    retainDisabledFocus = pending && !enabled,
                )
            }
        }
    }
}

package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSection
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.okouFloatingContainer
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceRow
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.composer.R
import ai.okou.android.settingsRowClickable
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@get:StringRes
private val VisualizationOutput.label: Int
    get() =
        when (this) {
            VisualizationOutput.Presentation -> R.string.visualization_presentation
            VisualizationOutput.Website -> R.string.visualization_website
            VisualizationOutput.Spreadsheet -> R.string.visualization_spreadsheet
            VisualizationOutput.Report -> R.string.visualization_report
        }

@get:StringRes
private val VisualizationChart.label: Int
    get() =
        when (this) {
            VisualizationChart.Bar -> R.string.visualization_bar
            VisualizationChart.Line -> R.string.visualization_line
            VisualizationChart.Pie -> R.string.visualization_pie
            VisualizationChart.Scatter -> R.string.visualization_scatter
            VisualizationChart.Area -> R.string.visualization_area
            VisualizationChart.StackedBar -> R.string.visualization_stacked_bar
            VisualizationChart.Heatmap -> R.string.visualization_heatmap
            VisualizationChart.Bubble -> R.string.visualization_bubble
            VisualizationChart.Radar -> R.string.visualization_radar
            VisualizationChart.Sankey -> R.string.visualization_sankey
            VisualizationChart.Gantt -> R.string.visualization_gantt
            VisualizationChart.BarRace -> R.string.visualization_bar_race
            VisualizationChart.Candlestick -> R.string.visualization_candlestick
            VisualizationChart.Funnel -> R.string.visualization_funnel
            VisualizationChart.NestedDonut -> R.string.visualization_nested_donut
            VisualizationChart.RouteMap -> R.string.visualization_route_map
            VisualizationChart.ChoroplethMap -> R.string.visualization_choropleth_map
            VisualizationChart.WordCloud -> R.string.visualization_word_cloud
        }

@Composable
fun VisualizationSelection.summary(): String {
    val labels = listOfNotNull(output?.label) + charts.map { it.label }
    return labels.map { stringResource(it) }.joinToString(" · ")
}

/** The draft's choice above the composer: 36 dp single-row chip matching attachments and voice. */
@Composable
internal fun VisualizationSummary(
    selection: VisualizationSelection,
    enabled: Boolean,
    edit: () -> Unit,
    clear: () -> Unit,
) {
    val editLabel = stringResource(R.string.visualization_edit)
    val clearLabel = stringResource(R.string.visualization_clear)
    val chipShape = RoundedCornerShape(OkouRadius.chip)
    val innerShape = RoundedCornerShape(OkouRadius.thumbnail)
    Row(
        Modifier.heightIn(min = OkouControl.composerItemHeight)
            .okouFloatingContainer(chipShape)
            .padding(start = OkouSpace.six, end = OkouSpace.xs),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f, fill = false)
                .heightIn(min = OkouControl.composerItemHeight)
                .clip(innerShape)
                .semantics { onClick(label = editLabel, action = null) }
                .settingsRowClickable(enabled, edit)
                .padding(horizontal = OkouSpace.xs),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.six),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(UiR.drawable.okou_ic_bar_chart),
                null,
                Modifier.size(OkouIconSize.badge),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                selection.summary(),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier.size(width = 28.dp, height = OkouControl.composerItemHeight)
                .clip(innerShape)
                .clickable(
                    enabled = enabled,
                    interactionSource = null,
                    indication = ripple(focusRingShape = innerShape),
                    role = Role.Button,
                    onClick = clear,
                )
                .semantics { contentDescription = clearLabel },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(UiR.drawable.okou_ic_close),
                null,
                Modifier.size(OkouIconSize.badge),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The formats and the chart types as two grouped lists, marked as the model page marks its own. */
@Composable
internal fun ColumnScope.VisualizationOptions(
    selection: VisualizationSelection?,
    enabled: Boolean,
    onEdit: ((VisualizationSelection) -> VisualizationSelection) -> Unit,
) {
    SettingsSection(stringResource(R.string.visualization_format)) {
        SettingsGroup {
            Column(Modifier.selectableGroup()) {
                for (output in listOf(null) + VisualizationOutput.entries) {
                    if (output != null) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                    OkouChoiceRow(
                        stringResource(output?.label ?: R.string.visualization_none),
                        selected = selection?.output == output,
                        enabled = enabled,
                        onClick = { onEdit { it.copy(output = output) } },
                    )
                }
            }
        }
    }
    SettingsSection(stringResource(R.string.visualization_types)) {
        SettingsGroup {
            VisualizationChart.entries.forEachIndexed { index, chart ->
                if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                OkouChoiceRow(
                    stringResource(chart.label),
                    selected = chart in selection?.charts.orEmpty(),
                    enabled = enabled,
                    onClick = {
                        onEdit { current ->
                            val charts = current.charts
                            current.copy(
                                charts = if (chart in charts) charts - chart else charts + chart,
                            )
                        }
                    },
                    multiple = true,
                )
            }
        }
    }
    OkouActionButton(
        label = stringResource(R.string.visualization_clear),
        onClick = { onEdit { VisualizationSelection() } },
        enabled = enabled && selection != null,
        treatment = OkouActionTreatment.Text,
        // The label starts on the rows' text edge.
        contentPadding =
            PaddingValues(horizontal = OkouListDefaults.RowEdge, vertical = OkouSpace.sm),
    )
}

package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFieldCheckbox
import ai.okou.android.OkouFieldRadio
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.settingsRowClickable
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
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
internal fun VisualizationSelection.summary(): String {
    val labels = listOfNotNull(output?.label) + charts.map { it.label }
    return labels.map { stringResource(it) }.joinToString(" · ")
}

@Composable
internal fun VisualizationSummary(
    selection: VisualizationSelection,
    enabled: Boolean,
    edit: () -> Unit,
    clear: () -> Unit,
) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    val editLabel = stringResource(R.string.visualization_edit)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f)
                .heightIn(min = 48.dp)
                .semantics { onClick(label = editLabel, action = null) }
                .settingsRowClickable(enabled, edit)
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(UiR.drawable.okou_ic_bar_chart),
                null,
                Modifier.size(20.dp),
                tint = tint,
            )
            Text(
                selection.summary(),
                style = MaterialTheme.typography.labelLarge,
                color = tint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = clear, enabled = enabled) {
            Icon(
                painterResource(UiR.drawable.okou_ic_close),
                stringResource(R.string.visualization_clear),
            )
        }
    }
}

@Composable
internal fun VisualizationOptions(
    selection: VisualizationSelection?,
    enabled: Boolean,
    onEdit: ((VisualizationSelection) -> VisualizationSelection) -> Unit,
) {
    OkouActionButton(
        label = stringResource(R.string.visualization_clear),
        onClick = { onEdit { VisualizationSelection() } },
        enabled = enabled && selection != null,
        treatment = OkouActionTreatment.Text,
    )
    ChatOptionsHeading(R.string.visualization_format)
    Column(Modifier.selectableGroup()) {
        OkouFieldRadio(
            stringResource(R.string.visualization_none),
            selection?.output == null,
            enabled,
        ) {
            onEdit { it.copy(output = null) }
        }
        for (output in VisualizationOutput.entries) {
            OkouFieldRadio(stringResource(output.label), selection?.output == output, enabled) {
                onEdit { it.copy(output = output) }
            }
        }
    }
    ChatOptionsHeading(R.string.visualization_types)
    for (chart in VisualizationChart.entries) {
        OkouFieldCheckbox(
            stringResource(chart.label),
            chart in selection?.charts.orEmpty(),
            enabled,
        ) { checked ->
            onEdit { current ->
                current.copy(
                    charts =
                        if (checked) (current.charts + chart).distinct()
                        else current.charts - chart,
                )
            }
        }
    }
}

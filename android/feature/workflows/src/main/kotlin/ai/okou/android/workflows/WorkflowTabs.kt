package ai.okou.android.workflows

import ai.okou.android.EqualWidthTabs
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.workflows.R
import ai.okou.android.measureTabLabels
import ai.okou.android.state.WorkflowTab
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun WorkflowTabs(
    current: WorkflowTab,
    pick: (WorkflowTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val tabs = WorkflowTab.entries
    val labels = workflowTabLabels()
    Column(modifier.fillMaxWidth().background(colors.background)) {
        EqualWidthTabs(labels, onSelect = { pick(tabs[it]) }) { tabWidth, tabScroll, tabModifier ->
            PrimaryScrollableTabRow(
                selectedTabIndex = current.ordinal,
                scrollState = tabScroll,
                containerColor = colors.background,
                // Ink, not amber: a selection is never the primary commit colour.
                contentColor = colors.onSurface,
                edgePadding = 0.dp,
                minTabWidth = tabWidth,
                indicator = {
                    TabRowDefaults.PrimaryIndicator(
                        Modifier.tabIndicatorOffset(current.ordinal, matchContentSize = true),
                        width = Dp.Unspecified,
                        color = colors.onSurface,
                        shape = RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp),
                    )
                },
            ) {
                tabs.forEachIndexed { index, tab ->
                    Tab(
                        selected = tab == current,
                        onClick = { pick(tab) },
                        modifier =
                            tabModifier(index).testTag("workflow_tab_${tab.name.lowercase()}"),
                        text = { Text(labels[index]) },
                        selectedContentColor = colors.onSurface,
                        unselectedContentColor = colors.onSurfaceVariant,
                    )
                }
            }
        }
        Spacer(Modifier.height(OkouSpace.lg))
    }
}

@Composable
internal fun WorkflowTabsSkeleton() {
    val density = LocalDensity.current
    val tabLabels = workflowTabLabels()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val labelHeight = measureTabLabels(tabLabels, constraints.maxWidth).maxOf { it.height }
        val tabsHeight =
            with(density) {
                // Match the Material 3 text Tab's 20 sp baseline space and 48 dp minimum.
                maxOf(48.dp.roundToPx(), labelHeight + 20.sp.roundToPx()).toDp()
            }
        Row(
            Modifier.fillMaxWidth().heightIn(min = tabsHeight).testTag("workflow_loading_tabs"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(tabLabels.size) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    OkouSkeletonBlock(Modifier.fillMaxWidth(.64f).height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun workflowTabLabels(): List<String> =
    WorkflowTab.entries.map { tab ->
        stringResource(
            when (tab) {
                WorkflowTab.Instructions -> R.string.workflow_instructions
                WorkflowTab.Automations -> R.string.workflow_automations
            },
        )
    }

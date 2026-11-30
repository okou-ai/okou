package ai.okou.android.workflows

import ai.okou.android.R
import ai.okou.android.chat.ChatSkeletonBlock
import ai.okou.android.state.WorkflowTab
import ai.okou.android.updates.updateFocusOutline
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun WorkflowTabs(
    current: WorkflowTab,
    pick: (WorkflowTab) -> Unit,
    modifier: Modifier = Modifier,
    historyFocus: FocusRequester,
) {
    val colors = MaterialTheme.colorScheme
    val tabs = WorkflowTab.entries
    val labels = workflowTabLabels()
    val widestLabel = workflowTabLabelSizes(labels).maxOf { it.width }
    val tabFocus =
        remember(historyFocus) {
            tabs.map {
                if (it == WorkflowTab.History) historyFocus else FocusRequester()
            }
        }
    val stepRight = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    Column(modifier.fillMaxWidth().background(colors.background)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val viewportWidth = constraints.maxWidth
            val tabWidth =
                with(LocalDensity.current) {
                    val labelWidth = widestLabel + 2 * WorkflowTabLabelInset.roundToPx()
                    maxOf(viewportWidth / tabs.size, labelWidth).coerceAtMost(viewportWidth).toDp()
                }
            // A fresh horizontal viewport lets the native row reposition the selected tab on
            // resize.
            val tabScroll = remember(viewportWidth, tabWidth) { ScrollState(0) }
            PrimaryScrollableTabRow(
                selectedTabIndex = current.ordinal,
                scrollState = tabScroll,
                containerColor = colors.background,
                edgePadding = 0.dp,
                minTabWidth = tabWidth,
                indicator = {
                    TabRowDefaults.PrimaryIndicator(
                        Modifier.tabIndicatorOffset(current.ordinal, matchContentSize = true),
                        width = Dp.Unspecified,
                        shape = RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp),
                    )
                },
            ) {
                tabs.forEachIndexed { index, tab ->
                    Tab(
                        selected = tab == current,
                        onClick = { pick(tab) },
                        modifier =
                            Modifier.widthIn(max = tabWidth)
                                .focusRequester(tabFocus[index])
                                .updateFocusOutline(RoundedCornerShape(8.dp), colors.onBackground)
                                .onPreviewKeyEvent { event ->
                                    val next =
                                        when (event.key) {
                                            Key.DirectionLeft ->
                                                (index - stepRight + tabs.size) % tabs.size
                                            Key.DirectionRight ->
                                                (index + stepRight + tabs.size) % tabs.size
                                            Key.MoveHome -> 0
                                            Key.MoveEnd -> tabs.lastIndex
                                            else -> return@onPreviewKeyEvent false
                                        }
                                    if (event.type == KeyEventType.KeyDown) {
                                        tabFocus[next].requestFocus()
                                        pick(tabs[next])
                                    }
                                    true
                                }
                                .testTag("workflow_tab_${tab.name.lowercase()}"),
                        text = { Text(labels[index]) },
                        unselectedContentColor = colors.onSurfaceVariant,
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
internal fun WorkflowTabsSkeleton() {
    val density = LocalDensity.current
    val tabLabels = workflowTabLabels()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val labelWidth =
            with(density) {
                (constraints.maxWidth - 2 * WorkflowTabLabelInset.roundToPx()).coerceAtLeast(0)
            }
        val labelHeight = workflowTabLabelSizes(tabLabels, labelWidth).maxOf { it.height }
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
                    ChatSkeletonBlock(Modifier.fillMaxWidth(.64f).height(12.dp))
                }
            }
        }
    }
}

// The native Material 3 text Tab measures its label with this space on both sides.
private val WorkflowTabLabelInset = 16.dp

@Composable
private fun workflowTabLabels(): List<String> =
    WorkflowTab.entries.map { tab ->
        stringResource(
            when (tab) {
                WorkflowTab.Instructions -> R.string.workflow_instructions
                WorkflowTab.Automations -> R.string.workflow_automations
                WorkflowTab.History -> R.string.workflow_history
            },
        )
    }

@Composable
private fun workflowTabLabelSizes(
    labels: List<String>,
    maxWidth: Int = Constraints.Infinity,
): List<IntSize> {
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer(cacheSize = labels.size)
    return labels.map { label ->
        measurer.measure(label, style, constraints = Constraints(maxWidth = maxWidth)).size
    }
}

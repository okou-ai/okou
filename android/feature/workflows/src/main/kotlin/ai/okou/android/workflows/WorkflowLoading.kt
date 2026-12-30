package ai.okou.android.workflows

import ai.okou.android.OkouSegmentedItem
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceToolDirectorySkeletonLine
import ai.okou.android.designsystem.components.listsandrows.OkouDirectoryCardSkeleton
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.workflows.R
import ai.okou.android.workflowLabel
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
fun WorkflowDirectorySkeleton() {
    val count = 5
    Column(Modifier.workflowLoading()) {
        repeat(count) { index ->
            OkouDirectoryCardSkeleton(
                position = SegmentedRowPosition(index, count),
                showDescription = true,
            )
        }
    }
}

/** The automations of one chat while they load: rows of text on the grouped ground. */
@Composable
internal fun ChatAutomationsSkeleton() {
    val typography = MaterialTheme.typography
    val count = 3
    Column(
        Modifier.workflowLoading(R.string.workflow_automations).padding(top = OkouSpace.lg),
    ) {
        repeat(count) { index ->
            OkouSegmentedItem(SegmentedRowPosition(index, count)) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = OkouSpace.md),
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
                ) {
                    WorkspaceToolDirectorySkeletonLine(
                        typography.titleMedium.lineHeight,
                        Modifier.fillMaxWidth(.6f),
                    )
                    WorkspaceToolDirectorySkeletonLine(
                        typography.bodySmall.lineHeight,
                        Modifier.fillMaxWidth(.8f),
                    )
                }
            }
        }
    }
}

@Composable
internal fun WorkflowDetailSkeleton(modifier: Modifier) {
    val typography = MaterialTheme.typography
    Column(modifier.workflowLoading()) {
        val density = LocalDensity.current
        val titleLineHeight = with(density) { workflowDetailTitleStyle().lineHeight.toDp() }
        val descriptionLineHeight = with(density) { typography.bodyLarge.lineHeight.toDp() }
        val titleBarHeight = 20.dp
        // Reserve the scaled text slots without changing the gap between the bars.
        Column(
            Modifier.fillMaxWidth()
                .heightIn(min = titleLineHeight + 8.dp + descriptionLineHeight)
                .padding(top = ((titleLineHeight - titleBarHeight) / 2f).coerceAtLeast(0.dp)),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OkouSkeletonBlock(Modifier.fillMaxWidth(.52f).height(titleBarHeight))
            OkouSkeletonBlock(Modifier.fillMaxWidth(.8f).height(14.dp))
        }
        Spacer(Modifier.height(12.dp))
        // Leave room for the padded command chip and the adjacent scope label.
        WorkspaceToolDirectorySkeletonLine(
            typography.bodySmall.lineHeight,
            Modifier.fillMaxWidth(.44f).padding(vertical = 4.dp),
        )
        Spacer(Modifier.height(20.dp))
        WorkflowTabsSkeleton()
        HorizontalDivider()
        Spacer(Modifier.height(12.dp))
        WorkspaceToolDirectorySkeletonLine(
            typography.bodyLarge.lineHeight,
            Modifier.fillMaxWidth(.8f),
        )
        WorkspaceToolDirectorySkeletonLine(
            typography.bodyLarge.lineHeight,
            Modifier.fillMaxWidth(.64f),
        )
    }
}

@Composable
private fun Modifier.workflowLoading(
    @StringRes
    labelId: Int = workflowLabel(R.string.workspace_workflows, R.string.workspace_skills),
): Modifier {
    val label = stringResource(labelId)
    return fillMaxWidth().testTag("workflow_loading").semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
    }
}

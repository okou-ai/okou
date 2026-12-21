package ai.okou.android.workflows

import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceToolDirectoryRowSkeleton
import ai.okou.android.WorkspaceToolDirectorySkeletonLine
import ai.okou.android.feature.workflows.R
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
fun WorkflowDirectorySkeleton(@StringRes label: Int = R.string.workspace_workflows) {
    val typography = MaterialTheme.typography
    val count = 5
    Column(Modifier.workflowLoading(label)) {
        repeat(count) { index ->
            WorkspaceToolDirectoryRowSkeleton(
                Modifier.heightIn(min = 88.dp),
                segmented = SegmentedRowPosition(index, count),
                topOffset = 0.dp,
                supportingContent = {
                    Column {
                        WorkspaceToolDirectorySkeletonLine(
                            typography.bodyMedium.lineHeight,
                            Modifier.fillMaxWidth(.82f),
                        )
                        WorkspaceToolDirectorySkeletonLine(
                            typography.bodyMedium.lineHeight,
                            Modifier.fillMaxWidth(.5f),
                        )
                    }
                },
            ) {
                WorkspaceToolDirectorySkeletonLine(
                    typography.bodyLarge.lineHeight,
                    Modifier.fillMaxWidth(.7f),
                )
            }
        }
    }
}

@Composable
internal fun WorkflowDetailSkeleton(modifier: Modifier) {
    val typography = MaterialTheme.typography
    Column(modifier.workflowLoading()) {
        val density = LocalDensity.current
        val titleLineHeight = with(density) { typography.headlineSmall.lineHeight.toDp() }
        val descriptionLineHeight = with(density) { typography.bodyLarge.lineHeight.toDp() }
        val titleBarHeight = 24.dp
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
    @StringRes labelId: Int = R.string.workspace_workflows,
): Modifier {
    val label = stringResource(labelId)
    return fillMaxWidth().testTag("workflow_loading").semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
    }
}

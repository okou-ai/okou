package ai.okou.android.workflows

import ai.okou.android.WorkspaceDetailMaxContentWidth
import ai.okou.android.workspaceDetailHorizontalInset
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Dp

internal val WorkflowPaneMaxContentWidth = WorkspaceDetailMaxContentWidth

internal fun workflowPaneHorizontalInset(wide: Boolean) = workspaceDetailHorizontalInset(wide)

/** Keep controls in place while there is room for a usable content viewport. */
@Composable
internal fun WorkflowPaneLayout(
    feedback: @Composable () -> Unit,
    minimumBodyHeight: Dp,
    modifier: Modifier = Modifier,
    body: @Composable () -> Unit,
    controls: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val viewportHeight = constraints.maxHeight
        Layout(
            content = {
                Box(Modifier.fillMaxSize()) { body() }
                Column(Modifier.fillMaxWidth()) { controls() }
                Box { feedback() }
            },
            modifier =
                Modifier.widthIn(max = WorkflowPaneMaxContentWidth)
                    .fillMaxWidth()
                    .verticalScroll(scroll, overscrollEffect = null),
        ) { children, constraints ->
            val loose = constraints.copy(minHeight = 0)
            val group = children[1].measure(loose)
            val bodyHeight =
                maxOf(
                    viewportHeight - group.height,
                    minimumBodyHeight.roundToPx().coerceAtMost(viewportHeight),
                )
            val content =
                children[0].measure(
                    loose.copy(minHeight = bodyHeight, maxHeight = bodyHeight),
                )
            val notice = children[2].measure(loose.copy(maxHeight = viewportHeight))
            layout(constraints.maxWidth, content.height + group.height) {
                content.placeRelative(0, 0)
                group.placeRelative(0, content.height)
                if (notice.height > 0) {
                    // Keep the overlay inside the pane without giving it scroll extent.
                    val viewportTop = scroll.value
                    val visibleBodyBottom = minOf(content.height, viewportTop + viewportHeight)
                    notice.placeRelative(
                        (constraints.maxWidth - notice.width) / 2,
                        (visibleBodyBottom - notice.height).coerceAtLeast(viewportTop),
                    )
                }
            }
        }
    }
}

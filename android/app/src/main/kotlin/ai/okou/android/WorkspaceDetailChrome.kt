package ai.okou.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

private const val DETAIL_TOP_BAR_BACK = "back"
private const val DETAIL_TOP_BAR_TITLE = "title"
private const val DETAIL_TOP_BAR_ACTIONS = "actions"

@Composable
internal fun WorkspaceDetailTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    titleStyle: TextStyle = MaterialTheme.typography.titleLarge,
    onBack: (() -> Unit)? = null,
    backLabel: String = stringResource(R.string.back),
    backEnabled: Boolean = true,
    backModifier: Modifier = Modifier,
    backIcon: Int = R.drawable.ic_arrow_back,
    horizontalInset: Dp = 12.dp,
    noBackTitleStartInset: Dp = horizontalInset,
    showDivider: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.background,
    windowInsets: WindowInsets = WindowInsets(0, 0, 0, 0),
    trailingActionMaxWidth: Dp? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Column(
        modifier.fillMaxWidth().background(containerColor).windowInsetsPadding(windowInsets),
    ) {
        Layout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                if (onBack != null) {
                    IconButton(
                        onClick = onBack,
                        modifier =
                            Modifier.layoutId(DETAIL_TOP_BAR_BACK)
                                .then(backModifier)
                                .workspaceSearchFocusOutline(CircleShape),
                        enabled = backEnabled,
                    ) {
                        Icon(
                            painterResource(backIcon),
                            backLabel,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                Column(Modifier.layoutId(DETAIL_TOP_BAR_TITLE)) {
                    Text(
                        title,
                        modifier = Modifier.semantics { heading() },
                        style = titleStyle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitle != null) {
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (actions != null) {
                    Row(
                        Modifier.layoutId(DETAIL_TOP_BAR_ACTIONS),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        content = actions,
                    )
                }
            },
        ) { measurables, constraints ->
            val width = constraints.maxWidth
            val startInset = horizontalInset.roundToPx()
            val gap = 4.dp.roundToPx()
            val alignedEnd = trailingActionMaxWidth?.let { maxContentWidth ->
                val catalogWidth = minOf(width, maxContentWidth.roundToPx())
                val left = Alignment.CenterHorizontally.align(catalogWidth, width, layoutDirection)
                if (layoutDirection == LayoutDirection.Ltr) left + catalogWidth else width - left
            }
            val backMeasurable = measurables.firstOrNull { it.layoutId == DETAIL_TOP_BAR_BACK }
            val titleMeasurable = measurables.first { it.layoutId == DETAIL_TOP_BAR_TITLE }
            val actionsMeasurable = measurables.firstOrNull {
                it.layoutId == DETAIL_TOP_BAR_ACTIONS
            }
            val measureEnd = alignedEnd ?: (width - startInset)
            val childConstraints =
                constraints.copy(
                    minWidth = 0,
                    maxWidth = (measureEnd - startInset).coerceAtLeast(0),
                    minHeight = 0,
                )
            val backPlaceable = backMeasurable?.measure(childConstraints)
            val visibleActions =
                actionsMeasurable?.measure(childConstraints)?.takeIf { it.width > 0 }
            val contentEnd =
                if (visibleActions != null && alignedEnd != null) alignedEnd else width - startInset
            val titleStart =
                if (backPlaceable != null) startInset + backPlaceable.width + gap
                else noBackTitleStartInset.roundToPx()
            val titleWidth = (contentEnd - titleStart).coerceAtLeast(0)
            val inlineWidth =
                if (visibleActions != null)
                    (titleWidth - visibleActions.width - gap).coerceAtLeast(0)
                else titleWidth
            val inline =
                visibleActions == null ||
                    trailingActionMaxWidth == null ||
                    titleMeasurable.maxIntrinsicWidth(childConstraints.maxHeight) <= inlineWidth
            val heading =
                titleMeasurable.measure(
                    childConstraints.copy(maxWidth = if (inline) inlineWidth else titleWidth),
                )
            val rowHeight =
                maxOf(
                    TopAppBarDefaults.TopAppBarExpandedHeight.roundToPx(),
                    backPlaceable?.height ?: 0,
                    heading.height + 16.dp.roundToPx(),
                )
            val topHeight = if (inline) maxOf(rowHeight, visibleActions?.height ?: 0) else rowHeight
            val wrappedActionsHeight = if (inline) 0 else visibleActions.height
            val height = topHeight + wrappedActionsHeight
            layout(width, constraints.constrainHeight(height)) {
                backPlaceable?.placeRelative(startInset, (topHeight - backPlaceable.height) / 2)
                heading.placeRelative(titleStart, (topHeight - heading.height) / 2)
                if (visibleActions != null) {
                    visibleActions.placeRelative(
                        contentEnd - visibleActions.width,
                        if (inline) (topHeight - visibleActions.height) / 2 else topHeight,
                    )
                }
            }
        }
        if (showDivider) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
internal fun WorkspaceTwoPaneLayout(
    listWidth: Int?,
    showList: Boolean,
    showDetail: Boolean,
    modifier: Modifier = Modifier,
    list: @Composable (Modifier) -> Unit,
    detail: @Composable (Modifier) -> Unit,
) {
    Row(modifier.fillMaxSize()) {
        if (showList) {
            list(
                if (listWidth != null) Modifier.width((listWidth - 1).dp).fillMaxHeight()
                else Modifier.weight(1f).fillMaxHeight(),
            )
        }
        if (listWidth != null && showList) {
            VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if (showDetail) {
            detail(Modifier.weight(1f).fillMaxHeight())
        }
    }
}

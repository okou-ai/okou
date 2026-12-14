package ai.okou.android

import ai.okou.android.chat.ChatSkeletonBlock
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp

private val mediaShape = RoundedCornerShape(12.dp)
private val trailingSize = 24.dp

internal data class SegmentedRowPosition(val index: Int, val count: Int)

@Composable
internal fun workspaceSegmentedListItemColors(): ListItemColors {
    val container = MaterialTheme.colorScheme.surfaceContainerLow
    return ListItemDefaults.segmentedColors(
        containerColor = container,
        disabledContainerColor = container,
    )
}

internal fun Modifier.workspaceSegmentedRowPadding(
    position: SegmentedRowPosition,
    topOffset: Dp = 0.dp,
): Modifier =
    padding(
        start = 16.dp,
        end = 16.dp,
        top = if (position.index == 0) topOffset else 0.dp,
        bottom = if (position.index < position.count - 1) ListItemDefaults.SegmentedGap else 0.dp,
    )

@Composable
internal fun workspaceToolListItemShapes(): androidx.compose.material3.ListItemShapes {
    val activeShape = MaterialTheme.shapes.extraLarge
    return ListItemDefaults.shapes(
        selectedShape = activeShape,
        pressedShape = activeShape,
        focusedShape = activeShape,
    )
}

@Composable
internal fun WorkspaceToolDirectoryRow(
    title: String,
    selected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = Color.Unspecified,
    segmented: SegmentedRowPosition? = null,
    topOffset: Dp = 0.dp,
    @DrawableRes trailingIcon: Int = R.drawable.ic_chevron_right,
    leading: @Composable () -> Unit,
    supportingContent: @Composable (() -> Unit)? = null,
) {
    val trailing: @Composable () -> Unit = {
        Icon(
            painterResource(trailingIcon),
            contentDescription = null,
            modifier = Modifier.size(trailingSize),
        )
    }
    if (segmented != null) {
        val shapes = ListItemDefaults.segmentedShapes(segmented.index, segmented.count)
        val colors = workspaceSegmentedListItemColors()
        if (onClick == null) {
            SegmentedListItem(
                shapes = shapes,
                colors = colors,
                modifier =
                    Modifier.fillMaxWidth()
                        .workspaceSegmentedRowPadding(segmented, topOffset)
                        .then(modifier),
                leadingContent = { WorkspaceToolDirectoryMedia(leading) },
                supportingContent = supportingContent,
            ) {
                Text(title)
            }
            return
        }
        val foreground = if (selected) colors.selectedContentColor else colors.contentColor
        SegmentedListItem(
            selected = selected,
            onClick = onClick,
            shapes = shapes,
            modifier =
                Modifier.fillMaxWidth()
                    .workspaceSegmentedRowPadding(segmented, topOffset)
                    .then(modifier)
                    .focusProperties { canFocus = enabled }
                    .semantics { role = Role.Button }
                    .updateFocusOutline(shapes.focusedShape, foreground, keyboardOnly = true),
            enabled = enabled,
            leadingContent = { WorkspaceToolDirectoryMedia(leading) },
            trailingContent = trailing,
            supportingContent = supportingContent,
            colors = colors,
        ) {
            Text(title)
        }
        return
    }
    val shapes = workspaceToolListItemShapes()
    val colors = ListItemDefaults.colors(containerColor = containerColor)
    if (onClick == null) {
        ListItem(
            modifier = modifier.fillMaxWidth(),
            colors = colors,
            leadingContent = { WorkspaceToolDirectoryMedia(leading) },
            supportingContent = supportingContent,
        ) {
            Text(title)
        }
        return
    }
    val foreground = if (selected) colors.selectedContentColor else colors.contentColor
    ListItem(
        selected = selected,
        onClick = onClick,
        modifier =
            modifier
                .fillMaxWidth()
                .focusProperties { canFocus = enabled }
                .semantics { role = Role.Button }
                .updateFocusOutline(shapes.focusedShape, foreground, keyboardOnly = true),
        enabled = enabled,
        leadingContent = { WorkspaceToolDirectoryMedia(leading) },
        trailingContent = trailing,
        supportingContent = supportingContent,
        shapes = shapes,
        colors = colors,
    ) {
        Text(title)
    }
}

@Composable
internal fun WorkspaceToolDirectoryRowSkeleton(
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Unspecified,
    segmented: SegmentedRowPosition? = null,
    topOffset: Dp = 0.dp,
    supportingContent: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = { Spacer(Modifier.size(trailingSize)) },
    content: @Composable () -> Unit,
) {
    val leadingPlaceholder: @Composable () -> Unit = {
        ChatSkeletonBlock(Modifier.size(40.dp), cornerRadius = 12.dp)
    }
    if (segmented != null) {
        SegmentedListItem(
            shapes = ListItemDefaults.segmentedShapes(segmented.index, segmented.count),
            modifier =
                Modifier.fillMaxWidth()
                    .workspaceSegmentedRowPadding(segmented, topOffset)
                    .then(modifier),
            colors = workspaceSegmentedListItemColors(),
            leadingContent = leadingPlaceholder,
            trailingContent = trailingContent,
            supportingContent = supportingContent,
            content = content,
        )
        return
    }
    ListItem(
        modifier = modifier.fillMaxWidth(),
        colors = ListItemDefaults.colors(containerColor = containerColor),
        leadingContent = leadingPlaceholder,
        trailingContent = trailingContent,
        supportingContent = supportingContent,
        content = content,
    )
}

@Composable
internal fun WorkspaceToolDirectorySkeletonLine(
    lineHeight: TextUnit,
    modifier: Modifier = Modifier,
) {
    val slotHeight = with(LocalDensity.current) { maxOf(14.dp, lineHeight.toDp()) }
    Box(
        modifier.heightIn(min = slotHeight),
        contentAlignment = Alignment.CenterStart,
    ) {
        ChatSkeletonBlock(
            Modifier.fillMaxWidth().height(14.dp).testTag("workspace_tool_skeleton_text"),
        )
    }
}

@Composable
internal fun WorkspaceToolDirectoryMedia(content: @Composable () -> Unit) {
    Box(
        Modifier.size(40.dp).clip(mediaShape).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

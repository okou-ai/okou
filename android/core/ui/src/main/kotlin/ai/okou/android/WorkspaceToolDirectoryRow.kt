package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.identity.OkouLogoTileCornerRatio
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp

private val mediaSize = OkouControl.logoTile
private val mediaShape = RoundedCornerShape(mediaSize * OkouLogoTileCornerRatio)
private val trailingSize = OkouIconSize.inline

data class SegmentedRowPosition(val index: Int, val count: Int)

/**
 * Segmented rows take iOS's grouped row surface (`groupedRow`: white in light, #1C1C1E in dark) so
 * they read as grouped cards on the grouped ground, as iOS lists draw them.
 */
@Composable
fun workspaceSegmentedListItemColors(): ListItemColors {
    val container = LocalOkouColors.current.groupedRow
    return ListItemDefaults.segmentedColors(
        containerColor = container,
        disabledContainerColor = container,
    )
}

fun Modifier.workspaceSegmentedRowPadding(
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
fun workspaceToolListItemShapes(): androidx.compose.material3.ListItemShapes {
    val activeShape = MaterialTheme.shapes.extraLarge
    return ListItemDefaults.shapes(
        selectedShape = activeShape,
        pressedShape = activeShape,
        focusedShape = activeShape,
    )
}

@Composable
fun OkouSegmentedItem(
    position: SegmentedRowPosition,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean? = null,
    enabled: Boolean = true,
    topOffset: Dp = 0.dp,
    applyRowPadding: Boolean = true,
    leadingContent: (@Composable () -> Unit)? = null,
    overlineContent: (@Composable () -> Unit)? = null,
    supportingContent: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val shapes = ListItemDefaults.segmentedShapes(position.index, position.count)
    val colors = workspaceSegmentedListItemColors()
    val foreground = if (selected == true) colors.selectedContentColor else colors.contentColor
    val rowModifier =
        Modifier.fillMaxWidth()
            .let {
                if (applyRowPadding) it.workspaceSegmentedRowPadding(position, topOffset) else it
            }
            .then(modifier)
            .semantics { role = Role.Button }
    WithButtonFocusOutline(foreground) {
        if (selected != null) {
            SegmentedListItem(
                selected = selected,
                onClick = onClick,
                shapes = shapes,
                modifier = rowModifier,
                enabled = enabled,
                leadingContent = leadingContent,
                overlineContent = overlineContent,
                supportingContent = supportingContent,
                trailingContent = trailingContent,
                verticalAlignment = Alignment.CenterVertically,
                colors = colors,
                content = content,
            )
        } else {
            SegmentedListItem(
                onClick = onClick,
                shapes = shapes,
                modifier = rowModifier,
                enabled = enabled,
                leadingContent = leadingContent,
                overlineContent = overlineContent,
                supportingContent = supportingContent,
                trailingContent = trailingContent,
                verticalAlignment = Alignment.CenterVertically,
                colors = colors,
                content = content,
            )
        }
    }
}

@Composable
fun OkouSegmentedItem(
    position: SegmentedRowPosition,
    modifier: Modifier = Modifier,
    topOffset: Dp = 0.dp,
    applyRowPadding: Boolean = true,
    leadingContent: (@Composable () -> Unit)? = null,
    overlineContent: (@Composable () -> Unit)? = null,
    supportingContent: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val rowModifier =
        Modifier.fillMaxWidth()
            .let {
                if (applyRowPadding) it.workspaceSegmentedRowPadding(position, topOffset) else it
            }
            .then(modifier)
    SegmentedListItem(
        shapes = ListItemDefaults.segmentedShapes(position.index, position.count),
        modifier = rowModifier,
        leadingContent = leadingContent,
        overlineContent = overlineContent,
        supportingContent = supportingContent,
        trailingContent = trailingContent,
        verticalAlignment = Alignment.CenterVertically,
        colors = workspaceSegmentedListItemColors(),
        content = content,
    )
}

@Composable
fun WorkspaceToolDirectoryRow(
    title: String,
    selected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = Color.Unspecified,
    segmented: SegmentedRowPosition? = null,
    topOffset: Dp = 0.dp,
    @DrawableRes trailingIcon: Int = R.drawable.okou_ic_chevron_right,
    leading: @Composable () -> Unit,
    supportingContent: @Composable (() -> Unit)? = null,
) {
    val trailing: @Composable () -> Unit = {
        OkouRowChevron(
            color =
                if (enabled) LocalOkouColors.current.trailingValue else LocalContentColor.current,
            icon = trailingIcon,
        )
    }
    if (segmented != null) {
        if (onClick == null) {
            OkouSegmentedItem(
                position = segmented,
                modifier = modifier,
                topOffset = topOffset,
                leadingContent = { WorkspaceToolDirectoryMedia(leading) },
                supportingContent = supportingContent,
            ) {
                Text(title)
            }
            return
        }
        OkouSegmentedItem(
            position = segmented,
            onClick = onClick,
            modifier = modifier,
            selected = selected,
            enabled = enabled,
            topOffset = topOffset,
            leadingContent = { WorkspaceToolDirectoryMedia(leading) },
            supportingContent = supportingContent,
            trailingContent = trailing,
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
    WithButtonFocusOutline(foreground) {
        ListItem(
            selected = selected,
            onClick = onClick,
            modifier = modifier.fillMaxWidth().semantics { role = Role.Button },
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
}

@Composable
fun WorkspaceToolDirectoryRowSkeleton(
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Unspecified,
    segmented: SegmentedRowPosition? = null,
    topOffset: Dp = 0.dp,
    supportingContent: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = { Spacer(Modifier.size(trailingSize)) },
    content: @Composable () -> Unit,
) {
    val leadingPlaceholder: @Composable () -> Unit = {
        OkouSkeletonBlock(
            Modifier.size(mediaSize),
            cornerRadius = mediaSize * OkouLogoTileCornerRatio,
        )
    }
    if (segmented != null) {
        OkouSegmentedItem(
            position = segmented,
            modifier = modifier,
            topOffset = topOffset,
            leadingContent = leadingPlaceholder,
            supportingContent = supportingContent,
            trailingContent = trailingContent,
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
fun WorkspaceToolDirectorySkeletonLine(
    lineHeight: TextUnit,
    modifier: Modifier = Modifier,
) {
    OkouSkeletonLine(
        lineHeight = lineHeight,
        modifier = modifier,
        barModifier = Modifier.fillMaxWidth().testTag("workspace_tool_skeleton_text"),
    )
}

/**
 * The iOS `OkouLogoTile` look at `logoTile` size: a partner mark on a quiet square tile
 * (`state-hover` fill, hairline border), its corner 27 % of its size like an app icon's, so logos
 * of any shape line up. Unlike the shared tile it keeps its content's semantics, which some rows
 * announce.
 */
@Composable
fun WorkspaceToolDirectoryMedia(content: @Composable () -> Unit) {
    val okou = LocalOkouColors.current
    Box(
        Modifier.size(mediaSize)
            .clip(mediaShape)
            .background(okou.fillHover)
            .border(OkouSpace.hairline, okou.tokens.border, mediaShape),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

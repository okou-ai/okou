package ai.okou.android

import ai.okou.android.chat.ChatSkeletonBlock
import ai.okou.android.updates.updateFocusOutline
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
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
private val trailingSize = 18.dp

@Composable
internal fun WorkspaceToolDirectoryControls(
    modifier: Modifier = Modifier,
    endPadding: Dp = 16.dp,
    content: @Composable () -> Unit,
) {
    Column(
        modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp, end = endPadding),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        content()
    }
}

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
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = Color.Unspecified,
    leading: @Composable () -> Unit,
    supportingContent: @Composable (() -> Unit)? = null,
) {
    val shapes = workspaceToolListItemShapes()
    val colors = ListItemDefaults.colors(containerColor = containerColor)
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
        leadingContent = { DirectoryRowMedia(leading) },
        trailingContent = {
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(trailingSize),
            )
        },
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
    supportingContent: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    ListItem(
        modifier = modifier.fillMaxWidth(),
        colors = ListItemDefaults.colors(containerColor = containerColor),
        leadingContent = { DirectoryRowMedia {} },
        trailingContent = { Spacer(Modifier.size(trailingSize)) },
        supportingContent = supportingContent,
        content = content,
    )
}

@Composable
internal fun WorkspaceToolDirectorySkeletonLine(
    lineHeight: TextUnit,
    modifier: Modifier = Modifier,
) {
    val slotHeight = with(LocalDensity.current) { lineHeight.toDp() }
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
private fun DirectoryRowMedia(content: @Composable () -> Unit) {
    Box(
        Modifier.size(40.dp).clip(mediaShape).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

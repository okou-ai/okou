package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.workspaceSearchFocusOutline
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal val ChatTitleHorizontalPadding = 8.dp
internal val ChatTitleVerticalPadding = 4.dp
private val ModelChevronSize = 16.dp

@Composable
internal fun Modifier.chatModelSelector(
    model: ChatModelPickerState?,
    onClick: () -> Unit,
): Modifier {
    if (model == null) return padding(start = ChatTitleHorizontalPadding)
    val shape = MaterialTheme.shapes.medium
    return sizeIn(minWidth = 48.dp, minHeight = 48.dp)
        .clip(shape)
        .workspaceSearchFocusOutline(shape)
        .testTag("chat-model-selector")
        .clickable(
            enabled = model.enabled,
            role = Role.Button,
            onClickLabel = stringResource(R.string.chat_options_model),
            onClick = onClick,
        )
        .padding(horizontal = ChatTitleHorizontalPadding, vertical = ChatTitleVerticalPadding)
}

@Composable
internal fun ChatModelSubtitle(model: ChatModelPickerState?, project: String?) {
    if (project == null) {
        if (model != null) ModelName(model)
        return
    }
    if (model == null) {
        ProjectName(project)
        return
    }

    Layout(
        content = {
            ProjectName(project)
            Spacer(
                Modifier.padding(horizontal = 4.dp)
                    .size(2.dp)
                    .background(MaterialTheme.colorScheme.onSurfaceVariant, CircleShape),
            )
            ModelName(model)
        },
    ) { (projectName, dot, modelName), constraints ->
        val separator = dot.measure(constraints)
        val available = constraints.maxWidth - separator.width
        val chevron = if (model.enabled) ModelChevronSize.roundToPx() else 0
        // Protect a share for a long project, but never strand unused space on either side.
        val reserved =
            minOf(
                projectName.maxIntrinsicWidth(constraints.maxHeight),
                (available - chevron).coerceAtLeast(0) * 2 / 5,
            )
        val selection = modelName.measure(constraints.copy(maxWidth = available - reserved))
        val context = projectName.measure(constraints.copy(maxWidth = available - selection.width))
        val height = maxOf(context.height, selection.height)
        layout(context.width + separator.width + selection.width, height) {
            context.placeRelative(0, (height - context.height) / 2)
            separator.placeRelative(context.width, (height - separator.height) / 2)
            selection.placeRelative(
                context.width + separator.width,
                (height - selection.height) / 2,
            )
        }
    }
}

@Composable
private fun ProjectName(project: String) {
    Text(
        project,
        modifier = Modifier.semantics(mergeDescendants = true) {},
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun ModelName(model: ChatModelPickerState) {
    val label = model.label()
    val description = "${stringResource(R.string.chat_options_model)}, $label"
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.clearAndSetSemantics { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            modifier = Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelMedium,
            color = if (model.enabled) colors.onSurface else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (model.enabled)
            Icon(
                painterResource(R.drawable.ic_expand_more),
                null,
                Modifier.size(ModelChevronSize),
                tint = colors.onSurface,
            )
    }
}

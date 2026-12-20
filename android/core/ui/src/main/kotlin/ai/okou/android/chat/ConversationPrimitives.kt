package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LatestCopyJob
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.settingsRowRipple
import ai.okou.android.updateFocusOutline
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset

// Provisional replies can copy from the transcript before Full Code navigation is available.
class ConversationCopyActions(val feedback: (CopyFeedbackNotice) -> Unit) {
    val job = LatestCopyJob()
}

val LocalConversationCopy = compositionLocalOf<ConversationCopyActions?> { null }

// Transcript actions share a clipboard destination. Standalone readers own their own copy.
@Composable
fun rememberConversationCopyJob(): LatestCopyJob =
    LocalConversationCopy.current?.job ?: remember { LatestCopyJob() }

@Composable
fun ConversationBlockHeader(
    label: String,
    @StringRes copyLabel: Int,
    onCopy: (() -> Unit)?,
    highlighted: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            Modifier.weight(1f),
            color = if (highlighted) colors.onSecondaryContainer else colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        if (onCopy != null) CodeIconButton(UiR.drawable.okou_ic_content_copy, copyLabel, onCopy)
    }
}

@Composable
fun CodeIconButton(
    @DrawableRes icon: Int,
    @StringRes description: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (LocalDestinationInteractive.current) {
        IconButton(
            onClick,
            modifier.updateFocusOutline(
                CircleShape,
                MaterialTheme.colorScheme.onSurface,
                keyboardOnly = true,
            ),
            enabled = enabled,
        ) {
            Icon(painterResource(icon), stringResource(description), Modifier.size(24.dp))
        }
    } else {
        // Keep the same 48dp button slot and icon visual on passive pages without exposing actions.
        Box(modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = LocalContentColor.current.copy(alpha = if (enabled) 1f else 0.38f),
            )
        }
    }
}

@Composable
fun ConversationTextAction(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean = true,
    role: Role? = null,
    endAligned: Boolean = false,
    content: @Composable (Color) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier.layout { measurable, constraints ->
                val outset = 8.dp.roundToPx()
                val action = measurable.measure(constraints.offset(horizontal = outset))
                layout(constraints.constrainWidth(action.width - outset), action.height) {
                    action.placeRelative(if (endAligned) 0 else -outset, 0)
                }
            }
            .then(modifier)
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(shape)
            .updateFocusOutline(shape, colors.onSurface, keyboardOnly = true, outlineInset = 3.dp)
            .clickable(
                enabled = enabled,
                role = role,
                interactionSource = null,
                indication = settingsRowRipple,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = if (endAligned) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        content(colors.onSurfaceVariant)
    }
}

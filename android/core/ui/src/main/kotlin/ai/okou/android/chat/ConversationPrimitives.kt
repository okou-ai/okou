package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LatestCopyJob
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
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

/**
 * The slim header of a code or data block, iOS `OkouCodeBlockStyle`'s: 32 dp tall, the label in
 * medium caption muted text 12 dp in, and its actions ([CodeIconButton]) at the trailing edge.
 */
@Composable
fun ConversationBlockHeader(
    label: String,
    @StringRes copyLabel: Int,
    onCopy: (() -> Unit)?,
    highlighted: Boolean = false,
    extraAction: @Composable () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    DisableSelection {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = OkouControl.codeHeaderHeight)
                .padding(start = OkouSpace.md),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                Modifier.weight(1f),
                color = if (highlighted) colors.onSecondaryContainer else colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            )
            extraAction()
            if (onCopy != null) CodeIconButton(UiR.drawable.okou_ic_content_copy, copyLabel, onCopy)
        }
    }
}

/**
 * A code block's header action, as the transcript's copy glyph: a 16 dp `placeholder` (gray-600)
 * glyph centred in a 48 × 32 dp slot with an unbounded ripple. Passive pages keep the glyph in its
 * slot without exposing the action.
 */
@Composable
fun CodeIconButton(
    @DrawableRes icon: Int,
    @StringRes description: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val slot =
        modifier.size(width = OkouControl.minimumTarget, height = OkouControl.codeHeaderHeight)
    val label = stringResource(description)
    val interactive = LocalDestinationInteractive.current
    Box(
        if (interactive) {
            slot
                .clickable(
                    enabled = enabled,
                    interactionSource = null,
                    indication = ripple(bounded = false, radius = OkouControl.codeHeaderHeight / 2),
                    role = Role.Button,
                    onClick = onClick,
                )
                .semantics { contentDescription = label }
        } else slot,
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.inline),
            tint = LocalOkouColors.current.placeholder.copy(alpha = if (enabled) 1f else 0.38f),
        )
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
            .updateFocusOutline(shape, colors.onSurface, outlineInset = 3.dp)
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

package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.designsystem.components.content.ChatCardDefaults
import ai.okou.android.designsystem.components.content.ChatCardSurface
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.updateFocusOutline
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

val ConversationResourceCardMediaMaxWidth = 480.dp

/**
 * A resource in the transcript (a workflow, a mail draft, a browser session), iOS `ChatCardSurface`
 * on Material's `Card`: `cardFill` and 16 dp corners. The whole card is the button when it opens
 * something; focus and clicks wait until the destination is interactive.
 */
@Composable
fun ConversationResourceCard(
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    headerOnly: Boolean = false,
    content: @Composable (Modifier) -> Unit,
) {
    // A card with more below its heading rounds only the heading's top corners.
    val shape =
        if (headerOnly) RoundedCornerShape(topStart = OkouRadius.chat, topEnd = OkouRadius.chat)
        else ChatCardDefaults.shape
    val interactive = LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    ChatCardSurface(modifier) {
        val interaction =
            if (onClick == null) {
                Modifier.updateFocusOutline(
                        shape,
                        MaterialTheme.colorScheme.onSurface,
                    )
                    .focusable()
            } else {
                Modifier.clickable(
                    interactionSource = null,
                    indication = ripple(focusRingShape = shape),
                    role = Role.Button,
                ) {
                    if (latestInteractive) onClick()
                }
            }
        content(
            Modifier.clip(shape)
                .focusProperties { if (!interactive) canFocus = false }
                .then(contentModifier)
                .then(interaction),
        )
    }
}

/**
 * A resource card's heading row, as iOS `ChatCardSummary` lays out `ChatCardHeader`: 16 × 12 dp
 * inside, at least the 48 dp target, the leading glyph 10 dp from the text, the title and its
 * detail lines 2 dp apart in the card's detail style, and 12 dp to the trailing chevron.
 */
@Composable
fun ConversationResourceCardHeader(
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = OkouControl.minimumTarget)
            .padding(ChatCardDefaults.contentPadding),
        horizontalArrangement = Arrangement.spacedBy(ChatCardDefaults.glyphGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(ChatCardDefaults.detailGap),
        ) {
            CompositionLocalProvider(
                LocalTextStyle provides ChatCardDefaults.detailStyle(),
                LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                content()
            }
        }
        trailing()
    }
}

/** A resource card's title: iOS `ChatCardHeader`'s Callout medium in the foreground. */
@Composable
fun ConversationResourceCardTitle(text: String) {
    Text(text, style = ChatCardDefaults.titleStyle(), color = MaterialTheme.colorScheme.onSurface)
}

/**
 * The trailing disclosure glyph, the shared [OkouRowChevron] (or [icon] for a card that leaves the
 * app), 12 dp from the text as iOS `ChatCardSummary`'s chevron (the header's 10 dp gap plus 2 dp
 * here). Keep the same space when the destination is unavailable.
 */
@Composable
fun ConversationResourceCardTrailingIcon(
    @DrawableRes icon: Int,
    size: Dp = OkouIconSize.inline,
    visible: Boolean = true,
) {
    val slot = Modifier.padding(start = ChatCardDefaults.trailingIconInset).size(size)
    if (visible) OkouRowChevron(slot.testTag("resource-card-trailing-icon"), icon = icon)
    else Spacer(slot)
}

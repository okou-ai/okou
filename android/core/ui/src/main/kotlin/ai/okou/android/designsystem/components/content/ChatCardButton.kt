package ai.okou.android.designsystem.components.content

import ai.okou.android.designsystem.components.actions.okouPressedFill
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** iOS `ChatCardButtonStyle.Emphasis`. */
enum class ChatCardButtonEmphasis {
    /** The web's small outline button: a gray-400 hairline on the page fill. */
    Standard,

    /** A bare text action. */
    Detail,

    /** The card's one committing action (Send, Allow): amber with an ink label. */
    Primary,
}

/** iOS `ChatCardButtonStyle` metrics on Material's buttons. */
object ChatCardButtonDefaults {
    val shape: Shape = RoundedCornerShape(OkouRadius.small)
    val contentPadding = PaddingValues(horizontal = OkouSpace.md, vertical = OkouSpace.sm)

    /** iOS's 44 pt control; Material still pads the touch target to 48 dp. */
    val minHeight = 44.dp
    const val DisabledAlpha = 0.5f
}

/**
 * True inside a card's action row ([ChatCardActions], `ConversationActionButtons`), so shared
 * action buttons can draw [ChatCardButton]'s metrics there.
 */
val LocalChatCardActions = staticCompositionLocalOf { false }

/**
 * iOS `ChatCardButtonStyle` on Material 3's `Button` (primary, amber), `OutlinedButton` (standard)
 * and `TextButton` (detail): 8 dp corners, 12 × 8 dp padding, a 44 dp control in a 48 dp target, a
 * medium Subheadline label, no elevation, and half opacity while disabled. Pressed, the fill
 * deepens as every Okou button's does. A [destructive] action (Discard, Deny) keeps its treatment
 * and turns its label red. While [pending] the button keeps its look and focus, ignores clicks and
 * reads as disabled; [layoutLabels] reserve the widest label so the button does not resize when its
 * label changes.
 */
@Composable
fun ChatCardButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    emphasis: ChatCardButtonEmphasis = ChatCardButtonEmphasis.Standard,
    enabled: Boolean = true,
    destructive: Boolean = false,
    layoutLabels: List<String> = emptyList(),
    pending: Boolean = false,
    announcePending: Boolean = pending,
) {
    val okou = LocalOkouColors.current
    val active = enabled && !pending
    val labelColor =
        when {
            emphasis == ChatCardButtonEmphasis.Primary -> okou.onPrimaryAction
            destructive -> okou.tokens.destructive
            else -> okou.tokens.foreground
        }
    val container =
        when (emphasis) {
            ChatCardButtonEmphasis.Primary -> okou.primaryAction
            ChatCardButtonEmphasis.Standard -> okou.tokens.background
            ChatCardButtonEmphasis.Detail -> Color.Transparent
        }
    val pressedContainer =
        when (emphasis) {
            ChatCardButtonEmphasis.Primary -> okou.primaryActionPressed
            ChatCardButtonEmphasis.Standard -> okou.fillPressed
            ChatCardButtonEmphasis.Detail -> container
        }
    val interactions = remember { MutableInteractionSource() }
    // Disabled keeps the enabled colors under iOS's 50 % opacity rather than Material's grey.
    val colors =
        ButtonDefaults.buttonColors(
            containerColor = okouPressedFill(container, pressedContainer, interactions, active),
            contentColor = labelColor,
            disabledContainerColor = container,
            disabledContentColor = labelColor,
        )
    val flat = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp)
    val buttonModifier =
        modifier
            .heightIn(min = ChatCardButtonDefaults.minHeight)
            .then(
                if (enabled || pending) Modifier
                else Modifier.alpha(ChatCardButtonDefaults.DisabledAlpha),
            )
            .then(
                if (pending) {
                    Modifier.semantics {
                        disabled()
                        if (announcePending) liveRegion = LiveRegionMode.Polite
                    }
                } else Modifier,
            )
    val click = { if (active) onClick() }
    when (emphasis) {
        ChatCardButtonEmphasis.Primary ->
            Button(
                onClick = click,
                modifier = buttonModifier,
                enabled = enabled || pending,
                shape = ChatCardButtonDefaults.shape,
                colors = colors,
                elevation = flat,
                contentPadding = ChatCardButtonDefaults.contentPadding,
                interactionSource = interactions,
            ) {
                ChatCardButtonLabel(label, layoutLabels)
            }
        ChatCardButtonEmphasis.Standard ->
            OutlinedButton(
                onClick = click,
                modifier = buttonModifier,
                enabled = enabled || pending,
                shape = ChatCardButtonDefaults.shape,
                colors = colors,
                elevation = flat,
                border = BorderStroke(OkouSpace.hairline, okou.tokens.gray400),
                contentPadding = ChatCardButtonDefaults.contentPadding,
                interactionSource = interactions,
            ) {
                ChatCardButtonLabel(label, layoutLabels)
            }
        ChatCardButtonEmphasis.Detail ->
            TextButton(
                onClick = click,
                modifier = buttonModifier,
                enabled = enabled || pending,
                shape = ChatCardButtonDefaults.shape,
                colors = colors,
                elevation = flat,
                contentPadding = ChatCardButtonDefaults.contentPadding,
                interactionSource = interactions,
            ) {
                ChatCardButtonLabel(label, layoutLabels)
            }
    }
}

@Composable
private fun ChatCardButtonLabel(label: String, layoutLabels: List<String>) {
    val style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    if (layoutLabels.isEmpty()) {
        Text(label, style = style, textAlign = TextAlign.Center)
        return
    }
    Box(contentAlignment = Alignment.Center) {
        for (layoutLabel in layoutLabels) {
            Text(
                layoutLabel,
                Modifier.clearAndSetSemantics {}.alpha(0f),
                style = style,
                textAlign = TextAlign.Center,
            )
        }
        Text(label, style = style, textAlign = TextAlign.Center)
    }
}

package ai.okou.android.designsystem.components.actions

import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.Flow

/**
 * The theming of Material's Button, OutlinedButton and TextButton for iOS `OkouButtonStyle`: amber
 * with an ink label for the primary commit, the Web's outline button (a gray-400 hairline around an
 * ink label), and an ink text action. Material keeps its ripple, focus ring and touch target; Okou
 * sets the colors, shape, type, heights and paddings. Buttons are flat: no elevation.
 */
object OkouButtonDefaults {
    /** iOS `OkouControl.largeHeight`: a page's one full-width action. */
    val Height = OkouControl.largeHeight

    /** iOS `OkouControl.minimumTarget` (44 pt), which is Material's 48 dp target on Android. */
    val CompactHeight = OkouControl.minimumTarget

    /** iOS: 20 pt sideways and 12 pt vertical. */
    val ContentPadding = PaddingValues(horizontal = OkouSpace.xl, vertical = OkouSpace.md)

    /** iOS compact: 12 pt sideways and 8 pt vertical. */
    val CompactContentPadding = PaddingValues(horizontal = OkouSpace.md, vertical = OkouSpace.sm)

    /** iOS `OkouCompactButtonLabel`: a 16 pt glyph 6 pt before the title. */
    val IconSize = OkouIconSize.inline
    val IconSpacing = OkouSpace.six

    /** iOS `OkouRadius.control` (14 pt). */
    val shape: Shape = RoundedCornerShape(OkouRadius.control)

    /**
     * iOS `isCapsule`, also Material's own full-rounded button. A capsule sized by its label keeps
     * [CapsuleSidePadding] so the title clears the rounded ends.
     */
    val capsuleShape: Shape = CircleShape
    val CapsuleSidePadding = OkouSpace.xl

    /** iOS dims a disabled button as a whole to half. */
    const val DisabledAlpha = 0.5f

    /** iOS Body semibold (17 sp), or Subheadline semibold (15 sp) when compact. */
    @Composable
    fun textStyle(compact: Boolean): TextStyle =
        (if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge)
            .copy(fontWeight = FontWeight.SemiBold)

    @Composable
    fun primaryColors(): ButtonColors {
        val okou = LocalOkouColors.current
        return ButtonColors(
            containerColor = okou.primaryAction,
            contentColor = okou.onPrimaryAction,
            disabledContainerColor = okou.primaryAction.copy(alpha = DisabledAlpha),
            disabledContentColor = okou.onPrimaryAction.copy(alpha = DisabledAlpha),
        )
    }

    /** An ink label, or the `destructive` red (Material's `error`, Web `destructive`). */
    @Composable
    private fun label(destructive: Boolean): Color =
        if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface

    /** A destructive action keeps the outline and turns its label red (Remove, Delete). */
    @Composable
    fun outlineColors(
        destructive: Boolean = false,
        containerColor: Color = LocalOkouColors.current.tokens.background,
    ): ButtonColors {
        val label = label(destructive)
        return ButtonColors(
            containerColor = containerColor,
            contentColor = label,
            disabledContainerColor = containerColor,
            disabledContentColor = label.copy(alpha = DisabledAlpha),
        )
    }

    @Composable
    fun outlineBorder(
        enabled: Boolean,
        color: Color = LocalOkouColors.current.tokens.gray400,
    ): BorderStroke =
        BorderStroke(OkouSpace.hairline, if (enabled) color else color.copy(alpha = DisabledAlpha))

    @Composable
    fun textColors(destructive: Boolean = false): ButtonColors {
        val label = label(destructive)
        return ButtonColors(
            containerColor = Color.Transparent,
            contentColor = label,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = label.copy(alpha = DisabledAlpha),
        )
    }
}

internal enum class OkouButtonKind {
    Primary,
    Outline,
    Text,
}

/**
 * A control's fill as iOS presses it: over 150 ms it deepens from [container] to [pressedContainer]
 * (`primary-pressed` on amber, the `state-pressed` layer on a neutral fill), under Material's own
 * ripple. Every Okou button takes its fill from here, so a card's buttons, a form's and the
 * floating controls answer a finger alike.
 */
@Composable
internal fun okouPressedFill(
    container: Color,
    pressedContainer: Color,
    interactions: InteractionSource,
    enabled: Boolean = true,
): Color {
    val pressed by interactions.collectIsPressedAsState()
    val press by
        animateFloatAsState(
            if (pressed && enabled) 1f else 0f,
            if (rememberReducedMotion()) snap() else OkouMotion.press(),
            label = "Press",
        )
    return lerp(container, pressedContainer, press)
}

/** The one Material button behind `OkouActionButton` and its siblings. */
@Composable
internal fun OkouButtonFrame(
    kind: OkouButtonKind,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    pending: Boolean,
    announcePending: Boolean,
    destructive: Boolean,
    isCompact: Boolean,
    shape: Shape,
    outlineContainer: Color,
    outlineEdge: Color,
    contentPadding: PaddingValues,
    minHeight: Dp = if (isCompact) OkouButtonDefaults.CompactHeight else OkouButtonDefaults.Height,
    textStyle: TextStyle = OkouButtonDefaults.textStyle(isCompact),
    content: @Composable RowScope.() -> Unit,
) {
    val active = enabled && !pending
    val okou = LocalOkouColors.current
    val interactions = remember { PendingInteractionSource() }
    interactions.pending = pending
    val colors =
        when (kind) {
            OkouButtonKind.Primary -> OkouButtonDefaults.primaryColors()
            OkouButtonKind.Outline ->
                OkouButtonDefaults.outlineColors(destructive, outlineContainer)
            OkouButtonKind.Text -> OkouButtonDefaults.textColors(destructive)
        }
    // A pending write stays enabled for Material, so it keeps keyboard focus, but it is drawn and
    // announced as disabled and its click does nothing.
    val shownColors =
        if (pending) {
            ButtonColors(
                containerColor = colors.disabledContainerColor,
                contentColor = colors.disabledContentColor,
                disabledContainerColor = colors.disabledContainerColor,
                disabledContentColor = colors.disabledContentColor,
            )
        } else colors
    val pressedContainer =
        when (kind) {
            OkouButtonKind.Primary -> okou.primaryActionPressed
            OkouButtonKind.Outline -> okou.tokens.statePressed.compositeOver(colors.containerColor)
            OkouButtonKind.Text -> colors.containerColor
        }
    val frameColors =
        shownColors.copy(
            containerColor =
                okouPressedFill(shownColors.containerColor, pressedContainer, interactions, active),
        )
    val focusRing =
        if (active && kind == OkouButtonKind.Primary) okou.onPrimaryAction
        else MaterialTheme.colorScheme.onSurface
    val frameModifier =
        modifier
            .heightIn(min = minHeight)
            .then(
                if (pending) {
                    Modifier.semantics {
                        disabled()
                        if (announcePending) liveRegion = LiveRegionMode.Polite
                    }
                } else Modifier,
            )
    val activate = { if (active) onClick() }
    val materialEnabled = enabled || pending
    val label: @Composable RowScope.() -> Unit = {
        val row = this
        CompositionLocalProvider(LocalTextStyle provides textStyle) { row.content() }
    }
    WithButtonFocusOutline(focusRing) {
        when (kind) {
            OkouButtonKind.Primary ->
                Button(
                    onClick = activate,
                    modifier = frameModifier,
                    enabled = materialEnabled,
                    shape = shape,
                    colors = frameColors,
                    elevation = null,
                    contentPadding = contentPadding,
                    interactionSource = interactions,
                    content = label,
                )
            OkouButtonKind.Outline ->
                OutlinedButton(
                    onClick = activate,
                    modifier = frameModifier,
                    enabled = materialEnabled,
                    shape = shape,
                    colors = frameColors,
                    border = OkouButtonDefaults.outlineBorder(active, outlineEdge),
                    contentPadding = contentPadding,
                    interactionSource = interactions,
                    content = label,
                )
            OkouButtonKind.Text ->
                TextButton(
                    onClick = activate,
                    modifier = frameModifier,
                    enabled = materialEnabled,
                    shape = shape,
                    colors = frameColors,
                    contentPadding = contentPadding,
                    interactionSource = interactions,
                    content = label,
                )
        }
    }
}

/**
 * Lets focus through and drops presses and hovers that start while a write is pending, so a pending
 * button draws no ripple and no hover layer. A press or hover that began before stays paired with
 * its end.
 */
private class PendingInteractionSource : MutableInteractionSource {
    private val source = MutableInteractionSource()
    private val shown = mutableSetOf<Interaction>()
    var pending = false

    override val interactions: Flow<Interaction>
        get() = source.interactions

    override suspend fun emit(interaction: Interaction) {
        if (admit(interaction)) source.emit(interaction)
    }

    override fun tryEmit(interaction: Interaction): Boolean =
        if (admit(interaction)) source.tryEmit(interaction) else true

    private fun admit(interaction: Interaction): Boolean =
        when (interaction) {
            is PressInteraction.Press,
            is HoverInteraction.Enter -> !pending && shown.add(interaction)
            is PressInteraction.Release -> shown.remove(interaction.press)
            is PressInteraction.Cancel -> shown.remove(interaction.press)
            is HoverInteraction.Exit -> shown.remove(interaction.enter)
            else -> true
        }
}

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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.Flow

/**
 * The theming of Material's Button, FilledTonalButton and TextButton for iOS `OkouButtonStyle`: the
 * palette's action fill and label for the primary commit, a neutral fill and ink label for the
 * rest, and an ink text action. Material keeps its ripple, focus ring and touch target; Okou sets
 * the colors, shape, type, heights and paddings. Buttons are flat: no elevation.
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
            contentColor = okou.primaryActionLabel,
            disabledContainerColor = okou.primaryAction.copy(alpha = DisabledAlpha),
            disabledContentColor = okou.primaryActionLabel.copy(alpha = DisabledAlpha),
        )
    }

    /** An ink label, or the `destructive` red (Material's `error`, Web `destructive`). */
    @Composable
    private fun label(destructive: Boolean): Color =
        if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface

    /**
     * The secondary button: iOS outlines it, Android fills it with the neutral
     * [OkouColors.tonalFill] and draws no line. A destructive one keeps the fill and turns its
     * label red (Remove, Delete).
     */
    @Composable
    fun tonalColors(destructive: Boolean = false): ButtonColors {
        val label = label(destructive)
        val container = LocalOkouColors.current.tonalFill
        return ButtonColors(
            containerColor = container,
            contentColor = label,
            disabledContainerColor = container.copy(alpha = container.alpha * DisabledAlpha),
            disabledContentColor = label.copy(alpha = DisabledAlpha),
        )
    }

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
    Tonal,
    Text,
}

/**
 * A control's fill as iOS presses it: over 150 ms it deepens from [container] to [pressedContainer]
 * (`primary-pressed` on the action fill, the `state-pressed` layer on a neutral fill), under
 * Material's own ripple. Interpolation stays in the draw phase so animation frames do not recompose
 * the control.
 */
@Composable
internal fun Modifier.okouPressedBackground(
    container: Color,
    pressedContainer: Color,
    interactions: InteractionSource,
    enabled: Boolean = true,
): Modifier {
    if (container == pressedContainer) {
        return if (container == Color.Transparent) this else this.background(container)
    }
    val pressed by interactions.collectIsPressedAsState()
    return this.okouPressedBackground(container, pressedContainer, pressed, enabled)
}

@Composable
internal fun Modifier.okouPressedBackground(
    container: Color,
    pressedContainer: Color,
    pressed: Boolean,
    enabled: Boolean = true,
): Modifier {
    if (container == pressedContainer) {
        return if (container == Color.Transparent) this else this.background(container)
    }
    val press =
        animateFloatAsState(
            if (pressed && enabled) 1f else 0f,
            if (rememberReducedMotion()) snap() else OkouMotion.press(),
            label = "Press",
        )
    return this.drawBehind { drawRect(lerp(container, pressedContainer, press.value)) }
}

private val NoOpClick: () -> Unit = {}

/**
 * Flat Material-aligned button container whose pressed fill animates in the draw phase, keeping the
 * 48 dp interactive touch target outside the clipped visual shape and Material ripple/focus ring.
 */
@Composable
private fun OkouButtonContainer(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    shape: Shape,
    containerColor: Color,
    pressedContainerColor: Color,
    contentColor: Color,
    pressedEnabled: Boolean,
    contentPadding: PaddingValues,
    textStyle: TextStyle,
    interactionSource: MutableInteractionSource,
    content: @Composable RowScope.() -> Unit,
) {
    CompositionLocalProvider(
        LocalContentColor provides contentColor,
        LocalTextStyle provides textStyle,
    ) {
        Box(
            modifier =
                modifier
                    .semantics { role = Role.Button }
                    .minimumInteractiveComponentSize()
                    .clip(shape)
                    .okouPressedBackground(
                        container = containerColor,
                        pressedContainer = pressedContainerColor,
                        interactions = interactionSource,
                        enabled = pressedEnabled,
                    )
                    .clickable(
                        interactionSource = interactionSource,
                        indication = ripple(focusRingShape = shape),
                        enabled = enabled,
                        onClick = onClick,
                    ),
            propagateMinConstraints = true,
        ) {
            Row(
                Modifier.defaultMinSize(ButtonDefaults.MinWidth, ButtonDefaults.MinHeight)
                    .padding(contentPadding),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )
        }
    }
}

/** The one flat button container behind `OkouActionButton` and its siblings. */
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
            OkouButtonKind.Tonal -> OkouButtonDefaults.tonalColors(destructive)
            OkouButtonKind.Text -> OkouButtonDefaults.textColors(destructive)
        }
    // A pending write stays enabled for Material, so it keeps keyboard focus, but it is drawn and
    // announced as disabled and its click does nothing.
    val containerColor = if (active) colors.containerColor else colors.disabledContainerColor
    val contentColor = if (active) colors.contentColor else colors.disabledContentColor
    val pressedContainer =
        when (kind) {
            OkouButtonKind.Primary -> okou.primaryActionPressed
            OkouButtonKind.Tonal -> okou.tokens.statePressed.compositeOver(colors.containerColor)
            OkouButtonKind.Text -> colors.containerColor
        }
    val primary = active && kind == OkouButtonKind.Primary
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
    val activate = if (active) onClick else NoOpClick
    WithButtonFocusOutline(
        if (primary) okou.primaryActionLabel else MaterialTheme.colorScheme.onSurface,
        rippleColor = if (primary) okou.primaryActionRipple else Color.Unspecified,
    ) {
        OkouButtonContainer(
            onClick = activate,
            modifier = frameModifier,
            enabled = enabled || pending,
            shape = shape,
            containerColor = containerColor,
            pressedContainerColor = pressedContainer,
            contentColor = contentColor,
            pressedEnabled = active,
            contentPadding = contentPadding,
            textStyle = textStyle,
            interactionSource = interactions,
            content = content,
        )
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

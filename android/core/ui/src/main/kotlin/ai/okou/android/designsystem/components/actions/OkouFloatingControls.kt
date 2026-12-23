package ai.okou.android.designsystem.components.actions

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp

private const val DisabledContentAlpha = 0.38f

/**
 * Android's counterpart of the iOS glass controls (`OkouGlassControl`) that stand alone over a
 * page, a list or a picture. Glass shows its shape with a light body and a rim; Android draws the
 * same two things flat: the `floatingControl` surface inside a 1 dp `floatingControlEdge`, one
 * recipe for the white page, the sidebar's warm ground, the grouped ground and a photo, in both
 * appearances and under every color theme. No blur, no shadow. In a top app bar use a plain
 * `IconButton` instead.
 */
object OkouFloatingControlDefaults {
    val EdgeWidth: Dp = OkouSpace.one
    val shape: Shape = CircleShape

    val containerColor: Color
        @Composable get() = LocalOkouColors.current.floatingControl

    val edgeColor: Color
        @Composable get() = LocalOkouColors.current.floatingControlEdge

    /** The edge stays at full strength while a control is disabled, so its shape stays visible. */
    val edge: BorderStroke
        @Composable get() = BorderStroke(EdgeWidth, edgeColor)
}

/**
 * The floating controls' surface and edge for a container that takes its touches elsewhere: a mark
 * inside a wider button, or a badge over a picture.
 */
@Composable
fun Modifier.okouFloatingContainer(shape: Shape = OkouFloatingControlDefaults.shape): Modifier =
    background(OkouFloatingControlDefaults.containerColor, shape)
        .border(OkouFloatingControlDefaults.edge, shape)

/** The surface, taking the neutral `state-pressed` layer while pressed. */
@Composable
private fun floatingContainerColor(interactions: InteractionSource): Color {
    val okou = LocalOkouColors.current
    return okouPressedFill(okou.floatingControl, okou.floatingControlPressed, interactions)
}

/** The flat container behind every floating control; its size comes from [modifier]. */
@Composable
fun OkouFloatingSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    content: @Composable () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val shape = OkouFloatingControlDefaults.shape
    // Surface has no long press, so one gesture handler owns both presses. It sits on the surface
    // itself: the control is a single node for TalkBack, with the caller's label, role and tag.
    Surface(
        modifier =
            modifier
                .clip(shape)
                .combinedClickable(
                    interactionSource = interactions,
                    indication = ripple(focusRingShape = shape),
                    enabled = enabled,
                    onLongClickLabel = onLongClickLabel.takeIf { onLongClick != null },
                    onLongClick = onLongClick,
                    onClick = onClick,
                ),
        shape = shape,
        color = floatingContainerColor(interactions),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = OkouFloatingControlDefaults.edge,
        content = content,
    )
}

/**
 * A standalone round control with one icon (search beside New Message, a chat page's menu):
 * Material's OutlinedIconButton on the floating surface, 20 dp glyph, [size] across.
 */
@Composable
fun OkouFloatingIconButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = OkouControl.minimumTarget,
) {
    val interactions = remember { MutableInteractionSource() }
    val content = MaterialTheme.colorScheme.onSurface
    OutlinedIconButton(
        onClick = onClick,
        modifier = modifier.size(size).semantics { this.contentDescription = contentDescription },
        enabled = enabled,
        shape = OkouFloatingControlDefaults.shape,
        colors =
            IconButtonDefaults.outlinedIconButtonColors(
                containerColor = floatingContainerColor(interactions),
                contentColor = content,
                disabledContainerColor = OkouFloatingControlDefaults.containerColor,
                disabledContentColor = content.copy(alpha = DisabledContentAlpha),
            ),
        border = OkouFloatingControlDefaults.edge,
        interactionSource = interactions,
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.toolbar),
        )
    }
}

/**
 * The thumb-reach "New Message" capsule (iOS `OkouGlassPrompt` on a page): the floating surface as
 * a capsule with a leading 20 dp mark and a one-line prompt in the placeholder grey, read as the
 * place to start writing rather than as a filled button.
 */
@Composable
fun OkouFloatingCapsule(
    @DrawableRes icon: Int,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val okou = LocalOkouColors.current
    OkouFloatingSurface(
        onClick = onClick,
        enabled = enabled,
        onLongClick = onLongClick,
        onLongClickLabel = onLongClickLabel,
        modifier = modifier.semantics { role = Role.Button },
    ) {
        Row(
            Modifier.heightIn(min = OkouControl.minimumTarget)
                .padding(horizontal = OkouSpace.lg)
                .alpha(if (enabled) 1f else DisabledContentAlpha),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.standard),
                tint = okou.placeholder,
            )
            Text(
                label,
                Modifier.weight(1f),
                color = okou.placeholder,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            trailing?.invoke(this)
        }
    }
}

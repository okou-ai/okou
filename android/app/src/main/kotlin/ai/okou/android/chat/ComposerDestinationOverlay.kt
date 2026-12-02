package ai.okou.android.chat

import ai.okou.android.R
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val CardTop = HorizontalAlignmentLine(::minOf)
private val DestinationExit = tween<Float>(150, easing = CubicBezierEasing(0.3f, 0f, 1f, 1f))
private val DestinationGap = 6.dp
private val DestinationTouchHeight = 48.dp
private val DestinationVerticalPadding = 3.dp
private val DestinationIconSize = 16.dp
private val CardAnchor = Modifier.layout { measurable, constraints ->
    val card = measurable.measure(constraints)
    layout(card.width, card.height, mapOf(CardTop to 0)) { card.placeRelative(0, 0) }
}

internal data class ComposerDestination(
    val name: String,
    @DrawableRes val icon: Int?,
    val endInset: Dp = 0.dp,
    val onSelect: (() -> Unit)? = null,
    val selectionEnabled: Boolean = true,
    val notice: String? = null,
    val onCheckDelivery: (() -> Unit)? = null,
)

@Composable
internal fun composerDestinationHeadroom(interactive: Boolean = false): Dp {
    val typography = MaterialTheme.typography
    return with(LocalDensity.current) {
        val label =
            maxOf(
                typography.bodyLarge.lineHeight.toDp(),
                typography.labelLarge.lineHeight.toDp(),
                DestinationIconSize,
            ) + DestinationVerticalPadding * 2
        (if (interactive) maxOf(label, DestinationTouchHeight) else label) + DestinationGap
    }
}

@Composable
internal fun ComposerDestinationOverlay(
    destination: ComposerDestination?,
    composer: @Composable (cardAnchor: Modifier) -> Unit,
) {
    val reduceMotion =
        rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f
    val opacity = remember { Animatable(1f) }
    var lastDestination by remember { mutableStateOf(destination) }
    LaunchedEffect(destination, reduceMotion) {
        if (destination != null) {
            lastDestination = destination
            opacity.snapTo(1f)
        } else if (lastDestination != null) {
            if (!reduceMotion) opacity.animateTo(0f, DestinationExit)
            lastDestination = null
        }
    }
    val label = destination ?: lastDestination.takeUnless { reduceMotion }
    Layout(
        content = {
            composer(if (label != null) CardAnchor else Modifier)
            if (label != null) {
                Column(
                    Modifier.graphicsLayer {
                        alpha = if (destination != null) 1f else opacity.value
                    },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    label.notice?.let {
                        val colors = MaterialTheme.colorScheme
                        Column(
                            Modifier.fillMaxWidth()
                                .background(colors.inverseSurface, RoundedCornerShape(8.dp))
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                        ) {
                            Text(
                                it,
                                color = colors.inverseOnSurface,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            label.onCheckDelivery?.let { check ->
                                TextButton(
                                    onClick = check,
                                    enabled = destination != null,
                                    colors =
                                        ButtonDefaults.textButtonColors(
                                            contentColor = colors.inverseOnSurface,
                                        ),
                                ) {
                                    Text(stringResource(R.string.composer_check))
                                }
                            }
                        }
                    }
                    DestinationLabel(label, destination != null)
                }
            }
        },
    ) { measurables, constraints ->
        val card = measurables[0].measure(constraints)
        val labelWidth = (card.width - (label?.endInset ?: 0.dp).roundToPx()).coerceAtLeast(0)
        val hint = measurables.getOrNull(1)?.measure(Constraints(maxWidth = labelWidth))
        val cardTop = if (hint != null) card[CardTop] else AlignmentLine.Unspecified
        // The scroller reports the card's top, which can extend above its clipped viewport.
        layout(card.width, card.height) {
            card.placeRelative(0, 0)
            if (hint != null && cardTop != AlignmentLine.Unspecified) {
                val visibleCardTop = cardTop.coerceAtLeast(0)
                hint.placeRelative(0, visibleCardTop - hint.height - DestinationGap.roundToPx())
            }
        }
    }
}

@Composable
private fun DestinationLabel(
    destination: ComposerDestination,
    visible: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val action = destination.onSelect
    val sendTo = stringResource(R.string.composer_send_to)
    val contentAlpha = if (destination.selectionEnabled) 1f else 0.38f
    fun Color.contentColor() = copy(alpha = alpha * contentAlpha)
    Row(
        Modifier.testTag("composer_destination")
            .then(
                if (action == null) Modifier.clearAndSetSemantics { hideFromAccessibility() }
                else
                    Modifier.heightIn(min = DestinationTouchHeight)
                        .clip(shape)
                        .clickable(
                            enabled = visible && destination.selectionEnabled,
                            role = Role.Button,
                            onClick = action,
                        )
                        .semantics { contentDescription = "$sendTo ${destination.name}" },
            )
            .background(colors.surfaceContainerLow, shape)
            .padding(horizontal = 8.dp, vertical = DestinationVerticalPadding),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            sendTo,
            color = colors.onSurfaceVariant.contentColor(),
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        destination.icon?.let {
            Icon(
                painterResource(it),
                contentDescription = null,
                modifier = Modifier.size(DestinationIconSize),
                tint = colors.onSurfaceVariant.contentColor(),
            )
        }
        Text(
            destination.name,
            Modifier.weight(1f, fill = false),
            color = colors.onSurface.contentColor(),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (action != null)
            Icon(
                painterResource(R.drawable.ic_expand_more),
                contentDescription = null,
                modifier = Modifier.size(DestinationIconSize),
                tint = colors.onSurfaceVariant.contentColor(),
            )
    }
}

package ai.okou.android.chat

import ai.okou.android.R
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp

private val CardTop = HorizontalAlignmentLine(::minOf)
private val DestinationExit = tween<Float>(150, easing = CubicBezierEasing(0.3f, 0f, 1f, 1f))
private val CardAnchor = Modifier.layout { measurable, constraints ->
    val card = measurable.measure(constraints)
    layout(card.width, card.height, mapOf(CardTop to 0)) { card.placeRelative(0, 0) }
}

@Composable
internal fun ComposerDestinationOverlay(
    projectName: String?,
    composer: @Composable (cardAnchor: Modifier) -> Unit,
) {
    val transition = updateTransition(projectName, label = "Project send destination")
    val reduceMotion =
        rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f
    val showOverlay = projectName != null || (!reduceMotion && transition.currentState != null)
    Layout(
        content = {
            composer(if (showOverlay) CardAnchor else Modifier)
            if (reduceMotion) {
                if (projectName != null) DestinationLabel(projectName)
            } else if (showOverlay) {
                transition.AnimatedContent(
                    transitionSpec = {
                        (EnterTransition.None togetherWith fadeOut(DestinationExit)).using(null)
                    },
                    contentKey = { it != null },
                ) { name ->
                    if (name != null) DestinationLabel(name)
                }
            }
        },
    ) { measurables, constraints ->
        val card = measurables[0].measure(constraints)
        val destination = measurables.getOrNull(1)?.measure(Constraints(maxWidth = card.width))
        val top = if (destination != null) card[CardTop] else AlignmentLine.Unspecified
        // The scroller supplies the card's actual top. Only the scroller reports a layout size.
        layout(card.width, card.height) {
            card.placeRelative(0, 0)
            if (destination != null && top != AlignmentLine.Unspecified) {
                destination.placeRelative(0, top - destination.height - 6.dp.roundToPx())
            }
        }
    }
}

@Composable
private fun DestinationLabel(projectName: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.testTag("composer_destination")
            .clearAndSetSemantics { hideFromAccessibility() }
            .background(colors.surfaceContainerLow, RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.composer_send_to),
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(
            painterResource(R.drawable.ic_folder),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = colors.onSurfaceVariant,
        )
        Text(
            projectName,
            Modifier.weight(1f, fill = false),
            color = colors.onSurface,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

package ai.okou.android.designsystem.components.selectionandinput

import ai.okou.android.designsystem.components.actions.OkouFloatingControlDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonColors
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One choice of an [OkouSegmentControl]. */
data class OkouSegment<T>(val value: T, val title: String, val enabled: Boolean = true)

/**
 * Material's single-choice [SegmentedButton]s themed as iOS `OkouSegmentControl`, the page-level
 * switch (Discover / Custom, All / Draft / Sent): a full-width 48 dp capsule track in
 * `segment-track` inside the floating controls' 1 dp edge, with equal segments; the selected one is
 * inset 2 dp in `segment-selected`. No check mark, no seams and no shadow (Android draws buttons
 * flat; iOS's 1.5 dp lift is dropped); 15 sp medium labels (`labelLarge`), supporting text until
 * selected.
 */
object OkouSegmentControlDefaults {
    val Height = OkouControl.segmentHeight
    /** The selected segment's inset from the track. */
    val Inset = OkouSpace.two
    /** Track and segments are full capsules. */
    val TrackShape = CircleShape
    val SegmentShape = CircleShape

    @Composable
    fun colors(): SegmentedButtonColors {
        val tokens = LocalOkouColors.current.tokens
        return SegmentedButtonDefaults.colors(
            activeContainerColor = tokens.segmentSelected,
            activeContentColor = tokens.foreground,
            activeBorderColor = Color.Transparent,
            inactiveContainerColor = Color.Transparent,
            inactiveContentColor = tokens.mutedForeground,
            inactiveBorderColor = Color.Transparent,
            disabledActiveContainerColor = tokens.segmentSelected,
            disabledActiveContentColor = tokens.foreground.copy(alpha = DisabledAlpha),
            disabledActiveBorderColor = Color.Transparent,
            disabledInactiveContainerColor = Color.Transparent,
            disabledInactiveContentColor = tokens.mutedForeground.copy(alpha = DisabledAlpha),
            disabledInactiveBorderColor = Color.Transparent,
        )
    }
}

private const val DisabledAlpha = 0.38f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> OkouSegmentControl(
    selection: T,
    options: List<OkouSegment<T>>,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = OkouSegmentControlDefaults.colors()
    val border = SegmentedButtonDefaults.borderStroke(Color.Transparent, 0.dp)
    SingleChoiceSegmentedButtonRow(
        modifier
            .fillMaxWidth()
            .height(OkouSegmentControlDefaults.Height)
            .background(
                LocalOkouColors.current.tokens.segmentTrack,
                OkouSegmentControlDefaults.TrackShape,
            )
            // The track alone is 1.05:1 on the grouped ground; the edge keeps the switch a shape.
            .border(OkouFloatingControlDefaults.edge, OkouSegmentControlDefaults.TrackShape)
            .padding(OkouSegmentControlDefaults.Inset),
        space = 0.dp,
    ) {
        for (option in options) {
            val selected = option.value == selection
            SegmentedButton(
                selected = selected,
                onClick = { onSelect(option.value) },
                shape = OkouSegmentControlDefaults.SegmentShape,
                modifier = Modifier.fillMaxHeight(),
                enabled = enabled && option.enabled,
                colors = colors,
                border = border,
                icon = {},
            ) {
                Text(
                    option.title,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

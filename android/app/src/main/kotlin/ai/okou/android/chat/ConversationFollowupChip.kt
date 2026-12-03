package ai.okou.android.chat

import ai.okou.android.R
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MinimumInteractiveTopAlignmentLine
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.constrainHeight

@Composable
internal fun ConversationFollowupChip(
    prompt: String,
    opacity: State<Float>,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Layout(
        content = {
            val exiting =
                if (onClick == null)
                    Modifier.focusProperties { canFocus = false }
                        .clearAndSetSemantics { hideFromAccessibility() }
                else Modifier
            SuggestionChip(
                onClick = { onClick?.invoke() },
                label = { Text(prompt, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                icon = {
                    Icon(
                        painterResource(R.drawable.ic_lightbulb),
                        contentDescription = null,
                        modifier = Modifier.size(SuggestionChipDefaults.IconSize),
                    )
                },
                modifier =
                    Modifier.testTag("conversation_followup").then(exiting).graphicsLayer {
                        alpha = opacity.value
                    },
            )
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val chip = measurables.single().measure(constraints)
        // Align the visible stroke, while the native chip keeps its full touch target.
        val touchInset = chip[MinimumInteractiveTopAlignmentLine].coerceAtLeast(0)
        val gap = (ComposerFloatingGap - ChatComposerTopInset).roundToPx()
        val fullHeight = chip.height - touchInset + gap
        val clearance = constraints.constrainHeight(fullHeight)
        layout(chip.width, clearance) {
            chip.placeRelative(0, clearance - fullHeight)
        }
    }
}

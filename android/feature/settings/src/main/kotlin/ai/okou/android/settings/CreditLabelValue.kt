package ai.okou.android.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal val CreditBreakdownDotSize = 10.dp
internal val CreditBreakdownDotGap = 8.dp

// Match the separate pixel rounding of the dot and Row spacing at fractional densities.
internal fun Modifier.indentPastCreditDot(stacked: Boolean): Modifier =
    if (stacked) padding(start = CreditBreakdownDotSize).padding(start = CreditBreakdownDotGap)
    else this

/** Reserve the value's natural width inline. The enclosing detail or action owns semantics. */
@Composable
internal fun CreditLabelValue(
    stacked: Boolean,
    modifier: Modifier = Modifier,
    stackedSpacing: Dp = 2.dp,
    inlineSpacing: Dp = 12.dp,
    verticalAlignment: Alignment.Vertical = Alignment.Top,
    content: @Composable (label: Modifier, value: Modifier, valueAlign: TextAlign) -> Unit,
) {
    if (stacked) {
        Column(
            modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(stackedSpacing),
        ) {
            content(Modifier.fillMaxWidth(), Modifier.fillMaxWidth(), TextAlign.Start)
        }
    } else {
        Row(
            modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(inlineSpacing),
            verticalAlignment = verticalAlignment,
        ) {
            content(Modifier.weight(1f), Modifier, TextAlign.End)
        }
    }
}

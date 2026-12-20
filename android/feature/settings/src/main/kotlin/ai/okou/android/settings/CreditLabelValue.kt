package ai.okou.android.settings

import ai.okou.android.settingsDetailsStacked
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun CreditBreakdownRow(
    dotColor: Color,
    label: String,
    value: String,
    supporting: String? = null,
    isHeading: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val style = if (isHeading) typography.titleSmall else typography.bodyMedium
    val stacked = settingsDetailsStacked()
    val inlineBalance = !stacked && !isHeading
    val dotSize = 10.dp
    val dotGap = if (inlineBalance) 10.dp else 8.dp
    // Round the dot and gap separately to preserve the text origin at fractional densities.
    val inset = Modifier.padding(start = dotSize).padding(start = dotGap)

    CreditLabelValue(
        stacked = stacked,
        modifier = Modifier.semantics(mergeDescendants = true) {},
        inlineSpacing = if (isHeading) 8.dp else 12.dp,
        verticalAlignment = if (isHeading) Alignment.CenterVertically else Alignment.Top,
    ) { labelModifier, valueModifier, align ->
        Column(labelModifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val textModifier = Modifier.fillMaxWidth().then(inset)
            Box {
                val position =
                    if (inlineBalance) Modifier.padding(top = 5.dp)
                    else Modifier.align(Alignment.CenterStart)
                Box(position.size(dotSize).background(dotColor, CircleShape))
                Text(label, modifier = textModifier, style = style, color = colors.onSurface)
            }
            if (supporting != null) {
                Text(
                    supporting,
                    modifier = textModifier,
                    style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
        }
        Text(
            value,
            modifier = if (stacked) valueModifier.then(inset) else valueModifier,
            style = style.copy(fontFeatureSettings = "tnum"),
            fontWeight = if (isHeading) null else FontWeight.Medium,
            color = colors.onSurface,
            textAlign = align,
        )
    }
}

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

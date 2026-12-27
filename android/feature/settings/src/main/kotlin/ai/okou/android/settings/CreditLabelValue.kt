package ai.okou.android.settings

import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.settingsDetailsStacked
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val BreakdownDotSize = 10.dp
private val BreakdownLabelSpacing = Arrangement.spacedBy(2.dp)

@Composable
private fun BoxScope.BreakdownDot(inlineBalance: Boolean, color: Color? = null) {
    val position =
        if (inlineBalance) Modifier.padding(top = 6.dp) else Modifier.align(Alignment.CenterStart)
    val dot = position.size(BreakdownDotSize)
    if (color == null) {
        OkouSkeletonBlock(dot, cornerRadius = BreakdownDotSize / 2)
    } else {
        Box(dot.background(color, CircleShape))
    }
}

private fun Modifier.breakdownTextInset(inlineBalance: Boolean): Modifier {
    val gap = if (inlineBalance) 10.dp else 8.dp
    // Round the dot and gap separately to preserve the text origin at fractional densities.
    return padding(start = BreakdownDotSize).padding(start = gap)
}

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
    val style = if (isHeading) typography.titleSmall else typography.bodyLarge
    val stacked = settingsDetailsStacked()
    val inlineBalance = !stacked && !isHeading
    val inset = Modifier.breakdownTextInset(inlineBalance)

    CreditLabelValue(
        stacked = stacked,
        modifier = Modifier.semantics(mergeDescendants = true) {},
        inlineSpacing = if (isHeading) 8.dp else 12.dp,
        verticalAlignment = if (isHeading) Alignment.CenterVertically else Alignment.Top,
    ) { labelModifier, valueModifier, align ->
        Column(labelModifier, verticalArrangement = BreakdownLabelSpacing) {
            val textModifier = Modifier.fillMaxWidth().then(inset)
            Box {
                BreakdownDot(inlineBalance, dotColor)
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
            color = colors.onSurface,
            textAlign = align,
        )
    }
}

@Composable
internal fun CreditBreakdownRowPlaceholder(showDescription: Boolean) {
    val stacked = settingsDetailsStacked()
    val inset = Modifier.breakdownTextInset(inlineBalance = !stacked)
    val lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
    CreditLabelValue(stacked) { label, value, _ ->
        Column(label, verticalArrangement = BreakdownLabelSpacing) {
            Box {
                BreakdownDot(inlineBalance = !stacked)
                OkouSkeletonLine(lineHeight, inset, Modifier.width(112.dp))
            }
            if (showDescription) {
                OkouSkeletonLine(
                    MaterialTheme.typography.bodySmall.lineHeight,
                    inset,
                    Modifier.width(164.dp).testTag("credit-balance-placeholder-description"),
                )
            }
        }
        OkouSkeletonLine(
            lineHeight,
            if (stacked) value.then(inset) else value,
            Modifier.width(56.dp).testTag("credit-balance-placeholder-value"),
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

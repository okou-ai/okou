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

@Composable
private fun BoxScope.BreakdownDot(inlineBalance: Boolean, color: Color?) {
    val position =
        if (inlineBalance) Modifier.padding(top = 6.dp) else Modifier.align(Alignment.CenterStart)
    val dot = position.size(BreakdownDotSize)
    if (color == null) {
        OkouSkeletonBlock(dot, cornerRadius = BreakdownDotSize / 2)
    } else {
        Box(dot.background(color, CircleShape))
    }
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
    BreakdownRowLayout(
        dotColor = dotColor,
        modifier = Modifier.semantics(mergeDescendants = true) {},
        isHeading = isHeading,
        label = { Text(label, modifier = it, style = style, color = colors.onSurface) },
        supporting = {
            if (supporting != null) {
                Text(
                    supporting,
                    modifier = it,
                    style = typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.onSurfaceVariant,
                )
            }
        },
    ) { modifier, align ->
        Text(
            value,
            modifier = modifier,
            style = style.copy(fontFeatureSettings = "tnum"),
            color = colors.onSurface,
            textAlign = align,
        )
    }
}

@Composable
internal fun CreditBreakdownRowPlaceholder(showDescription: Boolean) {
    val type = MaterialTheme.typography
    BreakdownRowLayout(
        dotColor = null,
        label = { OkouSkeletonLine(type.bodyLarge.lineHeight, it, Modifier.width(112.dp)) },
        supporting = {
            if (showDescription) {
                OkouSkeletonLine(
                    type.bodySmall.lineHeight,
                    it,
                    Modifier.width(164.dp).testTag("credit-balance-placeholder-description"),
                )
            }
        },
    ) { modifier, _ ->
        OkouSkeletonLine(
            type.bodyLarge.lineHeight,
            modifier,
            Modifier.width(56.dp).testTag("credit-balance-placeholder-value"),
        )
    }
}

@Composable
private fun BreakdownRowLayout(
    dotColor: Color?,
    modifier: Modifier = Modifier,
    isHeading: Boolean = false,
    label: @Composable (Modifier) -> Unit,
    supporting: @Composable (Modifier) -> Unit,
    value: @Composable (Modifier, TextAlign) -> Unit,
) {
    val stacked = settingsDetailsStacked()
    val inlineBalance = !stacked && !isHeading
    val gap = if (inlineBalance) 10.dp else 8.dp
    // Round the dot and gap separately to preserve the text origin at fractional densities.
    val inset = Modifier.padding(start = BreakdownDotSize).padding(start = gap)
    CreditLabelValue(
        stacked = stacked,
        modifier = modifier,
        inlineSpacing = if (isHeading) 8.dp else 12.dp,
        verticalAlignment = if (isHeading) Alignment.CenterVertically else Alignment.Top,
    ) { labelModifier, valueModifier, align ->
        Column(labelModifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val textModifier = Modifier.fillMaxWidth().then(inset)
            Box {
                BreakdownDot(inlineBalance, dotColor)
                label(textModifier)
            }
            supporting(textModifier)
        }
        value(if (stacked) valueModifier.then(inset) else valueModifier, align)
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

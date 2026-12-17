package ai.okou.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp

@Composable
fun OkouSkeletonBlock(modifier: Modifier, cornerRadius: Dp = 8.dp) {
    Box(
        modifier.background(
            MaterialTheme.colorScheme.surfaceContainerHigh,
            RoundedCornerShape(cornerRadius),
        ),
    )
}

@Composable
fun OkouSkeletonLine(
    lineHeight: Dp,
    modifier: Modifier = Modifier,
    barModifier: Modifier = Modifier.fillMaxWidth(),
) {
    Box(
        modifier.heightIn(min = maxOf(14.dp, lineHeight)),
        contentAlignment = Alignment.CenterStart,
    ) {
        OkouSkeletonBlock(barModifier.height(14.dp))
    }
}

@Composable
fun OkouSkeletonLine(
    lineHeight: TextUnit,
    modifier: Modifier = Modifier,
    barModifier: Modifier = Modifier.fillMaxWidth(),
) {
    OkouSkeletonLine(
        lineHeight = with(LocalDensity.current) { lineHeight.toDp() },
        modifier = modifier,
        barModifier = barModifier,
    )
}

@Composable
fun OkouMeasuredSkeletonLine(
    widthFraction: Float,
    textMeasurer: TextMeasurer,
    modifier: Modifier = Modifier,
) {
    // Measure the slot's typography using the same nonlinear scaling as the rendered title.
    val lineHeight =
        textMeasurer.measure("M", style = LocalTextStyle.current, maxLines = 1).size.height
    OkouSkeletonLine(
        lineHeight = with(LocalDensity.current) { lineHeight.toDp() },
        modifier = modifier.fillMaxWidth(),
        barModifier = Modifier.fillMaxWidth(widthFraction),
    )
}

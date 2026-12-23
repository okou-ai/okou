package ai.okou.android

import ai.okou.android.designsystem.components.statusandfeedback.okouShimmer
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouRadius
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit

/**
 * iOS `OkouSkeletonBlock`: a placeholder shape in the Web's `skeleton` grey (gray-200), at the
 * small (8 dp) corner unless told otherwise. It does not move on its own: it carries the group's
 * one shared shimmer (`okouShimmer`), so a light passes over every block of a skeleton together.
 */
@Composable
fun OkouSkeletonBlock(modifier: Modifier, cornerRadius: Dp = OkouRadius.small) {
    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier
            .clip(shape)
            .background(LocalOkouColors.current.tokens.skeleton, shape)
            .okouShimmer(),
    )
}

/** One text line's place: a 16 dp bar (the Web's `h-4`), centred in the line it stands for. */
@Composable
fun OkouSkeletonLine(
    lineHeight: Dp,
    modifier: Modifier = Modifier,
    barModifier: Modifier = Modifier.fillMaxWidth(),
) {
    Box(
        modifier.heightIn(min = maxOf(OkouControl.skeletonLine, lineHeight)),
        contentAlignment = Alignment.CenterStart,
    ) {
        OkouSkeletonBlock(barModifier.height(OkouControl.skeletonLine))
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

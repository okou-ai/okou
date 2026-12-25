package ai.okou.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Material's indeterminate circular indicator, themed as iOS's muted system spinner:
 * `muted-foreground` (`onSurfaceVariant`) by default, since `primary` is ink. With reduced motion
 * or an inactive lifecycle it holds still as a three-quarter arc.
 */
@Composable
fun OkouCircularProgressIndicator(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    strokeWidth: Dp = ProgressIndicatorDefaults.CircularStrokeWidth,
    reducedMotion: Boolean = rememberReducedMotion(),
) {
    if (!rememberAnimationActive(reducedMotion)) {
        Canvas(modifier.progressSemantics().size(40.dp)) {
            val stroke = strokeWidth.toPx()
            val diameter = (size.minDimension - stroke).coerceAtLeast(0f)
            drawArc(
                color = color,
                startAngle = -90f,
                sweepAngle = 270f,
                useCenter = false,
                topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f),
                size = Size(diameter, diameter),
                style =
                    Stroke(stroke, cap = ProgressIndicatorDefaults.CircularIndeterminateStrokeCap),
            )
        }
    } else {
        CircularProgressIndicator(modifier, color = color, strokeWidth = strokeWidth)
    }
}

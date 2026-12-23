package ai.okou.android.designsystem.components.statusandfeedback

import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection

/** `OkouUsageMeter`'s tone: orange at 25 % or less, red when the limit is reached. */
enum class OkouUsageTone {
    Normal,
    Low,
    Exhausted;

    companion object {
        fun of(remaining: Double): OkouUsageTone =
            when {
                remaining <= 0.0 -> Exhausted
                remaining <= 25.0 -> Low
                else -> Normal
            }
    }
}

/**
 * iOS `OkouUsageMeter`, the one allowance row: the name in 17 sp on the left, the value on the
 * right in 15 sp tabular digits ("80% remaining", muted; orange when low; "Limit reached" in red),
 * a 6 dp capsule that fills with what is left (ink, orange at 25 % or less), and the reset below in
 * 12 sp caption. One direction, "remaining", everywhere. The caller supplies the localized
 * [valueLabel] and [resetLabel]. Ported rather than Material's progress bar: Material leaves a
 * notch between the fill's rounded end and the track, where iOS draws the fill over one whole
 * capsule.
 */
@Composable
fun OkouUsageMeter(
    title: String,
    remaining: Double,
    valueLabel: String,
    modifier: Modifier = Modifier,
    resetLabel: String? = null,
) {
    val okou = LocalOkouColors.current
    val tokens = okou.tokens
    val tone = OkouUsageTone.of(remaining)
    val fill =
        when (tone) {
            OkouUsageTone.Normal -> tokens.foreground
            OkouUsageTone.Low -> okou.warning
            OkouUsageTone.Exhausted -> tokens.destructive
        }
    val valueColor =
        when (tone) {
            OkouUsageTone.Normal -> tokens.mutedForeground
            OkouUsageTone.Low -> okou.warning
            OkouUsageTone.Exhausted -> tokens.destructive
        }
    val fraction = (remaining / 100.0).coerceIn(0.0, 1.0).toFloat()
    Column(
        modifier.fillMaxWidth().padding(vertical = OkouSpace.xs).semantics(
            mergeDescendants = true,
        ) {
            progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
        },
        verticalArrangement = Arrangement.spacedBy(OkouSpace.six),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
            Text(
                title,
                Modifier.weight(1f).alignByBaseline(),
                color = tokens.foreground,
                style = OkouStatusType.body,
            )
            Text(
                valueLabel,
                Modifier.alignByBaseline(),
                color = valueColor,
                style = OkouStatusType.subheadline.copy(fontFeatureSettings = "tnum"),
            )
        }
        Canvas(Modifier.fillMaxWidth().height(scaledWithBody(OkouControl.meterHeight))) {
            val radius = CornerRadius(size.height / 2f)
            drawRoundRect(tokens.nestedFill, cornerRadius = radius)
            val width = size.width * fraction
            if (width > 0f) {
                val start = if (layoutDirection == LayoutDirection.Rtl) size.width - width else 0f
                drawRoundRect(
                    fill,
                    topLeft = Offset(start, 0f),
                    size = Size(width, size.height),
                    cornerRadius = radius,
                )
            }
        }
        if (resetLabel != null) {
            Text(resetLabel, color = tokens.mutedForeground, style = OkouStatusType.caption)
        }
    }
}

package ai.okou.android.settings

import ai.okou.android.api.generated.UsageSubscriptionTokensBucketsItem
import ai.okou.android.api.generated.UsageSubscriptionTokensModelsItem
import ai.okou.android.api.generated.UsageSubscriptionTokensTotals
import android.icu.text.CompactDecimalFormat
import androidx.compose.ui.graphics.Color
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong

internal object ModelUsageSeriesPalette {
    val light: List<Color> =
        listOf(
            Color(0xFF2563EB),
            Color(0xFFC2410C),
            Color(0xFF047857),
            Color(0xFF7C3AED),
            Color(0xFFBE185D),
            Color(0xFF0E7490),
            Color(0xFFA16207),
            Color(0xFF4338CA),
            Color(0xFFBE123C),
            Color(0xFF0F766E),
            Color(0xFF7E22CE),
            Color(0xFF0369A1),
        )

    val dark: List<Color> =
        listOf(
            Color(0xFF60A5FA),
            Color(0xFFFB923C),
            Color(0xFF34D399),
            Color(0xFFA78BFA),
            Color(0xFFF472B6),
            Color(0xFF22D3EE),
            Color(0xFFFBBF24),
            Color(0xFF818CF8),
            Color(0xFFFB7185),
            Color(0xFF2DD4BF),
            Color(0xFFC084FC),
            Color(0xFF38BDF8),
        )

    fun colorForIndex(index: Int, dark: Boolean): Color {
        val palette = if (dark) this.dark else light
        return palette[Math.floorMod(index, palette.size)]
    }
}

internal data class ModelUsageSeries(
    val model: UsageSubscriptionTokensModelsItem,
    val color: Color,
)

internal data class NiceYAxis(val max: Double, val ticks: List<Double>)

internal data class BucketModelRow(
    val modelKey: String,
    val label: String,
    val color: Color,
    val totalTokens: Double,
)

internal data class BucketModelBreakdown(
    val visible: List<BucketModelRow>,
    val overflowCount: Int,
    val overflowTokens: Double,
)

internal fun totalInputTokens(
    inputTokens: Double,
    cacheReadTokens: Double,
    cacheWriteTokens: Double,
): Double = inputTokens + cacheReadTokens + cacheWriteTokens

internal fun cacheTokens(cacheReadTokens: Double, cacheWriteTokens: Double): Double =
    cacheReadTokens + cacheWriteTokens

internal fun cacheHitRate(
    inputTokens: Double,
    cacheReadTokens: Double,
    cacheWriteTokens: Double,
): Double? {
    val totalInput = totalInputTokens(inputTokens, cacheReadTokens, cacheWriteTokens)
    if (totalInput <= 0.0) return null
    return cacheReadTokens / totalInput
}

internal fun UsageSubscriptionTokensTotals.totalInputTokens(): Double =
    totalInputTokens(inputTokens, cacheReadTokens, cacheWriteTokens)

internal fun UsageSubscriptionTokensTotals.cacheTokens(): Double =
    cacheTokens(cacheReadTokens, cacheWriteTokens)

internal fun UsageSubscriptionTokensTotals.cacheHitRate(): Double? =
    cacheHitRate(inputTokens, cacheReadTokens, cacheWriteTokens)

internal fun UsageSubscriptionTokensModelsItem.cacheTokens(): Double =
    cacheTokens(cacheReadTokens, cacheWriteTokens)

internal fun UsageSubscriptionTokensModelsItem.cacheHitRate(): Double? =
    cacheHitRate(inputTokens, cacheReadTokens, cacheWriteTokens)

internal fun UsageSubscriptionTokensBucketsItem.cacheHitRate(): Double? {
    var input = 0.0
    var cacheRead = 0.0
    var cacheWrite = 0.0
    for (entry in byModel) {
        input += entry.inputTokens
        cacheRead += entry.cacheReadTokens
        cacheWrite += entry.cacheWriteTokens
    }
    return cacheHitRate(input, cacheRead, cacheWrite)
}

internal fun computeNiceYAxis(maxValue: Double, tickCount: Int = 4): NiceYAxis {
    require(tickCount >= 2) { "Y axis needs at least two ticks" }
    if (maxValue <= 0.0) return NiceYAxis(max = 0.0, ticks = listOf(0.0))
    val intervals = tickCount - 1
    val targetStep = maxValue / intervals
    val magnitude = 10.0.pow(floor(log10(targetStep)))
    val normalized = targetStep / magnitude
    val niceFactor =
        when {
            normalized <= 1.0 -> 1.0
            normalized <= 2.0 -> 2.0
            normalized <= 2.5 && magnitude >= 10.0 -> 2.5
            normalized <= 5.0 -> 5.0
            else -> 10.0
        }
    val step = (niceFactor * magnitude).coerceAtLeast(1.0)
    return NiceYAxis(max = step * intervals, ticks = List(tickCount) { it * step })
}

internal fun formatTokenCount(tokens: Double, locale: Locale = Locale.getDefault()): String =
    if (tokens < 10_000.0) {
        NumberFormat.getIntegerInstance(locale).format(tokens.roundToLong())
    } else {
        compactTokenFormatter(locale).format(tokens)
    }

internal fun formatAxisTokenCount(tokens: Double, locale: Locale = Locale.getDefault()): String =
    if (tokens < 1_000.0) {
        NumberFormat.getIntegerInstance(locale).format(tokens.roundToLong())
    } else {
        compactTokenFormatter(locale).format(tokens)
    }

internal fun formatCacheHitRate(rate: Double?, locale: Locale = Locale.getDefault()): String {
    if (rate == null) return "—"
    return NumberFormat.getPercentInstance(locale)
        .apply {
            maximumFractionDigits = 1
            minimumFractionDigits = 0
        }
        .format(rate)
}

internal fun buildModelSeries(
    models: List<UsageSubscriptionTokensModelsItem>,
    dark: Boolean,
): List<ModelUsageSeries> = models.mapIndexed { index, item ->
    ModelUsageSeries(model = item, color = ModelUsageSeriesPalette.colorForIndex(index, dark))
}

internal fun buildBucketBreakdown(
    bucket: UsageSubscriptionTokensBucketsItem,
    series: List<ModelUsageSeries>,
    maxVisibleModels: Int = 4,
): BucketModelBreakdown {
    val byModel = bucket.byModel.associateBy { it.modelKey }
    val positive =
        series
            .mapNotNull { item ->
                val entry = byModel[item.model.modelKey]
                if (entry != null && entry.totalTokens > 0.0) {
                    BucketModelRow(
                        modelKey = item.model.modelKey,
                        label = item.model.label,
                        color = item.color,
                        totalTokens = entry.totalTokens,
                    )
                } else null
            }
            .sortedByDescending { it.totalTokens }
    val visible = positive.take(maxVisibleModels)
    val overflow = positive.drop(maxVisibleModels)
    return BucketModelBreakdown(
        visible = visible,
        overflowCount = overflow.size,
        overflowTokens = overflow.sumOf { it.totalTokens },
    )
}

internal data class PositionedXLabel(val index: Int, val leftPx: Float)

internal fun layoutXAxisLabels(
    labelWidthsPx: List<Float>,
    plotLeftPx: Float,
    plotRightPx: Float,
    minGapPx: Float,
    rtl: Boolean,
): List<PositionedXLabel> {
    val count = labelWidthsPx.size
    if (count == 0) return emptyList()
    val plotWidth = (plotRightPx - plotLeftPx).coerceAtLeast(1f)
    val slotWidth = plotWidth / count
    val maxWidth = labelWidthsPx.maxOrNull() ?: 0f
    val step = ceil((maxWidth + minGapPx) / slotWidth).toInt().coerceAtLeast(1)
    val result = mutableListOf<PositionedXLabel>()
    var previousRight = Float.NEGATIVE_INFINITY
    var previousLeft = Float.POSITIVE_INFINITY
    for (index in 0 until count step step) {
        val width = labelWidthsPx[index]
        val visualSlot = if (rtl) count - 1 - index else index
        val centerX = plotLeftPx + (visualSlot + 0.5f) * slotWidth
        val left =
            (centerX - width / 2f).coerceIn(
                plotLeftPx,
                (plotRightPx - width).coerceAtLeast(plotLeftPx),
            )
        val right = left + width
        val fits = if (rtl) right + minGapPx <= previousLeft else left >= previousRight + minGapPx
        if (fits) {
            result += PositionedXLabel(index = index, leftPx = left)
            previousRight = right
            previousLeft = left
        }
    }
    return result
}

private fun compactTokenFormatter(locale: Locale): CompactDecimalFormat =
    CompactDecimalFormat.getInstance(locale, CompactDecimalFormat.CompactStyle.SHORT).apply {
        maximumFractionDigits = 1
    }

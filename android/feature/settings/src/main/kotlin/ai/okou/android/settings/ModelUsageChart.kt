package ai.okou.android.settings

import ai.okou.android.OkouMotion
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.api.generated.UsageSubscriptionTokensBucketsItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R
import ai.okou.android.rememberReducedMotion
import ai.okou.android.settingsDetailsStacked
import ai.okou.android.updateFocusOutline
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.min

private data class ChartBarSegment(
    val modelKey: String,
    val color: Color,
    val totalTokens: Double,
)

@Composable
internal fun ModelUsageChart(
    rangeLabel: String,
    totalTokens: Double,
    buckets: List<UsageSubscriptionTokensBucketsItem>,
    series: List<ModelUsageSeries>,
    locale: Locale,
    selectedBucketIndex: Int?,
    highlightedModelKey: String?,
    onSelectBucket: (Int?) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (buckets.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val layoutDirection = LocalLayoutDirection.current
    val rtl = layoutDirection == LayoutDirection.Rtl
    val textMeasurer = rememberTextMeasurer()
    val axisStyle =
        MaterialTheme.typography.labelSmall.copy(
            color = colors.onSurfaceVariant,
            fontFeatureSettings = "tnum",
        )
    val bucketSegments =
        remember(buckets, series) {
            buckets.map { bucket ->
                val byModel = bucket.byModel.associateBy { it.modelKey }
                series.mapNotNull { item ->
                    val entry = byModel[item.model.modelKey]
                    if (entry != null && entry.totalTokens > 0.0) {
                        ChartBarSegment(
                            modelKey = item.model.modelKey,
                            color = item.color,
                            totalTokens = entry.totalTokens,
                        )
                    } else null
                }
            }
        }
    val maxBucketTokens = remember(buckets) { buckets.maxOf { it.totalTokens } }
    val yAxis = remember(maxBucketTokens) { computeNiceYAxis(maxBucketTokens) }
    val yTickLayouts =
        remember(yAxis, axisStyle, locale, textMeasurer) {
            yAxis.ticks.map { tick ->
                textMeasurer.measure(formatAxisTokenCount(tick, locale), style = axisStyle)
            }
        }
    val xLabelLayouts =
        remember(buckets, axisStyle, textMeasurer) {
            buckets.map { bucket -> textMeasurer.measure(bucket.label, style = axisStyle) }
        }
    val yLabelWidth =
        remember(yTickLayouts) { yTickLayouts.maxOfOrNull { it.size.width }?.toFloat() ?: 0f }
    val yLabelHeight =
        remember(yTickLayouts) { yTickLayouts.maxOfOrNull { it.size.height }?.toFloat() ?: 0f }
    val xLabelHeight =
        remember(xLabelLayouts) { xLabelLayouts.maxOfOrNull { it.size.height }?.toFloat() ?: 0f }
    val xLabelWidths = remember(xLabelLayouts) { xLabelLayouts.map { it.size.width.toFloat() } }
    val topSegmentPath = remember { Path() }
    val chartFocus = remember { FocusRequester() }
    val latestSelected by rememberUpdatedState(selectedBucketIndex)
    val latestOnSelect by rememberUpdatedState(onSelectBucket)

    val selectedBucket = selectedBucketIndex?.let { buckets.getOrNull(it) }
    val rangeSummaryTokens =
        stringResource(R.string.settings_model_usage_tokens, formatTokenCount(totalTokens, locale))
    val chartDescription =
        if (selectedBucket != null) {
            val selectedTokens =
                stringResource(
                    R.string.settings_model_usage_tokens,
                    formatTokenCount(selectedBucket.totalTokens, locale),
                )
            stringResource(
                R.string.settings_model_usage_chart_selected,
                rangeLabel,
                rangeSummaryTokens,
                selectedBucket.label,
                selectedTokens,
            )
        } else {
            stringResource(
                R.string.settings_model_usage_chart_summary,
                rangeLabel,
                rangeSummaryTokens,
            )
        }

    val reducedMotion = rememberReducedMotion()
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (
                        event.type == KeyEventType.KeyDown &&
                            event.key == Key.Escape &&
                            latestSelected != null
                    ) {
                        chartFocus.requestFocus()
                        latestOnSelect(null)
                        true
                    } else false
                }
                .then(
                    if (reducedMotion) Modifier
                    else Modifier.animateContentSize(OkouMotion.ContentSize),
                ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val chartShape = RoundedCornerShape(12.dp)
        Box(
            Modifier.fillMaxWidth()
                .clip(chartShape)
                .focusRequester(chartFocus)
                .updateFocusOutline(chartShape, colors.onSurface, keyboardOnly = true)
                .focusable()
                .semantics { contentDescription = chartDescription }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val count = buckets.size
                    when (event.key) {
                        Key.DirectionLeft,
                        Key.DirectionRight -> {
                            val forward = (event.key == Key.DirectionRight) xor rtl
                            val current = latestSelected
                            val next =
                                when {
                                    current == null -> if (forward) 0 else count - 1
                                    forward -> (current + 1).coerceAtMost(count - 1)
                                    else -> (current - 1).coerceAtLeast(0)
                                }
                            latestOnSelect(next)
                            true
                        }
                        Key.Enter,
                        Key.NumPadEnter,
                        Key.Spacebar -> {
                            if (latestSelected != null) {
                                latestOnSelect(null)
                            } else {
                                val firstNonZero =
                                    buckets.indexOfFirst { it.totalTokens > 0.0 }.takeIf { it >= 0 }
                                        ?: 0
                                latestOnSelect(firstNonZero)
                            }
                            true
                        }
                        else -> false
                    }
                },
        ) {
            Canvas(
                Modifier.fillMaxWidth()
                    .height(200.dp)
                    .pointerInput(buckets, yLabelWidth, rtl) {
                        detectTapGestures { offset ->
                            val (plotLeft, plotRight) =
                                plotHorizontalBounds(
                                    canvasWidthPx = size.width.toFloat(),
                                    yLabelWidthPx = yLabelWidth,
                                    yGutterGapPx = 8.dp.toPx(),
                                    edgePaddingPx = 4.dp.toPx(),
                                    rtl = rtl,
                                )
                            val idx =
                                bucketIndexForX(
                                    x = offset.x,
                                    plotLeft = plotLeft,
                                    plotRight = plotRight,
                                    count = buckets.size,
                                    rtl = rtl,
                                )
                            if (idx != null) {
                                latestOnSelect(if (latestSelected == idx) null else idx)
                            }
                        }
                    }
                    .pointerInput(buckets, yLabelWidth, rtl) {
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                val (plotLeft, plotRight) =
                                    plotHorizontalBounds(
                                        canvasWidthPx = size.width.toFloat(),
                                        yLabelWidthPx = yLabelWidth,
                                        yGutterGapPx = 8.dp.toPx(),
                                        edgePaddingPx = 4.dp.toPx(),
                                        rtl = rtl,
                                    )
                                bucketIndexForX(
                                        x = offset.x,
                                        plotLeft = plotLeft,
                                        plotRight = plotRight,
                                        count = buckets.size,
                                        rtl = rtl,
                                    )
                                    ?.let { latestOnSelect(it) }
                            },
                            onHorizontalDrag = { change, _ ->
                                change.consume()
                                val (plotLeft, plotRight) =
                                    plotHorizontalBounds(
                                        canvasWidthPx = size.width.toFloat(),
                                        yLabelWidthPx = yLabelWidth,
                                        yGutterGapPx = 8.dp.toPx(),
                                        edgePaddingPx = 4.dp.toPx(),
                                        rtl = rtl,
                                    )
                                bucketIndexForX(
                                        x = change.position.x,
                                        plotLeft = plotLeft,
                                        plotRight = plotRight,
                                        count = buckets.size,
                                        rtl = rtl,
                                    )
                                    ?.let { latestOnSelect(it) }
                            },
                        )
                    },
            ) {
                val yGutterGap = 8.dp.toPx()
                val edgePadding = 4.dp.toPx()
                val topPadding = ceil(yLabelHeight / 2f) + 2.dp.toPx()
                val bottomArea = xLabelHeight + 8.dp.toPx()

                val (plotLeft, plotRight) =
                    plotHorizontalBounds(
                        canvasWidthPx = size.width,
                        yLabelWidthPx = yLabelWidth,
                        yGutterGapPx = yGutterGap,
                        edgePaddingPx = edgePadding,
                        rtl = rtl,
                    )
                val plotTop = topPadding
                val plotBottom = (size.height - bottomArea).coerceAtLeast(plotTop + 1f)
                val plotWidth = (plotRight - plotLeft).coerceAtLeast(1f)
                val plotHeight = (plotBottom - plotTop).coerceAtLeast(1f)

                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                val strokeWidth = 1.dp.toPx()
                val yMax = yAxis.max

                // Horizontal gridlines & Y-axis labels
                yAxis.ticks.forEachIndexed { tickIndex, tickValue ->
                    val fraction = if (yMax > 0.0) (tickValue / yMax).toFloat() else 0f
                    val y = plotBottom - fraction * plotHeight
                    drawLine(
                        color = colors.outlineVariant,
                        start = Offset(plotLeft, y),
                        end = Offset(plotRight, y),
                        strokeWidth = strokeWidth,
                        pathEffect = if (tickIndex == 0) null else dashEffect,
                    )
                    val layout = yTickLayouts[tickIndex]
                    val labelX =
                        if (rtl) plotRight + yGutterGap
                        else (plotLeft - yGutterGap - layout.size.width).coerceAtLeast(0f)
                    val labelY =
                        (y - layout.size.height / 2f).coerceIn(
                            0f,
                            plotBottom - layout.size.height / 2f,
                        )
                    drawText(layout, topLeft = Offset(labelX, labelY))
                }

                // Bars
                val count = buckets.size
                val slotWidth = plotWidth / count
                val minBarWidth = min(4.dp.toPx(), slotWidth * 0.85f)
                val barWidth = (slotWidth * 0.64f).coerceIn(minBarWidth, 28.dp.toPx())
                val minVisibleBarHeight = 2.dp.toPx()
                val topRadiusPx = 3.dp.toPx()
                val selectionRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())

                buckets.forEachIndexed { index, bucket ->
                    val visualSlot = if (rtl) count - 1 - index else index
                    val slotLeft = plotLeft + visualSlot * slotWidth
                    val isSelectedBucket = selectedBucketIndex == index

                    if (isSelectedBucket) {
                        drawRoundRect(
                            color = colors.onSurface.copy(alpha = 0.08f),
                            topLeft = Offset(slotLeft + 1.dp.toPx(), plotTop),
                            size = Size((slotWidth - 2.dp.toPx()).coerceAtLeast(1f), plotHeight),
                            cornerRadius = selectionRadius,
                        )
                    }

                    if (bucket.totalTokens > 0.0 && yMax > 0.0) {
                        val rawHeight =
                            (bucket.totalTokens / yMax).toFloat().coerceIn(0f, 1f) * plotHeight
                        val totalBarHeight = rawHeight.coerceAtLeast(minVisibleBarHeight)
                        val barLeft = slotLeft + (slotWidth - barWidth) / 2f
                        val segments = bucketSegments[index]
                        val segmentSum = segments.sumOf { it.totalTokens }

                        if (segmentSum > 0.0) {
                            var cursorBottom = plotBottom
                            segments.forEachIndexed { segIndex, segment ->
                                val isTopSegment = segIndex == segments.lastIndex
                                val segmentHeight =
                                    if (isTopSegment) {
                                        (cursorBottom - (plotBottom - totalBarHeight))
                                            .coerceAtLeast(0f)
                                    } else {
                                        (segment.totalTokens / segmentSum).toFloat() *
                                            totalBarHeight
                                    }
                                val segmentTop =
                                    (cursorBottom - segmentHeight).coerceAtLeast(plotTop)
                                val alpha =
                                    segmentAlpha(
                                        modelKey = segment.modelKey,
                                        highlightedModelKey = highlightedModelKey,
                                        bucketIndex = index,
                                        selectedBucketIndex = selectedBucketIndex,
                                    )
                                val drawColor = segment.color.copy(alpha = alpha)
                                val actualHeight = (cursorBottom - segmentTop).coerceAtLeast(0f)
                                if (actualHeight > 0f) {
                                    if (isTopSegment) {
                                        val r = min(topRadiusPx, min(barWidth / 2f, actualHeight))
                                        topSegmentPath.reset()
                                        topSegmentPath.addRoundRect(
                                            RoundRect(
                                                rect =
                                                    Rect(
                                                        left = barLeft,
                                                        top = segmentTop,
                                                        right = barLeft + barWidth,
                                                        bottom = cursorBottom,
                                                    ),
                                                topLeft = CornerRadius(r, r),
                                                topRight = CornerRadius(r, r),
                                                bottomRight = CornerRadius.Zero,
                                                bottomLeft = CornerRadius.Zero,
                                            ),
                                        )
                                        drawPath(topSegmentPath, color = drawColor)
                                    } else {
                                        drawRect(
                                            color = drawColor,
                                            topLeft = Offset(barLeft, segmentTop),
                                            size = Size(barWidth, actualHeight),
                                        )
                                    }
                                }
                                cursorBottom = segmentTop
                            }
                        }
                    }
                }

                // Non-overlapping X-axis labels
                val xLabelTop = plotBottom + 6.dp.toPx()
                val positionedXLabels =
                    layoutXAxisLabels(
                        labelWidthsPx = xLabelWidths,
                        plotLeftPx = plotLeft,
                        plotRightPx = plotRight,
                        minGapPx = 8.dp.toPx(),
                        rtl = rtl,
                    )
                for (positioned in positionedXLabels) {
                    drawText(
                        xLabelLayouts[positioned.index],
                        topLeft = Offset(positioned.leftPx, xLabelTop),
                    )
                }
            }
        }

        if (selectedBucket != null) {
            BucketDetailStrip(
                bucket = selectedBucket,
                series = series,
                locale = locale,
                onClose = { restoreFocus ->
                    if (restoreFocus) chartFocus.requestFocus()
                    onSelectBucket(null)
                },
            )
        }
    }
}

@Composable
private fun BucketDetailStrip(
    bucket: UsageSubscriptionTokensBucketsItem,
    series: List<ModelUsageSeries>,
    locale: Locale,
    onClose: (restoreFocus: Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val breakdown = remember(bucket, series) { buildBucketBreakdown(bucket, series) }
    val cacheRate = remember(bucket) { bucket.cacheHitRate() }
    var closeFocused by remember { mutableStateOf(false) }
    val tokenSummary =
        stringResource(
            R.string.settings_model_usage_tokens,
            formatTokenCount(bucket.totalTokens, locale),
        )
    val summaryLine =
        if (cacheRate != null) {
            val cacheShort =
                stringResource(
                    R.string.settings_model_usage_cache_short,
                    formatCacheHitRate(cacheRate, locale),
                )
            "$tokenSummary · $cacheShort"
        } else tokenSummary

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainer,
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        bucket.label,
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.onSurface,
                    )
                    Text(
                        summaryLine,
                        modifier = Modifier.fillMaxWidth(),
                        style =
                            MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = colors.onSurfaceVariant,
                    )
                }
                WithButtonFocusOutline(colors.onSurface) {
                    IconButton(
                        onClick = { onClose(closeFocused) },
                        modifier = Modifier.onFocusChanged { closeFocused = it.isFocused },
                    ) {
                        Icon(
                            painterResource(UiR.drawable.okou_ic_close),
                            contentDescription = stringResource(UiR.string.updates_close),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (bucket.totalTokens <= 0.0 || breakdown.visible.isEmpty()) {
                    Text(
                        stringResource(R.string.settings_model_usage_no_bucket_usage),
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    breakdown.visible.forEach { row ->
                        BucketModelBreakdownRow(
                            dotColor = row.color,
                            label = row.label,
                            tokens = formatTokenCount(row.totalTokens, locale),
                        )
                    }
                    if (breakdown.overflowCount > 0) {
                        BucketModelBreakdownRow(
                            dotColor = colors.onSurfaceVariant,
                            label =
                                stringResource(
                                    R.string.settings_model_usage_other_models,
                                    breakdown.overflowCount,
                                ),
                            tokens = formatTokenCount(breakdown.overflowTokens, locale),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BucketModelBreakdownRow(
    dotColor: Color,
    label: String,
    tokens: String,
) {
    val colors = MaterialTheme.colorScheme
    val stacked = settingsDetailsStacked()
    val tokenStyle =
        MaterialTheme.typography.bodySmall.copy(
            fontWeight = FontWeight.Medium,
            fontFeatureSettings = "tnum",
        )
    if (stacked) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(10.dp).background(dotColor, CircleShape))
                Text(
                    label,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurface,
                )
            }
            Text(
                tokens,
                modifier = Modifier.fillMaxWidth().padding(start = 18.dp),
                style = tokenStyle,
                color = colors.onSurface,
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(10.dp).background(dotColor, CircleShape))
            Text(
                label,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                tokens,
                style = tokenStyle,
                color = colors.onSurface,
            )
        }
    }
}

private fun plotHorizontalBounds(
    canvasWidthPx: Float,
    yLabelWidthPx: Float,
    yGutterGapPx: Float,
    edgePaddingPx: Float,
    rtl: Boolean,
): Pair<Float, Float> {
    val left = if (rtl) edgePaddingPx else yLabelWidthPx + yGutterGapPx
    val right =
        if (rtl) canvasWidthPx - yLabelWidthPx - yGutterGapPx else canvasWidthPx - edgePaddingPx
    return left to right
}

private fun bucketIndexForX(
    x: Float,
    plotLeft: Float,
    plotRight: Float,
    count: Int,
    rtl: Boolean,
): Int? {
    val width = plotRight - plotLeft
    if (count <= 0 || width <= 0f) return null
    val clamped = ((x - plotLeft) / width).coerceIn(0f, 0.9999f)
    val slot = (clamped * count).toInt().coerceIn(0, count - 1)
    return if (rtl) count - 1 - slot else slot
}

private fun segmentAlpha(
    modelKey: String,
    highlightedModelKey: String?,
    bucketIndex: Int,
    selectedBucketIndex: Int?,
): Float {
    val modelDimmed = highlightedModelKey != null && modelKey != highlightedModelKey
    val bucketDimmed = selectedBucketIndex != null && bucketIndex != selectedBucketIndex
    return when {
        modelDimmed -> 0.25f
        bucketDimmed -> 0.40f
        else -> 1f
    }
}

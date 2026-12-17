package ai.okou.android.settings

import ai.okou.android.api.generated.UsageSubscriptionTokensBucketsItem
import ai.okou.android.api.generated.UsageSubscriptionTokensBucketsItemByModelItem
import ai.okou.android.api.generated.UsageSubscriptionTokensModelsItem
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.resolvePalette
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelUsagePresentationTest {
    @Test
    fun cacheMetricsMatchWebFormulasAndHandleZeroInput() {
        assertEquals(110_000.0, totalInputTokens(20_000.0, 80_000.0, 10_000.0), 0.001)
        assertEquals(90_000.0, cacheTokens(80_000.0, 10_000.0), 0.001)
        assertEquals(80_000.0 / 110_000.0, cacheHitRate(20_000.0, 80_000.0, 10_000.0)!!, 0.0001)
        assertNull(cacheHitRate(0.0, 0.0, 0.0))
        assertEquals("—", formatCacheHitRate(null, Locale.US))
        assertEquals("72.7%", formatCacheHitRate(80_000.0 / 110_000.0, Locale.US))
        assertEquals("0%", formatCacheHitRate(0.0, Locale.US))
    }

    @Test
    fun tokenAndAxisFormattersFollowCompactThresholds() {
        assertEquals("0", formatTokenCount(0.0, Locale.US))
        assertEquals("9,999", formatTokenCount(9_999.0, Locale.US))
        assertEquals("10K", formatTokenCount(10_000.0, Locale.US))
        assertEquals("12.5K", formatTokenCount(12_500.0, Locale.US))
        assertEquals("1.2M", formatTokenCount(1_200_000.0, Locale.US))

        assertEquals("0", formatAxisTokenCount(0.0, Locale.US))
        assertEquals("500", formatAxisTokenCount(500.0, Locale.US))
        assertEquals("1K", formatAxisTokenCount(1_000.0, Locale.US))
        assertEquals("2.5K", formatAxisTokenCount(2_500.0, Locale.US))
    }

    @Test
    fun niceYAxisComputesCleanTicksCoveringMaxValue() {
        assertEquals(NiceYAxis(0.0, listOf(0.0)), computeNiceYAxis(0.0))

        val tiny = computeNiceYAxis(2.0)
        assertEquals(listOf(0.0, 1.0, 2.0, 3.0), tiny.ticks)
        assertEquals(3.0, tiny.max, 0.001)

        // Small counts stay on whole-integer steps instead of 2.5 (which would round to 0, 3, 5,
        // 8).
        val small = computeNiceYAxis(7.0)
        assertEquals(listOf(0.0, 5.0, 10.0, 15.0), small.ticks)
        assertEquals(15.0, small.max, 0.001)

        val medium = computeNiceYAxis(12_400.0)
        assertEquals(listOf(0.0, 5_000.0, 10_000.0, 15_000.0), medium.ticks)
        assertEquals(15_000.0, medium.max, 0.001)

        for (sample in
            listOf(1.0, 3.0, 6.0, 7.0, 8.0, 9.0, 15.0, 24.0, 70.0, 700.0, 12_400.0, 1_200_000.0)) {
            val axis = computeNiceYAxis(sample)
            assertEquals(4, axis.ticks.size)
            assertTrue("Expected max >= $sample, got ${axis.max}", axis.max >= sample)
            assertEquals(0.0, axis.ticks.first(), 0.001)
            assertEquals(axis.max, axis.ticks.last(), 0.001)
            val step = axis.ticks[1] - axis.ticks[0]
            assertEquals("Expected integer step for $sample", kotlin.math.floor(step), step, 0.0)
            for (i in 1 until axis.ticks.size) {
                assertEquals(step, axis.ticks[i] - axis.ticks[i - 1], 0.0)
            }
        }
    }

    @Test
    fun bucketBreakdownShowsTopFourModelsAndAggregatesOverflow() {
        val bucket =
            UsageSubscriptionTokensBucketsItem(
                bucketStart = "2026-12-13T09:00:00.000Z",
                bucketKey = "b0",
                label = "09:00",
                totalTokens = 2100.0,
                requests = 10.0,
                byModel =
                    listOf(
                        bucketModel("m-zero", 0.0),
                        bucketModel("m-5", 150.0),
                        bucketModel("m-1", 800.0),
                        bucketModel("m-6", 50.0),
                        bucketModel("m-3", 400.0),
                        bucketModel("m-2", 500.0),
                        bucketModel("m-4", 200.0),
                    ),
            )
        val models =
            listOf(
                modelSummary("m-1", "Model One", 800.0),
                modelSummary("m-2", "Model Two", 500.0),
                modelSummary("m-3", "Model Three", 400.0),
                modelSummary("m-4", "Model Four", 200.0),
                modelSummary("m-5", "Model Five", 150.0),
                modelSummary("m-6", "Model Six", 50.0),
                modelSummary("m-zero", "Model Zero", 0.0),
            )
        val series = buildModelSeries(models, dark = false)
        val breakdown = buildBucketBreakdown(bucket, series)

        assertEquals(listOf("m-1", "m-2", "m-3", "m-4"), breakdown.visible.map { it.modelKey })
        assertEquals("Model One", breakdown.visible[0].label)
        assertEquals("Model Three", breakdown.visible[2].label)
        assertEquals(ModelUsageSeriesPalette.light[0], breakdown.visible[0].color)
        assertEquals(2, breakdown.overflowCount)
        assertEquals(200.0, breakdown.overflowTokens, 0.001)
    }

    @Test
    fun bucketCacheHitRateAggregatesAcrossModels() {
        val bucket =
            UsageSubscriptionTokensBucketsItem(
                bucketStart = "2026-12-13T09:00:00.000Z",
                bucketKey = "b0",
                label = "09:00",
                totalTokens = 1000.0,
                requests = 2.0,
                byModel =
                    listOf(
                        UsageSubscriptionTokensBucketsItemByModelItem(
                            modelKey = "a",
                            totalTokens = 600.0,
                            inputTokens = 100.0,
                            outputTokens = 100.0,
                            cacheReadTokens = 300.0,
                            cacheWriteTokens = 100.0,
                            requests = 1.0,
                        ),
                        UsageSubscriptionTokensBucketsItemByModelItem(
                            modelKey = "b",
                            totalTokens = 400.0,
                            inputTokens = 200.0,
                            outputTokens = 100.0,
                            cacheReadTokens = 100.0,
                            cacheWriteTokens = 0.0,
                            requests = 1.0,
                        ),
                    ),
            )
        // totalInput = (100+300+100) + (200+100+0) = 800; cacheRead = 400 -> 50%
        assertEquals(0.5, bucket.cacheHitRate()!!, 0.0001)
    }

    @Test
    fun xAxisLabelLayoutNeverOverlapsUnderEdgeClampingInLtrOrRtl() {
        val widths = List(6) { 70f }
        for (rtl in listOf(false, true)) {
            val placed =
                layoutXAxisLabels(
                    labelWidthsPx = widths,
                    plotLeftPx = 20f,
                    plotRightPx = 260f,
                    minGapPx = 8f,
                    rtl = rtl,
                )
            assertTrue("Expected at least two labels (rtl=$rtl)", placed.size >= 2)
            val ordered = placed.sortedBy { it.leftPx }
            for (i in 0 until ordered.lastIndex) {
                val leftEnd = ordered[i].leftPx + widths[ordered[i].index]
                val nextStart = ordered[i + 1].leftPx
                assertTrue(
                    "Labels overlapped in rtl=$rtl: $leftEnd + 8 > $nextStart",
                    leftEnd + 8f <= nextStart,
                )
            }
        }
    }

    @Test
    fun allSeriesColorsMeetNonTextContrastAcrossEveryThemePalette() {
        for (palette in UserPreferencesColorTheme.entries) {
            for (dark in listOf(false, true)) {
                val scheme = resolvePalette(palette, dark)
                val series =
                    if (dark) ModelUsageSeriesPalette.dark else ModelUsageSeriesPalette.light
                assertEquals(12, series.size)
                for ((index, color) in series.withIndex()) {
                    val onCard = contrastRatio(color, scheme.surfaceContainerLow)
                    val onStrip = contrastRatio(color, scheme.surfaceContainer)
                    assertTrue(
                        "Series $index on $palette (dark=$dark) surfaceContainerLow contrast $onCard < 3.0",
                        onCard >= 3.0,
                    )
                    assertTrue(
                        "Series $index on $palette (dark=$dark) surfaceContainer contrast $onStrip < 3.0",
                        onStrip >= 3.0,
                    )
                }
            }
        }
    }

    private fun modelSummary(key: String, label: String, total: Double) =
        UsageSubscriptionTokensModelsItem(
            modelKey = key,
            label = label,
            totalTokens = total,
            inputTokens = total,
            outputTokens = 0.0,
            cacheReadTokens = 0.0,
            cacheWriteTokens = 0.0,
            requests = if (total > 0.0) 1.0 else 0.0,
        )

    private fun bucketModel(key: String, total: Double) =
        UsageSubscriptionTokensBucketsItemByModelItem(
            modelKey = key,
            totalTokens = total,
            inputTokens = total,
            outputTokens = 0.0,
            cacheReadTokens = 0.0,
            cacheWriteTokens = 0.0,
            requests = if (total > 0.0) 1.0 else 0.0,
        )

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val l1 = foreground.luminance().toDouble()
        val l2 = background.luminance().toDouble()
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }
}

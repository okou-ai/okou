package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.designsystem.catalog.DesignSystemCatalogActivity
import ai.okou.android.settings.*
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun scrub() =
        runNativeCase("usage-failure.png", "usage.xml") {
            val scenario = ActivityScenario.launch(DesignSystemCatalogActivity::class.java)
            onCleanup { scenario.close() }
            val data = fixture()
            val service =
                object : ModelUsageService {
                    override suspend fun subscriptionTokenUsage(
                        range: ModelUsageRange,
                        timezone: String,
                    ) = data
                }
            scenario.onActivity { activity ->
                val model =
                    ModelUsageSettings(
                        activity.lifecycleScope,
                        service,
                        { true },
                        { throw it },
                        { error("disabled") },
                    )
                activity.setContent {
                    OkouTheme(dark = false) {
                        Surface(Modifier.fillMaxSize()) {
                            Column(
                                Modifier.safeDrawingPadding()
                                    .verticalScroll(rememberScrollState())
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                ModelUsagePage("Example", model, "UTC")
                            }
                        }
                    }
                }
            }
            val nav = CaptureNavigation(instrumentation)
            val chart = nav.await(app.pkgSelector().descStartsWith("Today: ")).visibleBounds
            val left = chart.left + chart.width() / 16
            val right = chart.right - chart.width() / 40
            fun drag(forward: Boolean) {
                val start = if (forward) left else right
                val end = if (forward) right else left
                check(device.swipe(start, chart.centerY(), end, chart.centerY(), 100))
                val hour = if (forward) "23:00" else "00:00"
                nav.await(app.pkgSelector().descContains(". $hour: "))
                nav.await(app.pkgText(hour))
            }
            ScreenCapture.recordVideo("scrub.mp4") { drag(true) }
            ScreenCapture.takeScreenshot("selected.png")
            drag(false)
            val frames = mutableListOf<Long>()
            var missed = 0
            var dropped = 0
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, skipped ->
                val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                frames += duration
                if (duration > metrics.getMetric(FrameMetrics.DEADLINE)) missed++
                dropped += skipped
            }
            scenario.onActivity {
                it.window.addOnFrameMetricsAvailableListener(
                    listener,
                    Handler(Looper.getMainLooper()),
                )
            }
            try {
                repeat(6) { drag(it % 2 == 0) }
            } finally {
                scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener) }
            }
            instrumentation.waitForIdleSync()
            check(frames.isNotEmpty())
            Log.i("ModelUsageTiming", "frames=${frames.size} missed=$missed dropped=$dropped")
            frames.chunked(100).forEach {
                Log.i("ModelUsageTiming", "framesNs=" + it.joinToString(","))
            }
            nav.await(app.pkgDesc("Close")).click()
            check(device.waitGone(app.pkgDesc("Close")))
        }

    private fun fixture(): ModelUsageSnapshot {
        val buckets =
            List(24) { hour ->
                val label = String.format(Locale.US, "%02d:00", hour)
                val count =
                    when (hour % 6) {
                        1 -> 0
                        2 -> 6
                        else -> 4
                    }
                val entries =
                    List(count) { i ->
                        val tokens = 12_500.0 + (hour + i) * 1_000
                        ModelUsageBucketModel(
                            "m$i",
                            tokens,
                            2_000.0,
                            tokens - 11_000,
                            8_000.0,
                            1_000.0,
                            1.0,
                        )
                    }
                ModelUsageBucket(
                    "2026-12-13T$label:00Z",
                    label,
                    label,
                    entries.sumOf { it.totalTokens },
                    count.toDouble(),
                    entries,
                )
            }
        val models =
            buckets
                .flatMap { it.byModel }
                .groupBy { it.modelKey }
                .map { (key, items) ->
                    ModelUsageModelSummary(
                        key,
                        "Model $key",
                        items.sumOf { it.totalTokens },
                        items.sumOf { it.inputTokens },
                        items.sumOf { it.outputTokens },
                        items.sumOf { it.cacheReadTokens },
                        items.sumOf { it.cacheWriteTokens },
                        items.sumOf { it.requests },
                    )
                }
                .sortedByDescending { it.totalTokens }
        val totals =
            ModelUsageTotals(
                models.sumOf { it.totalTokens },
                models.sumOf { it.inputTokens },
                models.sumOf { it.outputTokens },
                models.sumOf { it.cacheReadTokens },
                models.sumOf { it.cacheWriteTokens },
                models.sumOf { it.requests },
            )
        return ModelUsageSnapshot(
            ModelUsagePeriod("2026-12-13T00:00:00Z", "2026-12-13T23:59:59Z"),
            ModelUsageGranularity.HOUR,
            "UTC",
            totals,
            models,
            buckets,
        )
    }
}

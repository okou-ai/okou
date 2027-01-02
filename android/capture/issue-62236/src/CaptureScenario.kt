package ai.okou.android.capture

import ai.okou.android.OkouTheme
import ai.okou.android.ScreenCapture
import ai.okou.android.chat.*
import ai.okou.android.runNativeCase
import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.os.Trace
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private class Trial(
        val blocks: List<MarkdownBlock>,
        val useWindow: Boolean,
        val cache: MarkdownTableWidthCache,
        val state: LazyListState,
    ) {
        var draws = 0
        lateinit var ahead: MarkdownScrollAhead
        lateinit var fling: FlingBehavior
    }

    private var current by mutableStateOf<Trial?>(null)

    private fun table(start: Int, count: Int) = buildString {
        append("| Key | Area | Count | Cost |\n| --- | --- | ---: | ---: |\n")
        for (i in start + 1 until start + count) append("| Item $i | North | $i | $i.50 |\n")
    }

    private fun mark(name: String) {
        Trace.beginSection(name)
        Trace.endSection()
    }

    private val probe =
        MarkdownHighlightSlots(
            applyModifier = { modifier, _, padding ->
                if (padding == null) modifier
                else
                    modifier.layout { measurable, constraints ->
                        Trace.beginSection("benchTextMeasure")
                        val cell = measurable.measure(constraints)
                        Trace.endSection()
                        layout(cell.width, cell.height) { cell.placeRelative(0, 0) }
                    }
            },
        )

    @Composable
    private fun Reply(trial: Trial) {
        BoxWithConstraints(Modifier.width(320.dp).height(320.dp)) {
            val height = constraints.maxHeight
            val ahead = remember(height) { MarkdownScrollAhead(height) }
            trial.ahead = ahead
            trial.fling = ScrollableDefaults.flingBehavior()
            val position = trial.state
            val request: () -> MarkdownDemand = {
                MarkdownDemand.Viewport(
                    height,
                    position.firstVisibleItemScrollOffset,
                    !position.isScrollInProgress,
                )
            }
            CompositionLocalProvider(
                LocalMarkdownScrollAhead provides ahead,
                LocalMarkdownTableWidthCache provides trial.cache,
                LocalMarkdownTextMeasurer provides rememberTextMeasurer(),
            ) {
                LazyColumn(
                    Modifier.fillMaxSize().nestedScroll(ahead).drawWithContent {
                        drawContent()
                        mark("benchDraw/" + position.firstVisibleItemScrollOffset)
                        trial.draws++
                    },
                    reverseLayout = true,
                    state = position,
                ) {
                    item {
                        MarkdownBlocks(
                            trial.blocks,
                            MaterialTheme.typography.bodyLarge,
                            "fixture",
                            highlights = probe,
                            measureFromEnd = if (trial.useWindow) request else null,
                        )
                    }
                }
            }
        }
    }

    private suspend fun frames(n: Int) {
        repeat(n) { withFrameNanos {} }
    }

    private suspend fun runCase(
        name: String,
        shape: String,
        blocks: List<MarkdownBlock>,
        window: Boolean,
    ) {
        val cache = MarkdownTableWidthCache()
        suspend fun phase(label: String, action: suspend () -> Unit) {
            frames(2)
            val tag = "case/$name/$shape/$label"
            Trace.beginAsyncSection(tag, 1)
            action()
            frames(6)
            val trial = checkNotNull(current)
            check(trial.draws > 0)
            Trace.endAsyncSection(tag, 1)
            Log.i(
                "TableBench",
                "$tag offset=${trial.state.firstVisibleItemScrollOffset} draws=${trial.draws} h=${trial.state.layoutInfo.viewportSize.height}",
            )
        }
        suspend fun mount(label: String, offset: Int = 0): Trial {
            val trial = Trial(blocks, window, cache, LazyListState(0, offset))
            phase(label) { current = trial }
            return trial
        }
        val start = mount("open")
        val page = start.state.layoutInfo.viewportSize.height
        phase("drag") {
            start.state.scroll {
                repeat(10) {
                    withFrameNanos { scrollBy(page * .065f) }
                }
            }
        }
        val second = mount("reopen")
        phase("fling") {
            second.state.scroll {
                val scrollScope = this
                val delegate =
                    object : ScrollScope {
                        override fun scrollBy(pixels: Float): Float {
                            val movement = Offset(0f, pixels)
                            second.ahead.onPreScroll(movement, NestedScrollSource.SideEffect)
                            val used = scrollScope.scrollBy(pixels)
                            val delta = Offset(0f, used)
                            second.ahead.onPostScroll(
                                delta,
                                movement - delta,
                                NestedScrollSource.SideEffect,
                            )
                            return used
                        }
                    }
                with(second.fling) { delegate.performFling(page * 6f) }
            }
        }
        val middle = mount("restore", if (shape == "small") page / 6 else page * 6)
        phase("steps") {
            repeat(3) {
                withFrameNanos { middle.state.dispatchRawDelta(page * .78f) }
            }
        }
    }

    private fun startTrace(shell: UiAutomation, pkg: String) {
        val config =
            """
            buffers { size_kb: 65536 fill_policy: RING_BUFFER }
            data_sources { config { name: "linux.ftrace" ftrace_config {
                atrace_apps: "$pkg"
                atrace_categories: "view"
                atrace_categories: "gfx"
                atrace_categories: "dalvik"
                ftrace_events: "sched/sched_switch"
            } } }
            data_sources { config { name: "android.surfaceflinger.frametimeline" } }
            write_into_file: true
            file_write_period_ms: 1000
            duration_ms: 180000
        """
                .trimIndent()
        val pipes =
            shell.executeShellCommandRw(
                "perfetto --txt -c - --detach=table62236 -o /data/misc/perfetto-traces/rows.pftrace",
            )
        ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).use { it.write(config.toByteArray()) }
        val result =
            ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use {
                it.readText()
            }
        Log.i("TableBench", "trace start $result")
    }

    private fun finishTrace(shell: UiAutomation) {
        val stopped = shell.executeShellCommand("perfetto --attach=table62236 --stop")
        val result =
            ParcelFileDescriptor.AutoCloseInputStream(stopped).bufferedReader().use {
                it.readText()
            }
        Log.i("TableBench", "trace stop $result")
        val trace = shell.executeShellCommand("cat /data/misc/perfetto-traces/rows.pftrace")
        ParcelFileDescriptor.AutoCloseInputStream(trace).use { input ->
            TestStorage().openOutputFile("rows.pftrace").use { output ->
                Log.i("TableBench", "trace size " + input.copyTo(output))
            }
        }
    }

    @Test
    fun capture() =
        runNativeCase("table-failure") {
            val small = markdownBlocks(table(0, 12))
            val large = markdownBlocks(table(0, 120))
            val split = markdownBlocks((0..9).joinToString("\n") { table(it * 12, 12) })
            check(split.size == 10)
            val activity = autoClose(ActivityScenario.launch(ComponentActivity::class.java))
            activity.onActivity { host ->
                host.setContent {
                    OkouTheme(dark = false) {
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.padding(16.dp)) {
                                current?.let { trial -> key(trial) { Reply(trial) } }
                            }
                        }
                    }
                }
            }
            val shell = instrumentation.uiAutomation
            fun series(passes: String, prefix: String) {
                runBlocking(AndroidUiDispatcher.Main) {
                    frames(20)
                    passes.forEachIndexed { pass, arm ->
                        val name = "$prefix$pass$arm"
                        runCase(name, "small", small, false)
                        runCase(name, "large", large, arm == 'B')
                        runCase(name, "split", split, true)
                    }
                }
            }
            series("AB", "warm")
            startTrace(shell, instrumentation.targetContext.packageName)
            try {
                series("ABBABAAB", "pass")
            } finally {
                finishTrace(shell)
            }
            val cache = MarkdownTableWidthCache()
            fun show(offset: Int) =
                runBlocking(AndroidUiDispatcher.Main) {
                    val trial = Trial(large, true, cache, LazyListState(0, offset))
                    current = trial
                    frames(8)
                    check(trial.draws > 0)
                    trial
                }
            val first = show(0)
            check(device.wait(Until.hasObject(By.text("Item 119")), 5000))
            ScreenCapture.takeScreenshot("open.png")
            val page = first.state.layoutInfo.viewportSize.height
            runBlocking(AndroidUiDispatcher.Main) {
                val movement = Offset(0f, page * 3f)
                first.state.scroll {
                    first.ahead.onPreScroll(movement, NestedScrollSource.UserInput)
                    val used = Offset(0f, scrollBy(movement.y))
                    first.ahead.onPostScroll(used, movement - used, NestedScrollSource.UserInput)
                }
                frames(10)
                Log.i("TableBench", "large drag " + first.state.firstVisibleItemScrollOffset)
                check(first.state.firstVisibleItemScrollOffset == page * 3)
            }
            val middle = show(page * 6)
            check(middle.state.firstVisibleItemScrollOffset == page * 6)
            ScreenCapture.takeScreenshot("restore.png")
            runBlocking(AndroidUiDispatcher.Main) {
                middle.state.scrollToItem(0, page * 30)
                frames(10)
                Log.i("TableBench", "immediate jump " + middle.state.firstVisibleItemScrollOffset)
                middle.state.requestScrollToItem(0, page * 30)
                frames(10)
                Log.i("TableBench", "saved jump " + middle.state.firstVisibleItemScrollOffset)
            }
            check(device.wait(Until.hasObject(By.text("Key")), 5000))
            check(!middle.state.canScrollForward)
            ScreenCapture.takeScreenshot("start.png")
            val steps = show(0)
            runBlocking(AndroidUiDispatcher.Main) {
                repeat(24) {
                    withFrameNanos { steps.state.dispatchRawDelta(page * .78f) }
                    frames(2)
                }
                Log.i("TableBench", "step to start " + steps.state.firstVisibleItemScrollOffset)
                check(!steps.state.canScrollForward)
                check(
                    steps.state.firstVisibleItemScrollOffset ==
                        middle.state.firstVisibleItemScrollOffset,
                )
            }
            check(device.wait(Until.hasObject(By.text("Key")), 5000))
        }
}

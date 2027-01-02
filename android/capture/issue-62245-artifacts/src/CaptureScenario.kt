package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.artifacts.*
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import android.view.Choreographer
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun catalog() = runNativeCase("failure.png", "hierarchy.xml") {
        val activity = launchMain()
        val nav = CaptureNavigation(instrumentation)
        val clock = SystemClock::elapsedRealtimeNanos
        val position = LazyListState()
        val published = AtomicReference<Pair<ArtifactItem, String?>>()
        val accepted = CountDownLatch(1)
        var state by mutableStateOf(ArtifactCatalogState())
        var composing by mutableStateOf(false)
        var tick by mutableIntStateOf(0)
        var label = "boot"
        var ready = CountDownLatch(1)
        var drawn = -1
        val data = ArrayList<String>()
        activity.onActivity { a ->
            a.setContent {
                OkouTheme {
                    val stamp = tick
                    val windowView = a.window.decorView
                    Surface(
                        modifier = Modifier.fillMaxSize().drawWithContent {
                            drawContent()
                            if (stamp != drawn) {
                                val now = clock()
                                drawn = stamp
                                val waiter = ready
                                val info = position.layoutInfo
                                val index = position.firstVisibleItemIndex
                                val offset = position.firstVisibleItemScrollOffset
                                val key = info.visibleItemsInfo.firstOrNull { it.key.toString().startsWith("file-") }?.key
                                val cpu = Debug.threadCpuTimeNanos()
                                val alloc = Debug.getRuntimeStat("art.gc.bytes-allocated")
                                data.add("draw $label $now $cpu $alloc $index $offset $key ${info.totalItemsCount}")
                                windowView.viewTreeObserver.registerFrameCommitCallback { waiter.countDown() }
                            }
                        }
                    ) {
                        Column(Modifier.systemBarsPadding()) {
                            Text(if (composing) "Search   ca…  $stamp" else "Artifacts   $stamp",
                                Modifier.padding(16.dp))
                            ArtifactCatalogBody(
                                model = null,
                                state = state,
                                refreshSnackbar = remember { SnackbarHostState() },
                                query = ArtifactQuery(),
                                hasPendingInput = composing,
                                onFilter = {},
                                onClearQuery = {},
                                position = position,
                                selectedId = null,
                                returnFocus = remember { DirectoryReturnFocus() },
                                fallbackFocus = remember { FocusRequester() },
                                filterFocus = remember { FocusRequester() },
                                onSelect = { item, visit ->
                                    data.add("action $label ${clock()} ${item.id} ${visit?.initialLink}")
                                    published.set(item to visit?.initialLink)
                                    accepted.countDown()
                                },
                            )
                        }
                    }
                }
            }
        }
        check(ready.await(10, TimeUnit.SECONDS)) { "No catalog commit" }

        val config = """
            buffers { size_kb: 32768 fill_policy: RING_BUFFER }
            data_sources { config { name: "android.surfaceflinger.frametimeline" } }
            data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
            data_sources { config { name: "linux.ftrace" ftrace_config {
              ftrace_events: "sched/sched_switch"
              ftrace_events: "sched/sched_waking"
              atrace_apps: "${app.packageName}"
              atrace_categories: "gfx"
              atrace_categories: "view"
            } } }
            duration_ms: 45000
        """.trimIndent()
        val (out, input) = instrumentation.uiAutomation.executeShellCommandRw("perfetto --txt -c - -o -")
        val tracing = thread {
            ParcelFileDescriptor.AutoCloseInputStream(out).use { source ->
                TestStorage().openOutputFile("catalog.perfetto-trace").use { source.copyTo(it) }
            }
        }
        ParcelFileDescriptor.AutoCloseOutputStream(input).use { it.write(config.toByteArray()) }

        fun step(name: String, change: () -> Unit) {
            val latch = CountDownLatch(1)
            instrumentation.runOnMainSync {
                label = name
                ready = latch
                Trace.beginSection("Catalog $name")
                val alloc = Debug.getRuntimeStat("art.gc.bytes-allocated")
                val cpu = Debug.threadCpuTimeNanos()
                data.add("start $name ${clock()} $cpu $alloc")
                change()
                tick++
                Trace.endSection()
            }
            check(latch.await(8, TimeUnit.SECONDS)) { "Missing draw $name" }
        }

        fun pages(day: String, run: Int) {
            val prefix = "$day-$run"
            val base = 1798804800000L
            val items = List(2040) { n ->
                val time = base - (if (day == "single") 1000L else 21600000L) * n
                ArtifactItem("file-$n", "Catalog item $n", ArtifactKind.File, time)
            }
            fun page(name: String, rows: List<ArtifactItem>, held: Boolean = false) {
                val snapshot = ArtifactCatalogState(
                    catalog = ConfirmedArtifactCatalog(ArtifactPage(rows, "owned:${rows.size}"), clock()),
                )
                step("$prefix-$name") {
                    composing = held
                    state = snapshot
                }
            }
            fun scroll(size: String) {
                val latch = CountDownLatch(1)
                instrumentation.runOnMainSync {
                    var frame = 0
                    Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
                        override fun doFrame(time: Long) {
                            position.dispatchRawDelta(36f)
                            val index = position.firstVisibleItemIndex
                            val offset = position.firstVisibleItemScrollOffset
                            data.add("move $prefix-$size ${clock()} $index $offset $time")
                            if (++frame < 18) Choreographer.getInstance().postFrameCallback(this) else latch.countDown()
                        }
                    })
                }
                check(latch.await(8, TimeUnit.SECONDS))
                step("$prefix-$size-home") { position.requestScrollToItem(0) }
            }
            fun edit(n: Int, label: String, count: Int) =
                items.take(count).toMutableList().apply { this[n] = this[n].copy(title = label) }

            step("$prefix-reset") {
                position.requestScrollToItem(0)
                composing = false
                state = ArtifactCatalogState()
            }
            page("first", items.take(40))
            page("append80", items.take(80))
            page("append120", items.take(120))
            page("refresh120", edit(0, "Updated", 120))
            step("$prefix-ime120") { composing = true }
            page("held120", edit(0, "Revised", 120), true)
            step("$prefix-commit120") { composing = false }
            scroll("small")
            page("deep", items.take(1920))
            for (n in 1960..2040 step 40) page("append$n", items.take(n))
            page("refresh2040", edit(0, "Updated", 2040))
            step("$prefix-ime2040") { composing = true }
            page("held2040", edit(0, "Revised", 2040), true)
            page("withdraw2040", items.drop(1), true)
            step("$prefix-commit2040") { composing = false }
            scroll("large")
        }
        try {
            pages("single", 0)
            for (run in 1..4) {
                if (run % 2 == 1) {
                    pages("many", run)
                    pages("single", run)
                } else {
                    pages("single", run)
                    pages("many", run)
                }
            }
            val target = nav.await(app.pkgText("Catalog item 1"))
            ScreenCapture.takeScreenshot("catalog.png")
            val bounds = target.visibleBounds
            data.add("tap catalog ${clock()}")
            check(device.click(bounds.centerX(), bounds.centerY()))
            check(accepted.await(4, TimeUnit.SECONDS))
            check(published.get().first.id == "file-1" && published.get().second == "file-1")
        } finally {
            TestStorage().openOutputFile("events.txt").bufferedWriter().use { w ->
                data.forEach { w.appendLine(it) }
            }
            Log.i("CatalogCapture", "${data.size} events")
            tracing.join(52000)
        }
    }
}

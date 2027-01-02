package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.chat.*
import ai.okou.android.state.ChatSearchState
import android.graphics.Rect
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private lateinit var host: MainActivity
    private val search = ChatSearchState()
    private val focus = WorkspaceSearchInputFocus()
    private var rows by mutableStateOf(ChatListUiState())
    private val view
        get() = host.window.decorView

    private val events = StringBuilder()
    @Volatile private var connection: InputConnection? = null
    private var opened: String? = null

    private fun mark(name: String) {
        val now = SystemClock.elapsedRealtimeNanos()
        val cpu = Debug.threadCpuTimeNanos()
        events.appendLine("$name $now $cpu")
    }

    private fun tap(target: Rect) {
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event =
                MotionEvent.obtain(
                    now,
                    now,
                    action,
                    target.exactCenterX(),
                    target.exactCenterY(),
                    0,
                )
            host.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    private fun NativeCaseScope.measure(
        id: String,
        query: String,
        key: String,
        count: Int,
        click: Rect? = null,
        action: () -> Unit,
    ) {
        val done = CountDownLatch(1)
        instrumentation.onMain {
            opened = null
            var hasText = false
            var ready = false
            val startAlloc = Debug.getRuntimeStat("art.gc.bytes-allocated")!!.toLong()
            view.viewTreeObserver.addOnPreDrawListener(
                object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (!hasText && search.input.text.toString() == query) {
                            hasText = true
                            mark("$id:text")
                        }
                        val info = search.position.layoutInfo
                        if (
                            !ready &&
                                hasText &&
                                search.keyword == query &&
                                info.totalItemsCount == count &&
                                info.visibleItemsInfo.any { it.key == key }
                        ) {
                            ready = true
                            mark("$id:result")
                            view.viewTreeObserver.removeOnPreDrawListener(this)
                            view.postOnAnimation {
                                if (click != null) {
                                    mark("$id:tap")
                                    tap(click)
                                }
                                mark("$id:end")
                                val bytes =
                                    Debug.getRuntimeStat("art.gc.bytes-allocated")!!.toLong() -
                                        startAlloc
                                events.appendLine("$id:alloc $bytes 0")
                                view.postOnAnimation { done.countDown() }
                            }
                        }
                        return true
                    }
                },
            )
            mark("$id:start")
            action()
        }
        check(done.await(10, TimeUnit.SECONDS)) {
            "Timeout $id " +
                instrumentation.onMain {
                    listOf(
                        search.input.text,
                        search.keyword,
                        search.type,
                        search.position.layoutInfo.totalItemsCount,
                        search.position.layoutInfo.visibleItemsInfo.map { it.key },
                    )
                }
        }
        if (click != null) check(opened == key) { "Opened $opened for $id instead of $key" }
    }

    private fun NativeCaseScope.trace(run: () -> Unit) {
        val (out, input) = instrumentation.uiAutomation.executeShellCommandRw("sh")
        val name = "/data/misc/perfetto-traces/okou-title-${SystemClock.uptimeMillis()}.trace"
        ParcelFileDescriptor.AutoCloseInputStream(out).use { stream ->
            val ctrl = ParcelFileDescriptor.AutoCloseOutputStream(input)
            val script =
                """
                cat <<'CFG' | perfetto --txt -c - -o $name >&2 &
                buffers { size_kb: 65536 fill_policy: RING_BUFFER }
                duration_ms: 120000
                data_sources { config { name: "android.surfaceflinger.frametimeline" } }
                data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
                data_sources { config { name: "linux.ftrace" ftrace_config {
                 ftrace_events: "sched/sched_switch"
                 ftrace_events: "sched/sched_waking"
                 atrace_categories: "gfx"
                 atrace_categories: "view"
                 atrace_apps: "${app.packageName}"
                } } }
                CFG
                pid=${'$'}!
                trap 'kill -INT "${'$'}pid"; wait "${'$'}pid"; cat $name; rm -f $name' EXIT
            """
                    .trimIndent() + "\n"
            ctrl.write(script.toByteArray())
            try {
                check(device.waitCondition { Trace.isEnabled() }) { "Perfetto did not start" }
                run()
            } finally {
                ctrl.close()
                TestStorage().openOutputFile("titles.perfetto-trace").use { stream.copyTo(it) }
                TestStorage().openOutputFile("events.txt").use {
                    it.write(events.toString().toByteArray())
                }
            }
        }
    }

    @Test
    fun measureTitles() =
        runNativeCase("failure.png", "failure.xml") {
            preserveAppState()
            val scenario = launchMainAndTrackReadyJobs()
            val ime = PlatformTextInputInterceptor { request, _ ->
                connection = request.createInputConnection(EditorInfo())
                try {
                    awaitCancellation()
                } finally {
                    connection = null
                }
            }
            val allRows =
                List(10000) { i ->
                    val label =
                        when (i) {
                            9 -> "Alphx report"
                            10 -> "Alpha report"
                            11 -> "Omega report"
                            else -> "Workspace 项目 weekly report $i — design review and notes"
                        }
                    testConfirmedChat("row-$i", label)
                }
            fun data(size: Int) =
                ChatListUiState(confirmedAt = 1L, threadsByRecency = allRows.take(size))
            scenario.onActivity { activity ->
                host = activity
                rows = data(48)
                activity.setContent {
                    OkouTheme(dark = false) {
                        InterceptPlatformTextInput(ime) {
                            Surface(Modifier.fillMaxSize().systemBarsPadding()) {
                                WorkspaceSearchScreen(
                                    state = rows,
                                    search = search,
                                    searchInputFocus = focus,
                                    focusOnEntry = true,
                                    onOpen = {
                                        opened = it.id
                                        mark("open-${it.id}")
                                    },
                                )
                            }
                        }
                    }
                }
            }
            check(device.waitCondition { connection != null })
            text("Recent chats")
            val all = text("All").visibleBounds
            val chats = text("Chats").visibleBounds
            measure("warm", "alpha", "row-10", 2) { search.restoreQuery("alpha") }
            val hit = text("Alpha report").visibleBounds
            check(!hit.isEmpty)
            trace {
                for (n in listOf(48, 300, 10000)) {
                    val list = data(n)
                    instrumentation.onMain { rows = list }
                    for (i in 0..5) {
                        val id = "$n-$i"
                        val last = n == 10000 && i == 5
                        instrumentation.onMain { focus.requester.requestFocus() }
                        check(device.waitCondition { connection != null })
                        measure("$id-prefix", "alph", "row-9", 3) { search.restoreQuery("alph") }
                        measure("$id-hit", "alpha", "row-10", 2, hit) {
                            checkNotNull(connection).commitText("a", 1)
                        }
                        measure("$id-miss", "alphaz", "search_empty", 1) {
                            checkNotNull(connection).commitText("z", 1)
                        }
                        if (last) {
                            text("No results")
                            ScreenCapture.takeScreenshot("empty.png")
                        }
                        measure("$id-rapid", "omega", "row-11", 2, hit) {
                            search.restoreQuery("rep")
                            view.postOnAnimation {
                                search.restoreQuery("alpha")
                                view.postOnAnimation {
                                    mark("$id-rapid:last")
                                    search.restoreQuery("omega")
                                }
                            }
                        }
                        measure("$id-wide", "report", "row-0", 3) { search.restoreQuery("report") }
                        if (last) {
                            desc("View all Chats")
                            ScreenCapture.takeScreenshot("all.png")
                        }
                        measure("$id-chats", "report", "row-0", n + 1) { tap(chats) }
                        if (last) {
                            text(allRows[2].title!!)
                            ScreenCapture.takeScreenshot("chats.png")
                        }
                        measure("$id-all", "report", "row-0", 3) { tap(all) }
                        measure("$id-clear", "", "row-0", 9) { search.clearQuery() }
                    }
                }
                text("Recent chats")
                ScreenCapture.takeScreenshot("recent.png")
                Log.i("TitleSearch", "Completed title scenarios")
            }
        }
}

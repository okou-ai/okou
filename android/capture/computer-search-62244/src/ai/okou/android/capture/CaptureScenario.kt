package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.remotedevices.*
import ai.okou.android.state.ComputersDirectoryScope
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.Trace
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private class Page(
        val state: RemoteDeviceDirectoryUiState,
        val query: String,
        val scope: ComputersDirectoryScope,
        val expected: String,
        val visit: Int,
        val baseline: Boolean,
    )

    private class Step(val name: String, val page: Page) {
        val done = CountDownLatch(1)
        var cpu = 0L
        var bytes = 0L
        var drawn = false
        var result: String? = null
    }

    private var content by mutableStateOf<Page?>(null)
    private var prepare by mutableStateOf<Step?>(null)
    private var running by mutableStateOf<Step?>(null)
    private var origin = 0f
    private var visit = 0
    private val log = StringBuilder()

    private fun marker(name: String) {
        Trace.beginSection("pc:$name")
        Trace.endSection()
    }

    private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0L

    @Composable
    private fun Catalog(activity: ComponentActivity) {
        val pending = prepare
        val step = running
        val page = content
        val view = activity.window.decorView
        val position = key(page?.visit) { rememberLazyListState() }
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().systemBarsPadding().drawWithContent {
                    drawContent()
                    if (pending != null && pending === prepare) {
                        marker("pre:" + pending.name)
                        view.postOnAnimation {
                            if (pending === prepare) {
                                pending.bytes = allocated()
                                pending.cpu = Debug.threadCpuTimeNanos()
                                marker("start:" + pending.name)
                                if (page != null && page.visit == pending.page.visit &&
                                    (page.scope != pending.page.scope || page.query != pending.page.query)
                                ) {
                                    position.requestScrollToItem(0)
                                }
                                captureBaseline = pending.page.baseline
                                content = pending.page
                                prepare = null
                                running = pending
                            }
                        }
                    }
                    if (step != null && step === running && !step.drawn) {
                        val first = position.layoutInfo.visibleItemsInfo.firstOrNull {
                            it.key.toString().startsWith("computer:")
                        }
                        if (first != null) {
                            step.drawn = true
                            marker("draw:" + step.name)
                            val cpu = Debug.threadCpuTimeNanos() - step.cpu
                            val allocatedBytes = allocated() - step.bytes
                            val y = origin + first.offset + first.size * 0.45f
                            val x = view.width / 2f
                            log.appendLine("${step.name},$cpu,$allocatedBytes,${first.key == computerRowKey(step.page.expected)}")
                            view.postOnAnimation {
                                if (step.page.state.devices != null) {
                                    marker("touch:" + step.name)
                                    val time = SystemClock.uptimeMillis()
                                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                                        val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, x, y, 0)
                                        activity.dispatchTouchEvent(event)
                                        event.recycle()
                                    }
                                } else {
                                    step.result = "saved"
                                }
                                view.postOnAnimation {
                                    view.postOnAnimation { step.done.countDown() }
                                }
                            }
                        }
                    }
                },
            ) {
                Text("Computers  ·  " + page?.query.orEmpty(), Modifier.padding(12.dp))
                if (page != null) {
                    key(page.visit) {
                        ComputersCatalogBody(
                            model = null,
                            state = page.state,
                            scope = page.scope,
                            query = page.query,
                            hasPendingInput = false,
                            currentUserId = null,
                            isWorkspaceAdmin = false,
                            activeChats = emptyList(),
                            runningIndicator = {},
                            position = position,
                            announcements = remember { PaneReadAnnouncements() },
                            selectedId = null,
                            returnFocus = remember { DirectoryReturnFocus() },
                            fallbackFocus = remember { FocusRequester() },
                            filterFocus = remember { FocusRequester() },
                            rowStillPresent = { true },
                            workspaceReady = true,
                            onClearQuery = {},
                            onScope = {},
                            onSelectDevice = { id ->
                                running?.let {
                                    it.result = id
                                    marker("accept:" + it.name)
                                }
                            },
                            onOpenChat = {},
                            onManageLimit = null,
                            modifier = Modifier.weight(1f).onGloballyPositioned {
                                origin = it.positionInWindow().y
                            },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun compare() = runNativeCase("catalog-error.png", "catalog-error.xml") {
        val scenario = autoClose(ActivityScenario.launch(ComponentActivity::class.java))
        scenario.onActivity { activity ->
            activity.setContent { OkouTheme(dark = false) { Catalog(activity) } }
        }
        val data = listOf(12, 1000).associateWith { size ->
            val devices = (1..size).map {
                RemoteDeviceItem(
                    id = it.toString(),
                    displayName = "Lab $it",
                    connections = listOf(RemoteDeviceConnectionInfo("c$it", "Unit #$it.", null)),
                    sharedWithMe = it % 3 == 0,
                )
            }.sortedBy { it.displayName }
            val saved = devices.filterNot { it.sharedWithMe }.map {
                SavedComputer(it.id, it.displayName)
            }.shuffled(Random(62244))
            RemoteDeviceDirectoryUiState(devices = devices, savedComputers = saved)
        }
        try {
            captureTrace(1) {
                for (round in 0..10) {
                    for ((size, live) in if (round % 2 == 0) data.entries.toList() else data.entries.reversed()) {
                        for (baseline in if (round % 2 == 0) listOf(true, false) else listOf(false, true)) {
                        val sample = 2 * round + if (baseline) 0 else 1
                        fun run(
                            action: String,
                            query: String = "",
                            filter: ComputersDirectoryScope = ComputersDirectoryScope.All,
                            state: RemoteDeviceDirectoryUiState = live,
                            expected: String = "1",
                            reopen: Boolean = false,
                        ) {
                            if (reopen) visit++
                            val page = Page(state, query, filter, expected, visit, baseline)
                            val step = Step("$size-$sample-$action", page)
                            instrumentation.runOnMainSync { prepare = step }
                            check(step.done.await(15, TimeUnit.SECONDS)) { "Missing draw " + step.name }
                            val want = if (state.devices == null) "saved" else expected
                            check(step.result == want) { "Wrong or missing action " + step.name }
                        }
                        run("open", reopen = true)
                        run("type1", "l")
                        run("type2", "LA")
                        run("type3", "lab 1")
                        run("mine", "lab", ComputersDirectoryScope.Mine)
                        run("shared", "lab", ComputersDirectoryScope.SharedWithMe, expected = "3")
                        run("all", "lab")
                        run("recent", "lab", state = live.copy(recentAccess = mapOf("8" to 1)), expected = "8")
                        run("selective", " #7. ", expected = "7", reopen = true)
                        run("saved", state = live.copy(devices = null, directoryRefreshing = true), reopen = true)
                        run("live")
                        }
                    }
                }
            }
            ScreenCapture.takeScreenshot("computers.png")
        } finally {
            TestStorage().openOutputFile("catalog.csv").use { it.write(log.toString().toByteArray()) }
        }
    }

    private fun NativeCaseScope.captureTrace(round: Int, block: () -> Unit) {
        val file = "/data/misc/perfetto-traces/computers-${UUID.randomUUID()}.perfetto-trace"
        val automation = instrumentation.uiAutomation
        val (out, input) =
            automation.executeShellCommandRw("perfetto --background-wait --txt -c - -o $file")
        val pid =
            ParcelFileDescriptor.AutoCloseInputStream(out).bufferedReader().use { result ->
                ParcelFileDescriptor.AutoCloseOutputStream(input).use { control ->
                    control.write(
                        """
                    buffers { size_kb: 32768 fill_policy: RING_BUFFER }
                    duration_ms: 450000
                    write_into_file: true
                    file_write_period_ms: 2500
                    data_sources { config { name: "android.surfaceflinger.frametimeline" } }
                    data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
                    data_sources { config { name: "linux.ftrace" ftrace_config {
                      atrace_apps: "${app.packageName}"
                      ftrace_events: "sched/sched_switch"
                      atrace_categories: "view"
                      atrace_categories: "gfx"
                    } } }
                    """
                            .trimIndent()
                            .toByteArray(),
                    )
                }
                result.readText().trim().toInt()
            }
        try {
            check(device.waitCondition { Trace.isEnabled() }) { "Trace did not start" }
            block()
        } finally {
            device.executeShellCommand("kill -TERM $pid")
            check(
                device.waitCondition {
                    pid.toString() !in
                        device.executeShellCommand("pidof perfetto").trim().split(" ")
                },
            )
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("cat $file"))
                .use { result ->
                    TestStorage().openOutputFile("computers-$round.perfetto-trace").use {
                        check(result.copyTo(it) > 0)
                    }
                }
        }
    }
}

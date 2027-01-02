package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.settings.*
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.Trace
import android.view.MotionEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.*
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private fun data(size: Int) =
        LabFeatureSwitchCatalog(
            (size - 1 downTo 0).map { n ->
                LabFeatureSwitch(
                    "sample_" + n.toString().padStart(3, '0'),
                    false,
                    "team" + (n % 5),
                    (if (n % 3 == 0) "Local" else "Remote") +
                        " preview of an updated workspace setting when opening a conversation.",
                    FeatureSwitchRolloutStage.entries[n % 4],
                )
            },
        )

    @Test
    fun measure() =
        runNativeCase("error.png", "hierarchy.xml") {
            preserveAppState()
            val scenario = ActivityScenario.launch(ComponentActivity::class.java)
            onCleanup { scenario.close() }
            val nav = CaptureNavigation(instrumentation)
            var page by mutableStateOf("idle")
            var state by mutableStateOf(FeatureSwitchState())
            val catalogs = listOf(51, 300).associateWith(::data)
            val toggle: (String, Boolean) -> Unit = { key, enabled ->
                Trace.beginSection("accept-toggle")
                state = state.copy(pending = FeatureSwitchChange.Toggle(key, enabled))
                Trace.endSection()
            }
            var current = true
            scenario.onActivity { host ->
                val callback = checkNotNull(host.window.callback)
                host.window.callback =
                    object : Window.Callback by callback {
                        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                            Trace.beginSection("touch:" + event.actionMasked)
                            return try {
                                callback.dispatchTouchEvent(event)
                            } finally {
                                Trace.endSection()
                            }
                        }
                    }
                host.window.decorView.viewTreeObserver.addOnDrawListener {
                    Trace.beginSection("offset:" + SwitchProbe.position())
                    Trace.endSection()
                }
                host.setContent {
                    OkouTheme {
                        val route = page
                        val density = LocalDensity.current
                        val narrow = route.startsWith("narrow")
                        val width = if (narrow) Modifier.width(320.dp) else Modifier.fillMaxWidth()
                        CompositionLocalProvider(
                            LocalDensity provides
                                if (narrow) Density(density.density, 2f) else density,
                        ) {
                            key(route) {
                                Box(
                                    width
                                        .fillMaxHeight()
                                        .background(
                                            ai.okou.android.designsystem.foundations.LocalOkouColors
                                                .current
                                                .groupedBackground,
                                        )
                                        .systemBarsPadding()
                                        .drawWithContent {
                                            drawContent()
                                            if (!route.startsWith("catalog"))
                                                SwitchProbe.mark(route)
                                        },
                                ) {
                                    if (route.startsWith("catalog")) {
                                        if (current) {
                                            FeatureSwitchContent(state, true, toggle = toggle)
                                        } else {
                                            val scroll = rememberScrollState()
                                            SwitchProbe.position = { scroll.value.toString() }
                                            SettingsPage(scroll) { height ->
                                                EagerFeatureSwitchContent(
                                                    state,
                                                    true,
                                                    height,
                                                    toggle = toggle,
                                                )
                                            }
                                        }
                                    } else if (route != "idle") {
                                        SettingsPage(rememberScrollState()) {
                                            if (route == "narrow-loading")
                                                DeveloperOptionsPlaceholder(true)
                                            else
                                                DeveloperOptionsPage(
                                                    remember { SnackbarHostState() },
                                                    featureSwitches = {
                                                        SettingsGroup {
                                                            SettingsRow(
                                                                "Feature switches",
                                                                leading = null,
                                                                onClick = {},
                                                            )
                                                        }
                                                    },
                                                )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            fun operation(name: String, result: String, action: () -> Unit) {
                Trace.beginSection("test:$name")
                try {
                    val bytes =
                        checkNotNull(Debug.getRuntimeStat("art.gc.bytes-allocated")).toLong()
                    val gc = checkNotNull(Debug.getRuntimeStat("art.gc.gc-time")).toLong()
                    instrumentation.runOnMainSync {
                        SwitchProbe.drawn = ""
                        Trace.beginSection("event:$name")
                        try {
                            action()
                        } finally {
                            Trace.endSection()
                        }
                    }
                    check(device.waitCondition(25000) { SwitchProbe.drawn == result }) {
                        "$name failed: expected $result got ${SwitchProbe.drawn}"
                    }
                    val allocated =
                        checkNotNull(Debug.getRuntimeStat("art.gc.bytes-allocated")).toLong() -
                            bytes
                    val pauses = checkNotNull(Debug.getRuntimeStat("art.gc.gc-time")).toLong() - gc
                    Trace.beginSection("alloc:$allocated/$pauses")
                    Trace.endSection()
                    instrumentation.waitForIdleSync()
                } finally {
                    Trace.endSection()
                }
            }
            fun ready(route: String) = operation(route, route) { page = route }
            check(device.waitCondition { SwitchProbe.drawn == "idle" })
            captureTrace(0) {
                ready("developer-first")
                nav.await(app.pkgText("Feature switches"))
                ScreenCapture.takeScreenshot("developer.png")
                ready("idle")
                ready("developer-repeat")
                ready("narrow-loading")
                ScreenCapture.takeScreenshot("loading.png")
                ready("narrow-ready")
                nav.await(app.pkgText("Feature switches"))
                ScreenCapture.takeScreenshot("wrapped.png")
                ready("idle")
            }
            val orders = listOf(false, true, true, false, false, true, true, false)
            for ((index, variant) in orders.withIndex()) captureTrace(index + 1) {
                val round = index / 2 + 1
                instrumentation.runOnMainSync { current = variant }
                for (size in if (round == 2) listOf(300, 51) else listOf(51, 300)) {
                    val catalog = catalogs.getValue(size)
                    val original = FeatureSwitchState(SettingsRead(catalog))
                    val all = "/any/false"
                    val name = "$round-$size"
                    Trace.beginSection(if (current) "variant:lazy" else "variant:eager")
                    Trace.endSection()
                    instrumentation.runOnMainSync {
                        page = "catalog-load-$name"
                        state = FeatureSwitchState()
                    }
                    nav.await(editText()) { !it.isEnabled }
                    operation("delivery-$name", all) { state = original }
                    nav.await(editText(true))
                    if (current && round == 1 && size == 51) ScreenCapture.takeScreenshot("all.png")
                    operation("search-$name", "local/any/false") {
                        SwitchProbe.input.setTextAndPlaceCursorAtEnd("local")
                    }
                    operation("filter-$name", "local/team0/false") { SwitchProbe.choose("team0") }
                    operation("unfilter-$name", "local/any/false") { SwitchProbe.choose(null) }
                    operation("clear-$name", all) {
                        SwitchProbe.input.setTextAndPlaceCursorAtEnd("")
                    }
                    val chip = nav.await(app.pkgSelector().textContains("Maintainer")).visibleBounds
                    val first =
                        nav.await(app.pkgSelector().checkable(true).enabled(true)) {
                            it.visibleBounds.top > chip.bottom
                        }
                    Trace.beginSection("test:pending-$name")
                    try {
                        first.click()
                        check(device.waitCondition { SwitchProbe.drawn == "/any/true" })
                    } finally {
                        Trace.endSection()
                    }
                    operation("pending-search-$name", "local/any/true") {
                        SwitchProbe.input.setTextAndPlaceCursorAtEnd("local")
                    }
                    nav.await(editText(true))
                    if (current && round == 1 && size == 51)
                        ScreenCapture.takeScreenshot("saving.png")
                    operation("rollback-$name", "local/any/false") { state = original }
                    ready("idle")
                    operation("repeat-$name", all) { page = "catalog-repeat-$name" }
                    val list =
                        nav.await(app.pkgSelector().scrollable(true).hasDescendant(editText()))
                    Trace.beginSection("test:scroll-$name")
                    try {
                        list.scroll(Direction.DOWN, 0.8f)
                        device
                            .waitForStableInActiveWindow(stableTimeoutMs = 600)
                            .screenshot
                            ?.recycle()
                    } finally {
                        Trace.endSection()
                    }
                    if (current && round == 1 && size == 51)
                        ScreenCapture.takeScreenshot("scroll.png")
                    ready("idle")
                }
            }
        }

    private fun NativeCaseScope.captureTrace(round: Int, block: () -> Unit) {
        val file = "/data/misc/perfetto-traces/switches-${UUID.randomUUID()}.perfetto-trace"
        val automation = instrumentation.uiAutomation
        val (out, input) =
            automation.executeShellCommandRw("perfetto --background-wait --txt -c - -o $file")
        val pid =
            ParcelFileDescriptor.AutoCloseInputStream(out).bufferedReader().use { result ->
                ParcelFileDescriptor.AutoCloseOutputStream(input).use { control ->
                    control.write(
                        """
                    buffers { size_kb: 32768 fill_policy: RING_BUFFER }
                    duration_ms: 180000
                    write_into_file: true
                    file_write_period_ms: 2500
                    data_sources { config { name: "android.surfaceflinger.frametimeline" } }
                    data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
                    data_sources { config { name: "linux.ftrace" ftrace_config {
                      atrace_apps: "${app.packageName}"
                      ftrace_events: "sched/sched_switch"
                      atrace_categories: "input"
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
                    TestStorage().openOutputFile("switches-$round.perfetto-trace").use {
                        check(result.copyTo(it) > 0)
                    }
                }
            device.executeShellCommand("rm -f $file")
        }
    }
}

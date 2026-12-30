package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import android.os.Handler
import android.os.HandlerThread
import android.view.*
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.allViews
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.*
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun settings() =
        runNativeCase("settings-failure.png", "settings-tree.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val fixture = autoClose(ChatListApiFixture())
            replace(app::chatService, fixture.service)
            auth.state.value = testAuthenticationState()
            val activity = launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            val entry = app.pkgDesc(R.string.settings).enabled(true)
            val back = app.pkgDesc(UiR.string.okou_back).enabled(true)
            val balance = app.getString(SettingsR.string.settings_credit_balance)
            val rows = app.pkgSelector().scrollable(true)
            val appearance =
                app.pkgSelector()
                    .clickable(true)
                    .enabled(true)
                    .hasDescendant(app.pkgText(SettingsR.string.appearance))
            fun settle() {
                device.waitForStableInActiveWindow(stableTimeoutMs = 1800).screenshot?.recycle()
            }
            fun open() {
                nav.await(entry).click()
                nav.await(app.pkgText(balance))
                settle()
                nav.await(back)
            }
            fun leave(toolbar: Boolean) {
                if (toolbar) nav.await(back).click() else device.pressBackKey()
                device.awaitChatList(app)
                settle()
                nav.await(entry)
            }
            nav.await(app.pkgText("Personal chat"))
            settle()
            ScreenCapture.takeScreenshot("list.png")

            // Android tracing writes directly into managed test storage for this emulator only.
            val (output, input) = instrumentation.uiAutomation.executeShellCommandRw("sh")
            val control = android.os.ParcelFileDescriptor.AutoCloseOutputStream(input)
            val traceCopy =
                kotlin.concurrent.thread(name = "SettingsCapture") {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(output).use { data ->
                        androidx.test.services.storage
                            .TestStorage()
                            .openOutputFile("settings.perfetto-trace")
                            .use { data.copyTo(it) }
                    }
                }
            onCleanup {
                control.close()
                traceCopy.join(12000)
            }
            val script =
                """
                printf '%s' '
                buffers { size_kb: 49152 fill_policy: RING_BUFFER }
                duration_ms: 120000
                data_sources {
                    config {
                        name: "linux.ftrace"
                        ftrace_config {
                            atrace_categories: "gfx"
                            atrace_categories: "view"
                            atrace_categories: "input"
                            atrace_apps: "${app.packageName}"
                        }
                    }
                }
                data_sources { config { name: "android.surfaceflinger.frametimeline" } }
                data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
                ' | perfetto --txt -c - -o - &
                tracer=$!
                trap 'kill -INT "${'$'}tracer"; wait "${'$'}tracer"' EXIT
                """
                    .trimIndent() + "\n"
            control.write(script.toByteArray())
            control.flush()
            val running =
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice): Boolean = android.os.Trace.isEnabled()
                }
            check(device.wait(running, 10000) == true) { "Perfetto did not enable app tracing" }
            fun marker(label: String) {
                android.os.Trace.beginSection("SettingsPerf/$label")
                android.os.Trace.endSection()
            }
            val records = ConcurrentLinkedQueue<String>()
            val thread = HandlerThread("FrameMetrics").apply { start() }
            onCleanup { thread.quitSafely() }
            val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
                fun metric(id: Int) = metrics.getMetric(id)
                records.add(
                    "frame ${metric(FrameMetrics.VSYNC_TIMESTAMP)} ${metric(FrameMetrics.LAYOUT_MEASURE_DURATION)} ${metric(FrameMetrics.DRAW_DURATION)} ${metric(FrameMetrics.TOTAL_DURATION)} $dropped",
                )
            }
            var sample = "idle"
            var ready = false
            var anchor: SemanticsNode? = null
            fun mark(name: String) = instrumentation.runOnMainSync {
                sample = name
                marker("start/$sample")
                ready = false
                anchor = null
                records.add("start ${System.nanoTime()} $sample")
            }
            fun findAnchor(node: SemanticsNode): SemanticsNode? {
                if (sample.startsWith("open")) {
                    if (
                        node.config.getOrNull(SemanticsProperties.Text)?.any {
                            it.text == balance
                        } == true
                    )
                        return node
                } else if (
                    node.config.getOrNull(SemanticsProperties.TestTag) == "workspace_settings"
                )
                    return node
                return node.children.firstNotNullOfOrNull(::findAnchor)
            }
            activity.onActivity { owner ->
                val window = owner.window
                val decor = window.decorView
                val original = checkNotNull(window.callback)
                val root = decor.allViews.filterIsInstance<ViewRootForTest>().first()
                val observer = ViewTreeObserver.OnPreDrawListener {
                    if (sample.startsWith("open") || sample.startsWith("back")) {
                        if (anchor == null)
                            anchor = findAnchor(root.semanticsOwner.unmergedRootSemanticsNode)
                        anchor?.let {
                            val x = it.positionInRoot.x
                            if (!ready) {
                                val parents = generateSequence(it) { node -> node.parent }.toList()
                                if (
                                    parents.none { node ->
                                        SemanticsProperties.HideFromAccessibility in node.config
                                    } &&
                                        parents.any { node ->
                                            SemanticsActions.OnClick in node.config &&
                                                SemanticsProperties.Disabled !in node.config
                                        }
                                ) {
                                    marker("ready/$sample")
                                    ready = true
                                }
                            }
                            marker("x/$sample/$x")
                            records.add("draw ${System.nanoTime()} $sample $x")
                        }
                    }
                    true
                }
                window.callback =
                    object : Window.Callback by original {
                        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                            if (event.actionMasked == MotionEvent.ACTION_UP)
                                records.add("up ${System.nanoTime()} $sample").also {
                                    marker("up/$sample")
                                }
                            return original.dispatchTouchEvent(event)
                        }

                        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                            if (event.action == KeyEvent.ACTION_UP)
                                records.add("up ${System.nanoTime()} $sample").also {
                                    marker("up/$sample")
                                }
                            return original.dispatchKeyEvent(event)
                        }
                    }
                decor.viewTreeObserver.addOnPreDrawListener(observer)
                window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
                onCleanup {
                    instrumentation.runOnMainSync {
                        window.removeOnFrameMetricsAvailableListener(listener)
                        decor.viewTreeObserver.removeOnPreDrawListener(observer)
                        window.callback = original
                    }
                }
            }
            try {
                repeat(5) { i ->
                    mark("open$i")
                    open()
                    mark(if (i % 2 == 0) "backToolbar$i" else "backSystem$i")
                    leave(i % 2 == 0)
                }
                mark("open5")
                open()
                ScreenCapture.takeScreenshot("overview.png")
                mark("scroll")
                nav.await(rows).scroll(Direction.DOWN, 0.58f, 900)
                val preference = nav.reveal(rows, appearance, requireFullAction = true)
                mark("tap")
                preference.click()
                nav.await(
                    app.pkgSelector()
                        .checkable(true)
                        .hasDescendant(app.pkgText(SettingsR.string.appearance_system)),
                )
                settle()
                mark("done")
                control.close()
                traceCopy.join(12000)
                check(!traceCopy.isAlive)
                ScreenCapture.takeScreenshot("preferences.png")
                device.pressBackKey()
                settle()
                nav.await(back)
                ScreenCapture.recordVideo("settings.mp4") {
                    leave(false)
                    nav.await(entry).click()
                    nav.await(appearance)
                    settle()
                    nav.await(back)
                }
            } finally {
                androidx.test.services.storage
                    .TestStorage()
                    .openOutputFile("settings-frames.txt")
                    .bufferedWriter()
                    .use { out -> records.forEach { out.appendLine(it) } }
            }
        }
}

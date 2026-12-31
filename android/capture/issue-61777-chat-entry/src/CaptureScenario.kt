package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.*
import androidx.compose.ui.layout.positionInRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

private const val TAG = "ChatEntryProbe"

private fun View.awaitFrame(condition: () -> Boolean) {
    val ready = CountDownLatch(1)
    val checkFrame =
        object : Runnable {
            override fun run() {
                if (condition()) ready.countDown() else postOnAnimation(this)
            }
        }
    postOnAnimation(checkFrame)
    try {
        check(ready.await(10, TimeUnit.SECONDS)) { "Pane did not reach its destination" }
    } finally {
        removeCallbacks(checkFrame)
    }
}

private fun currentX() = ChatEntryProbe.page?.takeIf { it.isAttached }?.positionInRoot()?.x?.toInt()

private class Feedback(val window: Window, val rect: Rect, val handler: Handler) {
    private val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
    private var initial = 0
    var change = 0L
    private var attempts = 0

    fun prime() {
        val done = CountDownLatch(1)
        PixelCopy.request(
            window,
            Rect(rect),
            bitmap,
            { result ->
                if (result == PixelCopy.SUCCESS) initial = bitmap.getPixel(8, 8)
                done.countDown()
            },
            handler,
        )
        check(done.await(3, TimeUnit.SECONDS))
    }

    fun sample() {
        PixelCopy.request(
            window,
            Rect(rect),
            bitmap,
            { result ->
                val pixel = bitmap.getPixel(8, 8)
                if (
                    result == PixelCopy.SUCCESS &&
                        kotlin.math.abs((pixel and 255) - (initial and 255)) >= 3
                ) {
                    change = System.nanoTime()
                    Log.i(TAG, "pixel $change $initial $pixel")
                } else if (++attempts < 60) handler.postDelayed({ sample() }, 6)
            },
            handler,
        )
    }
}

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun forward() {
        repeat(4) { group -> measureGroup(group) }
    }

    private fun measureGroup(group: Int) =
        runNativeCase("entry-failed.png", "entry-hierarchy.xml") {
            preserveAppState()
            val auth = preserveAuth()
            val fixture = autoClose(ChatListApiFixture())
            val rows =
                (1..32).map {
                    ChatReplayFixture.event(
                        it,
                        "created",
                        thread = ChatReplayFixture.uuid(100 + it),
                        title = "Reading notes $it",
                        at = "2026-11-12T00:00:${ChatReplayFixture.pad2(it)}.000Z",
                    )
                } + chatEventWire(seq = 33)
            fixture.events = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                    ChatReplayFixture.eventsJson(*rows.toTypedArray()).toJsonResponse()
                else ChatReplayFixture.eventsJson().toJsonResponse()
            }
            fixture.indicators = { """{"threads":{},"unreadAt":{}}""".toJsonResponse() }
            fixture.historyCatchUp = { """{"events":{},"notFoundThreads":[]}""".toJsonResponse() }
            fixture.historyThreadIds =
                (1..32).map { ChatReplayFixture.uuid(100 + it) }.toSet() + CHAT_PERSONAL
            replace(app::chatService, fixture.service)
            auth.state.value = testAuthenticationState(user = "forward-fixture-$group")
            val scenario = launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            fun row(title: String = "Personal chat") =
                nav.await(
                    app.pkgSelector().clickable(true).hasDescendant(app.pkgText(title)),
                ) {
                    it.isEnabled &&
                        it.visibleBounds.height() >=
                            (48 * app.resources.displayMetrics.density).toInt()
                }
            fun back() = nav.await(app.pkgDesc(UiR.string.okou_back)) { it.isEnabled }
            lateinit var window: Window
            scenario.onActivity { window = it.window }
            val view = window.decorView
            fun loaded() {
                nav.await(app.pkgText("Native history reply"))
                view.awaitFrame { currentX() == 0 }
            }
            fun returned() {
                view.awaitFrame { currentX() == null }
                row()
            }
            row()
            fun warmUp() {
                row().click()
                loaded()
                back().click()
                returned()
            }
            if (group == 0) {
                ScreenCapture.recordVideo("open.mp4") { warmUp() }
                ScreenCapture.takeScreenshot("inbox.png")
            } else warmUp()
            val frames = HandlerThread("frame-log")
            frames.start()
            onCleanup { frames.quitSafely() }
            val handler = Handler(frames.looper)
            val metrics = Window.OnFrameMetricsAvailableListener { _, m, missed ->
                val t = m.getMetric(FrameMetrics.VSYNC_TIMESTAMP)
                val anim = m.getMetric(FrameMetrics.ANIMATION_DURATION)
                val layout = m.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
                val draw = m.getMetric(FrameMetrics.DRAW_DURATION)
                val total = m.getMetric(FrameMetrics.TOTAL_DURATION)
                Log.i(TAG, "frame $t $anim $layout $draw $total $missed")
            }
            val original = checkNotNull(window.callback)
            val samples = mutableListOf<String>()
            var opening = false
            var feedback: Feedback? = null
            val inputs =
                object : Window.Callback by original {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        if (event.actionMasked == MotionEvent.ACTION_DOWN && opening) {
                            Log.i(TAG, "down ${System.nanoTime()}")
                            feedback?.sample()
                        }
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            Log.i(TAG, "touch ${System.nanoTime()}")
                            if (opening) {
                                opening = false
                                ChatEntryProbe.rows = 0
                                ChatEntryProbe.rowCpu = 0L
                                ChatEntryProbe.viewport = 0
                                ChatEntryProbe.detail = 0L
                                ChatEntryProbe.detailCpu = 0L
                                ChatEntryProbe.accepted = 0L
                                val choreographer = Choreographer.getInstance()
                                choreographer.postFrameCallback { first ->
                                    samples +=
                                        "first $first ${System.nanoTime()} ${android.os.Debug.threadCpuTimeNanos()}"
                                    choreographer.postFrameCallback { second ->
                                        samples +=
                                            "second $second ${System.nanoTime()} ${android.os.Debug.threadCpuTimeNanos()}"
                                    }
                                }
                            }
                        }
                        return original.dispatchTouchEvent(event)
                    }
                }
            val observer = ViewTreeObserver.OnDrawListener {
                val time = System.nanoTime()
                val x = currentX() ?: -1
                val reply = ChatEntryProbe.reply?.takeIf { it.isAttached }
                samples +=
                    "draw $time $x ${ChatEntryProbe.rows} ${ChatEntryProbe.rowCpu} ${ChatEntryProbe.viewport} ${reply?.positionInRoot()?.x?.toInt() ?: -1} ${reply?.positionInRoot()?.y?.toInt() ?: -1} ${android.os.Debug.threadCpuTimeNanos()} ${ChatEntryProbe.detail} ${ChatEntryProbe.detailCpu}"
            }
            instrumentation.runOnMainSync {
                window.addOnFrameMetricsAvailableListener(metrics, handler)
                window.callback = inputs
                view.viewTreeObserver.addOnDrawListener(observer)
            }
            onCleanup {
                instrumentation.runOnMainSync {
                    window.callback = original
                    window.removeOnFrameMetricsAvailableListener(metrics)
                    view.viewTreeObserver.removeOnDrawListener(observer)
                }
            }
            val history = fixture.historyRows
            repeat(22) { slot ->
                val index = 22 * group + slot
                val baseline = (slot % 2 == 0) == (group == 0 || group == 3)
                instrumentation.runOnMainSync { ChatEntryProbe.baseline = baseline }
                repeat(2) { view.awaitFrame { true } }
                val cold = slot < 18 && slot % 3 == 0
                val title = if (slot < 18) "Reading notes ${32 - slot/3}" else "Personal chat"
                val start = row(title)
                val center = start.visibleCenter
                val gate = CountDownLatch(1)
                fixture.historyRows = { request ->
                    Log.i(TAG, "history $index ${System.nanoTime()}")
                    check(gate.await(10, TimeUnit.SECONDS))
                    history(request)
                }
                val pixels =
                    if (slot >= 18)
                        Feedback(
                                window,
                                Rect(center.x - 8, center.y - 8, center.x + 8, center.y + 8),
                                handler,
                            )
                            .also { it.prime() }
                    else null
                instrumentation.runOnMainSync {
                    samples.clear()
                    opening = true
                    feedback = pixels
                }
                Log.i(TAG, "open $index $cold ${System.nanoTime()} $baseline")
                try {
                    start.click()
                    view.awaitFrame { currentX() == 0 }
                    Log.i(TAG, "rest $index ${System.nanoTime()}")
                } finally {
                    gate.countDown()
                }
                view.awaitFrame {
                    val reply = ChatEntryProbe.reply
                    currentX() == 0 &&
                        reply != null &&
                        reply.isAttached &&
                        reply.positionInRoot().y in 0f..view.height.toFloat()
                }
                val copy = instrumentation.onMain {
                    Log.i(
                        TAG,
                        "prepare $index ${ChatEntryProbe.seek} ${ChatEntryProbe.first} ${ChatEntryProbe.second} ${ChatEntryProbe.accepted}",
                    )
                    samples.toList()
                }
                Log.i(TAG, "action $index ${System.nanoTime()}")
                check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                returned()
                check(row(title).visibleCenter == center)
                Log.i(TAG, "end $index ${System.nanoTime()}")
                copy.forEach { Log.i(TAG, "sample $index $it") }
            }
            row().click()
            view.awaitFrame { (currentX() ?: 0) > 0 }
            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            returned()
        }
}

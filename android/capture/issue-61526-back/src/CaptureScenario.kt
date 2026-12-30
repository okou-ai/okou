package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.*
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

private const val TAG = "ListReturnProbe"

private fun root(view: View): RootForTest? {
    if (view is RootForTest) return view
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) root(view.getChildAt(i))?.let {
            return it
        }
    }
    return null
}

private fun conversation(node: SemanticsNode): SemanticsNode? {
    if (node.config.getOrNull(SemanticsProperties.TestTag) == "conversation") return node
    for (child in node.children) conversation(child)?.let {
        return it
    }
    return null
}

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

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun backToInbox() =
        runNativeCase("back-failed.png", "back-hierarchy.xml") {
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
            replace(app::chatService, fixture.service)
            auth.state.value = testAuthenticationState(user = "return-fixture")
            val scenario = launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            fun row() =
                nav.await(
                    app.pkgSelector().clickable(true).hasDescendant(app.pkgText("Personal chat")),
                ) {
                    it.isEnabled &&
                        it.visibleBounds.height() >=
                            (48 * app.resources.displayMetrics.density).toInt()
                }
            fun back() = nav.await(app.pkgDesc(UiR.string.okou_back)) { it.isEnabled }
            lateinit var window: Window
            scenario.onActivity { window = it.window }
            val view = window.decorView
            fun loaded(): SemanticsNode {
                nav.await(app.pkgText("Native history reply"))
                val target = instrumentation.onMain {
                    checkNotNull(
                        conversation(
                            checkNotNull(root(view)).semanticsOwner.unmergedRootSemanticsNode,
                        ),
                    )
                }
                view.awaitFrame { target.layoutInfo.isPlaced && target.positionInRoot.x == 0f }
                return target
            }
            row()
            ScreenCapture.recordVideo("back.mp4") {
                row().click()
                val target = loaded()
                back().click()
                view.awaitFrame { !target.layoutInfo.isAttached }
                row()
            }
            ScreenCapture.takeScreenshot("returned.png")

            val origin = row().visibleCenter
            val frames = HandlerThread("ui-frame-log")
            frames.start()
            onCleanup { frames.quitSafely() }
            val metrics = Window.OnFrameMetricsAvailableListener { _, m, missed ->
                val t = m.getMetric(FrameMetrics.VSYNC_TIMESTAMP)
                val anim = m.getMetric(FrameMetrics.ANIMATION_DURATION)
                val layout = m.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
                val draw = m.getMetric(FrameMetrics.DRAW_DURATION)
                val total = m.getMetric(FrameMetrics.TOTAL_DURATION)
                Log.i(TAG, "frame $t $anim $layout $draw $total $missed")
            }
            val original = checkNotNull(window.callback)
            val inputs =
                object : Window.Callback by original {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        if (event.actionMasked == MotionEvent.ACTION_UP)
                            Log.i(TAG, "touch ${System.nanoTime()}")
                        return original.dispatchTouchEvent(event)
                    }

                    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                        if (
                            event.keyCode == KeyEvent.KEYCODE_BACK &&
                                event.action == KeyEvent.ACTION_UP
                        )
                            Log.i(TAG, "key ${System.nanoTime()}")
                        return original.dispatchKeyEvent(event)
                    }
                }
            instrumentation.runOnMainSync {
                window.addOnFrameMetricsAvailableListener(metrics, Handler(frames.looper))
                window.callback = inputs
            }
            onCleanup {
                instrumentation.runOnMainSync {
                    window.callback = original
                    window.removeOnFrameMetricsAvailableListener(metrics)
                }
            }

            repeat(16) { index ->
                val system = index % 2 == 1
                val start = row()
                check(start.visibleCenter == origin)
                Log.i(TAG, "open $index ${System.nanoTime()}")
                start.click()
                val target = loaded()
                val button = back()
                val samples = mutableListOf<Pair<Long, Float>>()
                val listener = ViewTreeObserver.OnDrawListener {
                    if (target.layoutInfo.isAttached)
                        samples += System.nanoTime() to target.positionInRoot.x
                }
                instrumentation.runOnMainSync { view.viewTreeObserver.addOnDrawListener(listener) }
                try {
                    Log.i(TAG, "back $index $system ${System.nanoTime()}")
                    if (system) check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                    else button.click()
                    view.awaitFrame { !target.layoutInfo.isAttached }
                    Log.i(TAG, "done $index ${System.nanoTime()}")
                } finally {
                    instrumentation.runOnMainSync {
                        view.viewTreeObserver.removeOnDrawListener(listener)
                    }
                }
                Log.i(
                    TAG,
                    "positions $index " + samples.joinToString(" ") { "${it.first}:${it.second}" },
                )
            }
            row().click()
            val last = loaded()
            back().click()
            view.awaitFrame { !last.layoutInfo.isAttached }
            row()
            repeat(24) { round ->
                view.awaitFrame { true }
                scenario.onActivity { activity ->
                    timeTitles(activity, round, old = round % 2 == 0)
                    timeTitles(activity, round, old = round % 2 != 0)
                }
            }
        }
}

package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.chat.MarkdownBlocks
import ai.okou.android.chat.optionsPreviewBlocks
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.entrybaseline.OkouNavDisplay as Before
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.*
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.*
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

private const val TAG = "EntryMotion"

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
    fun openChat() =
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
            replace(app::chatService, fixture.service)
            auth.state.value = testAuthenticationState(user = "entry-fixture")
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
            ScreenCapture.recordVideo("entry.mp4") {
                row().click()
                val first = loaded()
                back().click()
                view.awaitFrame { !first.layoutInfo.isAttached }
                row().click()
                loaded()
            }
            ScreenCapture.takeScreenshot("settled.png")
            val frames = HandlerThread("ui-frame-log")
            frames.start()
            onCleanup { frames.quitSafely() }
            val metrics = Window.OnFrameMetricsAvailableListener { _, m, missed ->
                val t = m.getMetric(FrameMetrics.VSYNC_TIMESTAMP)
                val anim = m.getMetric(FrameMetrics.ANIMATION_DURATION)
                val layout = m.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
                val draw = m.getMetric(FrameMetrics.DRAW_DURATION)
                val sync = m.getMetric(FrameMetrics.SYNC_DURATION)
                val swap = m.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
                val total = m.getMetric(FrameMetrics.TOTAL_DURATION)
                val deadline = m.getMetric(FrameMetrics.DEADLINE)
                Log.i(TAG, "frame $t $anim $layout $draw $sync $swap $total $deadline $missed")
            }
            var trial by mutableStateOf<Trial?>(null)
            val original = checkNotNull(window.callback)
            val inputs =
                object : Window.Callback by original {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        if (event.actionMasked == MotionEvent.ACTION_UP) trial?.touch()
                        return original.dispatchTouchEvent(event)
                    }
                }
            val listener = ViewTreeObserver.OnDrawListener { trial?.sample(view) }
            scenario.onActivity { activity ->
                window.addOnFrameMetricsAvailableListener(metrics, Handler(frames.looper))
                window.callback = inputs
                view.viewTreeObserver.addOnDrawListener(listener)
                activity.setContent {
                    OkouTheme(false) {
                        trial?.let { key(it) { it.Render() } }
                    }
                }
            }
            onCleanup {
                instrumentation.runOnMainSync {
                    window.callback = original
                    window.removeOnFrameMetricsAvailableListener(metrics)
                    view.viewTreeObserver.removeOnDrawListener(listener)
                }
            }
            fun tap(trial: Trial) {
                val point = instrumentation.onMain {
                    val button = checkNotNull(trial.button)
                    check(button.isAttached)
                    val bounds = button.boundsInWindow()
                    check(bounds.width > 200 && bounds.height > 100)
                    bounds.center
                }
                check(device.click(point.x.toInt(), point.y.toInt()))
            }
            fun measure(index: Int, mode: String, old: Boolean) {
                val current = Trial(index, mode, old)
                instrumentation.runOnMainSync { trial = current }
                view.awaitFrame { current.button?.isAttached == true }
                tap(current)
                check(current.rest.await(8, TimeUnit.SECONDS)) {
                    "No settled destination $mode $old"
                }
                tap(current)
                view.awaitFrame { current.ackDrawn > 0 }
                instrumentation.runOnMainSync { current.report() }
            }
            repeat(2) { measure(-1, "during", it == 0) }
            repeat(10) { round ->
                for ((slot, mode) in
                    listOf("before", "during", "after", "empty", "during").withIndex()) {
                    val index = round * 5 + slot
                    measure(index, mode, round % 2 == 0)
                    measure(index, mode, round % 2 != 0)
                }
            }
        }
}

private val blocks =
    optionsPreviewBlocks(
        "**Reading notes**\n\n" +
            "The walking route starts at the library. Follow the river past the old bridge.\n\n" +
            "| Stop | Time | Distance |\n| --- | --- | --- |\n| Library | 09:00 | 0 km |\n" +
            "| Bridge | 09:20 | 1.2 km |\n| Gardens | 09:45 | 2.5 km |\n\n" +
            "Bring light shoes and water. Return to the library by the riverside path.",
        interactiveLinks = false,
    )

private class Trial(private val round: Int, private val mode: String, private val old: Boolean) {
    private var open by mutableStateOf(false)
    private var ready by mutableStateOf(mode == "before")
    private var requested = false
    private var acknowledged by mutableStateOf(false)
    private var openButton: LayoutCoordinates? = null
    private var nextButton: LayoutCoordinates? = null
    val button: LayoutCoordinates?
        get() = if (open) nextButton else openButton

    private var home: LayoutCoordinates? = null
    private var page: LayoutCoordinates? = null
    private var start = 0L
    private var firstLayout = 0L
    private var rested = 0L
    private var tapUp = 0L
    private var clicked = 0L
    var ackDrawn = 0L
    val rest = CountDownLatch(1)
    private val samples = mutableListOf<String>()
    private var draws = 0

    fun touch() {
        if (open) tapUp = System.nanoTime() else start = System.nanoTime()
    }

    fun sample(view: View) {
        val target = page ?: return
        if (start == 0L || !target.isAttached || ackDrawn != 0L) return
        val time = System.nanoTime()
        val x = target.positionInRoot().x.toInt()
        val atRest = x == 0 && home?.isAttached == false
        samples += "$time:$x:$draws"
        if (
            !requested &&
                ((mode == "during" && x < target.size.width * 0.85f) || (mode == "after" && atRest))
        ) {
            requested = true
            view.post { ready = true }
        }
        if (atRest && rested == 0L) rested = time
        if (atRest && (mode == "empty" || firstLayout != 0L)) rest.countDown()
        if (acknowledged) ackDrawn = time
    }

    fun report() {
        Log.i(
            TAG,
            "run $round $mode $old $start $firstLayout $rested $tapUp $clicked $ackDrawn " +
                samples.joinToString(" "),
        )
    }

    @Composable
    fun Render() {
        val stack = if (open) listOf(0, 1) else listOf(0)
        val content: @Composable (Int) -> Unit = { destination ->
            val detail = destination == 1
            Box(
                Modifier.fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .onPlaced { if (detail) page = it else home = it }
                    .drawBehind { if (detail) draws++ },
            ) {
                if (detail) {
                    if (ready) {
                        LazyColumn(Modifier.fillMaxWidth().padding(20.dp, 52.dp)) {
                            item {
                                MarkdownBlocks(
                                    blocks = blocks,
                                    style = MaterialTheme.typography.bodyMedium,
                                    focusPrefix = "notes",
                                    modifier =
                                        Modifier.onPlaced {
                                            if (firstLayout == 0L) firstLayout = System.nanoTime()
                                        },
                                )
                            }
                        }
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize().padding(20.dp, 52.dp)) {
                        items(32) { Text("Reading notes $it", Modifier.padding(12.dp)) }
                    }
                }
                Box(
                    Modifier.align(Alignment.BottomCenter)
                        .padding(bottom = 56.dp)
                        .fillMaxWidth()
                        .height(56.dp)
                        .onPlaced { if (detail) nextButton = it else openButton = it }
                        .background(MaterialTheme.colorScheme.primaryContainer)
                        .clickable {
                            if (detail) {
                                clicked = System.nanoTime()
                                acknowledged = true
                            } else open = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(if (!detail) "Open" else if (acknowledged) "Done" else "Next")
                }
            }
        }
        if (old) Before(backStack = stack, content = content)
        else OkouNavDisplay(backStack = stack, content = content)
    }
}

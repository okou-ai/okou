package ai.okou.android.capture

import ai.okou.android.OkouTheme
import ai.okou.android.ScreenCapture
import ai.okou.android.chat.*
import ai.okou.android.runNativeCase
import android.os.ParcelFileDescriptor
import android.os.Trace
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

private const val SHORT = "已整理好本周的进度。\n\n**第一步**，打开项目，依次核对任务和状态。\n\n如果需要更多信息，可以在这里继续提问。"
private const val TABLE =
    "本周的项目进度如下。\n\n| 项目 | 状态 | 负责人 |\n| --- | --- | --- |\n| 设计 | 已完成 | Alex |\n| 开发 | 进行中 | Lin |\n| 文档 | 待确认 | Mina |\n| 验收 | 未开始 | Noah |\n\n下次更新会补充验收结果。"
private val links = ConversationLinkActions({ _, _ -> }, null, {})
private val context = ConversationActionContext("fixture", chatFormsEnabled = true)

private class Trial(
    val name: String,
    val row: ConversationMessage,
    val cache: ReplyMarkdownCache,
    val index: Int,
) {
    var placed = false
    val drawn = CompletableDeferred<Unit>()
}

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun compare() =
        runNativeCase("reply-failure") {
            val scenario = autoClose(ActivityScenario.launch(ComponentActivity::class.java))
            val frames = Channel<String>()
            val resume = Channel<Unit>()
            val pkg = instrumentation.targetContext.packageName
            val remote =
                "/data/misc/perfetto-traces/reply-" +
                    java.util.UUID.randomUUID() +
                    ".perfetto-trace"
            val (out, input) = instrumentation.uiAutomation.executeShellCommandRw("sh")
            val control = ParcelFileDescriptor.AutoCloseOutputStream(input)
            val trace = ParcelFileDescriptor.AutoCloseInputStream(out)
            onCleanup {
                control.close()
                trace.use { raw ->
                    TestStorage().openOutputFile("reply.perfetto-trace").use { to ->
                        check(raw.copyTo(to) > 0) { "Missing Perfetto trace" }
                    }
                }
            }
            val command = "perfetto -t 180s -b 96mb -a $pkg -o $remote view gfx"
            control.write(
                ("$command >&2 &\n" +
                        "trap 'kill -INT $! && wait $!; cat $remote; rm -f $remote' EXIT\n")
                    .toByteArray(),
            )
            scenario.onActivity { activity ->
                activity.setContent { Replies(frames, resume) }
            }
            runBlocking {
                withTimeout(150_000L) {
                    repeat(4) {
                        val name = frames.receive()
                        ScreenCapture.takeScreenshot(name)
                        resume.send(Unit)
                    }
                }
            }
        }
}

@Composable
private fun Replies(frames: Channel<String>, resume: Channel<Unit>) {
    OkouTheme(dark = false) {
        var active by remember { mutableStateOf<Trial?>(null) }
        val trial = active
        BoxWithConstraints(Modifier.fillMaxSize().navigationBarsPadding()) {
            val bottom = constraints.maxHeight.toFloat()
            if (trial != null)
                key(trial) {
                    CompositionLocalProvider(
                        LocalReplyMarkdownCache provides trial.cache,
                        LocalMarkdownTableWidthCache provides
                            remember { MarkdownTableWidthCache() },
                        LocalMarkdownTextMeasurer provides rememberTextMeasurer(),
                    ) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                            reverseLayout = true,
                        ) {
                            item(key = trial.row.key) {
                                Trace.beginSection("Reply.Item")
                                val cpu = android.os.Debug.threadCpuTimeNanos()
                                Column(
                                    Modifier.fillMaxWidth()
                                        .onGloballyPositioned { layout ->
                                            if (
                                                !trial.placed &&
                                                    layout.size.height > 0 &&
                                                    abs(
                                                        layout.positionInRoot().y +
                                                            layout.size.height - bottom,
                                                    ) <= 1
                                            ) {
                                                trial.placed = true
                                                Trace.beginSection("Reply.Positioned")
                                                Trace.endSection()
                                            }
                                        }
                                        .drawWithContent {
                                            drawContent()
                                            if (trial.placed && !trial.drawn.isCompleted) {
                                                Trace.beginSection("Reply.Drawn")
                                                Trace.endSection()
                                                trial.drawn.complete(Unit)
                                            }
                                        },
                                ) {
                                    ConversationMessageRow(
                                        entry = trial.row,
                                        links = links,
                                        actionContext = context,
                                    )
                                }
                                val elapsed = android.os.Debug.threadCpuTimeNanos() - cpu
                                Trace.endSection()
                                Trace.beginSection("Reply.CpuItem/$elapsed")
                                Trace.endSection()
                            }
                        }
                    }
                }
        }
        LaunchedEffect(Unit) {
            withTimeout(10_000L) {
                while (!Trace.isEnabled()) withFrameNanos {}
            }
            repeat(8) { withFrameNanos {} }
            var cookie = 0
            val cases = listOf("short" to SHORT, "table" to TABLE)
            val variants = listOf("before", "after")
            repeat(129) { sequence ->
                val capture = sequence == 128
                for ((name, source) in if (sequence % 2 == 0) cases else cases.reversed()) {
                    for (variant in
                        if ((sequence / 2) % 2 == 0) variants else variants.reversed()) {
                        probeCandidate = variant == "after"
                        val cache = ReplyMarkdownCache()
                        val row =
                            ConversationMessage(
                                HistoryMessage(
                                    "fixture",
                                    "test",
                                    HistoryRole.Assistant,
                                    listOf(HistoryBlock(HistoryBlockKind.Text, source)),
                                    sourceSeqId = 1L,
                                ),
                            )
                        for (phase in if (capture) listOf("still") else listOf("first", "reopen")) {
                            val trial =
                                Trial(
                                    "Sample/$name/$phase/$sequence/$variant",
                                    row,
                                    cache,
                                    ++cookie,
                                )
                            withFrameNanos {
                                Trace.beginAsyncSection(trial.name, trial.index)
                                active = trial
                            }
                            withTimeout(3000L) { trial.drawn.await() }
                            Trace.endAsyncSection(trial.name, trial.index)
                            withFrameNanos {}
                            if (capture) {
                                repeat(3) { withFrameNanos {} }
                                frames.send("$name-$variant.png")
                                resume.receive()
                            }
                            active = null
                            repeat(2) { withFrameNanos {} }
                        }
                    }
                }
            }
        }
    }
}

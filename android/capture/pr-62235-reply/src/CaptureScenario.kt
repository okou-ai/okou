package ai.okou.android.capture

import ai.okou.android.OkouTheme
import ai.okou.android.ScreenCapture
import ai.okou.android.chat.*
import ai.okou.android.designsystem.components.statusandfeedback.OkouChatSkeleton
import ai.okou.android.runNativeCase
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.Trace
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.*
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

private const val SHORT = "Review the **current plan** and send a summary.\n\nAll set."
private const val FENCE =
    "~~~okou-options\n" +
        """{"title":"Plan","options":[{"id":"one","label":"Brief","preview":"First **preview**"},{"id":"two","label":"Long","preview":"Hidden detail"}],"actions":[{"type":"confirm","label":"Use it"}]}""" +
        "\n~~~"
private val ctx = ConversationActionContext("11111111-1111-4111-8111-111111111111", true)
private val links = ConversationLinkActions({ _, _ -> }, null, {})

private object Artifacts : ConversationArtifactPresentation, ConversationArtifactParser {
    override val parser: ConversationArtifactParser
        get() = this

    override fun parseArtifact(destination: String) =
        if (destination.startsWith("/artifacts/"))
            MarkdownArtifactMatch(
                destination,
                "Report",
                { title ->
                    ReplyArtifact(
                        destination,
                        title,
                        destination,
                        ai.okou.android.artifacts.ArtifactKind.File,
                        "Report",
                    )
                },
                false,
                false,
            )
        else null

    override fun withRestoreKey(key: String?) = this

    @Composable
    override fun rememberMarkdownEmbeds(
        blocks: List<MarkdownBlock>,
        compactReply: Boolean,
        focusPrefix: String,
        artifactTurnKey: String,
        links: ConversationLinkActions?,
        highlight: ConversationFindHighlight?,
        findImage: String?,
        renderAction: MarkdownActionSlot,
    ) = MarkdownEmbedSlots(renderAction = renderAction)

    @Composable
    override fun RemainingArtifacts(
        cards: List<ReplyArtifact>,
        turnKey: String,
        modifier: Modifier,
    ) {
        check(cards.size == 16) { "Unexpected footer ${cards.size}" }
        Text("${cards.size} documents", modifier)
    }
}

private fun row(source: String, work: List<HistoryMessage> = emptyList(), stream: Boolean = false) =
    ConversationMessage(listOf(message("reply", source, stream)), work)

private fun message(id: String, source: String, stream: Boolean = false) =
    HistoryMessage(
        id,
        "run",
        HistoryRole.Assistant,
        listOf(HistoryBlock(HistoryBlockKind.Text, source)),
        sourceSeqId = 1L,
        streaming = stream,
    )

private fun paragraphs(count: Int) =
    (1..count).joinToString("") {
        "**Item $it**. One paragraph with a [reference](https://example.org/$it) and *a note* about the current plan.\n\n"
    }

private fun folded(segments: Int) =
    (1..16).map {
        message("folded$it", paragraphs(segments) + "[Report $it](/artifacts/report-$it)")
    }

private fun mark(name: String) {
    Trace.beginSection(name)
    Trace.endSection()
}

private class Trial(
    val group: Int,
    val name: String,
    val cache: ReplyMarkdownCache,
    val row: ConversationMessage,
    val index: Int,
    val options: Boolean,
) {
    var atBottom = false
    val drawn = CompletableDeferred<Unit>()
    val tapped = CompletableDeferred<Unit>()
    val resolved = CompletableDeferred<Unit>()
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
                "/data/misc/perfetto-traces/markdown-" +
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
            val cfg =
                """
                buffers { size_kb: 163840 fill_policy: RING_BUFFER }
                duration_ms: 400000
                data_sources { config { name: "linux.ftrace" ftrace_config {
                    atrace_apps: "$pkg" atrace_categories: "gfx" atrace_categories: "view"
                } } }
                data_sources { config { name: "android.surfaceflinger.frametimeline" } }
                data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
            """
                    .trimIndent()
            val command = "echo '$cfg' | perfetto --txt -c - -o $remote"
            control.write(
                ("$command >&2 &\n" +
                        "trap 'kill -INT $! && wait $!; cat $remote; rm -f $remote' EXIT\n")
                    .toByteArray(),
            )
            scenario.onActivity { activity ->
                activity.setContent { Replies(activity, frames, resume) }
            }
            runBlocking {
                withTimeout(360_000L) {
                    repeat(4) {
                        val name = frames.receive()
                        ScreenCapture.takeScreenshot(name)
                        resume.send(Unit)
                    }
                }
            }
        }
}

private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated")!!.toLong()

@Composable
private fun Replies(activity: ComponentActivity, frames: Channel<String>, resume: Channel<Unit>) {
    OkouTheme(dark = false) {
        var active by remember { mutableStateOf<Trial?>(null) }
        val trial = active
        val center = remember { mutableStateOf(Offset.Zero) }
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Box(
                Modifier.size(52.dp)
                    .align(Alignment.End)
                    .onGloballyPositioned { center.value = it.boundsInWindow().center }
                    .clickable {
                        active?.let { t ->
                            if (t.tapped.complete(Unit)) mark("Accepted")
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text("Tap")
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val heightPx = constraints.maxHeight
                if (trial != null)
                    key(trial.group) {
                        CompositionLocalProvider(
                            LocalReplyMarkdownCache provides trial.cache,
                            LocalMarkdownTableWidthCache provides
                                remember { MarkdownTableWidthCache() },
                            LocalMarkdownTextMeasurer provides rememberTextMeasurer(),
                        ) {
                            Body(trial, heightPx)
                        }
                    }
            }
        }
        LaunchedEffect(Unit) {
            withTimeout(12_000L) {
                while (!Trace.isEnabled() || center.value == Offset.Zero) withFrameNanos {}
            }
            repeat(8) { withFrameNanos {} }
            val long = paragraphs(115)
            val large = paragraphs(175)
            val cases =
                listOf(
                    "short" to row(SHORT),
                    "long" to row(long + "Last **paragraph**."),
                    "medium" to row(paragraphs(41) + "End."),
                    "folded" to row(SHORT, folded(3)),
                    "large" to row(large + "Last **paragraph**."),
                    "largecard" to row(large + FENCE),
                    "largefolded" to row(SHORT, folded(11)),
                    "word" to row("Compare the available options.\n\n$SHORT"),
                    "card" to row("Please choose.\n\n$FENCE"),
                    "rich" to row(long + FENCE),
                    "stream" to row(long + "Original **tail**.", stream = true),
                )
            var cookie = 0
            var group = 0
            val variants = listOf("before", "after")
            repeat(25) { sequence ->
                val capture = sequence == 24
                for ((name, entry) in if (sequence % 2 == 0) cases else cases.reversed()) {
                    if (capture && name !in listOf("large", "card")) continue
                    for (variant in
                        if ((sequence / 2) % 2 == 0) variants else variants.reversed()) {
                        oldPath = variant == "before"
                        val cache = ReplyMarkdownCache()
                        for (phase in
                            when {
                                capture -> listOf("still")
                                name == "stream" -> listOf("first", "edit", "finish")
                                else -> listOf("first", "reopen")
                            }) {
                            if (phase != "edit" && phase != "finish") {
                                group++
                                capturedBlocks = null
                            }
                            val updated =
                                when (phase) {
                                    "edit" ->
                                        row(
                                            long + "Updated [link](https://example.org/edit).",
                                            stream = true,
                                        )
                                    "finish" -> row(long + FENCE)
                                    else -> entry
                                }
                            val t =
                                Trial(
                                    group,
                                    "Sample/$name/$phase/$sequence/$variant",
                                    cache,
                                    updated,
                                    ++cookie,
                                    name == "rich" ||
                                        name == "largecard" ||
                                        name == "card" ||
                                        phase == "finish",
                                )
                            val initial = allocated()
                            withFrameNanos {
                                Trace.beginAsyncSection(t.name, t.index)
                                active = t
                            }
                            withFrameNanos {}
                            val touch = center.value
                            val time = SystemClock.uptimeMillis()
                            for (a in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                                val ev = MotionEvent.obtain(time, time, a, touch.x, touch.y, 0)
                                activity.dispatchTouchEvent(ev)
                                ev.recycle()
                            }
                            withTimeout(4000L) {
                                t.tapped.await()
                                t.drawn.await()
                                t.resolved.await()
                            }
                            mark("Allocated/${allocated() - initial}")
                            mark("Cache/${cache.counts()}")
                            Trace.endAsyncSection(t.name, t.index)
                            if (capture) {
                                repeat(6) { withFrameNanos {} }
                                frames.send("${if (name == "large") "long" else name}-$variant.png")
                                resume.receive()
                            }
                            if (name != "stream" || phase == "finish") active = null
                            repeat(2) { withFrameNanos {} }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Body(trial: Trial, height: Int) {
    val entry = trial.row
    val cards = if (entry.work.isEmpty()) null else Artifacts
    val format = rememberMarkdownTimeFormat()
    val completion =
        remember(entry) {
            if (entry.message.streaming) null
            else ConversationCompletion(entry.key, 1L, "prompt", entry.work + entry.message)
        }
    var waiting = false
    val answer: Boolean?
    if (oldPath) {
        answer =
            remember(completion, format) {
                completion?.replies?.any {
                    it.oldOptionsCard(ctx, true, cards != null, false, format, cards)
                } == true
            }
    } else {
        val config = ReplyRendering(ctx, true, false, cards != null, false, format, cards, null)
        answer = rememberHasOptions(completion, config)
        if (
            trial.name.contains("/first/") ||
                trial.name.contains("/reopen/") ||
                trial.name.contains("/still/")
        ) {
            waiting = preparingOpeningReply(entry, config)
        }
    }
    if (answer != null) {
        check(answer == trial.options)
        SideEffect {
            if (!trial.resolved.isCompleted) {
                mark("OptionsResolved")
                trial.resolved.complete(Unit)
            }
        }
    }
    val ready = !waiting
    val position = androidx.compose.foundation.lazy.rememberLazyListState()
    val bottom = remember { java.util.concurrent.atomic.AtomicInteger(-1) }
    LazyColumn(
        Modifier.fillMaxSize()
            .padding(horizontal = 16.dp)
            .layout { child, constraints ->
                Trace.beginSection("ListMeasure")
                val placeable = child.measure(constraints)
                Trace.endSection()
                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            }
            .drawWithContent {
                drawContent()
                if (!trial.drawn.isCompleted && ready && capturedBlocks == entry.message.blocks) {
                    check(abs(bottom.get() - height) <= 1) {
                        "Position ${bottom.get()} for $height"
                    }
                    mark("CorrectDraw")
                    trial.drawn.complete(Unit)
                }
            },
        state = position,
        reverseLayout = true,
    ) {
        if (waiting) item(key = "loading") { OkouChatSkeleton(shimmer = false) }
        else
            item(key = entry.key) {
                Trace.beginSection("RowComposition")
                Column(
                    Modifier.fillMaxWidth().onGloballyPositioned {
                        bottom.set((it.positionInParent().y + it.size.height).toInt())
                    },
                ) {
                    CompositionLocalProvider(LocalMarkdownTimeFormat provides format) {
                        ConversationMessageRow(
                            entry,
                            links = links,
                            actionContext = ctx,
                            artifacts = cards,
                            measureFromEnd = {
                                MarkdownDemand.Viewport(height, 0, keepNextPage = true)
                            },
                        )
                    }
                }
                Trace.endSection()
            }
    }
}

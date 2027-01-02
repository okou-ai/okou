package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.entryDisplayVariant
import ai.okou.android.chat.entryHold
import android.os.ParcelFileDescriptor
import android.os.Trace
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.*
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private data class Chat(val title: String, val turns: Int, val at: Int = 1) {
        val id = UUID.randomUUID().toString()
        val events = buildList {
            for (n in turns downTo 1) {
                val run = UUID.randomUUID().toString()
                val seq = 3L * (turns - n)
                add(promptEventWire(UUID.randomUUID().toString(), seq + 1, "Question $n", id, run))
                add(replyEventWire(UUID.randomUUID().toString(), seq + 2, "Answer $n", id, run))
                // Match the completion label as well as the three visible replies.
                val completion = UUID.randomUUID().toString().dropLast(1) + "a"
                add(completedEventWire(completion, seq + 3, id, run))
            }
        }
    }

    @Test
    fun compare() =
        runNativeCase("entry-error.png", "entry-error.xml") {
            preserveAppState()
            val fixture = autoClose(ChatListApiFixture())
            val warm = Chat("Warm up", 12)
            val delay = Chat("Delayed", 12)
            val measured =
                listOf(
                    Chat("First", 12),
                    Chat("Second", 12),
                    Chat("Third", 300, 151),
                    Chat("Fourth", 300, 151),
                    Chat("Fifth", 300, 151),
                    Chat("Sixth", 300, 151),
                )
            val chats = listOf(warm, delay) + measured
            val listEvents = chats.mapIndexed { i, chat ->
                chatEventWire(
                    id = UUID.randomUUID().toString(),
                    seq = 17L + i,
                    thread = chat.id,
                    title = chat.title,
                )
            }
            fixture.events = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                    ChatReplayFixture.eventsJson(*listEvents.toTypedArray()).toJsonResponse()
                else """{"events":[],"hasMore":false}""".toJsonResponse()
            }
            fixture.historyThreadIds = chats.map { it.id }.toSet()
            fixture.indicators = { """{"threads":{},"unreadAt":{}}""".toJsonResponse() }
            replace(app::chatService, fixture.service)
            val identity =
                WorkspaceIdentity(
                    BuildConfig.API_ORIGIN,
                    "user-a",
                    "session-a",
                    "org-a",
                    scopeHash(listOf("org:member")),
                )
            runBlocking {
                app.chatCache
                    .open(identity) { true }
                    .use { cache ->
                        for (chat in chats) {
                            fixture.setHistoryEvents(chat.id, chat.events)
                            val rows = chat.events.map { HistoryEvent.decode(it) }
                            cache.saveHistory(
                                testHistoryCheckpoint(rows),
                                System.currentTimeMillis(),
                                null,
                            )
                            if (chat.at != 1) {
                                val anchor = rows[3 * (chat.turns - chat.at) + 1]
                                check(
                                    cache.saveReadingAnchor(
                                        chat.id,
                                        ConversationAnchor(anchor.id, 48f),
                                    ),
                                )
                            }
                        }
                    }
            }
            launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            fun settle() {
                device.waitForStableInActiveWindow(stableTimeoutMs = 600).screenshot?.recycle()
            }
            fun open(chat: Chat, name: String, mode: Int = 1, scroll: Boolean = false) {
                entryDisplayVariant = mode
                val row =
                    nav.reveal(
                        chatListRegion(app),
                        app.pkgSelector().clickable(true).hasDescendant(app.pkgText(chat.title)),
                        requireFullAction = true,
                    )
                val target = app.pkgText("Answer ${chat.at}")
                val phase = name.substringBefore('-')
                val gate =
                    if (phase in listOf("before", "during", "after", "held"))
                        CompletableDeferred<Unit>()
                    else null
                entryHold = gate
                var mounted = false
                if (gate != null && phase != "held") {
                    entryMotionProbe = { x, width ->
                        if (width > 0 && x == width) mounted = true
                        if (
                            mounted &&
                                !gate.isCompleted &&
                                when (phase) {
                                    "before" -> true
                                    "during" -> x in 1 until width
                                    else -> x == 0
                                }
                        ) {
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                gate.complete(Unit)
                            }
                        }
                    }
                }
                fun allocation() =
                    android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLong() ?: 0L
                try {
                    val start = allocation()
                    section("open-$name-$mode") {
                        row.click()
                        if (phase == "held") {
                            nav.await(app.pkgSelector().desc("Loading conversation…"))
                            nav.await(editText(enabled = true))
                            ScreenCapture.takeScreenshot("waiting.png")
                            gate?.complete(Unit)
                        }
                        nav.await(target)
                        section("allocated-${allocation() - start}") {}
                        settle()
                    }
                } finally {
                    entryMotionProbe = null
                    gate?.complete(Unit)
                    entryHold = null
                }
                if (name == "during-0-2") ScreenCapture.takeScreenshot("previous.png")
                if (name == "during-0-3") ScreenCapture.takeScreenshot("restored.png")
                if (name == "reopen") ScreenCapture.takeScreenshot("ready.png")
                if (scroll) {
                    val viewport =
                        nav.await(app.pkgSelector().scrollable(true).hasDescendant(target))
                    val before = nav.await(target).visibleBounds
                    if (name.startsWith("stress-")) {
                        section("collect-$name-$mode") { Runtime.getRuntime().gc() }
                    }
                    section("scroll-$name-$mode") {
                        viewport.scroll(Direction.UP, 0.65f)
                        settle()
                    }
                    check(instrumentation.uiAutomation.clearCache())
                    check(device.findObject(target)?.visibleBounds != before)
                    if (name == "stress-0" || name == "stress-1") {
                        nav.await(app.pkgSelector().desc("Back to latest")).click()
                        nav.await(target) { it.visibleBounds == before }
                        settle()
                    }
                }
                device.pressBackKey()
                device.awaitChatList(app)
                settle()
            }
            open(warm, "warm", 0)
            open(warm, "warm")
            ScreenCapture.recordVideo("entry.mp4") {
                open(delay, "held")
                open(delay, "reopen")
            }
            for (round in 0..3) {
                captureTrace(round) {
                    for ((i, chat) in measured.withIndex()) {
                        val mode = (round + i) % 2
                        val phase = listOf("before", "during", "after")[i / 2]
                        val repeat = round == 3 || i % 2 == (round / 2) % 2
                        val first = if (round == 3) 1 - i % 2 else (round / 2 + round) % 2
                        open(chat, "$phase-$round-$i", mode)
                        if (repeat) {
                            open(chat, "retained-$round-$i-0", first)
                            open(
                                chat,
                                "retained-$round-$i-1",
                                1 - first,
                                scroll = round == 3,
                            )
                        }
                    }
                }
            }
            // Isolate the first scroll after collection from the normal opening measurements.
            // 2 uses the previous shared painter. 1 holds the vector for the visible list.
            captureTrace(4) {
                // Reuse the warm chats in both orders without adding rows under New Message.
                val probes = listOf(warm, delay, warm, delay)
                for ((i, chat) in probes.withIndex()) {
                    val mode = if (i in 1..2) 1 else 2
                    open(chat, "prepare-$i", mode)
                    open(chat, "stress-$i", mode, scroll = true)
                }
            }
        }

    private fun section(name: String, block: () -> Unit) {
        Trace.beginSection("entry:$name")
        try {
            block()
        } finally {
            Trace.endSection()
        }
    }

    private fun NativeCaseScope.captureTrace(round: Int, block: () -> Unit) {
        val file = "/data/misc/perfetto-traces/entry-${UUID.randomUUID()}.perfetto-trace"
        val automation = instrumentation.uiAutomation
        val (out, input) =
            automation.executeShellCommandRw("perfetto --background-wait --txt -c - -o $file")
        val pid =
            ParcelFileDescriptor.AutoCloseInputStream(out).bufferedReader().use { result ->
                ParcelFileDescriptor.AutoCloseOutputStream(input).use { control ->
                    control.write(
                        """
                    buffers { size_kb: 32768 fill_policy: RING_BUFFER }
                    duration_ms: 300000
                    write_into_file: true
                    file_write_period_ms: 2500
                    data_sources { config { name: "android.surfaceflinger.frametimeline" } }
                    data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
                    data_sources { config { name: "linux.ftrace" ftrace_config {
                      atrace_apps: "${app.packageName}"
                      ftrace_events: "sched/sched_switch"
                      atrace_categories: "view"
                      atrace_categories: "gfx"
                      atrace_categories: "dalvik"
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
                    TestStorage().openOutputFile("entry-$round.perfetto-trace").use {
                        check(result.copyTo(it) > 0)
                    }
                }
            device.executeShellCommand("rm -f $file")
        }
    }
}

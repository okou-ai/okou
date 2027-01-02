package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.RunOutputSignal
import ai.okou.android.chat.dayBaseline
import ai.okou.android.chat.dayOutput
import ai.okou.android.chat.daySample
import android.os.ParcelFileDescriptor
import android.os.Trace
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.*
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private data class Chat(
        val title: String,
        val daily: Boolean,
        val at: Int = 1,
        val live: Boolean = false,
    ) {
        val id = UUID.randomUUID().toString()
        val turns = 300
        val events = buildList {
            val date = Instant.parse("2026-11-30T12:00:00Z")
            for (n in turns downTo 1) {
                val time = date.minusSeconds((n - 1L) * (if (daily) 86400L else 60L)).toString()
                val run = UUID.randomUUID().toString()
                val seq = 3L * (turns - n)
                add(
                    promptEventWire(
                        UUID.randomUUID().toString(),
                        seq + 1,
                        "Question $n",
                        id,
                        run,
                        createdAt = time,
                    ),
                )
                add(
                    replyEventWire(
                        UUID.randomUUID().toString(),
                        seq + 2,
                        "Answer $n",
                        id,
                        run,
                        createdAt = time,
                    ),
                )
                val completion = UUID.randomUUID().toString().dropLast(1) + "a"
                add(completedEventWire(completion, seq + 3, id, run, createdAt = time))
            }
            if (live)
                add(
                    promptEventWire(
                        UUID.randomUUID().toString(),
                        901L,
                        "Live prompt",
                        id,
                        UUID.randomUUID().toString(),
                        createdAt = date.toString(),
                    ),
                )
        }
    }

    @Test
    fun compare() =
        runNativeCase("days-error.png", "days-error.xml") {
            preserveAppState()
            val fixture = autoClose(ChatListApiFixture())
            val measured =
                listOf(
                    Chat("Compact", false, 4),
                    Chat("Daily", true, 241),
                    Chat("Near", true, 4),
                    Chat("Earlier", false, 241),
                )
            val scroll = listOf(Chat("Reading", true, 241), Chat("Saved", false, 4))
            val live = listOf(Chat("Stream", true, live = true), Chat("Ongoing", true, live = true))
            val chats = measured + scroll + live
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
            fun open(chat: Chat, name: String, prior: Boolean, drag: Boolean = false) {
                dayBaseline = prior
                val mode = if (prior) "old" else "new"
                val row =
                    nav.reveal(
                        chatListRegion(app),
                        app.pkgSelector().clickable(true).hasDescendant(app.pkgText(chat.title)),
                        requireFullAction = true,
                    )
                val target = app.pkgText(if (chat.live) "Live prompt" else "Answer ${chat.at}")
                section("open-$name-$mode") {
                    row.click()
                    nav.await(target)
                    settle()
                }
                if (name == "daily-2")
                    ScreenCapture.takeScreenshot(if (prior) "prior.png" else "current.png")
                if (drag) {
                    val viewport =
                        nav.await(app.pkgSelector().scrollable(true).hasDescendant(target))
                    val before = nav.await(target).visibleBounds
                    section("scroll-$name-$mode") {
                        viewport.scroll(Direction.UP, 0.65f)
                        settle()
                    }
                    check(instrumentation.uiAutomation.clearCache())
                    check(device.findObject(target)?.visibleBounds != before)
                    if (name == "daily-3" && !prior) ScreenCapture.takeScreenshot("scroll.png")
                }
                if (chat.live) {
                    check(device.waitCondition { dayOutput?.target?.value?.threadId == chat.id })
                    val output = checkNotNull(dayOutput)
                    val active = checkNotNull(output.target.value)
                    val event = UUID.randomUUID().toString()
                    var text = ""
                    for (index in 0L..4L) {
                        val delta = if (index == 0L) "Writing" else " part$index"
                        text += delta
                        section("live-$index-$mode") {
                            instrumentation.runOnMainSync {
                                output.receive(
                                    active,
                                    RunOutputSignal.Delta(
                                        SessionOutputDelta(
                                            chat.id,
                                            active.runId,
                                            event,
                                            "part-$index",
                                            CHAT_DATE,
                                            index,
                                            delta,
                                        ),
                                    ),
                                )
                            }
                            nav.await(app.pkgText(text))
                            settle()
                        }
                    }
                }
                device.pressBackKey()
                device.awaitChatList(app)
                settle()
            }
            ScreenCapture.recordVideo("entry.mp4") {
                open(measured[0], "warm-old", true)
                open(measured[1], "warm-new", false)
            }
            TestStorage().openOutputFile("samples.csv").bufferedWriter().use { file ->
                repeat(9) { round ->
                    for (count in listOf(12, 300)) for (daily in listOf(false, true)) {
                        var sample = ""
                        instrumentation.runOnMainSync {
                            sample = daySample(app, daily, count, round)
                        }
                        file.write(sample)
                    }
                    file.flush()
                }
            }
            for ((i, chat) in measured.withIndex()) {
                captureTrace(i) {
                    val group = chat.title.lowercase()
                    open(chat, "$group-pre", i % 2 == 0)
                    for (round in 0..2) {
                        val first = (round + i) % 2 == 0
                        open(chat, "$group-$round", first)
                        open(chat, "$group-$round", !first)
                    }
                    open(chat, "$group-3", prior = i % 2 == 0, drag = true)
                }
            }
            captureTrace(4) {
                for ((i, chat) in scroll.withIndex()) {
                    open(chat, "control-$i-pre", i == 0)
                    open(chat, "control-$i", prior = i == 0, drag = true)
                }
            }
            captureTrace(5) {
                for ((i, chat) in live.withIndex()) open(chat, "live-$i", i == 0)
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
                    duration_ms: 180000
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
                    TestStorage().openOutputFile("entry-$round.perfetto-trace").use {
                        check(result.copyTo(it) > 0)
                    }
                }
            device.executeShellCommand("rm -f $file")
        }
    }
}

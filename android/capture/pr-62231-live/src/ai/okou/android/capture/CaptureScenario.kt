package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.RunOutputSignal
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.conversation.R as ConversationR
import android.os.ParcelFileDescriptor
import android.os.Trace
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private class Chat(val title: String, val turns: Int) {
        val id = uuid()
        val run = uuid()
        val stream = uuid()
        val queued = uuid()
        var seq = 0L
        val events = mutableListOf<String>()

        init {
            for (n in turns downTo 1) {
                val earlier = uuid()
                events += promptEventWire(uuid(), ++seq, "Question $n", id, earlier)
                events += replyEventWire(uuid(), ++seq, "Answer $n", id, earlier)
                events += completedEventWire(uuid(), ++seq, id, earlier)
            }
            events += promptEventWire(uuid(), ++seq, "Live prompt", id, run)
        }
    }

    @Test
    fun compare() =
        runNativeCase("live-error.png", "live-error.xml") {
            preserveAppState()
            val fixture = autoClose(ComposerApiFixture())
            val backend = fixture.chats
            val warm = Chat("Warm up", 8)
            val short = Chat("Short", 12)
            val long = Chat("Long", 300)
            val chats = listOf(warm, short, long)
            val listEvents = chats.mapIndexed { i, chat ->
                chatEventWire(id = uuid(), seq = 17L + i, thread = chat.id, title = chat.title)
            }
            backend.events = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                    ChatReplayFixture.eventsJson(*listEvents.toTypedArray()).toJsonResponse()
                else """{"events":[],"hasMore":false}""".toJsonResponse()
            }
            backend.historyThreadIds = chats.map { it.id }.toSet()
            backend.indicators = { """{"threads":{},"unreadAt":{}}""".toJsonResponse() }
            replace(app::chatService, fixture.workspace)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, createJournal("live-"))
            val realtime = TestRealtimeService()
            replace(app::realtimeService, realtime)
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
                            backend.setHistoryEvents(chat.id, chat.events)
                            val rows = chat.events.map { HistoryEvent.decode(it) }
                            cache.saveHistory(
                                testHistoryCheckpoint(rows),
                                System.currentTimeMillis(),
                                null,
                            )
                        }
                    }
            }
            var release = CountDownLatch(0)
            val scenario = launchMainAndTrackReadyJobs(::composerJobs) { release.countDown() }
            val nav = CaptureNavigation(instrumentation)
            fun settle() {
                device.waitForStableInActiveWindow(stableTimeoutMs = 450).screenshot?.recycle()
            }
            fun visit(chat: Chat) {
                val row =
                    nav.reveal(
                        chatListRegion(app),
                        app.pkgSelector().clickable(true).hasDescendant(app.pkgText(chat.title)),
                        requireFullAction = true,
                    )
                fun stage(name: String, body: () -> Unit) =
                    section("${chat.title}-$name") {
                        body()
                        settle()
                    }
                fun deliver() {
                    backend.setHistoryEvents(chat.id, chat.events)
                    scenario.onActivity {
                        val owner = ViewModelProvider(it)[SessionModel::class.java]
                        checkNotNull(owner.uiState.value.ready).history.invalidateLive(chat.id)
                    }
                }
                fun emit(index: Long, delta: String) =
                    realtime.output(
                        RunOutputSignal.Delta(
                            SessionOutputDelta(
                                chat.id,
                                chat.run,
                                chat.stream,
                                uuid(),
                                CHAT_DATE,
                                index,
                                delta,
                            ),
                        ),
                    )
                stage("open") {
                    row.click()
                    text("Live prompt")
                    device.assertEventually { realtime.target.value?.runId == chat.run }
                }
                stage("first") {
                    emit(0L, "First words")
                    text("First words")
                }
                stage("growth") {
                    emit(1L, " and more")
                    text("First words and more")
                }
                stage("queue") {
                    chat.events +=
                        promptEventWire(chat.queued, ++chat.seq, "Queued input", chat.id, null)
                    deliver()
                    text("Queued input")
                    text("First words and more")
                }
                stage("complete") {
                    chat.events +=
                        historyEventWire(
                            uuid(),
                            ++chat.seq,
                            chat.id,
                            "control.revoke",
                            "null",
                            null,
                            chat.queued,
                        )
                    chat.events +=
                        replyEventWire(chat.stream, ++chat.seq, "Finished reply", chat.id, chat.run)
                    chat.events += completedEventWire(uuid(), ++chat.seq, chat.id, chat.run)
                    deliver()
                    text("Finished reply")
                    device.assertEventually { !hasObject(app.pkgText("Queued input")) }
                }
                if (chat === long) {
                    val automation = uuid()
                    stage("automation") {
                        chat.events +=
                            historyEventWire(
                                automation,
                                ++chat.seq,
                                chat.id,
                                "input.automation",
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Queued task"}]}}""",
                                null,
                            )
                        deliver()
                        text(ConversationR.string.conversation_run_queued)
                        text("Finished reply")
                        device.assertEventually { !hasObject(app.pkgText("Queued task")) }
                    }
                    ScreenCapture.takeScreenshot("automation.png")
                    stage("clear") {
                        chat.events +=
                            historyEventWire(
                                uuid(),
                                ++chat.seq,
                                chat.id,
                                "control.revoke",
                                "null",
                                null,
                                automation,
                            )
                        deliver()
                        device.assertEventually {
                            !hasObject(app.pkgText(ConversationR.string.conversation_run_queued))
                        }
                        text("Finished reply")
                    }
                }
                editor(enabled = true).click()
                editor(enabled = true).text = "Local send"
                awaitIme(scenario, true)
                device.pressBackKey()
                awaitIme(scenario, false)
                val send =
                    nav.await(app.pkgDesc(UiR.string.composer_send).clickable(true).enabled(true))
                settle()
                release = CountDownLatch(1)
                val gate = release
                fixture.beforeSendReturn = { gate.await() }
                try {
                    stage("send") {
                        send.click()
                        editor(enabled = true, expectedText = "")
                        text("Local send")
                    }
                    if (chat !== warm) ScreenCapture.takeScreenshot("${chat.title.lowercase()}.png")
                    editor(enabled = true).text = "Next draft"
                    editor(enabled = true, expectedText = "Next draft")
                } finally {
                    gate.countDown()
                }
                if (chat !== long) {
                    if (device.hasObject(editText().focused(true))) {
                        editor(enabled = true).click()
                        awaitIme(scenario, true)
                        device.pressBackKey()
                        awaitIme(scenario, false)
                    }
                    desc(UiR.string.okou_back).click()
                    device.awaitChatList(app)
                    settle()
                }
            }
            ScreenCapture.recordVideo("warm.mp4") { visit(warm) }
            captureTrace {
                visit(short)
                visit(long)
            }
        }

    private fun section(name: String, block: () -> Unit) {
        Trace.beginSection("live:$name")
        try {
            block()
        } finally {
            Trace.endSection()
        }
    }

    private fun NativeCaseScope.captureTrace(block: () -> Unit) {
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
                    duration_ms: 120000
                    write_into_file: true
                    file_write_period_ms: 2500
                    data_sources { config { name: "android.surfaceflinger.frametimeline" } }
                    data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
                    data_sources { config { name: "linux.ftrace" ftrace_config {
                      atrace_apps: "${app.packageName}"
                      atrace_categories: "view"
                      atrace_categories: "gfx"
                      atrace_categories: "input"
                      atrace_categories: "dalvik"
                      ftrace_events: "sched/sched_switch"
                      ftrace_events: "sched/sched_waking"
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
                    TestStorage().openOutputFile("live.perfetto-trace").use {
                        check(result.copyTo(it) > 0)
                    }
                }
            device.executeShellCommand("rm -f $file")
        }
    }
}

private fun uuid() = UUID.randomUUID().toString()

package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.HistoryEvent
import android.os.ParcelFileDescriptor
import android.os.Trace
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.*
import java.util.UUID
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
            val warm = Chat("Warm up", 10)
            val short = Chat("Short", 12)
            val long = Chat("Long", 300)
            val restored = Chat("Restored", 300, 151)
            val chats = listOf(warm, short, long, restored)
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
            fun open(chat: Chat, name: String, scroll: Boolean = false) {
                val row =
                    nav.reveal(
                        chatListRegion(app),
                        app.pkgSelector().clickable(true).hasDescendant(app.pkgText(chat.title)),
                        requireFullAction = true,
                    )
                val target = app.pkgText("Answer ${chat.at}")
                section("open-$name") {
                    row.click()
                    nav.await(target)
                    settle()
                }
                if (scroll) {
                    ScreenCapture.takeScreenshot("${chat.title.lowercase()}.png")
                    val viewport =
                        nav.await(app.pkgSelector().scrollable(true).hasDescendant(target))
                    val before = nav.await(target).visibleBounds
                    section("scroll-$name") {
                        viewport.scroll(Direction.UP, 0.65f)
                        settle()
                    }
                    check(instrumentation.uiAutomation.clearCache())
                    check(device.findObject(target)?.visibleBounds != before)
                }
                device.pressBackKey()
                device.awaitChatList(app)
                settle()
            }
            ScreenCapture.recordVideo("warm.mp4") { open(warm, "warm") }
            captureTrace {
                open(short, "short-first")
                open(short, "short-reopen")
                open(long, "long-first")
                open(long, "long-reopen")
                open(short, "short-return", true)
                open(long, "long-return", true)
                open(restored, "older", true)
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
                    TestStorage().openOutputFile("entry.perfetto-trace").use {
                        check(result.copyTo(it) > 0)
                    }
                }
            device.executeShellCommand("rm -f $file")
        }
    }
}

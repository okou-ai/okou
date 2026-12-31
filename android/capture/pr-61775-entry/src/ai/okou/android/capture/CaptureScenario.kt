package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.scopeHash
import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.conversationTurns
import ai.okou.android.chat.entryDisplayVariant
import ai.okou.android.chat.projectHistory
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
            val older = listOf(Chat("Earlier", 300, 151), Chat("Middle", 300, 151), restored)
            val chats = listOf(warm, short, long) + older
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
            fun open(chat: Chat, name: String, mode: Int = 2, scroll: Boolean = false) {
                entryDisplayVariant = mode
                val row =
                    nav.reveal(
                        chatListRegion(app),
                        app.pkgSelector().clickable(true).hasDescendant(app.pkgText(chat.title)),
                        requireFullAction = true,
                    )
                val target = app.pkgText("Answer ${chat.at}")
                section("open-$name-$mode") {
                    row.click()
                    nav.await(target)
                    settle()
                }
                if (chat.at == 151 && name.endsWith("-5") && !scroll)
                    ScreenCapture.takeScreenshot("${chat.title.lowercase()}.png")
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
            // 0 is the original UI path, 1 the first PR, and 2 the revised PR.
            // Five chats in a fixed cycle exceed the active + three retained slots.
            val order = listOf("012", "120", "201", "210", "021", "102")
            val tail = listOf(0, 1, 2, 1, 0, 2)
            for ((round, sequence) in order.withIndex()) {
                captureTrace(round) {
                    val mode = tail[round]
                    val repeat = round == 0 || round == 1 || round == 5
                    open(short, "short-first-$round", mode)
                    if (repeat) open(short, "short-reopen-$round", mode)
                    open(long, "long-first-$round", mode)
                    if (repeat) {
                        open(long, "long-reopen-$round", mode)
                        open(short, "short-return-$round", mode, round == 5)
                        open(long, "long-return-$round", mode, round == 5)
                    }
                    for ((index, target) in older.withIndex()) {
                        open(
                            target,
                            "older-$index-$round",
                            sequence[index].digitToInt(),
                            round == 5 && index == 2,
                        )
                    }
                }
            }
            val rows = restored.events.map { HistoryEvent.decode(it) }
            val messages = projectHistory(testHistoryCheckpoint(rows)).messages
            captureTrace(6) {
                repeat(32) { i ->
                    val first = 1 + i % 2
                    section("bench-$i") {
                        entryDisplayVariant = first
                        val a = conversationTurns(messages, emptySet())
                        entryDisplayVariant = 3 - first
                        val b = conversationTurns(messages, emptySet())
                        check(a == b)
                    }
                }
            }
            entryDisplayVariant = 2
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

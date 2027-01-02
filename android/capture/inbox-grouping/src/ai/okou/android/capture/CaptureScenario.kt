package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.api.generated.Indicators
import ai.okou.android.chat.*
import android.os.ParcelFileDescriptor
import android.os.Trace
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private var revision = 0L

    private inner class Data(val n: Int, val old: Boolean) {
        val first = ConfirmedProject(CHAT_PROJECT, "Folder", CHAT_DATE, CHAT_DATE)
        val rest =
            List(if (n == 100) 3 else 39) { i ->
                ConfirmedProject(
                    ChatReplayFixture.uuid(30000 + i),
                    "Group $i",
                    CHAT_DATE,
                    CHAT_DATE,
                    lastArchivedAt = if (i == 0) "2026-10-03T00:00:00.000Z" else null,
                )
            }
        val baseRows =
            List(n) { i ->
                when (i) {
                    0 -> testConfirmedChat(CHAT_PERSONAL, "Personal chat", CHAT_PROJECT)
                    1 -> testConfirmedChat(CHAT_IN_PROJECT, "Project chat", CHAT_PROJECT)
                    else ->
                        testConfirmedChat(
                            ChatReplayFixture.uuid(i),
                            "Chat $i",
                            if (i % 7 == 0) null else rest[i % rest.size].id,
                            archived = i % 11 == 0,
                        )
                }
            }
        val indicators =
            Indicators(
                emptyMap(),
                baseRows
                    .filterIndexed { i, _ ->
                        i == 1 || i % 37 == 3 || i == n - 1
                    }
                    .associate { it.id to CHAT_DATE },
            )

        fun sample(
            header: String,
            rows: List<ConfirmedChat> = baseRows,
            pending: List<ProvisionalChat> = emptyList(),
            order: List<ConfirmedProject> = rest,
        ) =
            InboxProbe.Sample(
                old,
                ChatListUiState(
                    threads = rows,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    listPhase = ChatReadPhase.Ready,
                    projectList =
                        ProjectListUiState(
                            rows = listOf(first.copy(name = header)) + order,
                            source = ChatListSource.Network,
                            phase = ChatReadPhase.Ready,
                        ),
                    indicators = indicators,
                    indicatorsPhase = ChatReadPhase.Ready,
                    acceptedNewChats = pending,
                ),
                CHAT_PERSONAL,
                ++revision,
            )
    }

    private fun emit(sample: InboxProbe.Sample) {
        InboxProbe.point("emit:${sample.revision}")
        InboxProbe.sample = sample
        check(sample.ready.await(10, TimeUnit.SECONDS)) { "Missing draw ${sample.revision}" }
    }

    @Test
    fun compare() =
        runNativeCase("inbox-error.png", "inbox-error.xml") {
            preserveAppState()
            val fixture = autoClose(ChatListApiFixture())
            fixture.indicators = { """{"threads":{},"unreadAt":{}}""".toJsonResponse() }
            val tail = fixture.rowEventTail()
            fixture.commandResponse = { request ->
                val op =
                    when (request.requestUrl?.encodedPath) {
                        "/api/chat-threads/$CHAT_PERSONAL/archive" -> "archived"
                        "/api/chat-threads/$CHAT_PERSONAL/unarchive" -> "unarchived"
                        else -> null
                    }
                if (op == null) null
                else {
                    val seq = 24L + tail.size
                    tail.add(seq to request.rowEvent(seq, CHAT_PERSONAL, op))
                    MockResponse().setResponseCode(204)
                }
            }
            replace(app::chatService, fixture.service)
            onCleanup { InboxProbe.sample = null }
            launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            nav.await(app.pkgText("Personal chat"))
            val target =
                app.pkgSelector().clickable(true).hasDescendant(app.pkgText("Project chat"))
            fun row() =
                nav.await(target) {
                    it.isEnabled &&
                        it.visibleBounds.height() >=
                            (46 * app.resources.displayMetrics.density).toInt()
                }
            fun open() {
                InboxProbe.lastOpened = ""
                val item = row()
                InboxProbe.point("tap")
                item.click()
                nav.await(app.pkgText("Native history reply"))
                check(InboxProbe.lastOpened == CHAT_IN_PROJECT)
            }
            fun back() {
                device.pressBackKey()
                device.awaitChatList(app)
                row()
            }
            fun settle() {
                device.waitForStableInActiveWindow(stableTimeoutMs = 400).screenshot?.recycle()
            }
            emit(Data(100, true).sample("Warm"))
            row()
            ScreenCapture.recordVideo("inbox.mp4") {
                open()
                settle()
                back()
                settle()
            }
            val sizes = listOf(100, 10000)
            for (round in 0..3) {
                for (n in if (round % 2 == 0) sizes else sizes.reversed()) {
                    val modes = listOf(true, false)
                    val order = if ((round + n / 100) % 2 == 0) modes else modes.reversed()
                    captureTrace(round * 2 + sizes.indexOf(n)) {
                        for (old in order) {
                            val data = Data(n, old)
                            val key = "${round}:${n}:${if(old) "old" else "new"}"
                            emit(data.sample("Start"))
                            settle()
                            if (round == 0 && n == 10000 && !old)
                                ScreenCapture.takeScreenshot("inbox.png")
                            open()
                            settle()
                            section("$key:return") {
                                back()
                                open()
                            }
                            back()
                            settle()
                            val headers =
                                List(6) { i ->
                                    data.sample(
                                        "Folder $i",
                                        order = if (i % 2 == 0) data.rest.reversed() else data.rest,
                                    )
                                }
                            section("$key:headers") {
                                headers.forEach(::emit)
                                nav.await(app.pkgText("Folder 5"))
                                open()
                            }
                            back()
                            settle()
                            val pending =
                                List(4) { i ->
                                    data.sample(
                                        "Folder 5",
                                        pending =
                                            if (i % 2 == 0)
                                                listOf(
                                                    ProvisionalChat(
                                                        ChatReplayFixture.uuid(42000 + i),
                                                        ChatReplayFixture.uuid(44000),
                                                    ),
                                                )
                                            else emptyList(),
                                    )
                                }
                            section("$key:pending") {
                                pending.forEach(::emit)
                                open()
                            }
                            back()
                            settle()
                            val sync =
                                List(4) { i ->
                                    val changed = data.baseRows.toMutableList()
                                    changed[0] = changed[0].copy(title = "Personal $i")
                                    data.sample("Folder 5", rows = changed)
                                }
                            section("$key:rows") {
                                sync.forEach(::emit)
                                nav.await(app.pkgText("Personal 3"))
                                open()
                            }
                            back()
                            settle()
                            nav.await(app.pkgDesc("Filter")).click()
                            val unread = nav.await(app.pkgText("Unread"))
                            section("$key:filter") {
                                unread.click()
                                device.assertGone(app.pkgText("Personal 3"), "Expected Unread")
                                open()
                            }
                            back()
                            settle()
                            nav.await(app.pkgDesc("Filter")).click()
                            nav.await(app.pkgText("Chats")).click()
                            nav.await(app.pkgText("Personal 3"))
                            settle()
                            val y = nav.await(app.pkgText("Personal 3")).visibleCenter.y
                            val list = device.awaitChatList(app).visibleBounds
                            val edge = (48 * app.resources.displayMetrics.density).toInt()
                            section("$key:archive") {
                                check(device.swipe(list.right - edge, y, list.left + edge, y, 16))
                                device.assertGone(app.pkgText("Personal 3"), "Archive")
                                nav.await(app.pkgText("Chat archived"))
                                nav.await(app.pkgText("Undo")).click()
                                nav.await(app.pkgText("Personal 3"))
                                open()
                            }
                            back()
                            settle()
                        }
                    }
                }
            }
            check(tail.size == 32)
        }

    private fun section(name: String, block: () -> Unit) {
        Trace.beginSection("IB:op:$name")
        try {
            block()
        } finally {
            Trace.endSection()
        }
    }

    private fun NativeCaseScope.captureTrace(round: Int, block: () -> Unit) {
        val file = "/data/misc/perfetto-traces/inbox-${UUID.randomUUID()}.perfetto-trace"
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
                    TestStorage().openOutputFile("inbox-$round.perfetto-trace").use {
                        check(result.copyTo(it) > 0)
                    }
                }
            device.executeShellCommand("rm -f $file")
        }
    }
}

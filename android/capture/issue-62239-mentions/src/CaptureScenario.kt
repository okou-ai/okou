package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.chatRow
import ai.okou.android.ChatReplayFixture.uuid
import ai.okou.android.chat.*
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.inputmethod.InputConnection
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private val events = java.util.concurrent.ConcurrentLinkedQueue<String>()

    private fun mark(value: String) {
        events.add("${SystemClock.elapsedRealtimeNanos()} $value")
    }

    private fun stat(key: String) = Debug.getRuntimeStat("art.gc.$key")?.toLongOrNull() ?: -1L

    private fun profile(rows: List<ConfirmedChat>) {
        val queries = listOf("", "r", "n", "no", "nox", "no", "n", "")
        repeat(2) { iteration ->
            val source = composerMentionSource(rows)
            for (q in queries) {
                val start = Debug.threadCpuTimeNanos()
                val found = source.candidates(q)
                val cpu = Debug.threadCpuTimeNanos() - start
                mark("first ${rows.size} $iteration @$q ${found.size} $cpu")
            }
        }
        val source = composerMentionSource(rows)
        repeat(3) { queries.forEach { q -> source.candidates(q) } }
        for (query in listOf(listOf(""), listOf("r"), listOf("no"), listOf("nox"), queries)) {
            val cpu = LongArray(40)
            val bytes = stat("bytes-allocated")
            val count = stat("gc-count")
            val time = stat("gc-time")
            var sum = 0
            for (i in cpu.indices) {
                val start = Debug.threadCpuTimeNanos()
                for (q in query) sum += source.candidates(q).size
                cpu[i] = Debug.threadCpuTimeNanos() - start
            }
            val delta = stat("bytes-allocated") - bytes
            val gc = stat("gc-count") - count
            val elapsed = stat("gc-time") - time
            cpu.sort()
            mark(
                "warm ${rows.size} @${if (query.size > 1) "edits" else query.first()} sum=$sum p50=${cpu[19]} p90=${cpu[35]} bytes=${delta / 40} gc=$gc gcMs=$elapsed",
            )
        }
    }

    private fun NativeCaseScope.shell(script: String): String {
        val (output, input) = instrumentation.uiAutomation.executeShellCommandRw("sh")
        ParcelFileDescriptor.AutoCloseOutputStream(input).bufferedWriter().use {
            it.write(script + "\n")
        }
        return ParcelFileDescriptor.AutoCloseInputStream(output)
            .bufferedReader()
            .use { it.readText() }
            .trim()
    }

    @Test
    fun compareEdits() =
        runNativeCase("failure.png", "failure.xml") {
            val trace = "/data/misc/perfetto-traces/mentions62239.perfetto-trace"
            val pid =
                shell(
                        """
            printf '%s' '
            buffers { size_kb: 24576 fill_policy: RING_BUFFER }
            data_sources { config { name: "android.surfaceflinger.frametimeline" } }
            data_sources { config { name: "linux.ftrace" ftrace_config {
              atrace_categories: "gfx"
              atrace_categories: "view"
              atrace_apps: "${app.packageName}"
            } } }
            duration_ms: 120000
            ' | perfetto --background-wait --txt -o $trace -c -
        """
                            .trimIndent(),
                    )
                    .toIntOrNull()
            mark("trace $pid")
            try {
                val rows =
                    (1..10000).map {
                        chatRow(
                            uuid(it),
                            if (it == 10) "Budget Notes" else "Reports Weekly Project Tracker $it",
                        )
                    }
                val ordinary = rows.take(100)
                profile(ordinary)
                profile(rows)
                withDisplayOverrides(size = "900x2000", density = 320) {
                    exercise(ordinary, "ordinary.png")
                    exercise(rows, "large.png")
                }
            } finally {
                val storage = TestStorage()
                if (pid != null) {
                    val count =
                        shell(
                            "kill -INT $pid; for i in $(seq 1 100); do if [ -s $trace ] && [ ! -d /proc/$pid ]; then break; fi; sleep 0.1; done; wc -c $trace",
                        )
                    mark("trace-bytes $count")
                    val output = instrumentation.uiAutomation.executeShellCommand("cat $trace")
                    storage.openOutputFile("mentions.perfetto-trace").use { file ->
                        ParcelFileDescriptor.AutoCloseInputStream(output).use { it.copyTo(file) }
                    }
                }
                storage.openOutputFile("marks.txt").bufferedWriter().use { file ->
                    events.forEach {
                        file.appendLine(it)
                        Log.i("MentionProbe", it)
                    }
                }
            }
        }

    private fun NativeCaseScope.exercise(rows: List<ConfirmedChat>, image: String) {
        val target = ComposerTarget(projectId = CHAT_PROJECT)
        val state = MutableStateFlow(ChatListUiState(confirmedThreads = rows))
        val original = state.composerMentionDirectory()
        val directory =
            object : ComposerMentionDirectory by original {
                override fun observe(): ComposerMentionCatalogObservation {
                    val reading = original.observe()
                    val local = reading.initial.local
                    val timed =
                        object : ComposerMentionLocalCatalog by local {
                            override fun rankChats(
                                needle: String,
                                limit: Int,
                            ): List<MentionCandidate> {
                                val start = Debug.threadCpuTimeNanos()
                                val matches = local.rankChats(needle, limit)
                                val cost = Debug.threadCpuTimeNanos() - start
                                mark("rank ${rows.size} @$needle ${matches.size} $cost")
                                return matches
                            }
                        }
                    return ComposerMentionCatalogObservation(
                        ComposerMentionCatalog(timed),
                        reading.updates,
                    )
                }
            }
        val mentions = ComposerMentions(directory, null, emptyFlow(), { true }, { throw it })
        val path = CompletableDeferred<Unit>()
        val started = CountDownLatch(1)
        val files =
            ComposerWorkspaceFiles(
                resolveFolder = { ComposerWorkspaceFolder(CHAT_IN_PROJECT, "/reports") },
                search =
                    WorkspaceFileSearch { _, _, query, checkOwner ->
                        if (query == "no") started.countDown()
                        path.await()
                        checkOwner()
                        mark("return-path ${rows.size} @$query")
                        listOf(ComposerWorkspaceFile("notes.pdf", "file"))
                    },
                invalidations = emptyFlow(),
                authorized = { true },
                onFailure = { throw it },
            )
        val fixture =
            object : DraftComposerFixture {
                override val draftContext = app
                override val temporary =
                    TemporaryFolder(tempCacheDir("mentions")).also { it.create() }
            }
        fixture.withDraftComposer(workspaceFiles = files, mentionSource = mentions) { model ->
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    model.open(target)
                    activity.setContent {
                        OkouTheme(dark = false) {
                            Surface {
                                Box(
                                    Modifier.fillMaxSize().navigationBarsPadding(),
                                    contentAlignment = Alignment.BottomCenter,
                                ) {
                                    ChatComposerField(model, target, focusOnOpen = true)
                                }
                            }
                        }
                    }
                }
                device.assertEventually { model.uiState.value.journal != null }
                device.waitForIdle()
                val field = editor(enabled = true)
                if (!field.isFocused) field.click()
                editor(enabled = true, requireFocus = true)
                device.waitForIdle()
                lateinit var input: InputConnection
                scenario.onActivity {
                    input = focusedInputConnection(it)
                    mark("edit ${rows.size} @")
                    check(input.commitText("@", 1))
                }
                desc("Reports Weekly Project Tracker 1, chat")
                val edits = listOf("r", "", "n", "no", "nox", "no", "n", "no", "nox", "no")
                var pos = 0
                val alloc = stat("bytes-allocated")
                val gc = stat("gc-count")
                val time = stat("gc-time")
                scenario.onActivity { activity ->
                    for (window in WindowInspector.getGlobalWindowViews()) {
                        val name = if (window === activity.window.decorView) "edit" else "overlay"
                        window.viewTreeObserver.addOnDrawListener {
                            mark(
                                "draw ${rows.size} $name $pos ${model.uiState.value.entry(target).text}",
                            )
                        }
                    }
                }
                for (next in edits) {
                    val sent = SystemClock.elapsedRealtime()
                    instrumentation.runOnMainSync {
                        val previous = edits.getOrNull(pos - 1).orEmpty()
                        pos++
                        mark("edit ${rows.size} @$next $pos")
                        input.beginBatchEdit()
                        check(input.finishComposingText())
                        check(input.setSelection(previous.length + 1, previous.length + 1))
                        if (previous.length > next.length) check(input.deleteSurroundingText(1, 0))
                        else check(input.commitText(next.takeLast(1), 1))
                        input.endBatchEdit()
                    }
                    while (model.uiState.value.entry(target).text != "@$next") {
                        check(SystemClock.elapsedRealtime() - sent < 3000) {
                            "Missing edit @$next, found ${model.uiState.value.entry(target).text}"
                        }
                        SystemClock.sleep(5)
                    }
                    SystemClock.sleep(
                        (125 - (SystemClock.elapsedRealtime() - sent)).coerceAtLeast(0),
                    )
                }
                instrumentation.runOnMainSync { check(input.finishComposingText()) }
                check(started.await(8, TimeUnit.SECONDS))
                mark(
                    "burst ${rows.size} bytes=${stat("bytes-allocated") - alloc} gc=${stat("gc-count") - gc} gcMs=${stat("gc-time") - time}",
                )
                check(model.uiState.value.entry(target).text == "@no")
                desc("Budget Notes, chat")
                ScreenCapture.takeScreenshot("local-${rows.size}.png")
                mark("release ${rows.size}")
                path.complete(Unit)
                desc("File, notes.pdf")
                mark("visible ${rows.size}")
                ScreenCapture.takeScreenshot(image)
                val budget = desc("Budget Notes, chat")
                mark("tap ${rows.size}")
                budget.click()
                device.assertEventually { model.uiState.value.mentions(target).size == 1 }
                check(
                    model.uiState.value.mentions(target).single().target ==
                        ComposerMentionTarget.Chat(uuid(10), "Budget Notes"),
                )
                mark("accepted ${rows.size}")
                scenario.onActivity {
                    check(it.window.decorView.findFocus() != null)
                    it.window.insetsController?.hide(android.view.WindowInsets.Type.ime())
                }
                device.waitForIdle()
            }
        }
    }
}

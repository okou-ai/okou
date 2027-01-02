package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerSkill
import ai.okou.android.chat.ComposerSkills
import ai.okou.android.chat.SkillProject
import ai.okou.android.chat.SkillSuggestions
import ai.okou.android.chat.SlashCapture
import ai.okou.android.chat.composerWorkflowCatalog
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowService
import ai.okou.android.workflows.WorkflowRepository
import android.os.ParcelFileDescriptor
import android.os.Trace
import android.view.KeyEvent
import android.view.Window
import android.view.inputmethod.EditorInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private class Source(n: Int) : ComposerWorkflowService {
        private val order = (0 until n).shuffled(Random(62))
        private val entries = order.map { i ->
            ComposerWorkflow(
                "id-$i",
                if (i == 0) "review-aid" else "review-report-$i",
                "Review weekly report $i",
                "Write a digest of the changes for this release and notify the author $i",
            )
        }
        val project = SkillProject("project", "computer", "/repo")
        val loaded =
            SkillSuggestions(
                project,
                ComposerSkills.Loaded(
                    order.map { i ->
                        val name = if (i == 0) "aid" else "review-run-$i"
                        ComposerSkill(
                            ComposerMentionTarget.WorkspaceSkill(
                                "project",
                                name,
                                "$name/SKILL.md",
                                "workspace",
                            ),
                            "Write a digest of the changes for this release and notify the author $i",
                            "optional",
                        )
                    },
                ),
            )
        val loading = SkillSuggestions(project, ComposerSkills.Loading)

        override suspend fun composerWorkflows() = entries

        override suspend fun recentComposerWorkflows() = listOf("id-1", "id-4", "id-9")

        override suspend fun recordComposerWorkflowUse(ids: List<String>): List<String> =
            error("unexpected send")
    }

    @Test
    fun compare() =
        runNativeCase("slash-error.png", "slash-error.xml") {
            val authentication = preserveAuth()
            preserveAppState()
            val fixture = autoClose(ComposerApiFixture())
            val journal = createJournal("slash-case-")
            replace(app::chatService, fixture.workspace)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, journal)
            authentication.state.value = testAuthenticationState()
            val scenario = launchMainAndTrackReadyJobs(readyJobs = ::composerJobs)
            text(ChatListR.string.chat_new_message).click()
            editor(enabled = true).click()
            awaitIme(scenario, true)
            // LatinIME can mark the already committed word anew while the highlight draws.
            // Finish that native composition before dispatching a navigation key, just as a
            // committed-text user would. Keep every affected sample identifiable in the trace.
            lateinit var original: Window.Callback
            scenario.onActivity { activity ->
                original = checkNotNull(activity.window.callback)
                activity.window.callback =
                    object : Window.Callback by original {
                        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                            val sample = SlashCapture.sample
                            if (
                                event.action == KeyEvent.ACTION_DOWN &&
                                    (event.keyCode == KeyEvent.KEYCODE_ENTER ||
                                        event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) &&
                                    sample?.composing?.invoke() == true
                            ) {
                                sample.mark("imeFinish:${event.keyCode}")
                                val view = checkNotNull(activity.window.decorView.findFocus())
                                val editor =
                                    checkNotNull(view.onCreateInputConnection(EditorInfo()))
                                check(editor.finishComposingText())
                                check(sample.composing?.invoke() == false)
                            }
                            return original.dispatchKeyEvent(event)
                        }
                    }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val cases = listOf("", "review-report-3", "rev", "digest", "rvw", "revz", "aid")
            fun key(code: Int) = instrumentation.sendKeyDownUpSync(code)
            fun take(n: Int, source: Source, q: String, round: Int) {
                val label = "$n-$round-${q.ifEmpty { "bare" }}"
                val probe = SlashCapture.Sample(label, q)
                fun await(gate: CountDownLatch, step: String) {
                    check(gate.await(6, TimeUnit.SECONDS)) {
                        "$label $step failed. Current synthetic input: ${editor(true).text}"
                    }
                }
                val pending = q == "aid"
                instrumentation.onMain {
                    SlashCapture.skills = if (pending) source.loading else source.loaded
                }
                val pre = "go /$q".dropLast(1)
                editor(true, true).text = pre
                editor(true, true, pre)
                device.waitForStableInActiveWindow(stableTimeoutMs = 350).screenshot?.recycle()
                SlashCapture.sample = probe
                try {
                    probe.mark("start")
                    val last = q.lastOrNull()
                    val code =
                        when (last) {
                            null -> KeyEvent.KEYCODE_SLASH
                            '3' -> KeyEvent.KEYCODE_3
                            else -> KeyEvent.KEYCODE_A + (last - 'a')
                        }
                    key(code)
                    await(probe.edit, "edit")
                    await(probe.result, "result")
                    if (pending) {
                        instrumentation.onMain {
                            probe.mark("delivery")
                            SlashCapture.skills = source.loaded
                        }
                        await(probe.late, "mixed")
                    }
                    if (q != "revz") {
                        val expected =
                            when (q) {
                                "aid" -> "review-aid"
                                "review-report-3" -> q
                                else -> "review-report-1"
                            }
                        check(probe.first == expected) {
                            "$label: expected $expected saw ${probe.first}"
                        }
                        key(KeyEvent.KEYCODE_DPAD_DOWN)
                        await(probe.highlighted, "highlight")
                        key(KeyEvent.KEYCODE_ENTER)
                        await(probe.insertion, "insert")
                        editor(true, true, "go /$expected ")
                    } else {
                        check(probe.first == null)
                        editor(true, true, "go /$q")
                    }
                    probe.mark("done")
                } finally {
                    SlashCapture.sample = null
                }
                editor(true, true).text = "go next"
                editor(true, true, "go next")
                check(fixture.inputs.isEmpty())
            }
            try {
                for (n in listOf(32, 3000)) {
                    val source = Source(n)
                    val repo = WorkflowRepository(source, null, scope, { true }, { throw it })
                    instrumentation.onMain { repo.refresh() }
                    runBlocking {
                        withTimeout(5000) {
                            repo.state.first { it.snapshot?.recent?.isNotEmpty() == true }
                        }
                    }
                    instrumentation.onMain {
                        SlashCapture.catalog = repo.composerWorkflowCatalog()
                        SlashCapture.skills = source.loaded
                    }
                    take(n, source, "rev", -1)
                    captureTrace(n) {
                        repeat(4) { round ->
                            for (q in cases.shuffled(Random(round))) take(n, source, q, round)
                        }
                        repeat(4) { round ->
                            val fresh = Source(n)
                            instrumentation.onMain {
                                SlashCapture.catalog = repo.composerWorkflowCatalog()
                                SlashCapture.skills = null
                            }
                            take(n, fresh, "", round + 10)
                        }
                    }
                    if (n == 3000) {
                        editor(true, true).text = "go /rev"
                        editor(true, true, "go /rev")
                        CaptureNavigation(instrumentation)
                            .await(app.pkgSelector().textContains("/review-report-1"))
                        ScreenCapture.takeScreenshot("prefix.png")
                        editor(true, true).text = "go next"
                        editor(true, true, "go next")
                        instrumentation.onMain { SlashCapture.skills = source.loading }
                        editor(true, true).text = "go /aid"
                        CaptureNavigation(instrumentation)
                            .await(app.pkgSelector().textContains("/review-aid"))
                        instrumentation.onMain { SlashCapture.skills = source.loaded }
                        CaptureNavigation(instrumentation)
                            .await(app.pkgSelector().textContains("/aid"))
                        ScreenCapture.takeScreenshot("late.png")
                    }
                }
            } finally {
                instrumentation.onMain {
                    SlashCapture.skills = null
                    SlashCapture.catalog = null
                }
                scenario.onActivity { it.window.callback = original }
                scope.cancel()
            }
        }

    private fun NativeCaseScope.captureTrace(round: Int, block: () -> Unit) {
        val file = "/data/misc/perfetto-traces/slash-${UUID.randomUUID()}.perfetto-trace"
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
                    flush_period_ms: 2500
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
                    TestStorage().openOutputFile("slash-$round.perfetto-trace").use {
                        check(result.copyTo(it) > 0)
                    }
                }
            device.executeShellCommand("rm -f $file")
        }
    }
}

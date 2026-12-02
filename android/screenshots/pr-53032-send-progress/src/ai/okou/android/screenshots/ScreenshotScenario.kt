package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.TextDisposition
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

private const val ExistingProject = "Research"
private const val NewProject = "Launch planning"

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun existingChatShowsSendingAndItsRejectionInPlace() = withScreen("existing") {
        val target = ComposerTarget(CHAT_PERSONAL)
        val gate = latch()
        api.rejectSend = true
        api.beforeSendReturn = { check(gate.await(20, TimeUnit.SECONDS)) }
        find(text("Personal chat")).click()
        val prompt = "Turn the meeting notes into a checklist."
        send(prompt)
        val input = pending(target, prompt)
        ScreenshotCapture.capture("01-existing-chat-sending.png")
        gate.countDown()
        until("The existing chat shows a rejected receipt") {
            state().entry(target).receipt?.let {
                it.eventId == input.eventId && it.disposition == TextDisposition.Rejected
            } == true
        }
        bubble(prompt)
        ScreenshotCapture.capture("02-existing-chat-rejected.png")
    }

    @Test
    fun outsideProjectsUsesTheSameIndicatorWithAndWithoutMotion() = withScreen("outside") {
        val gate = latch()
        api.beforeCreateReturn = { check(gate.await(20, TimeUnit.SECONDS)) }
        find(label(R.string.composer_new)).click()
        val prompt = "Help me plan next week’s interviews."
        send(prompt)
        pending(ComposerTarget(), prompt)
        destination(app.getString(R.string.chat_project_outside), false)
        ScreenshotCapture.capture("03-first-message-outside-projects.png")

        device.executeShellCommand("settings put global animator_duration_scale 0")
        device.waitForIdle()
        bubble(prompt)
        ScreenshotCapture.capture("09-reduced-motion.png")
    }

    @Test
    fun existingProjectKeepsItsDestinationWhileTheFirstMessageSends() = withScreen("project") {
        val gate = latch()
        api.beforeCreateReturn = { check(gate.await(20, TimeUnit.SECONDS)) }
        find(label(R.string.composer_new)).click()
        destination(app.getString(R.string.chat_project_outside), true).click()
        find(text(ExistingProject)).click()
        destination(ExistingProject, true)
        val prompt = "Summarize these customer interviews."
        send(prompt)
        pending(ComposerTarget(), prompt)
        destination(ExistingProject, false)
        ScreenshotCapture.capture("04-first-message-in-project.png")
    }

    @Test
    fun newProjectKeepsOneBubbleThroughBackoffAndConfirmation() = withScreen("new-project") {
        val readGate = latch()
        val historyGate = latch()
        val writes = CopyOnWriteArrayList<String>()
        val reads = CopyOnWriteArrayList<String>()
        val original = api.chats.commandResponse
        api.chats.historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
        api.beforeHistoryReturn = { thread ->
            if (api.created.any { it.getValue("clientThreadId").jsonPrimitive.content == thread })
                check(historyGate.await(35, TimeUnit.SECONDS))
        }
        api.chats.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                request.method == "POST" && path == "/api/chat/events" -> {
                    writes += request.body.clone().readUtf8()
                    if (writes.size == 1)
                        checkNotNull(original(request)).setResponseCode(503)
                            .setHeader("Retry-After", "0")
                    else
                        jsonResponse(
                            """{"error":{"code":"CONFLICT","message":"First input identity is invalid or expired"}}""",
                        ).setResponseCode(409).setHeader("Retry-After", "6")
                }
                request.method == "GET" && path.contains("/inputs/") && path.endsWith("/status") -> {
                    reads += path
                    if (reads.size == 1)
                        jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Chat not found"}}""")
                            .setResponseCode(404)
                    else {
                        check(readGate.await(20, TimeUnit.SECONDS))
                        original(request)
                    }
                }
                else -> original(request)
            }
        }

        openNamedProject()
        val target = ComposerTarget()
        val prompt = "Draft a launch-day checklist."
        send(prompt)
        until("The ambiguous replay leaves the first message in automatic backoff") {
            state().entry(target).pending?.firstInput?.confirmationOnly == true
        }
        val input = pending(target, prompt)
        assertEquals(2, writes.size)
        assertEquals(writes.first(), writes.last())
        assertEquals(1, reads.size)
        destination(NewProject, false)
        ScreenshotCapture.capture("05-new-project-backoff.png")

        val path = "/api/chat-threads/${input.threadId}/inputs/${input.eventId}/status"
        until("The original input status is checked again automatically") { reads.size == 2 }
        assertEquals(listOf(path, path), reads.toList())
        assertEquals(input, pending(target, prompt))
        ScreenshotCapture.capture("06-new-project-checking.png")

        readGate.countDown()
        until("Late confirmation settles the original message") {
            state().entry(ComposerTarget(input.threadId)).receipt?.eventId == input.eventId &&
                state().messagesFor(input.threadId).none { it.sending }
        }
        find(text("New conversation"))
        bubble(prompt)
        assertEquals(2, writes.size)
        assertEquals(setOf(input.eventId), api.inputs.keys)
        assertEquals(1, api.created.size)
        ScreenshotCapture.capture("07-new-project-confirmed.png")
    }

    @Test
    fun aDefinitiveFirstMessageRejectionRestoresItsNamedProjectDraft() =
        withScreen("restore-draft") {
            api.rejectSend = true
            openNamedProject()
            val prompt = "Create a launch plan for the new Project."
            send(prompt)
            find(label(R.string.composer_first_send_rejected))
            destination(NewProject, true)
            assertEquals(prompt, editor().text)
            assertTrue(api.created.isEmpty())
            assertTrue(api.inputs.isEmpty())
            ScreenshotCapture.capture("08-first-message-draft-restored.png")
        }

    private class Screen(
        val app: TestOkouApplication,
        val device: UiDevice,
        val api: ComposerApiFixture,
        private val activity: ActivityScenario<MainActivity>,
        private val gates: MutableList<CountDownLatch>,
    ) {
        fun state(): ComposerState {
            var state: ComposerState? = null
            activity.onActivity {
                state = ViewModelProvider(it)[SessionModel::class.java]
                    .uiState.value.ready?.composer?.uiState?.value
            }
            return checkNotNull(state)
        }

        fun until(description: String, predicate: () -> Boolean) {
            assertTrue(description, device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = predicate()
            }, 10_000))
        }

        fun latch() = CountDownLatch(1).also { gates += it }
        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }

        fun text(value: String) = By.pkg(app.packageName).text(value)
        fun label(id: Int) = text(app.getString(id))
        fun editor() = find(By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true))

        fun destination(name: String, enabled: Boolean) =
            find(By.pkg(app.packageName)
                .hasChild(By.desc("${app.getString(R.string.composer_send_to)} $name"))
                .enabled(enabled))

        fun openNamedProject() {
            find(label(R.string.composer_new)).click()
            destination(app.getString(R.string.chat_project_outside), true).click()
            find(label(R.string.chat_project_create)).click()
            editor().text = NewProject
            find(label(R.string.composer_use_project_name)).click()
            destination(NewProject, true)
        }

        fun send(prompt: String) {
            editor().text = prompt
            find(By.pkg(app.packageName).desc(app.getString(R.string.composer_send)).enabled(true))
                .click()
        }

        fun bubble(prompt: String) {
            val matching = By.pkg(app.packageName)
                .text(Pattern.compile(Pattern.quote(prompt) + "\\n*"))
            find(matching)
            assertEquals(1, device.findObjects(matching).size)
        }

        fun pending(target: ComposerTarget, prompt: String): ai.okou.android.chat.PendingText {
            until("One local preview is still sending") {
                val state = state()
                val input = state.entry(target).pending ?: return@until false
                state.messagesFor(input.threadId).count { it.eventId == input.eventId && it.sending } == 1
            }
            bubble(prompt)
            return checkNotNull(state().entry(target).pending)
        }
    }

    private fun withScreen(name: String, run: Screen.() -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "send-progress-$name").toFile()
        val journal = ComposerJournalStore(app, directory)
        val api = ComposerApiFixture()
        val gates = mutableListOf<CountDownLatch>()
        val jobs = mutableListOf<Job>()
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null

        fun overrideOf(setting: String) =
            device.executeShellCommand("wm $setting").lineSequence()
                .firstOrNull { it.startsWith("Override ") }?.substringAfter(": ")?.trim()

        val size = overrideOf("size")
        val density = overrideOf("density")
        val night = device.executeShellCommand("cmd uimode night").substringAfter(':').trim()
        val duration = device.executeShellCommand("settings get global animator_duration_scale").trim()

        api.chats.projects = {
            jsonResponse(
                """{"projects":[{"id":"$CHAT_PROJECT","name":"$ExistingProject","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}""",
            )
        }
        app.chatService = api.service
        app.composerService = api.service
        app.journalStore = journal
        auth.state.value = testAuthenticationState(user = "send-progress-${UUID.randomUUID()}")
        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size 412x892")
            device.executeShellCommand("cmd uimode night no")
            device.executeShellCommand("settings put global animator_duration_scale 1")
            val opened = ActivityScenario.launch(MainActivity::class.java)
            activity = opened
            device.awaitChatList(app)
            val screen = Screen(app, device, api, opened, gates)
            screen.until("The authorized workspace is visible at 412dp in light mode") {
                var ready = false
                opened.onActivity {
                    val state = ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready
                    val light =
                        it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                            Configuration.UI_MODE_NIGHT_NO
                    if (state != null && light && device.displayWidth == 412 &&
                        app.resources.displayMetrics.densityDpi == 160) {
                        jobs += checkNotNull(state.composer.viewModelScope.coroutineContext[Job])
                        jobs += checkNotNull(state.chats.viewModelScope.coroutineContext[Job])
                        ready = true
                    }
                }
                ready
            }
            screen.run()
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("failure-$name.png")
                TestStorage().openOutputFile("failure-$name.xml").use { device.dumpWindowHierarchy(it) }
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            gates.forEach { it.countDown() }
            for (cleanup in listOf<() -> Unit>(
                { activity?.close() },
                { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } },
                { runBlocking { journal.close() } },
                { api.close() },
                { cache.restore() },
                { app.restoreApiPreferences(preferences) },
                {
                    app.chatService = oldChats
                    app.composerService = oldComposer
                    app.journalStore = oldJournal
                    auth.state.value = oldAuth
                },
                { check(directory.deleteRecursively()) },
                { device.executeShellCommand("cmd uimode night $night") },
                { device.executeShellCommand("wm density ${density ?: "reset"}") },
                { device.executeShellCommand("wm size ${size ?: "reset"}") },
                {
                    if (duration == "null")
                        device.executeShellCommand("settings delete global animator_duration_scale")
                    else if (duration.toFloatOrNull() != null)
                        device.executeShellCommand("settings put global animator_duration_scale $duration")
                },
            )) {
                try {
                    cleanup()
                } catch (error: Throwable) {
                    failures += error
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

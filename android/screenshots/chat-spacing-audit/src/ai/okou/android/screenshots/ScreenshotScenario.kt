package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.file.Files
import java.util.UUID
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val Reply = "The release is ready. The checklist is up to date."
private const val Prompt = "Draft a release checklist"

private enum class State {
    Complete, Queued, Working, Replying, Stopped, Failed,
}

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun phone() = capture("01-phone.png", State.Complete, keyboard = true)

    @Test
    fun wide() = capture("03-wide.png", State.Complete, screen = "760x892")

    @Test
    fun twoPanes() = capture("12-two-panes.png", State.Complete, screen = "1000x892")

    @Test
    fun short() = capture("04-short.png", State.Complete, screen = "440x460")

    @Test
    fun queued() = capture("05-queued.png", State.Queued)

    @Test
    fun working() = capture("06-working.png", State.Working)

    @Test
    fun replying() = capture("07-replying.png", State.Replying)

    @Test
    fun stopped() = capture("08-stopped.png", State.Stopped)

    @Test
    fun failed() = capture("09-failed.png", State.Failed)

    @Test
    fun large() = capture("10-large-text.png", State.Complete, largeText = true)

    private fun capture(
        file: String,
        state: State,
        screen: String = "440x892",
        largeText: Boolean = false,
        keyboard: Boolean = false,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldIdentity = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "reply-finish").toFile()
        val journal = ComposerJournalStore(app, directory)
        val requested = CountDownLatch(1)
        val oldZone = TimeZone.getDefault()
        val oldFontScale = device.executeShellCommand("settings get system font_scale").trim()
        val oldHardwareKeyboard = device.executeShellCommand(
            "settings get secure show_ime_with_hard_keyboard",
        ).trim()
        val oldHourCycle = device.executeShellCommand("settings get system time_12_24").trim()
        val oldNight = device.executeShellCommand("cmd uimode night").substringAfter(':').trim()
        fun originalOverride(which: String): String =
            device.executeShellCommand("wm $which").lineSequence()
                .firstOrNull { it.startsWith("Override ") }?.substringAfter(": ")?.trim() ?: "reset"
        val oldSize = originalOverride("size")
        val oldDensity = originalOverride("density")
        val jobs = mutableListOf<Job>()
        val api = ComposerApiFixture(simulateHistory = false)
        app.chatService = api.service
        app.composerService = api.service
        app.journalStore = journal
        auth.state.value = testAuthenticationState(user = "reply-finish-${UUID.randomUUID()}")
        val input = "88888888-1111-4888-8888-000000000001"
        val reply = if (state == State.Complete && !largeText && screen != "440x460") {
            "$Reply\n\n**Validation** passed for the Android and API builds.\n\n" +
                "- Confirm the release date.\n- Share the notes with the team.\n\n" +
                "```bash\ngit status --short\n```"
        } else Reply
        api.chats.setHistoryEvents(CHAT_PERSONAL, buildList {
            if (state != State.Complete) {
                // The visual gap is measurable only when the transcript fills the viewport.
                val priorRun = "88888888-2222-4888-8888-000000000001"
                val priorReply = (1..15).joinToString("\n\n") {
                    "Release note $it describes a reviewed change in the Android or API build. " +
                        "The latest checklist is recorded in the next message."
                }
                add(historyEventWire("88888888-2222-4888-8888-000000000002", 1, type = "input.prompt",
                    payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Review the release notes."}]}}""",
                    run = priorRun, createdAt = "2026-12-01T16:50:06Z"))
                add(historyEventWire("88888888-2222-4888-8888-000000000003", 2,
                    payload = """{"content":${JsonPrimitive(priorReply)}}""",
                    run = priorRun, createdAt = "2026-12-01T16:51:00Z"))
                add(historyEventWire("88888888-2222-4888-8888-000000000004", 3,
                    type = "run.completed", payload = "null",
                    run = priorRun, createdAt = "2026-12-01T16:51:01Z"))
            }
            add(historyEventWire(input, 4, type = "input.prompt",
                payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Can we ship the release?"}]}}""",
                run = if (state == State.Queued) null else ai.okou.android.HISTORY_RUN,
                createdAt = "2026-12-01T16:54:06Z"))
            if (state == State.Complete || state == State.Replying || state == State.Stopped) {
                add(historyEventWire("88888888-1111-4888-8888-000000000002", 5,
                    payload = """{"content":${JsonPrimitive(reply)}}""", createdAt = "2026-12-01T16:54:53Z"))
            }
            when (state) {
                State.Complete, State.Stopped ->
                    add(historyEventWire("88888888-1111-4888-8888-000000000003", 6,
                        type = if (state == State.Complete) "run.completed" else "run.cancelled",
                        payload = "null", createdAt = "2026-12-01T16:55:00Z"))
                State.Failed -> add(RecoveryApiFixture.failure(reason = "unknown", seq = 5))
                else -> Unit
            }
        })
        api.chats.followup = {
            requested.countDown()
            jsonResponse("""{"userEventId":"$input","followup":{"prompt":"$Prompt","kind":"talk"},"status":"available"}""")
        }
        var activity: ActivityScenario<MainActivity>? = null
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            device.executeShellCommand("settings put secure show_ime_with_hard_keyboard 1")
            device.executeShellCommand("settings put system time_12_24 ${if (largeText) 12 else 24}")
            device.executeShellCommand("settings put system font_scale ${if (largeText) 2.0 else 1.0}")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size $screen")
            device.executeShellCommand("cmd uimode night yes")
            val opened = ActivityScenario.launch(MainActivity::class.java)
            activity = opened
            device.awaitChatList(app)
            opened.onActivity {
                val ready = checkNotNull(ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready)
                jobs += checkNotNull(ready.chats.viewModelScope.coroutineContext[Job])
                jobs += checkNotNull(ready.composer.viewModelScope.coroutineContext[Job])
            }
            val chat = By.pkg(app.packageName).text("Personal chat")
            checkNotNull(device.wait(Until.findObject(chat), 10_000)).click()
            fun visible(value: String) {
                assertTrue("Expected visible text containing $value",
                    device.wait(Until.hasObject(By.pkg(app.packageName).textContains(value)), 10_000))
            }
            val stop = By.pkg(app.packageName).desc(app.getString(R.string.controls_stop))
            when (state) {
                State.Complete -> {
                    assertTrue(requested.await(10, TimeUnit.SECONDS))
                    visible(Prompt)
                    visible(Reply)
                }
                State.Queued -> visible("Waiting to start")
                State.Working -> {
                    visible("Working")
                    assertTrue(device.wait(Until.hasObject(stop), 10_000))
                }
                State.Replying -> {
                    visible(Reply)
                    assertTrue(device.wait(Until.hasObject(stop), 10_000))
                }
                State.Stopped -> visible("Stopped")
                State.Failed -> visible("This run couldn")
            }
            ScreenshotCapture.capture(file)
            if (state == State.Working) {
                val h = device.displayHeight
                val x = device.displayWidth / 2
                assertTrue(device.swipe(x, h / 4, x, h * 3 / 4, 24))
                assertTrue("Stop did not move to the top bar", device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice): Boolean =
                            (device.findObject(stop)?.visibleBounds?.bottom ?: h) < h / 5
                    },
                    5_000,
                ))
                ScreenshotCapture.capture("13-toolbar-stop.png")
            }
            if (keyboard) {
                val editorSelector = By.pkg(app.packageName).clazz("android.widget.EditText")
                val editor = checkNotNull(device.findObject(editorSelector))
                editor.click()
                editor.text = "First line"
                assertTrue("Keyboard did not open", device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice): Boolean {
                            var shown = false
                            opened.onActivity {
                                shown = ViewCompat.getRootWindowInsets(it.window.decorView)
                                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                            }
                            return shown
                        }
                    },
                    10_000,
                ))
                ScreenshotCapture.capture("02-keyboard.png")
                val draft = "First line\nSecond line"
                checkNotNull(device.findObject(editorSelector)).text = draft
                visible("Second line")
                ScreenshotCapture.capture("11-multiline-input.png")
            }
        } finally {
            activity?.close()
            try {
                runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } }
            } finally {
                runBlocking { journal.close() }
                api.close()
                cache.restore()
                app.restoreApiPreferences(preferences)
                app.chatService = oldChats
                app.composerService = oldComposer
                app.journalStore = oldJournal
                auth.state.value = oldIdentity
                directory.deleteRecursively()
                TimeZone.setDefault(oldZone)
                device.executeShellCommand("wm size $oldSize")
                device.executeShellCommand("wm density $oldDensity")
                device.executeShellCommand("cmd uimode night $oldNight")
                fun restore(setting: String, previous: String, namespace: String = "system") {
                    if (previous == "null") device.executeShellCommand("settings delete $namespace $setting")
                    else device.executeShellCommand("settings put $namespace $setting $previous")
                }
                restore("show_ime_with_hard_keyboard", oldHardwareKeyboard, namespace = "secure")
                restore("font_scale", oldFontScale)
                restore("time_12_24", oldHourCycle)
            }
        }
    }
}

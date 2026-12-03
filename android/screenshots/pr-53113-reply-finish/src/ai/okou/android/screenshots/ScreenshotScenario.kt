package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val Prompt = "Draft a checklist for the release"
private const val Reply = "The release is ready. The checklist is up to date."

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun aLateSuggestionKeepsTheReplyAndFocusedDraft() = capture(largeText = false) { device, app, release ->
        val draft = By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true)
        val suggestion = By.pkg(app.packageName).text(Prompt)
        ScreenshotCapture.capture("01-waiting.png")
        val editor = checkNotNull(device.wait(Until.findObject(draft), 5_000))
        editor.click()
        editor.text = "Keep this draft"
        val focused = By.pkg(app.packageName).clazz("android.widget.EditText").focused(true)
        assertTrue(device.wait(Until.hasObject(focused), 5_000))
        release.countDown()
        val action = checkNotNull(device.wait(Until.findObject(suggestion), 5_000))
        assertEquals("Keep this draft", checkNotNull(device.findObject(focused)).text)
        ScreenshotCapture.capture("02-followup.png")
        action.click()
        val inserted = By.pkg(app.packageName).clazz("android.widget.EditText")
            .focused(true).textContains(Prompt)
        assertTrue(device.wait(Until.hasObject(inserted), 5_000))
        assertTrue(checkNotNull(device.findObject(inserted)).text.contains("Keep this draft"))
    }

    @Test
    fun aSingleReplyAtLargeTextShowsTheFinishTimeWithoutASuggestion() =
        capture(largeText = true) { _, _, _ ->
            ScreenshotCapture.capture("03-large-text-single-reply.png")
        }

    private fun capture(
        largeText: Boolean,
        captureVisible: (UiDevice, TestOkouApplication, CountDownLatch) -> Unit,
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
        val release = CountDownLatch(1)
        val requested = CountDownLatch(1)
        val oldZone = TimeZone.getDefault()
        val oldFontScale = device.executeShellCommand("settings get system font_scale").trim()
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
        api.chats.setHistoryEvents(CHAT_PERSONAL, buildList {
            add(historyEventWire(input, 1, type = "input.prompt",
                payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Can we ship the release?"}]}}""",
                createdAt = "2026-12-01T16:54:06Z"))
            if (!largeText) {
                add(historyEventWire("88888888-1111-4888-8888-000000000002", 2,
                    payload = """{"content":"I checked the release checklist."}""",
                    createdAt = "2026-12-01T16:54:15Z"))
            }
            add(historyEventWire("88888888-1111-4888-8888-000000000003", 3,
                payload = """{"content":"$Reply"}""", createdAt = "2026-12-01T16:54:53Z"))
            add(historyEventWire("88888888-1111-4888-8888-000000000004", 4,
                type = "run.completed", payload = "null", createdAt = "2026-12-01T16:55:00Z"))
        })
        api.chats.followup = {
            requested.countDown()
            if (largeText) {
                jsonResponse("""{"userEventId":"$input","followup":null,"status":"unavailable"}""")
            } else {
                check(release.await(25, TimeUnit.SECONDS))
                jsonResponse("""{"userEventId":"$input","followup":{"prompt":"$Prompt","kind":"talk"},"status":"available"}""")
            }
        }
        var activity: ActivityScenario<MainActivity>? = null
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            device.executeShellCommand("settings put system time_12_24 ${if (largeText) 12 else 24}")
            device.executeShellCommand("settings put system font_scale ${if (largeText) 2.0 else 1.0}")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size ${if (largeText) "320x892" else "440x892"}")
            device.executeShellCommand("cmd uimode night ${if (largeText) "yes" else "no"}")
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
            val summary = By.pkg(app.packageName).textContains("Worked for 54 sec")
            assertTrue(device.wait(Until.hasObject(summary), 10_000))
            val hour = if (largeText) "12:55" else "00:55"
            val time = By.pkg(app.packageName).textContains(hour)
            assertTrue(device.wait(Until.hasObject(time), 10_000))
            assertTrue(requested.await(10, TimeUnit.SECONDS))
            assertTrue(device.wait(Until.hasObject(By.pkg(app.packageName).textContains(Reply)), 5_000))
            captureVisible(device, app, release)
        } finally {
            release.countDown()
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
                fun restore(setting: String, previous: String) {
                    if (previous == "null") device.executeShellCommand("settings delete system $setting")
                    else device.executeShellCommand("settings put system $setting $previous")
                }
                restore("font_scale", oldFontScale)
                restore("time_12_24", oldHourCycle)
            }
        }
    }
}

package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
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
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

private const val LongName =
    "Research notes for the winter customer interviews and the international launch next spring"

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun projectDestinationUsesTheRealComposerAndIme() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory =
            Files.createTempDirectory(app.cacheDir.toPath(), "project-destination").toFile()
        val journal = ComposerJournalStore(app, directory)
        val api = ComposerApiFixture()
        val send = CountDownLatch(1)
        val second = UUID.randomUUID().toString()
        api.beforeSendReturn = { send.await() }
        api.beforeInputStatusReturn = { send.await() }
        api.beforeHistoryReturn = { threadId ->
            if (api.created.any { it.getValue("clientThreadId").jsonPrimitive.content == threadId })
                send.await()
        }
        val historyCatchUp = api.chats.historyCatchUp
        api.chats.historyCatchUp = {
            if (send.count != 0L) jsonResponse("""{"events":{},"notFoundThreads":[]}""")
            else historyCatchUp(it)
        }
        api.chats.projects = {
            jsonResponse(
                """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"},{"id":"$second","name":"$LongName","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}""",
            )
        }
        app.chatService = api.service
        app.composerService = api.service
        app.journalStore = journal
        auth.state.value =
            testAuthenticationState(user = "project-destination-${UUID.randomUUID()}")
        var scenario: ActivityScenario<MainActivity>? = null
        val jobs = mutableListOf<Job>()
        val failures = mutableListOf<Throwable>()
        fun displayOverride(setting: String): String? =
            device
                .executeShellCommand("wm $setting")
                .lineSequence()
                .firstOrNull { it.startsWith("Override ") }
                ?.substringAfter(": ")
                ?.trim()

        val savedSize = displayOverride("size")
        val savedDensity = displayOverride("density")

        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun text(value: String) = find(By.pkg(app.packageName).text(value))
        fun editor() = find(By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true))
        fun waitFor(description: String, predicate: () -> Boolean) {
            assertTrue(
                description,
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice) = predicate()
                    },
                    10_000,
                ),
            )
        }
        fun focusedIme(visible: Boolean) {
            waitFor("Expected IME visibility $visible") {
                var current = false
                checkNotNull(scenario).onActivity {
                    current =
                        ViewCompat.getRootWindowInsets(it.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                current == visible
            }
        }
        fun findInput(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.packageName == app.packageName && node.className == "android.widget.EditText")
                return node
            for (index in 0 until node.childCount) {
                val match = node.getChild(index)?.let(::findInput)
                if (match != null) return match
            }
            return null
        }
        fun inputLabels(node: AccessibilityNodeInfo): List<String> = buildList {
            node.contentDescription?.toString()?.let(::add)
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { addAll(inputLabels(it)) }
            }
        }
        fun destination(name: String?) {
            val label = app.getString(R.string.composer_message)
            val expected =
                name?.let {
                    app.getString(R.string.composer_project_destination, label, it)
                } ?: label
            var observed = emptyList<String>()
            try {
                waitFor("Expected editor description $expected") {
                    val input = instrumentation.uiAutomation.rootInActiveWindow?.let(::findInput)
                    observed = input?.let(::inputLabels).orEmpty()
                    expected in observed
                }
            } catch (error: AssertionError) {
                throw AssertionError(
                    "Expected editor description $expected, observed $observed",
                    error,
                )
            }
        }
        fun openProject(name: String) {
            text(name).longClick()
            text(app.getString(R.string.composer_new_project)).click()
            editor().click()
            focusedIme(true)
            destination(name)
        }
        fun goBackToList() {
            assertTrue(device.pressBack())
            focusedIme(false)
            find(By.pkg(app.packageName).desc(app.getString(R.string.back))).click()
            device.awaitChatList(app)
        }

        try {
            device.executeShellCommand("wm size 412x892")
            device.executeShellCommand("wm density 160")
            waitFor("The emulator matches the reference window") {
                device.displayWidth == 412 &&
                    device.displayHeight == 892 &&
                    app.resources.displayMetrics.densityDpi == 160
            }
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            scenario.onActivity {
                val session =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                jobs += checkNotNull(session.composer.viewModelScope.coroutineContext[Job])
                jobs += checkNotNull(session.chats.viewModelScope.coroutineContext[Job])
            }
            text(app.getString(R.string.composer_new)).click()
            editor().click()
            focusedIme(true)
            destination(null)
            ScreenshotCapture.capture("workspace-keyboard.png")

            goBackToList()
            openProject(LongName)
            ScreenshotCapture.capture("project-long-name.png")

            goBackToList()
            openProject("Research")
            ScreenshotCapture.capture("project-keyboard.png")
            val prompt = "Prepare the launch review"
            editor().text = prompt
            find(By.pkg(app.packageName).desc(app.getString(R.string.composer_send)).enabled(true))
                .click()
            text(prompt)
            waitFor("The first input reached the fixture") { api.inputs.size == 1 }
            assertEquals(
                CHAT_PROJECT,
                api.created.single().getValue("projectId").jsonPrimitive.content,
            )
            val followup = "Check the briefing notes"
            editor().click()
            editor().text = followup
            focusedIme(true)
            destination("Research")
            val pending = editor().visibleBounds
            ScreenshotCapture.capture("project-pending.png")

            send.countDown()
            text("New conversation")
            destination(null)
            focusedIme(true)
            assertTrue(editor().isFocused)
            assertEquals(followup, editor().text)
            assertEquals(pending, editor().visibleBounds)
            text("Research")
            ScreenshotCapture.capture("project-confirmed.png")
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("failure.png")
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            send.countDown()
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } },
                    { runBlocking { journal.close() } },
                    { api.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    {
                        app.chatService = oldChat
                        app.composerService = oldComposer
                        app.journalStore = oldJournal
                        auth.state.value = oldAuth
                    },
                    { check(directory.deleteRecursively()) },
                    { device.executeShellCommand("wm density ${savedDensity ?: "reset"}") },
                    { device.executeShellCommand("wm size ${savedSize ?: "reset"}") },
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

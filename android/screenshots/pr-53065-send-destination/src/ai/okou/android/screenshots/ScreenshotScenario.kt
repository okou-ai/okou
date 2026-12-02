package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.FIRST_SUGGESTION_TITLE
import ai.okou.android.ForYouApiFixture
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
import android.content.res.Configuration
import android.view.WindowInsets
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

private const val LongProject =
    "Research notes for the winter customer interviews and the international launch next spring"
private const val PendingProject = "Launch planning"

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun newChatLight() =
        withWorkspace("new-chat-light") {
            openNewChat()
            destination(outside, enabled = true)
            ScreenshotCapture.capture("new-chat-outside-light.png")

            destination(outside, enabled = true).click()
            find(text(R.string.chat_project_create)).click()
            find(By.pkg(app.packageName).clazz("android.widget.EditText")).text = PendingProject
            find(text(R.string.composer_use_project_name)).click()
            destination(PendingProject, enabled = true)
            ScreenshotCapture.capture("new-chat-pending-light.png")

            val release = CountDownLatch(1)
            feed.composer.rejectSend = true
            feed.composer.beforeSendReturn = { check(release.await(20, TimeUnit.SECONDS)) }
            try {
                find(editor(R.string.composer_message, PendingProject)).text =
                    "Keep the selected destination"
                find(description(R.string.composer_send).enabled(true)).click()
                val locked = destination(PendingProject, enabled = false)
                locked.click()
                assertFalse(device.hasObject(text(R.string.chat_project_create)))
                ScreenshotCapture.capture("new-chat-locked-light.png")
            } finally {
                release.countDown()
            }
            destination(PendingProject, enabled = true)
        }

    @Test
    fun longProjectInShortDarkWindow() =
        withWorkspace("new-chat-dark", compact = true) {
            openNewChat()
            destination(outside, enabled = true).click()
            find(By.pkg(app.packageName).text(LongProject)).click()
            destination(LongProject, enabled = true)
            find(editor(R.string.composer_message, LongProject))
            ScreenshotCapture.capture("new-chat-long-dark-short.png")
        }

    @Test
    fun forYouExistingChatLight() =
        withWorkspace("for-you-light") {
            captureDirection("Personal chat", "for-you-existing-light.png")
        }

    @Test
    fun forYouNewChatInShortDarkWindow() =
        withWorkspace(
            "for-you-dark",
            compact = true,
            newDirection = true,
        ) {
            captureDirection(
                app.getString(R.string.composer_new),
                "for-you-new-dark-short.png",
                keepKeyboard = false,
            )
        }

    private class Workspace(
        val app: TestOkouApplication,
        val device: UiDevice,
        val feed: ForYouApiFixture,
        val scenario: ActivityScenario<MainActivity>,
    ) {
        val outside
            get() = app.getString(R.string.chat_project_outside)

        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }

        fun text(id: Int) = By.pkg(app.packageName).text(app.getString(id))

        fun description(id: Int) = By.pkg(app.packageName).desc(app.getString(id))

        fun destination(name: String, enabled: Boolean) =
            find(
                    By.pkg(app.packageName)
                        .clazz("android.widget.Button")
                        .desc(sendTo(name))
                        .enabled(enabled),
                )
                .also {
                    assertFalse(it.isCheckable)
                    if (enabled) assertTrue(it.isClickable) else assertFalse(it.isClickable)
                }

        private fun sendTo(name: String) = "${app.getString(R.string.composer_send_to)} $name"

        fun editor(prompt: Int, name: String) =
            By.pkg(app.packageName)
                .clazz("android.widget.EditText")
                .hasChild(
                    By.desc(
                        app.getString(
                            R.string.composer_project_destination,
                            app.getString(prompt),
                            name,
                        ),
                    ),
                )

        fun openNewChat() = find(text(R.string.composer_new).enabled(true)).click()

        fun awaitIme(visible: Boolean) {
            val condition =
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice): Boolean {
                        var matches = false
                        scenario.onActivity {
                            matches =
                                it.window.decorView.rootWindowInsets?.isVisible(
                                    WindowInsets.Type.ime(),
                                ) == visible
                        }
                        return matches
                    }
                }
            assertTrue("Expected keyboard visibility $visible", device.wait(condition, 10_000))
        }

        fun captureDirection(name: String, image: String, keepKeyboard: Boolean = true) {
            find(text(R.string.for_you)).click()
            find(By.pkg(app.packageName).text(FIRST_SUGGESTION_TITLE))
            val direction = text(R.string.for_you_write)
            repeat(4) {
                if (!device.hasObject(direction))
                    find(By.pkg(app.packageName).scrollable(true)).scroll(Direction.DOWN, 0.75f)
            }
            find(direction).click()
            awaitIme(visible = true)
            if (!keepKeyboard) {
                device.pressBack()
                awaitIme(visible = false)
            }
            find(editor(R.string.for_you_note, name))
            val close = find(description(R.string.for_you_hide_editor).enabled(true))
            assertFalse(device.hasObject(By.pkg(app.packageName).desc(sendTo(name))))
            ScreenshotCapture.capture(image)
            close.click()
            assertTrue(device.wait(Until.gone(editor(R.string.for_you_note, name)), 10_000))
        }
    }

    private fun withWorkspace(
        name: String,
        compact: Boolean = false,
        newDirection: Boolean = false,
        exercise: Workspace.() -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldFeed = app.forYouService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory =
            Files.createTempDirectory(app.cacheDir.toPath(), "destination-$name-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val feed = ForYouApiFixture()
        val failures = mutableListOf<Throwable>()

        fun shell(command: String) = device.executeShellCommand(command).trim()
        fun overrideOf(setting: String) =
            shell("wm $setting")
                .lineSequence()
                .firstOrNull { it.startsWith("Override ") }
                ?.substringAfter(": ")
        fun restoreSetting(namespace: String, setting: String, value: String) {
            if (value == "null") shell("settings delete $namespace $setting")
            else shell("settings put $namespace $setting $value")
        }

        val size = overrideOf("size")
        val density = overrideOf("density")
        val night = shell("cmd uimode night").substringAfter(':').trim()
        val scale = shell("settings get system font_scale")
        val softKeyboard = shell("settings get secure show_ime_with_hard_keyboard")
        val jobs = mutableListOf<Job>()
        var scenario: ActivityScenario<MainActivity>? = null

        if (newDirection) feed.firstDirectionThread = null
        feed.composer.chats.projects = {
            jsonResponse(
                """{"projects":[{"id":"$CHAT_PROJECT","name":"$LongProject","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}""",
            )
        }
        try {
            shell("wm density 160")
            shell(if (compact) "wm size 440x470" else "wm size 412x892")
            shell(if (compact) "cmd uimode night yes" else "cmd uimode night no")
            shell(
                if (compact) "settings put system font_scale 2.0"
                else "settings put system font_scale 1.0",
            )
            shell("settings put secure show_ime_with_hard_keyboard 1")
            app.chatService = feed.composer.service
            app.composerService = feed.composer.service
            app.forYouService = feed.service
            app.journalStore = journal
            auth.state.value =
                testAuthenticationState(user = "send-destination-${UUID.randomUUID()}")
            val opened = ActivityScenario.launch(MainActivity::class.java)
            scenario = opened
            device.awaitChatList(app)
            opened.onActivity {
                val config = it.resources.configuration
                val nightMode = config.uiMode and Configuration.UI_MODE_NIGHT_MASK
                assertTrue(if (compact) config.fontScale >= 2f else config.fontScale == 1f)
                assertTrue(
                    nightMode ==
                        if (compact) Configuration.UI_MODE_NIGHT_YES
                        else Configuration.UI_MODE_NIGHT_NO,
                )
            }
            Workspace(app, device, feed, opened).exercise()
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("failure-$name.png")
                TestStorage().openOutputFile("failure-$name.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    {
                        scenario?.onActivity {
                            val ready =
                                ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready
                            jobs +=
                                listOfNotNull(
                                    ready?.chats?.viewModelScope?.coroutineContext?.get(Job),
                                    ready?.composer?.viewModelScope?.coroutineContext?.get(Job),
                                    ready?.forYou?.viewModelScope?.coroutineContext?.get(Job),
                                )
                        }
                    },
                    { scenario?.close() },
                    { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } },
                    { runBlocking { journal.close() } },
                    { feed.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    {
                        app.chatService = oldChats
                        app.composerService = oldComposer
                        app.forYouService = oldFeed
                        app.journalStore = oldJournal
                        auth.state.value = oldAuth
                    },
                    { check(directory.deleteRecursively()) },
                    { shell("cmd uimode night $night") },
                    { shell("wm density ${density ?: "reset"}") },
                    { shell("wm size ${size ?: "reset"}") },
                    { restoreSetting("system", "font_scale", scale) },
                    { restoreSetting("secure", "show_ime_with_hard_keyboard", softKeyboard) },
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

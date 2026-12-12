package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun chatModel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "model-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val fixture = ComposerApiFixture()
        DefaultModelApiFixture(fixture.chats, gptLabel = "GPT 6.2 Sol")
        val projectEvent =
            chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 23,
                    thread = CHAT_IN_PROJECT,
                    extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    title = "设置",
                )
                .replace("\"selectedModel\":null", "\"selectedModel\":\"gpt-test\"")
        fixture.chats.projects = {
            jsonResponse(
                """{"projects":[{"id":"$CHAT_PROJECT","name":"Okou Android","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}""",
            )
        }
        fixture.chats.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                jsonResponse("""{"events":[$projectEvent],"hasMore":false}""")
            } else jsonResponse("""{"events":[],"hasMore":false}""")
        }
        val device = UiDevice.getInstance(instrumentation)
        val nav = ScreenshotNavigation(instrumentation)
        val previousScale = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()
        var scenario: ActivityScenario<MainActivity>? = null
        var composerJob: Job? = null
        var listJob: Job? = null
        fun text(label: String) = nav.await(By.pkg(app.packageName).text(label))
        fun editor() = nav.await(By.pkg(app.packageName).clazz("android.widget.EditText"))
        fun model() = nav.await(By.descContains("Model, GPT 6.2 Sol"))
        fun capture(name: String) {
            device.waitForIdle()
            ScreenshotCapture.capture(name)
        }
        val originalSize =
            device
                .executeShellCommand("wm size")
                .substringAfter("Override size: ", "")
                .trim()
                .ifEmpty { "reset" }
        val originalDensity =
            device
                .executeShellCommand("wm density")
                .substringAfter("Override density: ", "")
                .trim()
                .ifEmpty { "reset" }
        val night =
            device.executeShellCommand("cmd uimode night").substringAfter("Night mode: ").trim()
        fun configure(width: Int, scale: Float, dark: Boolean) {
            device.executeShellCommand("wm size ${width * 3}x2220")
            device.executeShellCommand("wm density 480")
            device.executeShellCommand("settings put system font_scale $scale")
            device.executeShellCommand("cmd uimode night " + if (dark) "yes" else "no")
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(value: UiDevice): Boolean {
                            val c = app.resources.configuration
                            return c.screenWidthDp == width &&
                                c.fontScale == scale &&
                                c.isNightModeActive == dark
                        }
                    },
                    10000,
                ),
            ) {
                app.resources.configuration.toString()
            }
        }
        fun press(name: String) {
            val bounds = model().visibleBounds
            val start = SystemClock.uptimeMillis()
            fun touch(action: Int) {
                val event =
                    MotionEvent.obtain(
                        start,
                        SystemClock.uptimeMillis(),
                        action,
                        bounds.exactCenterX(),
                        bounds.exactCenterY(),
                        0,
                    )
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try {
                    check(instrumentation.uiAutomation.injectInputEvent(event, true))
                } finally {
                    event.recycle()
                }
            }
            touch(MotionEvent.ACTION_DOWN)
            try {
                capture(name)
            } finally {
                touch(MotionEvent.ACTION_CANCEL)
            }
        }
        try {
            check(night in setOf("no", "yes", "auto", "custom")) { night }
            configure(360, 1f, false)
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.journalStore = journal
            auth.state.value = testAuthenticationState()
            scenario = ActivityScenario.launch(MainActivity::class.java)
            text("Okou Android")
            scenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                listJob = ready.chats.viewModelScope.coroutineContext[Job]
            }
            if (!device.hasObject(By.text("设置"))) text("Okou Android").click()
            text("设置").click()
            editor()
            nav.await(By.descContains("Model, GPT 6.2 Sol")) { it.isEnabled }
            capture("light.png")
            press("light-press.png")
            configure(360, 1f, true)
            editor()
            model()
            capture("dark.png")
            press("dark-press.png")
            configure(320, 1f, true)
            editor()
            model()
            capture("compact.png")
            configure(320, 1.3f, true)
            editor()
            model()
            capture("overflow.png")
            configure(320, 2f, true)
            editor()
            model()
            capture("large.png")
            model().click()
            text("Claude Sonnet 5")
            capture("picker.png")
        } catch (error: Throwable) {
            failures += error
            try {
                takeScreenshot().writeToTestStorage("model-failure.png")
                val tree = ByteArrayOutputStream()
                device.dumpWindowHierarchy(tree)
                println(tree.toString().chunked(3000).joinToString("\n"))
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { device.executeShellCommand("wm size $originalSize") },
                    { device.executeShellCommand("wm density $originalDensity") },
                    {
                        if (night in setOf("no", "yes", "auto", "custom"))
                            device.executeShellCommand("cmd uimode night $night")
                    },
                    {
                        device.executeShellCommand(
                            if (previousScale == "null") "settings delete system font_scale"
                            else "settings put system font_scale $previousScale",
                        )
                    },
                    {
                        runBlocking {
                            withTimeout(10000) {
                                composerJob?.join()
                                listJob?.join()
                            }
                        }
                    },
                    { runBlocking { journal.close() } },
                    { fixture.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    {
                        app.chatService = oldChats
                        app.composerService = oldComposer
                        app.journalStore = oldJournal
                        auth.state.value = oldAuth
                    },
                    { check(directory.deleteRecursively()) },
                )) try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

package ai.okou.android.screenshots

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
import ai.okou.android.testAuthenticationState
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun phone() = capture("phone", 412, 800)

    @Test fun wide() = capture("wide", 1200, 800, twoPanes = true)

    @Test fun compactWithKeyboard() = capture("compact", 412, 470, keepIme = true)

    private fun capture(
        name: String,
        width: Int,
        height: Int,
        twoPanes: Boolean = false,
        keepIme: Boolean = false,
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
            Files.createTempDirectory(app.cacheDir.toPath(), "direction-width-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val fixture = ForYouApiFixture()

        fun wmOverride(which: String): String =
            device
                .executeShellCommand("wm $which")
                .lineSequence()
                .firstOrNull { it.startsWith("Override ") }
                ?.substringAfter(": ")
                ?.trim() ?: "reset"

        val previousSize = wmOverride("size")
        val previousDensity = wmOverride("density")
        val previousImeSetting =
            device.executeShellCommand("settings get secure show_ime_with_hard_keyboard").trim()
        val jobs = mutableListOf<Job>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            app.chatService = fixture.composer.service
            app.composerService = fixture.composer.service
            app.forYouService = fixture.service
            app.journalStore = journal
            auth.state.value =
                testAuthenticationState(user = "direction-width-${UUID.randomUUID()}")

            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size ${width}x$height")
            device.executeShellCommand("settings put secure show_ime_with_hard_keyboard 1")
            val opened = ActivityScenario.launch(MainActivity::class.java)
            activity = opened
            device.awaitChatList(app)
            opened.onActivity {
                val bounds = it.windowManager.currentWindowMetrics.bounds
                assertEquals(width, bounds.width())
                assertEquals(height, bounds.height())
                assertEquals(160, it.resources.configuration.densityDpi)
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                jobs += checkNotNull(ready.chats.viewModelScope.coroutineContext[Job])
                jobs += checkNotNull(ready.composer.viewModelScope.coroutineContext[Job])
                jobs += checkNotNull(ready.forYou?.viewModelScope?.coroutineContext?.get(Job))
            }

            val imeType = WindowInsets.Type.ime()
            fun awaitIme(visible: Boolean) {
                val condition =
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice): Boolean {
                            var imeVisible = false
                            opened.onActivity {
                                imeVisible =
                                    it.window.decorView.rootWindowInsets?.isVisible(imeType) == true
                            }
                            return imeVisible == visible
                        }
                    }
                check(device.wait(condition, 10_000)) {
                    "Expected IME visibility $visible in $name"
                }
            }

            fun hideIme() {
                opened.onActivity { it.window.insetsController?.hide(imeType) }
                awaitIme(false)
            }

            fun await(selector: BySelector) =
                checkNotNull(device.wait(Until.findObject(selector), 10_000)) {
                    "Missing $selector in $name"
                }

            fun label(id: Int) = By.pkg(app.packageName).text(app.getString(id))

            fun captureEditor(entry: String, forYou: Boolean = false): Pair<Int, Int> {
                val editor = By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true)
                if (forYou) {
                    await(By.pkg(app.packageName).desc(app.getString(R.string.for_you_hide_editor)))
                }
                await(editor).click()
                await(By.copy(editor).focused(true))
                awaitIme(true)
                if (!keepIme) hideIme()
                device.waitForIdle()
                val bounds = await(editor).visibleBounds
                check(bounds.width() > 0 && bounds.height() > 0)
                ScreenshotCapture.capture("$name-$entry.png")
                return bounds.left to bounds.right
            }

            fun returnToInbox() {
                hideIme()
                if (!twoPanes)
                    await(By.pkg(app.packageName).desc(app.getString(R.string.back))).click()
                device.awaitChatList(app)
            }

            await(By.pkg(app.packageName).text("Personal chat")).click()
            val existing = captureEditor("existing")
            returnToInbox()
            await(label(R.string.composer_new)).click()
            val newChat = captureEditor("new")
            returnToInbox()
            await(label(R.string.for_you)).click()
            await(By.pkg(app.packageName).text(FIRST_SUGGESTION_TITLE))
            val directionAction = label(R.string.for_you_write)
            if (keepIme && !device.hasObject(directionAction)) {
                device.swipe(width / 2, height - 120, width / 2, height / 3, 60)
            }
            await(directionAction)
            device.waitForIdle()
            val directionText = app.getString(R.string.for_you_write)
            val directionLabel =
                instrumentation.uiAutomation.rootInActiveWindow
                    .findAccessibilityNodeInfosByText(directionText)
                    .first { it.text?.toString() == directionText && it.isVisibleToUser }
            val directionButton =
                generateSequence(directionLabel) { it.parent }.first { it.isClickable && it.isEnabled }
            check(directionButton.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val direction = captureEditor("for-you", forYou = true)
            assertEquals("Existing chat versus new chat in $name", existing, newChat)
            assertEquals("New chat versus For You in $name", newChat, direction)
        } catch (failure: Throwable) {
            runCatching { ScreenshotCapture.capture("$name-failure.png") }
                .exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        } finally {
            activity?.close()
            try {
                runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } }
            } finally {
                runBlocking { journal.close() }
                fixture.close()
                cache.restore()
                app.restoreApiPreferences(preferences)
                app.chatService = oldChats
                app.composerService = oldComposer
                app.forYouService = oldFeed
                app.journalStore = oldJournal
                auth.state.value = oldAuth
                directory.deleteRecursively()
                device.executeShellCommand("wm size $previousSize")
                device.executeShellCommand("wm density $previousDensity")
                if (previousImeSetting == "null") {
                    device.executeShellCommand("settings delete secure show_ime_with_hard_keyboard")
                } else {
                    device.executeShellCommand(
                        "settings put secure show_ime_with_hard_keyboard $previousImeSetting",
                    )
                }
            }
        }
    }
}

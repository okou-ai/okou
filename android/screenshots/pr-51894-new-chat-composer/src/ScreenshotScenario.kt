package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun editorStaysVisibleWhileTheAcceptedThreadWaitsForTheList() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val authentication = app.authentication as TestAuthentication
        val oldAuth = authentication.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldJournal = app.journalStore
        val oldTheme = app.initialPreferences
        val oldPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "new-chat-screenshot-").toFile()
        val journal = ComposerJournalStore(app, directory)
        val receive = CountDownLatch(1)
        val releaseList = CountDownLatch(1)
        val listRequested = CountDownLatch(1)
        fun override(name: String) = device.executeShellCommand("wm $name").lineSequence()
            .firstOrNull { it.startsWith("Override") }?.substringAfter(": ")?.trim() ?: "reset"
        val oldSize = override("size")
        val oldDensity = override("density")
        val oldFont = device.executeShellCommand("settings get system font_scale").trim()
        fun item(selector: BySelector) = checkNotNull(device.wait(Until.findObject(selector), 10_000)) {
            selector.toString()
        }
        fun await(description: String, predicate: () -> Boolean) {
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = predicate()
            }, 10_000)) { description }
        }
        fun label(value: String) = By.pkg(app.packageName).text(value)
        val input = By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true)
        fun editor() = item(input)
        val send = By.pkg(app.packageName).desc(app.getString(R.string.composer_send))
        val refresh = label(app.getString(R.string.chat_refresh))
        val first = "Summarize the project notes."
        val next = "Outline the launch."
        val updated = "Outline the launch plan."

        ComposerApiFixture().use { fixture ->
            fixture.beforeSendReturn = { receive.await() }
            fixture.beforeListReturn = { containsCreatedChat ->
                if (containsCreatedChat) {
                    listRequested.countDown()
                    releaseList.await()
                }
            }
            var scenario: ActivityScenario<MainActivity>? = null
            try {
                device.executeShellCommand("wm size 412x892")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 1.0")
                app.chatService = fixture.service
                app.composerService = fixture.service
                app.journalStore = journal
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                authentication.state.value = testAuthenticationState()
                val activity = ActivityScenario.launch(MainActivity::class.java)
                scenario = activity
                device.awaitChatList(app)
                item(label(app.getString(R.string.composer_new))).click()
                editor()
                ScreenshotCapture.capture("01-new-chat.png")

                editor().text = first
                item(By.pkg(app.packageName).desc(app.getString(R.string.composer_send)).enabled(true)).click()
                await("first input reached the server fixture") { fixture.inputs.size == 1 }
                item(label(first))
                editor().text = next
                await("next draft is editable while sending") { device.findObject(input)?.text == next }
                check(!item(send).isEnabled)
                ScreenshotCapture.capture("02-sending.png")

                val thread = fixture.created.single().getValue("clientThreadId").jsonPrimitive.content
                receive.countDown()
                await("receipt is settled with the list held") {
                    var accepted = false
                    activity.onActivity {
                        accepted = ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready
                            ?.composer?.uiState?.value?.entry(ComposerTarget())?.createdThreadId == thread
                    }
                    accepted && listRequested.count == 0L
                }
                item(label(first))
                check(editor().text == next && !device.hasObject(refresh) && !item(send).isEnabled)
                editor().text = updated
                await("next draft is editable after receipt") { device.findObject(input)?.text == updated }
                ScreenshotCapture.capture("03-receipt-before-list.png")

                releaseList.countDown()
                item(label("New conversation"))
                await("draft is ready in the confirmed conversation") {
                    device.findObject(send)?.isEnabled == true &&
                        device.findObject(input)?.text == updated
                }
                check(fixture.created.size == 1 && fixture.inputs.size == 1)
                ScreenshotCapture.capture("04-confirmed-chat.png")
            } finally {
                receive.countDown()
                releaseList.countDown()
                scenario?.close()
                authentication.state.value = oldAuth
                app.chatService = oldChats
                app.composerService = oldComposer
                app.journalStore = oldJournal
                app.initialPreferences = oldTheme
                runBlocking { journal.close() }
                cache.restore()
                app.restoreApiPreferences(oldPreferences)
                directory.deleteRecursively()
                device.executeShellCommand("wm size $oldSize")
                device.executeShellCommand("wm density $oldDensity")
                if (oldFont == "null") device.executeShellCommand("settings delete system font_scale")
                else device.executeShellCommand("settings put system font_scale $oldFont")
            }
        }
    }
}

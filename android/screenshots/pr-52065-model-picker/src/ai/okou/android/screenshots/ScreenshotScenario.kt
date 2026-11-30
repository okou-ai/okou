package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun capturesTheDefaultModelPicker() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val originalAuth = auth.state.value
        val originalService = app.chatService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        ChatListApiFixture().use { fixture ->
            val modelLabel = "GPT 5.6 Sol"
            DefaultModelApiFixture(fixture, gptLabel = modelLabel)
            try {
                app.chatService = fixture.service
                auth.state.value = testAuthenticationState()
                ActivityScenario.launch(MainActivity::class.java).use {
                    val device = UiDevice.getInstance(instrumentation)
                    device.awaitChatList(app)
                    device.openChatListSettings(app)
                    val entry =
                        By.pkg(app.packageName)
                            .text(app.getString(R.string.settings_default_model))
                            .enabled(true)
                    checkNotNull(device.wait(Until.findObject(entry), 10_000)).click()
                    val option = By.pkg(app.packageName).text(modelLabel).checkable(true)
                    checkNotNull(device.wait(Until.findObject(option), 10_000))
                    ScreenshotCapture.capture("model-picker.png")
                }
            } finally {
                app.chatService = originalService
                auth.state.value = originalAuth
                app.restoreApiPreferences(preferences)
                cache.restore()
            }
        }
    }
}

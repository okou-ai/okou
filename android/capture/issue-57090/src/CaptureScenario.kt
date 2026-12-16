package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun settings() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val nav = CaptureNavigation(instrumentation)
        val prefs = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        fun files() = app.cacheDir.listFiles()?.filter { it.name.startsWith("okou-") }?.toSet()
        fun recordings() =
            device.executeShellCommand("ls /data/local/tmp").lines().filter {
                it.startsWith("okou-")
            }
        val previous = files()
        val oldRecordings = recordings()
        try {
            app.restoreApiPreferences(emptyMap())
            ActivityScenario.launch(MainActivity::class.java).use {
                device.awaitChatList(app)
                ScreenCapture.takeScreenshot("list.png")
                ScreenCapture.recordVideo("settings.mp4") {
                    device.openChatListSettings(app)
                    nav.await(By.pkg(app.packageName).text(app.getString(R.string.settings)))
                    ScreenCapture.takeScreenshot("settings.png")
                }
                check(files() == previous)
                check(recordings() == oldRecordings)
                val intentional = AssertionError("end of test action")
                val actual = runCatching {
                    ScreenCapture.recordVideo(
                        "back.mp4",
                        bitRate = 4_000_000,
                        timeLimitSeconds = 30,
                    ) {
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK)) {
                            "Could not inject Back"
                        }
                        device.awaitChatList(app)
                        throw intentional
                    }
                }
                    .exceptionOrNull()
                if (actual !== intentional || actual.suppressed.isNotEmpty()) {
                    throw checkNotNull(actual)
                }
                check(files() == previous)
                check(recordings() == oldRecordings)
                check(device.executeShellCommand("pidof screenrecord").isBlank())
            }
        } finally {
            cache.restore()
            app.restoreApiPreferences(prefs)
        }
    }
}

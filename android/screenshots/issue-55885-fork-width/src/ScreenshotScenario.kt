package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.chatListRegion
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun branch() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val nav = ScreenshotNavigation(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldRecovery = app.recoveryService
        val prefs = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val api = ChatListApiFixture()
        val size =
            device.executeShellCommand("wm size").substringAfter("Override size: ", "reset").trim()
        val density =
            device
                .executeShellCommand("wm density")
                .substringAfter("Override density: ", "reset")
                .trim()
        val scale = device.executeShellCommand("settings get system font_scale").trim()
        val night = device.executeShellCommand("cmd uimode night").substringAfterLast(": ").trim()
        fun text(value: String) = By.pkg(app.packageName).text(value)
        fun clickable(label: BySelector) =
            if (nav.await(label).isClickable) label
            else By.pkg(app.packageName).clickable(true).hasDescendant(By.copy(label))
        fun sheet() {
            nav.await(text("Fork chat"))
            nav.await(text("Forked from Project chat"))
            nav.await(By.pkg(app.packageName).clazz("android.widget.EditText")) {
                it.isEnabled && it.isFocused
            }
            nav.await(By.pkg(app.packageName).desc("Send"))
            device.waitForIdle()
        }
        try {
            SettingsApiFixture(api).enabledFeatureSwitches = listOf("chatThreadFork")
            api.historyReply =
                "Start with a small pilot. Compare response time and customer satisfaction before expanding to the full team."
            app.chatService = api.service
            app.composerService = api.service
            app.recoveryService = api.service
            auth.state.value = testAuthenticationState(user = "fork-${UUID.randomUUID()}")
            device.executeShellCommand("cmd uimode night no")
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                try {
                    for (name in listOf("Research", "Project chat")) {
                        val item = text(name)
                        nav.reveal(chatListRegion(app), item)
                        nav.reveal(chatListRegion(app), clickable(item), requireFullAction = true)
                            .click()
                    }
                    nav.await(text(api.historyReply))
                    val fork =
                        clickable(
                            By.pkg(app.packageName)
                                .desc(app.getString(R.string.conversation_fork_here)),
                        )
                    nav.await(fork) { it.isEnabled && it.isClickable }
                    device.waitForIdle()
                    ScreenshotCapture.capture("source.png")
                    nav.await(fork) { it.isEnabled && it.isClickable }.click()
                    sheet()
                    ScreenshotCapture.capture("fork.png")
                    fun awaitConfig(large: Boolean) {
                        check(
                            device.wait(
                                object : Condition<UiDevice, Boolean> {
                                    override fun apply(device: UiDevice): Boolean {
                                        var ready = false
                                        activity.onActivity {
                                            val c = it.resources.configuration
                                            ready =
                                                (c.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                                                    Configuration.UI_MODE_NIGHT_YES &&
                                                    (!large ||
                                                        c.screenWidthDp <= 320 && c.fontScale >= 2f)
                                        }
                                        return ready
                                    }
                                },
                                10_000,
                            ),
                        )
                    }
                    device.executeShellCommand("cmd uimode night yes")
                    awaitConfig(false)
                    sheet()
                    ScreenshotCapture.capture("dark.png")
                    device.executeShellCommand("wm size 640x1600")
                    device.executeShellCommand("wm density 320")
                    device.executeShellCommand("settings put system font_scale 2.0")
                    awaitConfig(true)
                    nav.await(text("Fork chat"))
                    nav.await(By.pkg(app.packageName).desc("Send"))
                    device.waitForIdle()
                    ScreenshotCapture.capture("large.png")
                } catch (error: Throwable) {
                    try {
                        ScreenshotCapture.capture("failure.png")
                        TestStorage().openOutputFile("view.xml").use {
                            device.dumpWindowHierarchy(it)
                        }
                    } catch (diagnostic: Throwable) {
                        error.addSuppressed(diagnostic)
                    }
                    throw error
                }
            }
        } finally {
            device.executeShellCommand("wm size $size")
            device.executeShellCommand("wm density $density")
            device.executeShellCommand(
                if (scale.toFloatOrNull() == null) "settings delete system font_scale"
                else "settings put system font_scale $scale",
            )
            device.executeShellCommand("cmd uimode night $night")
            auth.state.value = oldAuth
            app.chatService = oldChats
            app.composerService = oldComposer
            app.recoveryService = oldRecovery
            app.restoreApiPreferences(prefs)
            api.close()
            cache.restore()
        }
    }
}

package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun standardText() = capture("default", 1f)
    @Test fun largeText() = capture("large", 2f)

    private fun capture(name: String, scale: Float) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val auth = app.authentication as TestAuthentication
        val priorAuth = auth.state.value
        val priorService = app.chatService
        val priorPreferences = app.snapshotApiPreferences()
        val priorSize = Regex("Override size: (\\d+x\\d+)").find(device.executeShellCommand("wm size"))?.groupValues?.get(1)
        val priorDensity = Regex("Override density: (\\d+)").find(device.executeShellCommand("wm density"))?.groupValues?.get(1)
        val priorScale = device.executeShellCommand("settings get system font_scale").trim()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val releaseList = CountDownLatch(1)
        val releaseUnread = CountDownLatch(if (scale == 1f) 1 else 0)
        fun find(selector: BySelector) = checkNotNull(device.wait(Until.findObject(selector), 10_000)) {
            "Missing $selector"
        }
        fun text(label: String) = By.pkg(app.packageName).text(label)
        fun row(label: String) = checkNotNull(generateSequence(find(text(label))) { it.parent }.firstOrNull { it.isClickable })
        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size 440x940")
            device.executeShellCommand("settings put system font_scale $scale")
            ChatListApiFixture().use { fixture ->
                app.chatService = fixture.service
                fixture.beforeResponse = { check(releaseList.await(20, TimeUnit.SECONDS)) }
                val indicators = fixture.indicators
                fixture.indicators = {
                    check(releaseUnread.await(30, TimeUnit.SECONDS))
                    indicators()
                }
                auth.state.value = testAuthenticationState(user = "list-deadline-$name-${UUID.randomUUID()}")
                try {
                    ActivityScenario.launch(MainActivity::class.java).use { activity ->
                        activity.onActivity { check(it.resources.configuration.fontScale == scale) }
                        device.awaitChatList(app)
                        val loading = By.pkg(app.packageName).desc(app.getString(R.string.chat_loading))
                        val filter = By.pkg(app.packageName).desc(app.getString(R.string.chat_filter))
                        val skeleton = find(loading).visibleBounds
                        val controls = find(filter).visibleBounds
                        check(skeleton.height() % 6 == 0)
                        val rowHeight = skeleton.height() / 6
                        check(if (scale == 1f) rowHeight == 56 else rowHeight >= 56)
                        ScreenshotCapture.capture("$name-loading.png")

                        releaseList.countDown()
                        val project = row("Research").visibleBounds
                        val chat = row("Personal chat").visibleBounds
                        check(device.wait(Until.gone(loading), 10_000))
                        check(project.top == skeleton.top && project.height() == rowHeight)
                        check(chat.top == project.bottom && chat.height() == rowHeight)
                        check(find(filter).visibleBounds == controls)
                        TestStorage().openOutputFile("$name-geometry.txt").use {
                            it.write("Font scale $scale. Placeholder and settled row height ${rowHeight}dp. Filter bounds $controls.\n".toByteArray())
                        }
                        ScreenshotCapture.capture("$name-loaded.png")
                        if (scale == 1f) {
                            find(filter).click()
                            find(text(app.getString(R.string.chat_unread))).click()
                            find(loading)
                            val unreadControls = find(filter).visibleBounds
                            ScreenshotCapture.capture("default-unread-loading.png")
                            releaseUnread.countDown()
                            row("Research")
                            check(device.wait(Until.gone(loading), 10_000))
                            check(find(filter).visibleBounds == unreadControls)
                            ScreenshotCapture.capture("default-unread-loaded.png")
                        }
                    }
                } finally {
                    releaseList.countDown()
                    releaseUnread.countDown()
                }
            }
        } finally {
            auth.state.value = priorAuth
            app.chatService = priorService
            app.restoreApiPreferences(priorPreferences)
            device.executeShellCommand("wm size ${priorSize ?: "reset"}")
            device.executeShellCommand("wm density ${priorDensity ?: "reset"}")
            device.executeShellCommand(
                if (priorScale == "null") "settings delete system font_scale"
                else "settings put system font_scale $priorScale",
            )
            cache.restore()
        }
    }
}

package ai.okou.android.screenshots

import ai.okou.android.ForYouApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.testAuthenticationState
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun phoneShowsUnreadBadge() = inbox("phone", 1080, 1920, 1f)

    @Test
    fun wideReadsCardsAndClearsBadge() = inbox("wide", 2400, 1700, 1f)

    @Test
    fun narrowShowsBadgeAtLargeText() = inbox("narrow-large-text", 682, 1920, 2f)

    private fun find(selector: BySelector) =
        checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }

    private fun awaitSummary(scenario: ActivityScenario<MainActivity>, count: Long) {
        check(device.wait(object : Condition<UiDevice, Boolean> {
            override fun apply(target: UiDevice): Boolean {
                var matches = false
                scenario.onActivity { activity ->
                    val ready = ViewModelProvider(activity)[SessionModel::class.java].uiState.value.ready
                    matches = ready?.forYou?.state?.value?.unreadCount == count
                }
                return matches
            }
        }, 10_000) == true) { "Expected $count unread cards" }
    }

    private fun inbox(name: String, width: Int, height: Int, fontScale: Float) {
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldFeed = app.forYouService
        val oldPrefs = app.snapshotApiPreferences()
        val oldSize = device.executeShellCommand("wm size")
            .lineSequence().firstOrNull { it.startsWith("Override size:") }
            ?.substringAfter(':')?.trim() ?: "reset"
        val oldScale = device.executeShellCommand("settings get system font_scale").trim()
        ForYouApiFixture().use { fixture ->
            try {
                device.executeShellCommand("wm size ${width}x$height")
                device.executeShellCommand("settings put system font_scale $fontScale")
                app.chatService = fixture.composer.service
                app.composerService = fixture.composer.service
                app.forYouService = fixture.service
                auth.state.value = testAuthenticationState(user = "inbox-badge-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity ->
                        check(activity.resources.configuration.fontScale == fontScale)
                        check((activity.resources.configuration.screenWidthDp >= 840) == (name == "wide"))
                    }
                    device.awaitChatList(app)
                    val row = By.pkg(app.packageName).text(app.getString(R.string.for_you))
                    awaitSummary(scenario, 3)
                    find(row)
                    instrumentation.waitForIdleSync()
                    ScreenshotCapture.capture("inbox-$name.png")
                    if (name == "wide") {
                        find(row).click()
                        val next = By.pkg(app.packageName).desc(app.getString(R.string.for_you_next))
                        awaitSummary(scenario, 2)
                        find(By.copy(next).enabled(true)).click()
                        awaitSummary(scenario, 1)
                        find(By.copy(next).enabled(true)).click()
                        awaitSummary(scenario, 0)
                        find(row)
                        instrumentation.waitForIdleSync()
                        ScreenshotCapture.capture("inbox-wide-read.png")
                    }
                }
            } finally {
                app.chatService = oldChat
                app.composerService = oldComposer
                app.forYouService = oldFeed
                app.restoreApiPreferences(oldPrefs)
                auth.state.value = oldAuth
                device.executeShellCommand("wm size $oldSize")
                device.executeShellCommand(
                    if (oldScale == "null") "settings delete system font_scale"
                    else "settings put system font_scale $oldScale",
                )
            }
        }
    }
}

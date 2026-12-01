package ai.okou.android.screenshots

import ai.okou.android.ForYouApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.NEXT_SUGGESTION_TITLE
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun phoneFeedbackFailure() = captureFeedbackFailure(wide = false)

    @Test
    fun wideFeedbackFailure() = captureFeedbackFailure(wide = true)

    private fun captureFeedbackFailure(wide: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldFeed = app.forYouService
        val oldPrefs = app.snapshotApiPreferences()
        val oldSize =
            device.executeShellCommand("wm size")
                .lineSequence()
                .firstOrNull { it.startsWith("Override size:") }
                ?.substringAfter(":")
                ?.trim() ?: "reset"

        fun find(label: String) =
            checkNotNull(device.wait(Until.findObject(By.pkg(app.packageName).text(label)), 8_000)) {
                "Missing $label"
            }

        val prefix = if (wide) "wide" else "phone"
        ForYouApiFixture().use { fixture ->
            try {
                if (wide) device.executeShellCommand("wm size 2400x1700")
                fixture.failFeedback = true
                app.chatService = fixture.composer.service
                app.composerService = fixture.composer.service
                app.forYouService = fixture.service
                auth.state.value = testAuthenticationState(user = "for-you-failure-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        scenario.onActivity {
                            val width = it.resources.configuration.screenWidthDp
                            check((width >= 840) == wide) { "Unexpected window width $width dp" }
                        }
                        device.awaitChatList(app)
                        find(app.getString(R.string.for_you)).click()
                        find(app.getString(R.string.for_you_feedback)).click()
                        val reasonLabel = app.getString(R.string.for_you_feedback_done)
                        val cancelLabel = app.getString(R.string.settings_cancel)
                        val reason = find(reasonLabel)
                        val reasonBounds = reason.visibleBounds
                        val cancelBounds = find(cancelLabel).visibleBounds

                        reason.click()
                        val notice = find(app.getString(R.string.for_you_action_failed))
                        val retry = find(app.getString(R.string.retry))
                        check(find(reasonLabel).visibleBounds == reasonBounds) { "Reason moved" }
                        check(find(cancelLabel).visibleBounds == cancelBounds) { "Cancel moved" }
                        check(notice.visibleBounds.bottom <= cancelBounds.top)
                        check(retry.visibleBounds.bottom <= cancelBounds.top)
                        ScreenshotCapture.capture("for-you-feedback-$prefix.png")

                        fixture.failFeedback = false
                        if (wide) {
                            val noticeSelector =
                                By.pkg(app.packageName).text(app.getString(R.string.for_you_action_failed))
                            check(device.wait(Until.gone(noticeSelector), 8_000))
                            check(find(reasonLabel).visibleBounds == reasonBounds)
                            check(find(cancelLabel).visibleBounds == cancelBounds)
                            find(reasonLabel).click()
                        } else {
                            retry.click()
                        }
                        find(NEXT_SUGGESTION_TITLE)
                        check(fixture.feedback.size == 2 && fixture.feedback[0] == fixture.feedback[1])
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("$prefix-diagnostic.png") }
                        throw failure
                    }
                }
            } finally {
                app.chatService = oldChat
                app.composerService = oldComposer
                app.forYouService = oldFeed
                app.restoreApiPreferences(oldPrefs)
                auth.state.value = oldAuth
                if (wide) device.executeShellCommand("wm size $oldSize")
            }
        }
    }
}

package ai.okou.android.screenshots

import ai.okou.android.FIRST_SUGGESTION_TITLE
import ai.okou.android.ForYouApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.NEXT_SUGGESTION_TITLE
import ai.okou.android.PAUSED_AUTOMATION
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.foryou.ForYouService
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun feedbackAndLaterAdvanceTheDeckAndEnableKeepsConfirmation() = verifyFeedback(enable = true)

    @Test
    fun dismissingAnAutomationReminderReturnsToThePriorCard() = verifyFeedback(enable = false)

    private fun verifyFeedback(enable: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldFeed = app.forYouService
        val oldPrefs = app.snapshotApiPreferences()
        val enabled = CopyOnWriteArrayList<String>()
        val dismissed = CopyOnWriteArrayList<String>()

        fun text(label: String) = By.pkg(app.packageName).text(label)
        fun find(selector: BySelector) = checkNotNull(
            device.wait(Until.findObject(selector), 8_000),
        ) { "Missing $selector" }
        fun find(label: String) = find(text(label))
        fun resource(id: Int) = find(app.getString(id))

        ForYouApiFixture().use { fixture ->
            try {
                app.chatService = fixture.composer.service
                app.composerService = fixture.composer.service
                app.forYouService = object : ForYouService by fixture.service {
                    override suspend fun enableAutomation(id: String) {
                        enabled += id
                    }

                    override suspend fun dismissEvent(id: String) {
                        dismissed += id
                        fixture.service.dismissEvent(id)
                    }
                }
                auth.state.value = testAuthenticationState(user = "for-you-feedback-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        device.awaitChatList(app)
                        resource(R.string.for_you).click()
                        find(FIRST_SUGGESTION_TITLE)
                        if (enable) {
                            resource(R.string.for_you_feedback).click()
                            val panel = app.getString(R.string.for_you_feedback_title)
                            find(panel)
                            resource(R.string.for_you_feedback_done).click()
                            find(NEXT_SUGGESTION_TITLE)
                            check(device.wait(Until.gone(text(panel)), 8_000))
                            instrumentation.waitForIdleSync()
                            check(!device.hasObject(text("Feedback saved")))
                            ScreenshotCapture.capture("for-you-after-feedback.png")
                            resource(R.string.for_you_later).click()
                        } else {
                            val next = By.pkg(app.packageName).desc(app.getString(R.string.for_you_next)).enabled(true)
                            find(next).click()
                            find(NEXT_SUGGESTION_TITLE)
                            find(next).click()
                        }
                        find(app.getString(R.string.for_you_automation_paused, "Interview summary"))
                        instrumentation.waitForIdleSync()
                        check(!device.hasObject(text("Feedback saved")))
                        if (enable) {
                            resource(R.string.for_you_enable).click()
                            resource(R.string.for_you_automation_enabled)
                            resource(R.string.for_you_empty)
                            check(enabled == listOf(PAUSED_AUTOMATION))
                            check(fixture.feedback.size == 2)
                            ScreenshotCapture.capture("for-you-automation-enabled.png")
                        } else {
                            resource(R.string.for_you_dismiss_reminder).click()
                            find(NEXT_SUGGESTION_TITLE)
                            instrumentation.waitForIdleSync()
                            check(!device.hasObject(text("Reminder dismissed")))
                            check(enabled.isEmpty())
                            ScreenshotCapture.capture("for-you-after-dismissing-reminder.png")
                        }
                        check(dismissed == listOf(PAUSED_AUTOMATION))
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("for-you-success-diagnostic-$enable.png") }
                        throw failure
                    }
                }
            } finally {
                app.chatService = oldChat
                app.composerService = oldComposer
                app.forYouService = oldFeed
                app.restoreApiPreferences(oldPrefs)
                auth.state.value = oldAuth
            }
        }
    }
}

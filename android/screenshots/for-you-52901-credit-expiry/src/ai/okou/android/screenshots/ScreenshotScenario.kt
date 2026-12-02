package ai.okou.android.screenshots

import ai.okou.android.EXPIRING_CREDITS
import ai.okou.android.ForYouApiFixture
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
    @Test
    fun reattemptCreditAcknowledgementAfterFailure() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldFeed = app.forYouService
        val oldPreferences = app.snapshotApiPreferences()
        val dismissStarted = CountDownLatch(1)
        val releaseDismiss = CountDownLatch(1)

        fun text(resource: Int) = By.pkg(app.packageName).text(app.getString(resource))
        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 8_000)) { "Missing $selector" }

        val week = R.string.for_you_credit_expiry_week
        val confirm = R.string.for_you_credit_expiry_acknowledge
        val failure = R.string.for_you_credit_expiry_acknowledge_failed
        ForYouApiFixture().use { fixture ->
            try {
                fixture.empty = true
                fixture.creditReminderDays = 7
                fixture.failDismiss = true
                fixture.beforeDismiss = {
                    dismissStarted.countDown()
                    check(releaseDismiss.await(15, TimeUnit.SECONDS))
                }
                app.chatService = fixture.composer.service
                app.composerService = fixture.composer.service
                app.forYouService = fixture.service
                auth.state.value =
                    testAuthenticationState(user = "for-you-credit-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        device.awaitChatList(app)
                        find(text(R.string.for_you)).click()
                        find(text(week))
                        val acknowledge = find(text(confirm).enabled(true))
                        val originalBounds = acknowledge.visibleBounds
                        ScreenshotCapture.capture("credit-expiry-ready.png")
                        try {
                            acknowledge.click()
                            check(dismissStarted.await(8, TimeUnit.SECONDS))
                            find(By.pkg(app.packageName).clazz("android.widget.ProgressBar"))
                            find(text(confirm))
                            ScreenshotCapture.capture("credit-expiry-pending.png")
                            check(device.click(originalBounds.centerX(), originalBounds.centerY()))
                            check(fixture.dismissals == listOf(EXPIRING_CREDITS))
                        } finally {
                            releaseDismiss.countDown()
                        }

                        find(text(failure))
                        val restored = find(text(confirm).enabled(true))
                        check(restored.visibleBounds == originalBounds)
                        check(!device.hasObject(text(R.string.retry)))
                        ScreenshotCapture.capture("credit-expiry-failed.png")
                        fixture.failDismiss = false
                        restored.click()
                        find(text(R.string.for_you_empty))
                        check(!device.hasObject(text(confirm)))
                        check(fixture.dismissals == listOf(EXPIRING_CREDITS, EXPIRING_CREDITS))
                        ScreenshotCapture.capture("credit-expiry-acknowledged.png")
                    } catch (error: Throwable) {
                        runCatching { ScreenshotCapture.capture("credit-expiry-diagnostic.png") }
                        throw error
                    }
                }
            } finally {
                releaseDismiss.countDown()
                app.chatService = oldChat
                app.composerService = oldComposer
                app.forYouService = oldFeed
                app.restoreApiPreferences(oldPreferences)
                auth.state.value = oldAuth
            }
        }
    }
}

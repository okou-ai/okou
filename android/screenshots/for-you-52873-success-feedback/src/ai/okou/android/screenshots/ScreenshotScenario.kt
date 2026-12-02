package ai.okou.android.screenshots

import ai.okou.android.FIRST_SUGGESTION_TITLE
import ai.okou.android.ForYouApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.NEXT_SUGGESTION_TITLE
import ai.okou.android.PAUSED_AUTOMATION
import ai.okou.android.R
import ai.okou.android.SUGGESTION_NOTE
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.foryou.ForYouService
import ai.okou.android.testAuthenticationState
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private enum class Outcome { FeedbackAndEnable, Dismiss, PresetSend, Direction }

    @Test
    fun feedbackAndLaterAdvanceTheDeckAndEnableKeepsConfirmation() =
        capture(Outcome.FeedbackAndEnable)

    @Test
    fun dismissingAnAutomationReminderReturnsToThePriorCard() = capture(Outcome.Dismiss)

    @Test
    fun confirmingAPresetSendAdvancesTheDeck() = capture(Outcome.PresetSend)

    @Test
    fun confirmingTheLastSelfWrittenDirectionShowsTheEmptyDeck() = capture(Outcome.Direction)

    private fun capture(outcome: Outcome) {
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
        fun nextCard() =
            find(By.pkg(app.packageName).desc(app.getString(R.string.for_you_next)).enabled(true))
        fun automation() = find(app.getString(R.string.for_you_automation_paused, "Interview summary"))
        fun assertNoSnackbar() {
            instrumentation.waitForIdleSync()
            check(!containsSnackbar(checkNotNull(instrumentation.uiAutomation.rootInActiveWindow))) {
                "Unexpected Snackbar after ${outcome.name}"
            }
        }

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
                        when (outcome) {
                            Outcome.FeedbackAndEnable -> {
                                resource(R.string.for_you_feedback).click()
                                val panel = app.getString(R.string.for_you_feedback_title)
                                find(panel)
                                resource(R.string.for_you_feedback_done).click()
                                find(NEXT_SUGGESTION_TITLE)
                                check(device.wait(Until.gone(text(panel)), 8_000))
                                assertNoSnackbar()
                                ScreenshotCapture.capture("for-you-after-feedback.png")
                                resource(R.string.for_you_later).click()
                                automation()
                                assertNoSnackbar()
                                resource(R.string.for_you_enable).click()
                                resource(R.string.for_you_automation_enabled)
                                resource(R.string.for_you_empty)
                                check(enabled == listOf(PAUSED_AUTOMATION))
                                check(dismissed == listOf(PAUSED_AUTOMATION))
                                check(fixture.feedback.size == 2)
                                ScreenshotCapture.capture("for-you-automation-enabled.png")
                            }
                            Outcome.Dismiss -> {
                                nextCard().click()
                                find(NEXT_SUGGESTION_TITLE)
                                nextCard().click()
                                automation()
                                resource(R.string.for_you_dismiss_reminder).click()
                                find(NEXT_SUGGESTION_TITLE)
                                assertNoSnackbar()
                                check(dismissed == listOf(PAUSED_AUTOMATION))
                                check(enabled.isEmpty())
                                ScreenshotCapture.capture("for-you-after-dismissing-reminder.png")
                            }
                            Outcome.PresetSend -> {
                                val started = CountDownLatch(1)
                                val release = CountDownLatch(1)
                                fixture.composer.beforeSendReturn = {
                                    started.countDown()
                                    check(release.await(15, TimeUnit.SECONDS))
                                }
                                try {
                                    find("Start a new chat and send").click()
                                    check(started.await(8, TimeUnit.SECONDS))
                                    find(FIRST_SUGGESTION_TITLE)
                                    check(!device.hasObject(text(NEXT_SUGGESTION_TITLE)))
                                } finally {
                                    release.countDown()
                                }
                                find(NEXT_SUGGESTION_TITLE)
                                assertNoSnackbar()
                                check(fixture.composer.inputs.size == 1)
                                check(fixture.consumes.size == 1)
                                ScreenshotCapture.capture("for-you-after-preset-send.png")
                            }
                            Outcome.Direction -> {
                                nextCard().click()
                                find(NEXT_SUGGESTION_TITLE)
                                resource(R.string.for_you_later).click()
                                automation()
                                resource(R.string.for_you_dismiss_reminder).click()
                                find(FIRST_SUGGESTION_TITLE)
                                resource(R.string.for_you_write).click()
                                find(By.pkg(app.packageName).clazz("android.widget.EditText"))
                                    .setText(SUGGESTION_NOTE)
                                find(
                                    By.pkg(app.packageName)
                                        .desc(app.getString(R.string.composer_send))
                                        .enabled(true),
                                ).click()
                                resource(R.string.for_you_empty)
                                assertNoSnackbar()
                                check(fixture.composer.inputs.size == 1)
                                ScreenshotCapture.capture("for-you-after-last-send.png")
                            }
                        }
                    } catch (failure: Throwable) {
                        runCatching {
                            ScreenshotCapture.capture("for-you-diagnostic-${outcome.name}.png")
                        }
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

    private fun containsSnackbar(node: AccessibilityNodeInfo): Boolean {
        if (
            node.liveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE &&
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_DISMISS }
        ) return true
        return (0 until node.childCount).any { index ->
            node.getChild(index)?.let(::containsSnackbar) == true
        }
    }
}

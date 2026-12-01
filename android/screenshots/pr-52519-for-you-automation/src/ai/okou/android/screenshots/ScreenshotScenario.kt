package ai.okou.android.screenshots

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
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun phoneReenablesBeforeDismissing() = verifyAutomationActions(wide = false)

    @Test
    fun wideDismissesTheReminderOnly() = verifyAutomationActions(wide = true)

    @Test
    fun narrowWrapsActionsWithEightDpSpacing() = verifyAutomationActions(wide = false, narrow = true)

    private fun verifyAutomationActions(wide: Boolean, narrow: Boolean = false) {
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
        val enabled = CopyOnWriteArrayList<String>()
        val dismissed = CopyOnWriteArrayList<String>()
        val enableStarted = CompletableDeferred<Unit>()
        val releaseEnable = CompletableDeferred<Unit>()

        fun text(label: String) = By.pkg(app.packageName).text(label)

        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 8_000)) { "Missing $selector" }

        fun action(selector: BySelector): UiObject2 =
            checkNotNull(generateSequence(find(selector)) { it.parent }.firstOrNull { it.isClickable }) {
                "The action $selector is missing a clickable accessibility node"
            }

        val name = when {
            wide -> "wide"
            narrow -> "narrow"
            else -> "phone"
        }
        val next = By.pkg(app.packageName).desc(app.getString(R.string.for_you_next))
        val enable = text(app.getString(R.string.for_you_enable))
        val processing = text(app.getString(R.string.for_you_action_processing))
        val dismiss = text(app.getString(R.string.for_you_dismiss_reminder))
        ForYouApiFixture().use { fixture ->
            try {
                if (wide) device.executeShellCommand("wm size 2400x1700")
                if (narrow) device.executeShellCommand("wm size 682x1920")
                app.chatService = fixture.composer.service
                app.composerService = fixture.composer.service
                app.forYouService = object : ForYouService by fixture.service {
                    override suspend fun enableAutomation(id: String) {
                        enabled.add(id)
                        enableStarted.complete(Unit)
                        releaseEnable.await()
                    }

                    override suspend fun dismissEvent(id: String) {
                        dismissed.add(id)
                        fixture.service.dismissEvent(id)
                    }
                }
                auth.state.value = testAuthenticationState(user = "for-you-automation-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        scenario.onActivity {
                            val width = it.resources.configuration.screenWidthDp
                            check((width >= 840) == wide) { "Unexpected window width $width dp" }
                            if (narrow) check(width in 255..265) { "Unexpected narrow width $width dp" }
                        }
                        device.awaitChatList(app)
                        find(text(app.getString(R.string.for_you))).click()
                        find(By.copy(next).enabled(true)).click()
                        find(text(NEXT_SUGGESTION_TITLE))
                        find(By.copy(next).enabled(true)).click()
                        find(text(app.getString(R.string.for_you_automation_paused, "Interview summary")))
                        val primary = action(By.copy(enable).enabled(true))
                        val secondary = action(By.copy(dismiss).enabled(true))
                        val primaryBounds = primary.visibleBounds
                        val secondaryBounds = secondary.visibleBounds
                        val density = app.resources.displayMetrics.density
                        if (narrow) {
                            val centerSpacing = (56 * density).roundToInt()
                            check(secondaryBounds.centerY() - primaryBounds.centerY() == centerSpacing) {
                                "Expected 48 dp targets separated by 8 dp, got $primaryBounds and $secondaryBounds"
                            }
                        } else {
                            val gap = (8 * density).roundToInt()
                            check(secondaryBounds.left - primaryBounds.right == gap) {
                                "Expected a horizontal gap of $gap px, got $primaryBounds and $secondaryBounds"
                            }
                        }
                        ScreenshotCapture.capture("for-you-paused-automation-$name.png")

                        if (wide) {
                            secondary.click()
                        } else {
                            primary.click()
                            runBlocking { withTimeout(8_000) { enableStarted.await() } }
                            val processingBounds = find(processing).visibleBounds
                            val dismissBounds = find(dismiss).visibleBounds
                            if (!narrow) ScreenshotCapture.capture("for-you-paused-automation-processing.png")
                            check(device.click(processingBounds.centerX(), processingBounds.centerY()))
                            check(device.click(dismissBounds.centerX(), dismissBounds.centerY()))
                            instrumentation.waitForIdleSync()
                            check(enabled == listOf(PAUSED_AUTOMATION)) {
                                "Expected one enable for $PAUSED_AUTOMATION, got $enabled"
                            }
                            check(dismissed.isEmpty()) { "Reminder was removed before enable completed" }
                            releaseEnable.complete(Unit)
                        }
                        find(text(NEXT_SUGGESTION_TITLE))
                        check(dismissed == listOf(PAUSED_AUTOMATION))
                        check(enabled == if (wide) emptyList<String>() else listOf(PAUSED_AUTOMATION))
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("automation-$name-diagnostic.png") }
                        throw failure
                    } finally {
                        releaseEnable.complete(Unit)
                    }
                }
            } finally {
                app.chatService = oldChat
                app.composerService = oldComposer
                app.forYouService = oldFeed
                app.restoreApiPreferences(oldPrefs)
                auth.state.value = oldAuth
                if (wide || narrow) device.executeShellCommand("wm size $oldSize")
            }
        }
    }
}

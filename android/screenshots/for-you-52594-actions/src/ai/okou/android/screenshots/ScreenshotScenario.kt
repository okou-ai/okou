package ai.okou.android.screenshots

import ai.okou.android.FIRST_SUGGESTION_TITLE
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
    fun phoneShowsTheActionsOnOneRow() = verifyActions(narrow = false)

    @Test
    fun narrowWindowWrapsTheActions() = verifyActions(narrow = true)

    private fun verifyActions(narrow: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldFeed = app.forYouService
        val oldPrefs = app.snapshotApiPreferences()
        val oldSize = device.executeShellCommand("wm size").lineSequence()
            .firstOrNull { it.startsWith("Override size:") }
            ?.substringAfter(":")?.trim() ?: "reset"
        val name = if (narrow) "narrow" else "phone"

        fun findText(label: String) = checkNotNull(
            device.wait(Until.findObject(By.pkg(app.packageName).text(label)), 8_000),
        ) { "Missing $label" }

        ForYouApiFixture().use { fixture ->
            try {
                if (narrow) device.executeShellCommand("wm size 682x1920")
                app.chatService = fixture.composer.service
                app.composerService = fixture.composer.service
                app.forYouService = fixture.service
                auth.state.value = testAuthenticationState(user = "for-you-actions-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        scenario.onActivity {
                            val width = it.resources.configuration.screenWidthDp
                            check(if (narrow) width in 255..265 else width >= 400) { "Unexpected width: $width dp" }
                        }
                        device.awaitChatList(app)
                        findText(app.getString(R.string.for_you)).click()
                        findText(FIRST_SUGGESTION_TITLE)
                        if (narrow) {
                            val next = checkNotNull(device.findObject(By.pkg(app.packageName).desc(app.getString(R.string.for_you_next))))
                            val start = next.visibleBounds.top - device.displayHeight / 25
                            val x = device.displayWidth / 2
                            check(device.swipe(x, start, x, start - device.displayHeight / 4, 30))
                        }
                        val actions = listOf(R.string.for_you_write, R.string.for_you_later, R.string.for_you_feedback)
                            .map { findText(app.getString(it)) }
                        val rows = actions.map { it.visibleBounds }.groupBy { it.centerY() }.values
                        check((rows.size > 1) == narrow) { "Unexpected action bounds: $rows" }
                        check(rows.all { row -> row.zipWithNext().all { (left, right) -> left.right < right.left } })
                        ScreenshotCapture.capture("for-you-suggestion-$name.png")

                        actions.last().click()
                        findText(app.getString(R.string.for_you_feedback_title))
                        findText(app.getString(R.string.settings_cancel)).click()
                        check(device.wait(Until.gone(By.pkg(app.packageName).text(app.getString(R.string.for_you_feedback_title))), 8_000))
                        findText(app.getString(R.string.for_you_later)).click()
                        findText(NEXT_SUGGESTION_TITLE)
                        check(fixture.feedback.size == 1)
                    } catch (error: Throwable) {
                        runCatching { ScreenshotCapture.capture("for-you-suggestion-$name-diagnostic.png") }
                        throw error
                    }
                }
            } finally {
                app.chatService = oldChat
                app.composerService = oldComposer
                app.forYouService = oldFeed
                app.restoreApiPreferences(oldPrefs)
                auth.state.value = oldAuth
                if (narrow) device.executeShellCommand("wm size $oldSize")
            }
        }
    }
}

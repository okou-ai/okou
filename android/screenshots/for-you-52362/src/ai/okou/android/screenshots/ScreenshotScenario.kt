package ai.okou.android.screenshots

import ai.okou.android.ForYouApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.NEXT_SUGGESTION_TITLE
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ForYouFeedbackRequest
import ai.okou.android.awaitChatList
import ai.okou.android.foryou.ForYouService
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun lightFeedback() = capture("light", false)

    @Test fun darkFeedback() = capture("dark", true)

    private fun capture(name: String, dark: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldFeed = app.forYouService
        val oldPrefs = app.snapshotApiPreferences()
        val night = device.executeShellCommand("cmd uimode night").substringAfterLast(":").trim()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fun selector(id: Int) = By.pkg(app.packageName).text(app.getString(id))
        fun waitFor(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 8_000)) { "Missing $selector" }

        ForYouApiFixture().use { fixture ->
            try {
                device.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}")
                app.chatService = fixture.composer.service
                app.composerService = fixture.composer.service
                app.forYouService = object : ForYouService by fixture.service {
                    override suspend fun feedback(id: String, request: ForYouFeedbackRequest) {
                        started.complete(Unit)
                        release.await()
                        fixture.service.feedback(id, request)
                    }
                }
                auth.state.value = testAuthenticationState(user = "feedback-surface-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { activity ->
                    try {
                        device.awaitChatList(app)
                        activity.onActivity {
                            val mode = it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                            check((mode == Configuration.UI_MODE_NIGHT_YES) == dark)
                        }
                        waitFor(selector(R.string.for_you)).click()
                        waitFor(By.pkg(app.packageName).text(fixture.firstSuggestionTitle))
                        val trigger = selector(R.string.for_you_feedback)
                        if (!device.hasObject(trigger)) {
                            val card = waitFor(By.pkg(app.packageName).scrollable(true))
                            repeat(5) { if (!device.hasObject(trigger)) card.scroll(Direction.DOWN, .7f) }
                        }
                        waitFor(trigger).click()
                        val title = selector(R.string.for_you_feedback_title)
                        waitFor(title)
                        val reasons = listOf(
                            R.string.for_you_feedback_done, R.string.for_you_feedback_not_planned,
                            R.string.for_you_later, R.string.for_you_feedback_less, R.string.for_you_feedback_dismiss,
                        )
                        reasons.forEach { waitFor(selector(it).enabled(true)) }
                        ScreenshotCapture.capture("$name-enabled.png")
                        waitFor(selector(R.string.for_you_feedback_done).enabled(true)).click()
                        runBlocking { withTimeout(8_000) { started.await() } }
                        reasons.forEach { waitFor(selector(it)) }
                        TestStorage().openOutputFile("$name-disabled.xml").use { device.dumpWindowHierarchy(it) }
                        ScreenshotCapture.capture("$name-disabled.png")
                        waitFor(selector(R.string.for_you_feedback_not_planned)).click()
                        waitFor(selector(R.string.settings_cancel)).click()
                        waitFor(title)
                        check(fixture.feedback.isEmpty())
                        release.complete(Unit)
                        waitFor(By.pkg(app.packageName).text(NEXT_SUGGESTION_TITLE))
                        check(fixture.feedback.single()["kind"]?.toString() == "\"already_done\"")
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("$name-diagnostic.png") }
                        throw failure
                    } finally {
                        release.complete(Unit)
                    }
                }
            } finally {
                app.chatService = oldChat
                app.composerService = oldComposer
                app.forYouService = oldFeed
                app.restoreApiPreferences(oldPrefs)
                auth.state.value = oldAuth
                device.executeShellCommand("cmd uimode night ${night.takeIf { it in setOf("yes", "no", "auto", "custom") } ?: "auto"}")
            }
        }
    }
}

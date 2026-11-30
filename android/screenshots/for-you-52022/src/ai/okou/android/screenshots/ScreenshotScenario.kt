package ai.okou.android.screenshots

import ai.okou.android.FIRST_SUGGESTION
import ai.okou.android.FIRST_SUGGESTION_TITLE
import ai.okou.android.ForYouApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.NEXT_SUGGESTION_TITLE
import ai.okou.android.R
import ai.okou.android.SUGGESTION_NOTE
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun forYou() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldFeed = app.forYouService
        val oldPrefs = app.snapshotApiPreferences()
        val size = device.executeShellCommand("wm size").substringAfter("Override size:", "").trim()
        val density =
            device.executeShellCommand("wm density").substringAfter("Override density:", "").trim()
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val night = device.executeShellCommand("cmd uimode night").substringAfterLast(":").trim()
        val holdCards = CountDownLatch(1)
        val fixture = ForYouApiFixture()
        app.chatService = fixture.composer.service
        app.composerService = fixture.composer.service
        app.forYouService = fixture.service
        auth.state.value =
            testAuthenticationState(user = "for-you-screenshots-${UUID.randomUUID()}")
        fixture.beforeCards = { holdCards.await() }
        fixture.failCards = true
        var scenario: ActivityScenario<MainActivity>? = null
        var jobs: List<Job> = emptyList()
        fun node(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun text(label: String) = node(By.pkg(app.packageName).text(label))
        fun label(id: Int, vararg args: Any) = app.getString(id, *args)
        fun button(id: Int) = node(By.pkg(app.packageName).desc(label(id)))
        fun waitForActivity(test: (MainActivity) -> Boolean) {
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(device: UiDevice): Boolean {
                            var passed = false
                            scenario?.onActivity { passed = test(it) }
                            return passed
                        }
                    },
                    10_000,
                ),
            )
        }
        fun unreadCount(count: Long) = waitForActivity { activity ->
            val model = ViewModelProvider(activity)[SessionModel::class.java]
            model.uiState.value.ready?.forYou?.state?.value?.unreadCount == count
        }
        fun ime(visible: Boolean) = waitForActivity { activity ->
            val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
            (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true) == visible
        }
        try {
            device.executeShellCommand("cmd uimode night no")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            unreadCount(3)
            ScreenshotCapture.capture("inbox-light.png")
            text(label(R.string.for_you)).click()
            button(R.string.for_you_loading)
            ScreenshotCapture.capture("loading-light.png")
            holdCards.countDown()
            text(label(R.string.for_you_read_failed))
            ScreenshotCapture.capture("read-failure.png")
            fixture.failCards = false
            text(label(R.string.retry)).click()
            text(FIRST_SUGGESTION_TITLE)
            text("Continue in the original chat")
            ScreenshotCapture.capture("suggestion-light.png")
            text(label(R.string.for_you_feedback)).click()
            text(label(R.string.for_you_feedback_dismiss))
            ScreenshotCapture.capture("feedback-light.png")
            fixture.failFeedback = true
            text(label(R.string.for_you_feedback_done)).click()
            text(label(R.string.for_you_action_failed))
            ScreenshotCapture.capture("action-failure.png")
            text(label(R.string.settings_cancel)).click()
            text(label(R.string.for_you_later)).click()
            val cardError = text(label(R.string.for_you_action_failed)).visibleBounds
            val pager = button(R.string.for_you_next).visibleBounds
            check(cardError.bottom <= pager.top && cardError.top > pager.top - pager.height() * 3)
            ScreenshotCapture.capture("card-action-failure.png")
            fixture.failFeedback = false
            text(label(R.string.for_you_write)).click()
            text(label(R.string.for_you_target, "Personal chat"))
            val editText = By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true)
            node(editText).click()
            ime(true)
            node(editText).text = SUGGESTION_NOTE
            waitForActivity {
                ViewModelProvider(it)[SessionModel::class.java]
                    .uiState
                    .value
                    .ready
                    ?.composer
                    ?.uiState
                    ?.value
                    ?.entry(ComposerTarget(suggestionId = FIRST_SUGGESTION))
                    ?.text == SUGGESTION_NOTE
            }
            device.pressBack()
            ime(false)
            check(node(editText).text.contains(SUGGESTION_NOTE))
            ScreenshotCapture.capture("direction-light.png")
            button(R.string.for_you_hide_editor).click()
            device.executeShellCommand("wm size 1000x1000")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("cmd uimode night yes")
            device.awaitChatList(app)
            text(FIRST_SUGGESTION_TITLE)
            unreadCount(2)
            waitForActivity { activity ->
                val configuration = activity.resources.configuration
                configuration.screenWidthDp >= 840 &&
                    configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                        Configuration.UI_MODE_NIGHT_YES
            }
            check(fixture.reads.count { it == FIRST_SUGGESTION } == 1)
            ScreenshotCapture.capture("wide-dark.png")
            device.executeShellCommand("settings put system font_scale 2.0")
            waitForActivity { it.resources.configuration.fontScale == 2f }
            text(label(R.string.for_you_feedback)).click()
            text(label(R.string.for_you_feedback_title))
            ScreenshotCapture.capture("wide-feedback-large.png")
            device.pressBack()
            device.executeShellCommand("settings put system font_scale 1.0")
            waitForActivity { it.resources.configuration.fontScale == 1f }
            button(R.string.for_you_next).click()
            text(NEXT_SUGGESTION_TITLE)
            button(R.string.for_you_next).click()
            text(label(R.string.for_you_automation_paused, "Interview summary"))
            ScreenshotCapture.capture("automation-dark.png")
            fixture.empty = true
            text(label(R.string.for_you_dismiss_reminder)).click()
            val empty = text(label(R.string.for_you_empty)).visibleBounds
            val confirmation = text(label(R.string.for_you_reminder_dismissed)).visibleBounds
            check(confirmation.top >= empty.bottom)
            ScreenshotCapture.capture("empty-dark.png")
        } finally {
            holdCards.countDown()
            scenario?.onActivity { activity ->
                jobs =
                    ViewModelProvider(activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready
                        ?.let {
                            listOfNotNull(
                                it.forYou?.viewModelScope?.coroutineContext?.get(Job),
                                it.composer.viewModelScope.coroutineContext[Job],
                                it.chats.viewModelScope.coroutineContext[Job],
                            )
                        }
                        .orEmpty()
            }
            scenario?.close()
            try {
                runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } }
            } finally {
                fixture.close()
                app.chatService = oldChat
                app.composerService = oldComposer
                app.forYouService = oldFeed
                app.restoreApiPreferences(oldPrefs)
                auth.state.value = oldAuth
                device.executeShellCommand("wm size ${size.ifEmpty { "reset" }}")
                device.executeShellCommand("wm density ${density.ifEmpty { "reset" }}")
                if (font.toFloatOrNull() == null)
                    device.executeShellCommand("settings delete system font_scale")
                else device.executeShellCommand("settings put system font_scale $font")
                device.executeShellCommand(
                    "cmd uimode night ${night.takeIf { it in setOf("yes", "no", "auto", "custom") } ?: "auto"}",
                )
            }
        }
    }
}

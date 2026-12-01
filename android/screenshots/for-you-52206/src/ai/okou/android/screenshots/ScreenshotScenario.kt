package ai.okou.android.screenshots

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
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun forYouSendTarget() {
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
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val night = device.executeShellCommand("cmd uimode night").substringAfterLast(":").trim()
        val fixture = ForYouApiFixture()
        app.chatService = fixture.composer.service
        app.composerService = fixture.composer.service
        app.forYouService = fixture.service
        auth.state.value = testAuthenticationState(user = "for-you-target-${UUID.randomUUID()}")
        var scenario: ActivityScenario<MainActivity>? = null
        var jobs: List<Job> = emptyList()
        fun label(id: Int, vararg args: Any) = app.getString(id, *args)
        fun node(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun text(value: String) = node(By.pkg(app.packageName).text(value))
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
        fun ime(visible: Boolean) = waitForActivity { activity ->
            val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
            (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true) == visible
        }
        fun imeBottom(activity: MainActivity) =
            ViewCompat.getRootWindowInsets(activity.window.decorView)
                ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
        fun editor() = node(By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true))
        fun ready(activity: MainActivity) =
            ViewModelProvider(activity)[SessionModel::class.java].uiState.value.ready
        fun awaitNote() = waitForActivity { activity ->
            val workspace = ready(activity) ?: return@waitForActivity false
            val direction = workspace.forYou?.state?.value?.direction
            direction != null &&
                workspace.composer.uiState.value
                    .entry(ComposerTarget(suggestionId = direction.cardId)).text == SUGGESTION_NOTE
        }
        fun openDirection(name: String) {
            text(label(R.string.for_you_write)).click()
            waitForActivity { activity ->
                val direction = ready(activity)?.forYou?.state?.value?.direction
                direction != null && (direction.chat?.title ?: label(R.string.composer_new)) == name
            }
            editor().click()
            ime(true)
        }
        try {
            device.executeShellCommand("cmd uimode night no")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            text(label(R.string.for_you)).click()
            text(FIRST_SUGGESTION_TITLE)
            openDirection("Personal chat")
            val viewport = device.displayWidth to device.displayHeight
            var keyboardInset = 0
            waitForActivity {
                keyboardInset = imeBottom(it)
                keyboardInset > 0
            }
            check(button(R.string.for_you_hide_editor).visibleBounds.bottom <=
                editor().visibleBounds.top)
            ScreenshotCapture.capture("with-source.png")

            editor().text = SUGGESTION_NOTE
            awaitNote()
            device.pressBack()
            ime(false)
            button(R.string.for_you_hide_editor).click()
            openDirection("Personal chat")
            awaitNote()
            device.pressBack()
            ime(false)
            button(R.string.for_you_hide_editor).click()
            button(R.string.for_you_next).click()
            text(NEXT_SUGGESTION_TITLE)
            val newChat = label(R.string.composer_new)
            openDirection(newChat)
            check((device.displayWidth to device.displayHeight) == viewport)
            waitForActivity { imeBottom(it) == keyboardInset }
            ScreenshotCapture.capture("without-source.png")

            editor().text = SUGGESTION_NOTE
            awaitNote()

            device.pressBack()
            ime(false)
            device.executeShellCommand("cmd uimode night yes")
            device.executeShellCommand("settings put system font_scale 2.0")
            val width = device.displayWidth
            val height = (470 * app.resources.displayMetrics.density).toInt()
            device.executeShellCommand("wm size ${width}x$height")
            waitForActivity {
                val config = it.resources.configuration
                config.fontScale == 2f &&
                    config.screenHeightDp < 480 &&
                    config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            }
            editor().click()
            ime(true)
            awaitNote()
            button(R.string.for_you_hide_editor)
            ScreenshotCapture.capture("dark-large-short.png")
        } finally {
            scenario?.onActivity { activity ->
                jobs =
                    ViewModelProvider(activity)[SessionModel::class.java].uiState.value.ready?.let {
                        listOfNotNull(
                            it.forYou?.viewModelScope?.coroutineContext?.get(Job),
                            it.composer.viewModelScope.coroutineContext[Job],
                            it.chats.viewModelScope.coroutineContext[Job],
                        )
                    }.orEmpty()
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

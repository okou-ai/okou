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
import androidx.test.uiautomator.Direction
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
        var scenario: ActivityScenario<MainActivity>? = null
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
        fun openForYou() {
            auth.state.value = testAuthenticationState(user = "for-you-target-${UUID.randomUUID()}")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            text(label(R.string.for_you)).click()
            text(FIRST_SUGGESTION_TITLE)
        }
        fun closeActivity() {
            val active = scenario ?: return
            var jobs: List<Job> = emptyList()
            active.onActivity { activity ->
                jobs = ready(activity)?.let {
                    listOfNotNull(
                        it.forYou?.viewModelScope?.coroutineContext?.get(Job),
                        it.composer.viewModelScope.coroutineContext[Job],
                        it.chats.viewModelScope.coroutineContext[Job],
                    )
                }.orEmpty()
            }
            active.close()
            scenario = null
            runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } }
        }
        fun openDirection(name: String) {
            val action = By.pkg(app.packageName).text(label(R.string.for_you_write))
            if (!device.hasObject(action)) {
                val card = node(By.pkg(app.packageName).scrollable(true))
                repeat(5) {
                    if (!device.hasObject(action)) card.scroll(Direction.DOWN, .7f)
                }
            }
            node(action).click()
            waitForActivity { activity ->
                val direction = ready(activity)?.forYou?.state?.value?.direction
                direction != null && (direction.chat?.title ?: label(R.string.composer_new)) == name
            }
            editor().click()
            ime(true)
        }
        fun isDark(activity: MainActivity) =
            activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
        fun checkEditorBelowClose() {
            check(button(R.string.for_you_hide_editor).visibleBounds.bottom <=
                editor().visibleBounds.top)
        }
        try {
            device.executeShellCommand("cmd uimode night no")
            openForYou()
            openDirection("Personal chat")
            val viewport = device.displayWidth to device.displayHeight
            var keyboardInset = 0
            waitForActivity {
                keyboardInset = imeBottom(it)
                keyboardInset > 0
            }
            checkEditorBelowClose()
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
            device.pressBack()
            ime(false)
            closeActivity()

            device.executeShellCommand("cmd uimode night yes")
            device.executeShellCommand("settings put system font_scale 2.0")
            openForYou()
            waitForActivity { it.resources.configuration.fontScale == 2f && isDark(it) }
            openDirection("Personal chat")
            checkEditorBelowClose()
            ScreenshotCapture.capture("dark-large.png")
            device.pressBack()
            ime(false)
            closeActivity()

            device.executeShellCommand("settings put system font_scale 1.0")
            val width = viewport.first
            val height = (470 * app.resources.displayMetrics.density).toInt()
            device.executeShellCommand("wm size ${width}x$height")
            openForYou()
            waitForActivity {
                val config = it.resources.configuration
                config.fontScale == 1f && config.screenHeightDp < 480 && isDark(it)
            }
            openDirection("Personal chat")
            checkEditorBelowClose()
            ScreenshotCapture.capture("short.png")
            device.pressBack()
            ime(false)
        } catch (failure: Throwable) {
            runCatching { ScreenshotCapture.capture("diagnostic.png") }
            throw failure
        } finally {
            try {
                closeActivity()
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

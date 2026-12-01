package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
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
import ai.okou.android.foryou.ForYouCard
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import android.net.Uri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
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
    fun matchingDestinations() {
        var viewport = 0 to 0
        var keyboardInset = 0
        captureScenario("with-source") {
            device.executeShellCommand("cmd uimode night no")
            launch()
            openDirection("Personal chat")
            viewport = device.displayWidth to device.displayHeight
            checkEditorBelowClose()
            waitForActivity {
                keyboardInset = imeBottom(it)
                keyboardInset > 0
            }
            ScreenshotCapture.capture("with-source.png")

            editor().text = SUGGESTION_NOTE
            awaitNote()
            dismissKeyboard()
            button(R.string.for_you_hide_editor).click()
            openDirection("Personal chat")
            awaitNote()
            dismissKeyboard()
        }
        captureScenario("without-source") {
            device.executeShellCommand("cmd uimode night no")
            useSourceFreeCard()
            launch()
            waitForActivity { activity ->
                val card = readyState(activity)?.forYou?.state?.value?.current
                card is ForYouCard.Suggestion && card.source == null
            }
            openDirection(label(R.string.composer_new))
            checkEditorBelowClose()
            check((device.displayWidth to device.displayHeight) == viewport)
            waitForActivity { imeBottom(it) == keyboardInset }
            ScreenshotCapture.capture("without-source.png")
            dismissKeyboard()
        }
    }

    @Test
    fun darkThemeAtLargeFontScale() = captureScenario("dark-large") {
        device.executeShellCommand("cmd uimode night yes")
        device.executeShellCommand("settings put system font_scale 2.0")
        val title = "Interview notes, onboarding decisions, and the rollout checklist for next quarter"
        setSourceTitle(title)
        launch()
        waitForActivity { it.resources.configuration.fontScale == 2f && isDark(it) }
        openDirection(title, mayScroll = true)
        checkEditorBelowClose()
        ScreenshotCapture.capture("dark-large.png")
        verifyAccessibleDestination(title)
        dismissKeyboard()
        checkEditorBelowClose()
    }

    @Test
    fun shortWindowWithKeyboard() = captureConstrainedIme("short", 470, 1f)

    @Test
    fun shortWindowWithKeyboardAndLargeFont() = captureConstrainedIme("short-large", 470, 2f)

    @Test
    fun tallKeyboardInRegularHeightWindow() =
        captureConstrainedIme("tight-ime", 490, 1f, withAttachment = true)

    @Test
    fun visibleCardEdgeBelowTheRetainedToolbar() =
        captureConstrainedIme("visible-edge", 590, 1f, withAttachment = true, compact = false)

    private fun captureConstrainedIme(
        name: String,
        heightDp: Int,
        fontScale: Float,
        withAttachment: Boolean = false,
        compact: Boolean = true,
    ) =
        captureScenario(name) {
            device.executeShellCommand("cmd uimode night yes")
            device.executeShellCommand("settings put system font_scale $fontScale")
            val width = device.displayWidth
            val height = (heightDp * density).toInt()
            device.executeShellCommand("wm size ${width}x$height")
            launch()
            waitForActivity {
                val configuration = it.resources.configuration
                configuration.fontScale == fontScale && device.displayHeight == height && isDark(it)
            }
            openDirection("Personal chat", mayScroll = true)
            if (withAttachment) {
                addUnreadableAttachment()
                if (compact) checkCompactAttachment()
            }
            checkCompactToolbar(hidden = compact)
            checkEditorBelowClose()
            ScreenshotCapture.capture("$name.png")
            dismissKeyboard()
            checkCompactToolbar(hidden = false)
            checkEditorBelowClose()
            if (withAttachment) checkInlineAttachment()
        }

    private fun captureScenario(name: String, block: NativeCapture.() -> Unit) {
        NativeCapture().use {
            try {
                it.block()
            } catch (failure: Throwable) {
                runCatching { ScreenshotCapture.capture("$name-diagnostic.png") }
                throw failure
            }
        }
    }

    private class NativeCapture : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val density get() = app.resources.displayMetrics.density
        private val auth = app.authentication as TestAuthentication
        private val oldAuth = auth.state.value
        private val oldChat = app.chatService
        private val oldComposer = app.composerService
        private val oldFeed = app.forYouService
        private val oldPrefs = app.snapshotApiPreferences()
        private val size = device.executeShellCommand("wm size").substringAfter("Override size:", "").trim()
        private val font = device.executeShellCommand("settings get system font_scale").trim()
        private val night = device.executeShellCommand("cmd uimode night").substringAfterLast(":").trim()
        private val fixture = ForYouApiFixture()
        private var scenario: ActivityScenario<MainActivity>? = null

        fun useSourceFreeCard() {
            fixture.firstSuggestionTitle = NEXT_SUGGESTION_TITLE
            fixture.firstDirectionThread = null
            fixture.firstPresetThread = null
        }

        fun setSourceTitle(title: String) {
            val chats = fixture.composer.chats
            val previous = chats.commandResponse
            chats.commandResponse = { request ->
                val path = checkNotNull(request.requestUrl).encodedPath
                if (path.endsWith("/$CHAT_PERSONAL/metadata")) {
                    jsonResponse("""{"id":"$CHAT_PERSONAL","title":"$title"}""")
                } else previous(request)
            }
        }

        fun launch() {
            app.chatService = fixture.composer.service
            app.composerService = fixture.composer.service
            app.forYouService = fixture.service
            auth.state.value = testAuthenticationState(user = "for-you-target-${UUID.randomUUID()}")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            text(label(R.string.for_you)).click()
            text(fixture.firstSuggestionTitle)
        }

        fun label(id: Int) = app.getString(id)
        private fun node(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }
        fun text(value: String) = node(By.pkg(app.packageName).text(value))
        fun button(id: Int) = node(By.pkg(app.packageName).desc(label(id)))
        fun editor() = node(By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true))
        fun readyState(activity: MainActivity) =
            ViewModelProvider(activity)[SessionModel::class.java].uiState.value.ready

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

        private fun ime(visible: Boolean) = waitForActivity { activity ->
            val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
            (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true) == visible
        }

        fun dismissKeyboard() {
            device.pressBack()
            ime(false)
        }

        fun imeBottom(activity: MainActivity) =
            ViewCompat.getRootWindowInsets(activity.window.decorView)
                ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0

        fun isDark(activity: MainActivity) =
            activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES

        fun awaitNote() = waitForActivity { activity ->
            val workspace = readyState(activity) ?: return@waitForActivity false
            val direction = workspace.forYou?.state?.value?.direction
            direction != null &&
                workspace.composer.uiState.value
                    .entry(ComposerTarget(suggestionId = direction.cardId)).text == SUGGESTION_NOTE
        }

        fun openDirection(name: String, mayScroll: Boolean = false) {
            val action = By.pkg(app.packageName).text(label(R.string.for_you_write))
            if (mayScroll && device.wait(Until.findObject(action), 1_000) == null) {
                val card = node(By.pkg(app.packageName).scrollable(true))
                repeat(5) {
                    if (!device.hasObject(action)) card.scroll(Direction.DOWN, .7f)
                }
            }
            node(action).click()
            waitForActivity { activity ->
                val direction = readyState(activity)?.forYou?.state?.value?.direction
                direction != null && (direction.chat?.title ?: label(R.string.composer_new)) == name
            }
            editor().click()
            ime(true)
        }

        fun addUnreadableAttachment() {
            val selection = Uri.parse("content://unavailable-test-document/unavailable.txt")
            var added = false
            waitForActivity { activity ->
                val workspace = readyState(activity) ?: return@waitForActivity false
                val direction = workspace.forYou?.state?.value?.direction ?: return@waitForActivity false
                val target = ComposerTarget(suggestionId = direction.cardId)
                if (!added) {
                    workspace.composer.addAttachments(target.key, target.key, listOf(selection))
                    added = true
                }
                workspace.composer.uiState.value.attachments(target).any {
                    it.filename == "unavailable.txt" && it.failure != null
                }
            }
        }

        fun checkCompactAttachment() {
            node(By.pkg(app.packageName).desc(app.getString(R.string.chat_attachment_count, 1)))
        }

        fun checkInlineAttachment() {
            node(By.pkg(app.packageName).desc("unavailable.txt"))
        }

        fun checkEditorBelowClose() {
            val close = button(R.string.for_you_hide_editor).visibleBounds
            val input = editor().visibleBounds
            check(close.bottom <= input.top && input.height() > 0)
        }

        fun checkCompactToolbar(hidden: Boolean) {
            val title = By.pkg(app.packageName).text(label(R.string.for_you))
            if (hidden) check(device.wait(Until.gone(title), 10_000)) else node(title)
        }

        fun verifyAccessibleDestination(name: String) {
            TestStorage().openOutputFile("destination-a11y.xml").use {
                device.dumpWindowHierarchy(it)
            }
            val description =
                app.getString(R.string.composer_project_destination, label(R.string.for_you_note), name)
            node(By.pkg(app.packageName).desc(description))
        }

        override fun close() {
            try {
                var jobs: List<Job> = emptyList()
                scenario?.onActivity { activity ->
                    jobs = readyState(activity)?.let {
                        listOfNotNull(
                            it.forYou?.viewModelScope?.coroutineContext?.get(Job),
                            it.composer.viewModelScope.coroutineContext[Job],
                            it.chats.viewModelScope.coroutineContext[Job],
                        )
                    }.orEmpty()
                }
                scenario?.close()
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

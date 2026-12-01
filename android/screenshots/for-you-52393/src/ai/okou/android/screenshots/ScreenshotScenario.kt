package ai.okou.android.screenshots

import ai.okou.android.FIRST_SUGGESTION
import ai.okou.android.ForYouApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.NEXT_SUGGESTION
import ai.okou.android.NEXT_SUGGESTION_TITLE
import ai.okou.android.PAUSED_AUTOMATION
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ForYouFeedbackRequest
import ai.okou.android.awaitChatList
import ai.okou.android.foryou.ForYouService
import ai.okou.android.testAuthenticationState
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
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
    @Test
    fun nativePagingAndReadConfirmation() = withFeed("paging") { ui, fixture, _, _ ->
        val second = NEXT_SUGGESTION_TITLE
        val last = ui.app.getString(R.string.for_you_automation_paused, "Interview summary")
        val firstReads = listOf(FIRST_SUGGESTION)
        val secondReads = firstReads + NEXT_SUGGESTION
        ui.page(1, fixture.firstSuggestionTitle)
        ui.reads(fixture, firstReads)
        ui.horizontal(from = .26f, to = .80f)
        ui.page(1, fixture.firstSuggestionTitle)
        check(fixture.reads == firstReads)

        ui.horizontal(from = .71f, to = .56f, steps = 96)
        ui.page(1, fixture.firstSuggestionTitle)
        check(fixture.reads == firstReads)

        // Keep a second page partially visible until a real Android ACTION_CANCEL arrives.
        ui.cancelHorizontalDrag {
            check(fixture.reads == firstReads)
            check(!ui.device.hasObject(ui.text(second)))
        }
        ui.page(1, fixture.firstSuggestionTitle)
        check(fixture.reads == firstReads)

        ui.horizontal()
        ui.page(2, second)
        ui.reads(fixture, secondReads)
        ScreenshotCapture.capture("paging.png")

        ui.find(ui.desc(R.string.for_you_previous)).click()
        ui.page(1, fixture.firstSuggestionTitle)
        ui.find(ui.desc(R.string.for_you_next)).click()
        ui.page(2, second)
        ui.horizontal(from = .20f, to = .82f)
        ui.page(1, fixture.firstSuggestionTitle)
        ui.horizontal()
        ui.page(2, second)
        check(fixture.reads == secondReads)
        ui.horizontal()
        ui.page(3, last)
        ui.reads(fixture, secondReads + PAUSED_AUTOMATION)
        ui.horizontal()
        ui.page(3, last)
        check(fixture.reads == secondReads + PAUSED_AUTOMATION)

        ui.keyboardPrevious()
        ui.page(2, second)
        ui.accessibleNext()
        ui.page(3, last)
        check(fixture.reads == secondReads + PAUSED_AUTOMATION)
        ui.gestureBack { ui.page(3, last) }
        ui.device.awaitChatList(ui.app)
    }

    @Test
    fun verticalScrollSurvivesSwipeAndButtonPaging() = withFeed("scroll") { ui, fixture, _, _ ->
        val heading = ui.text(fixture.firstSuggestionTitle)
        val initialTop = ui.find(heading).visibleBounds.top
        val startY = (ui.device.displayHeight * .75f).toInt()
        val endY = (ui.device.displayHeight * .29f).toInt()
        val x = ui.x(.49f)
        check(ui.device.swipe(x, startY, x, endY, 28))
        ui.device.waitForIdle()
        val feedback = ui.text(ui.app.getString(R.string.for_you_feedback))
        val title = ui.device.findObject(heading)
        check(title == null || title.visibleBounds.top < initialTop) {
            "The vertical swipe from ($x, $startY) to ($x, $endY) left the heading at $initialTop"
        }
        val feedbackY = ui.find(feedback).visibleBounds.centerY()
        ui.position(1)
        ui.reads(fixture, listOf(FIRST_SUGGESTION))
        ui.horizontal()
        ui.page(2, NEXT_SUGGESTION_TITLE)
        ui.find(ui.desc(R.string.for_you_previous)).click()
        ui.position(1)
        check(kotlin.math.abs(ui.find(feedback).visibleBounds.centerY() - feedbackY) <= 3)
    }

    @Test
    fun pagingLockDuringEditingFeedbackAndSubmission() = withFeed("locks") { ui, fixture, started, release ->
        val firstReads = listOf(FIRST_SUGGESTION)
        ui.page(1, fixture.firstSuggestionTitle)
        ui.reads(fixture, firstReads)
        ui.reveal(R.string.for_you_write).click()
        val close = ui.desc(R.string.for_you_hide_editor)
        ui.find(close)
        check(!ui.device.hasObject(ui.desc(R.string.for_you_next)))
        ui.horizontal(y = (ui.find(close).visibleBounds.top * .72).toInt())
        ui.find(close)
        check(!ui.device.hasObject(ui.text(NEXT_SUGGESTION_TITLE)))
        check(fixture.reads == firstReads)
        ui.find(close).click()
        ui.position(1)

        val feedback = R.string.for_you_feedback
        val heading = ui.text(ui.app.getString(R.string.for_you_feedback_title))
        val cancel = ui.text(ui.app.getString(R.string.settings_cancel))
        ui.reveal(feedback).click()
        val panelY = ui.find(heading).visibleBounds.centerY()
        ui.horizontal(y = panelY)
        ui.find(heading)
        check(fixture.reads == firstReads)
        ui.find(cancel).click()
        ui.position(1)

        // "Later" submits from the card body, leaving the underlying pager available to probe.
        ui.reveal(R.string.for_you_later).click()
        runBlocking { withTimeout(8_000) { started.await() } }
        ui.horizontal()
        ui.position(1)
        ui.find(ui.desc(R.string.for_you_next)).click()
        ui.position(1)
        check(fixture.reads == firstReads)
        release.complete(Unit)
        ui.position(1, 2)
        ui.reads(fixture, firstReads + NEXT_SUGGESTION)
        ui.horizontal()
        ui.reads(fixture, firstReads + NEXT_SUGGESTION + PAUSED_AUTOMATION)
        ui.position(2, 2)
    }

    private fun withFeed(
        name: String,
        test: (Device, ForYouApiFixture, CompletableDeferred<Unit>, CompletableDeferred<Unit>) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldComposer = app.composerService
        val oldFeed = app.forYouService
        val oldPrefs = app.snapshotApiPreferences()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val device = Device(app, UiDevice.getInstance(instrumentation))
        ForYouApiFixture().use { fixture ->
            val size = device.device.executeShellCommand("wm size")
                .lineSequence().firstOrNull { it.startsWith("Override size:") }
                ?.substringAfter(":")?.trim() ?: "reset"
            try {
                if (name == "scroll") {
                    device.shortenViewport()
                    fixture.firstSuggestionTitle = (1..6).joinToString(" ") { "Interview notes $it." }
                }
                app.chatService = fixture.composer.service
                app.composerService = fixture.composer.service
                app.forYouService = object : ForYouService by fixture.service {
                    override suspend fun feedback(id: String, request: ForYouFeedbackRequest) {
                        started.complete(Unit)
                        release.await()
                        fixture.service.feedback(id, request)
                    }
                }
                auth.state.value = testAuthenticationState(user = "for-you-paging-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        device.device.awaitChatList(app)
                        device.find(device.text(app.getString(R.string.for_you))).click()
                        test(device, fixture, started, release)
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
                if (name == "scroll") device.device.executeShellCommand("wm size $size")
            }
        }
    }

    private class Device(val app: TestOkouApplication, val device: UiDevice) {
        fun text(value: String): BySelector = By.pkg(app.packageName).text(value)

        fun desc(id: Int): BySelector = By.pkg(app.packageName).desc(app.getString(id))

        fun find(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 8_000)) { "Missing $selector" }

        fun reads(fixture: ForYouApiFixture, expected: List<String>) =
            await("Expected reads $expected, found ${fixture.reads}") { fixture.reads == expected }

        fun page(index: Int, label: String) {
            position(index)
            find(text(label))
        }

        fun position(index: Int, total: Int = 3) {
            find(By.pkg(app.packageName).desc(app.getString(R.string.for_you_position_description, index, total)))
        }

        fun footer() = find(desc(R.string.for_you_previous))

        fun x(fraction: Float) = (device.displayWidth * fraction).toInt()

        fun shortenViewport() {
            val height = device.displayHeight * 3 / 4
            device.executeShellCommand("wm size ${device.displayWidth}x$height")
            await("The short viewport did not apply") { device.displayHeight == height }
        }

        fun horizontal(
            from: Float = .84f,
            to: Float = .16f,
            steps: Int = 8,
            y: Int = (device.displayHeight * .42).toInt(),
        ) {
            check(device.swipe(x(from), y, x(to), y, steps))
            device.waitForIdle()
        }

        fun reveal(label: Int) = find(text(app.getString(label)).also { selector ->
            val end = footer().visibleBounds.top
            repeat(3) {
                if (!device.hasObject(selector)) {
                    check(device.swipe(x(.48f), (end * .85).toInt(), x(.48f), (end * .34).toInt(), 30))
                }
            }
        })

        fun keyboardPrevious() {
            val control = desc(R.string.for_you_previous)
            val focusedLabel = By.copy(control).focused(true)
            val focusedControl = By.focused(true).hasChild(By.copy(control))
            fun previousFocused() = device.hasObject(focusedLabel) || device.hasObject(focusedControl)
            repeat(20) {
                if (!previousFocused()) {
                    check(device.pressKeyCode(KeyEvent.KEYCODE_TAB))
                    device.waitForIdle()
                }
            }
            check(previousFocused())
            check(device.pressKeyCode(KeyEvent.KEYCODE_ENTER))
        }

        fun accessibleNext() {
            val label = app.getString(R.string.for_you_next)
            val root = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow)
            fun findNext(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if (node.contentDescription?.toString() == label) return node
                return (0 until node.childCount).firstNotNullOfOrNull { node.getChild(it)?.let(::findNext) }
            }
            val button = checkNotNull(findNext(root)) { "The paging control has no accessibility label" }
            val action = if (button.isClickable) button else checkNotNull(button.parent)
            check(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }

        fun cancelHorizontalDrag(whileDragging: () -> Unit) {
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val down = SystemClock.uptimeMillis()
            val y = device.displayHeight * .42f
            fun send(action: Int, fraction: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x(fraction).toFloat(), y, 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    check(automation.injectInputEvent(event, true))
                } finally {
                    event.recycle()
                }
            }
            send(MotionEvent.ACTION_DOWN, .8f)
            try {
                for (part in 1..10) {
                    send(MotionEvent.ACTION_MOVE, .8f - .032f * part)
                    SystemClock.sleep(16)
                }
                whileDragging()
            } finally {
                send(MotionEvent.ACTION_CANCEL, .48f)
                device.waitForIdle()
            }
        }

        fun gestureBack(assertOpen: () -> Unit) {
            val gestural = "com.android.internal.systemui.navbar.gestural"
            val old = device.executeShellCommand("cmd overlay list").lineSequence()
                .firstOrNull { it.startsWith("[x] com.android.internal.systemui.navbar.") }
                ?.substringAfter("[x] ")?.trim()
            try {
                fun gesturalNavigation() =
                    device.executeShellCommand("settings get secure navigation_mode").trim() == "2"
                if (!gesturalNavigation()) {
                    device.executeShellCommand("cmd overlay enable-exclusive --category $gestural")
                    await("Gestural navigation is disabled", ::gesturalNavigation)
                }
                assertOpen()
                val y = (device.displayHeight * .42).toInt()
                check(device.swipe(0, y, x(.36f), y, 22))
                device.awaitChatList(app)
            } finally {
                if (old != null && old != gestural)
                    device.executeShellCommand("cmd overlay enable-exclusive --category $old")
            }
        }

        private fun await(message: String, test: () -> Boolean) {
            check(device.wait(object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) = test()
            }, 8_000)) { message }
        }
    }
}

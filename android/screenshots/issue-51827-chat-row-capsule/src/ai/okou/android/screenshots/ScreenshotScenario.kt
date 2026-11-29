package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.chatEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import android.graphics.Rect
import android.os.LocaleList
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun defaultFontCapsules() = capture("normal", 1f)

    @Test
    fun largeFontCapsules() = capture("large", 2f)

    private fun capture(prefix: String, fontScale: Float) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val priorAuth = auth.state.value
        val priorService = app.chatService
        val priorPreferences = app.snapshotApiPreferences()
        val priorInitialPreferences = app.initialPreferences
        val localeManager = checkNotNull(app.getSystemService(LocaleManager::class.java))
        val priorLocales = localeManager.applicationLocales
        fun override(property: String) = device.executeShellCommand("wm $property")
            .lineSequence().firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ")?.trim() ?: "reset"
        val priorSize = override("size")
        val priorDensity = override("density")
        val priorFont = device.executeShellCommand("settings get system font_scale").trim()
        val priorLongPress = device.executeShellCommand("settings get secure long_press_timeout").trim()
        fun restoreSetting(namespace: String, key: String, value: String) {
            device.executeShellCommand(
                if (value == "null") "settings delete $namespace $key"
                else "settings put $namespace $key $value",
            )
        }
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val chat = "准备下周的团队分享"
        val project = "品牌发布"
        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size 1000x900")
            device.executeShellCommand("settings put system font_scale $fontScale")
            // Keep the real ripple visible long enough to read the rendered frame.
            device.executeShellCommand("settings put secure long_press_timeout 3000")
            app.initialPreferences = testPreferences().copy(
                theme = UserPreferencesTheme.DARK,
                locale = UserPreferencesLocale.ZH_HANS,
                colorTheme = UserPreferencesColorTheme.DEEP_LAGOON,
            )
            instrumentation.runOnMainSync { localeManager.applicationLocales = LocaleList.forLanguageTags("zh-Hans") }
            auth.state.value = testAuthenticationState(user = "row-capsule-${UUID.randomUUID()}")
            ChatListApiFixture().use { fixture ->
                val personal = chatEventWire(title = chat)
                val child = chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 23,
                    thread = CHAT_IN_PROJECT,
                    extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                )
                fixture.events = { request ->
                    val events = if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                        "$personal,$child" else ""
                    jsonResponse("""{"events":[$events],"hasMore":false}""")
                }
                fixture.projects = {
                    jsonResponse(
                        """{"projects":[{"id":"$CHAT_PROJECT","name":"$project","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}""",
                    )
                }
                app.chatService = fixture.service
                ActivityScenario.launch(MainActivity::class.java).use { activity ->
                    val chatSelector = By.pkg(app.packageName).text(chat)
                    val projectSelector = By.pkg(app.packageName).text(project)
                    checkNotNull(device.wait(Until.findObject(chatSelector), 15_000)).click()
                    check(device.wait(Until.hasObject(By.pkg(app.packageName).desc(app.getString(R.string.chat_actions))), 10_000))
                    check(app.resources.configuration.fontScale == fontScale)
                    fun rowBounds(node: UiObject2): Rect = generateSequence(node) { it.parent }
                        .first { it.isClickable }.visibleBounds
                    fun chatBounds(): Rect? = device.findObjects(chatSelector)
                        .filter { it.visibleBounds.centerX() < 400 }
                        .map(::rowBounds)
                        .firstOrNull { it.centerX() < 400 }
                    val bounds = checkNotNull(chatBounds())
                    val projectBounds = rowBounds(checkNotNull(device.wait(Until.findObject(projectSelector), 5_000)))
                    TestStorage().openOutputFile("$prefix-bounds.txt").use {
                        it.write("chat $bounds\nproject $projectBounds\n".toByteArray())
                    }
                    check(bounds.width() >= 280 && bounds.height() >= 56 && projectBounds.width() >= 280) {
                        "The row bounds are chat $bounds and Project $projectBounds"
                    }
                    if (fontScale > 1) check(bounds.height() > 56) { "Large chat row remained ${bounds.height()}px" }
                    val pointer = MotionEvent.PointerProperties().apply {
                        id = 0
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                    fun send(down: Long, action: Int, x: Float, y: Float) {
                        activity.onActivity { owner ->
                            val origin = IntArray(2)
                            owner.window.decorView.getLocationOnScreen(origin)
                            val coords = MotionEvent.PointerCoords().apply {
                                this.x = x - origin[0]
                                this.y = y - origin[1]
                                pressure = 1f
                                size = 1f
                            }
                            val event = MotionEvent.obtain(
                                down, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer), arrayOf(coords),
                                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
                            )
                            try {
                                owner.dispatchTouchEvent(event)
                            } finally {
                                event.recycle()
                            }
                        }
                    }
                    fun pixel(x: Int, y: Int): Int {
                        val frame = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                        return try { frame.getPixel(x, y) } finally { frame.recycle() }
                    }
                    fun awaitPixel(x: Int, y: Int, predicate: (Int) -> Boolean) {
                        val end = SystemClock.uptimeMillis() + 1500
                        do {
                            if (predicate(pixel(x, y))) return
                        } while (SystemClock.uptimeMillis() < end)
                        error("Expected rendered state at ($x, $y)")
                    }
                    fun press(row: Rect, name: String) {
                        val x = row.exactCenterX()
                        val y = row.exactCenterY()
                        val probeX = row.right - 34
                        val base = pixel(probeX, row.centerY())
                        val down = SystemClock.uptimeMillis()
                        send(down, MotionEvent.ACTION_DOWN, x, y)
                        try {
                            awaitPixel(probeX, row.centerY()) { it != base }
                            ScreenshotCapture.capture("$prefix-$name-press.png")
                        } finally {
                            send(down, MotionEvent.ACTION_CANCEL, x, y)
                        }
                        awaitPixel(probeX, row.centerY()) { it == base }
                    }
                    ScreenshotCapture.capture("$prefix-selected.png")
                    press(bounds, "chat")
                    press(projectBounds, "project")
                    val x = bounds.exactCenterX()
                    val y = bounds.exactCenterY()
                    val selectedColor = pixel(bounds.right - 38, bounds.centerY())
                    for ((sign, name) in listOf(-1 to "left", 1 to "right")) {
                        val down = SystemClock.uptimeMillis()
                        val movedX = x + 104 * sign
                        send(down, MotionEvent.ACTION_DOWN, x, y)
                        try {
                            send(down, MotionEvent.ACTION_MOVE, movedX, y)
                            val moved = device.wait(object : Condition<UiDevice, Rect?> {
                                override fun apply(device: UiDevice): Rect? = chatBounds()?.takeIf { current ->
                                    val delta = if (sign < 0) bounds.right - current.right else current.left - bounds.left
                                    delta in 101..107
                                }
                            }, 5_000)
                            checkNotNull(moved) { "Missing $name swipe from $bounds, saw ${chatBounds()}" }
                            ScreenshotCapture.capture("$prefix-swipe-$name.png")
                        } finally {
                            send(down, MotionEvent.ACTION_CANCEL, movedX, y)
                        }
                        check(device.wait(object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice) = chatBounds() == bounds
                        }, 5_000))
                        awaitPixel(bounds.right - 38, bounds.centerY()) { it == selectedColor }
                    }
                    ScreenshotCapture.capture("$prefix-restored.png")
                }
            }
        } finally {
            auth.state.value = priorAuth
            app.chatService = priorService
            app.restoreApiPreferences(priorPreferences)
            app.initialPreferences = priorInitialPreferences
            instrumentation.runOnMainSync { localeManager.applicationLocales = priorLocales }
            device.executeShellCommand("wm size $priorSize")
            device.executeShellCommand("wm density $priorDensity")
            restoreSetting("system", "font_scale", priorFont)
            restoreSetting("secure", "long_press_timeout", priorLongPress)
            cache.restore()
        }
    }
}

package ai.okou.android.screenshots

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
import ai.okou.android.resolvePalette
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import android.graphics.Color
import android.graphics.Rect
import android.os.LocaleList
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlin.math.abs
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun regularRows() = capture("normal", 1f)

    @Test
    fun scaledRows() = capture("large", 2f)

    private fun capture(prefix: String, fontScale: Float) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousService = app.chatService
        val previousPreferences = app.snapshotApiPreferences()
        val previousInitialPreferences = app.initialPreferences
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val localeManager = checkNotNull(app.getSystemService(LocaleManager::class.java))
        val previousLocales = localeManager.applicationLocales
        fun override(setting: String) = device.executeShellCommand("wm $setting")
            .lineSequence().firstOrNull { it.startsWith("Override ") }?.substringAfter(": ")?.trim()
            ?: "reset"
        val previousSize = override("size")
        val previousDensity = override("density")
        val previousFont = device.executeShellCommand("settings get system font_scale").trim()
        val previousLongPress = device.executeShellCommand("settings get secure long_press_timeout").trim()
        fun restoreSetting(namespace: String, key: String, value: String) {
            device.executeShellCommand(
                if (value == "null") "settings delete $namespace $key" else "settings put $namespace $key $value",
            )
        }
        val failures = mutableListOf<Throwable>()
        try {
            device.executeShellCommand("wm size 1000x900")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("settings put system font_scale $fontScale")
            // Leave time to capture the native ripple before the long-press menu opens.
            device.executeShellCommand("settings put secure long_press_timeout 3000")
            val dark = fontScale > 1f
            val palette = if (dark) UserPreferencesColorTheme.DEEP_LAGOON else UserPreferencesColorTheme.DEFAULT
            app.initialPreferences = testPreferences().copy(
                theme = if (dark) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                locale = UserPreferencesLocale.ZH_HANS,
                colorTheme = palette,
            )
            instrumentation.runOnMainSync {
                localeManager.applicationLocales = LocaleList.forLanguageTags("zh-Hans")
            }
            auth.state.value = testAuthenticationState(user = "swipe-capsules-${UUID.randomUUID()}")
            val ordinaryTitle = "整理品牌发布素材"
            val selectedTitle = "准备下周的团队分享"
            val projectTitle = "Research"
            ChatListApiFixture().use { fixture ->
                val personal = chatEventWire(title = selectedTitle)
                val child = chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 23,
                    thread = CHAT_IN_PROJECT,
                    extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    title = ordinaryTitle,
                )
                fixture.events = { request ->
                    val events = if (request.requestUrl?.queryParameter("sinceSeqId") == null) "$personal,$child" else ""
                    jsonResponse("""{"events":[$events],"hasMore":false}""")
                }
                app.chatService = fixture.service
                ActivityScenario.launch(MainActivity::class.java).use { activity ->
                    fun selector(title: String) = By.pkg(app.packageName).text(title)
                    fun text(title: String) = checkNotNull(
                        device.wait(Until.findObject(selector(title)), 15_000),
                    ) { "Missing $title" }
                    fun row(title: String): Rect? = device.findObjects(selector(title))
                        .filter { it.visibleBounds.centerX() < 320 }
                        .mapNotNull { node ->
                            generateSequence(node) { it.parent }.firstOrNull { it.isClickable }?.visibleBounds
                        }
                        .firstOrNull { it.centerX() < 320 }
                    fun bounds(title: String) = checkNotNull(row(title)) { "Missing row for $title" }
                    fun pixel(x: Int, y: Int): Int {
                        val frame = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                        return try { frame.getPixel(x, y) } finally { frame.recycle() }
                    }
                    fun awaitPixel(x: Int, y: Int, expected: Int) {
                        var observed = 0
                        val matched = device.wait(object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice): Boolean {
                                observed = pixel(x, y)
                                return observed == expected
                            }
                        }, 5_000)
                        check(matched) {
                            "Pixel ($x, $y) expected ${expected.toUInt().toString(16)}, got ${observed.toUInt().toString(16)}"
                        }
                    }
                    text(projectTitle).click()
                    text(ordinaryTitle)
                    text(selectedTitle).click()
                    check(device.wait(
                        Until.hasObject(By.pkg(app.packageName).desc(app.getString(R.string.chat_actions))),
                        10_000,
                    ))
                    val colors = resolvePalette(palette, dark)
                    val surface = colors.surface.toArgb()
                    val selectedFill = colors.secondaryContainer.toArgb()
                    val pointer = MotionEvent.PointerProperties().apply {
                        id = 0
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                    fun send(row: Rect, down: Long, action: Int, displacement: Float = 0f) {
                        activity.onActivity { owner ->
                            val origin = IntArray(2)
                            owner.window.decorView.getLocationOnScreen(origin)
                            val coordinates = MotionEvent.PointerCoords().apply {
                                x = row.exactCenterX() + displacement - origin[0]
                                y = row.exactCenterY() - origin[1]
                                pressure = 1f
                                size = 1f
                            }
                            val event = MotionEvent.obtain(
                                down, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer),
                                arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0,
                                InputDevice.SOURCE_TOUCHSCREEN, 0,
                            )
                            try { owner.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                    }
                    fun press(resting: Rect, name: String) {
                        val probeX = resting.right - 34
                        val base = pixel(probeX, resting.centerY())
                        val down = SystemClock.uptimeMillis()
                        send(resting, down, MotionEvent.ACTION_DOWN)
                        try {
                            check(device.wait(object : Condition<UiDevice, Boolean> {
                                override fun apply(device: UiDevice) = pixel(probeX, resting.centerY()) != base
                            }, 2_000)) { "No ripple for $name" }
                            check(pixel(resting.left + 5, resting.top + 4) == surface) { "Pressed $name extends past its cap" }
                            ScreenshotCapture.capture("$prefix-$name-press.png")
                        } finally {
                            send(resting, down, MotionEvent.ACTION_CANCEL)
                        }
                        awaitPixel(probeX, resting.centerY(), base)
                    }
                    fun swipe(title: String, distance: Int, fill: Int, image: String) {
                        val resting = bounds(title)
                        val radius = resting.height() / 2
                        val activeCapX = if (distance > 0) resting.left else resting.right - radius
                        fun capPixels(): IntArray {
                            val frame = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                            return try {
                                IntArray(radius * 6).also {
                                    frame.getPixels(it, 0, radius, activeCapX, resting.top, radius, 6)
                                }
                            } finally {
                                frame.recycle()
                            }
                        }
                        val restingCap = capPixels()
                        val down = SystemClock.uptimeMillis()
                        send(resting, down, MotionEvent.ACTION_DOWN)
                        try {
                            send(resting, down, MotionEvent.ACTION_MOVE, distance.toFloat())
                            checkNotNull(device.wait(object : Condition<UiDevice, Rect?> {
                                override fun apply(device: UiDevice) = row(title)?.takeIf {
                                    val exposure = if (distance > 0) it.left - resting.left else resting.right - it.right
                                    kotlin.math.abs(exposure - kotlin.math.abs(distance)) <= 3
                                }
                            }, 5_000)) { "$title did not follow the drag" }
                            fun edgeX(inset: Int) =
                                if (distance > 0) resting.left + inset else resting.right - 1 - inset
                            val boundary = kotlin.math.abs(distance) + 8
                            val track = if (kotlin.math.abs(distance) >= 72) colors.primary.toArgb() else selectedFill
                            awaitPixel(edgeX(28), resting.top + 5, track)
                            awaitPixel(edgeX(boundary), resting.top + 4, track)
                            awaitPixel(edgeX(boundary), resting.centerY() + 8, fill)
                            awaitPixel(edgeX(5), resting.top + 4, surface)
                            if (fill == surface) {
                                val frame = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                                try {
                                    check((0 until resting.height() / 2).all { inset ->
                                        val x = edgeX(resting.width() - 1 - inset)
                                        (0 until 6).all { y ->
                                            val color = frame.getPixel(x, resting.top + y)
                                            abs(Color.red(color) - Color.red(surface)) <= 1 &&
                                                abs(Color.green(color) - Color.green(surface)) <= 1 &&
                                                abs(Color.blue(color) - Color.blue(surface)) <= 1
                                        }
                                    }) { "Action color reached the opposite cap: $title, $distance" }
                                } finally {
                                    frame.recycle()
                                }
                            }
                            ScreenshotCapture.capture("$prefix-$image.png")
                            val nearStart = if (distance > 0) 0.25f else -0.25f
                            send(resting, down, MotionEvent.ACTION_MOVE, nearStart)
                            check(device.wait(object : Condition<UiDevice, Boolean> {
                                override fun apply(device: UiDevice) =
                                    row(title) == resting && capPixels().contentEquals(restingCap)
                            }, 5_000)) { "Action color remained at the resting pixel: $title, $distance" }
                            send(resting, down, MotionEvent.ACTION_MOVE, distance.toFloat())
                        } finally {
                            send(resting, down, MotionEvent.ACTION_CANCEL, distance.toFloat())
                        }
                        check(device.wait(object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice) = row(title) == resting
                        }, 5_000)) { "$title did not return after cancellation" }
                        awaitPixel(resting.right - 8, resting.centerY() + 8, fill)
                    }
                    val ordinary = bounds(ordinaryTitle)
                    val selected = bounds(selectedTitle)
                    check(app.resources.configuration.fontScale == fontScale)
                    check(if (fontScale > 1f) ordinary.height() > 56 else ordinary.height() == 56)
                    check(selected.height() == ordinary.height())
                    press(selected, "chat")
                    press(bounds(projectTitle), "project")
                    swipe(ordinaryTitle, 48, surface, "ordinary-right")
                    swipe(ordinaryTitle, -104, surface, "ordinary-left")
                    swipe(selectedTitle, 104, selectedFill, "selected-right")
                    swipe(selectedTitle, -104, selectedFill, "selected-left")
                    ScreenshotCapture.capture("$prefix-restored.png")
                    TestStorage().openOutputFile("$prefix-geometry.txt").use {
                        it.write("Font scale: $fontScale\nOrdinary: $ordinary\nSelected: $selected\n"
                            .plus("Verified curved edges in both directions and no action color on the covered cap.\n")
                            .plus("Matched the resting cap at 0.25 px while touch remained down in both directions.\n")
                            .toByteArray())
                    }
                }
            }
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            for (cleanup in listOf<() -> Unit>(
                { auth.state.value = previousAuth },
                { app.chatService = previousService },
                { app.restoreApiPreferences(previousPreferences) },
                { app.initialPreferences = previousInitialPreferences },
                { instrumentation.runOnMainSync { localeManager.applicationLocales = previousLocales } },
                { device.executeShellCommand("wm size $previousSize") },
                { device.executeShellCommand("wm density $previousDensity") },
                { restoreSetting("system", "font_scale", previousFont) },
                { restoreSetting("secure", "long_press_timeout", previousLongPress) },
                { cache.restore() },
            )) {
                try { cleanup() } catch (failure: Throwable) { failures += failure }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

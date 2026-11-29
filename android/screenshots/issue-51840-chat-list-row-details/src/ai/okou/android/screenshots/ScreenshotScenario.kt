package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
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
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun regularChatList() = capture("normal", 1f, dark = false)

    @Test
    fun scaledChatList() = capture("large", 2f, dark = true)

    @Test
    fun shortEmptyList() = capture("short", 1f, dark = false, shortEmpty = true)

    private fun capture(prefix: String, fontScale: Float, dark: Boolean, shortEmpty: Boolean = false) {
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
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        try {
            device.executeShellCommand(if (shortEmpty) "wm size 430x498" else "wm size 1000x900")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("settings put system font_scale $fontScale")
            app.initialPreferences = testPreferences().copy(
                theme = if (dark) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                locale = UserPreferencesLocale.ZH_HANS,
                colorTheme = UserPreferencesColorTheme.DEFAULT,
            )
            instrumentation.runOnMainSync {
                localeManager.applicationLocales = LocaleList.forLanguageTags("zh-Hans")
            }
            auth.state.value = testAuthenticationState(user = "list-details-${UUID.randomUUID()}")
            ChatListApiFixture().use { fixture ->
                if (shortEmpty) {
                    fixture.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
                    fixture.projects = { jsonResponse("""{"projects":[],"latestEventId":null,"latestSeqId":0}""") }
                    fixture.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
                } else seedList(fixture)
                app.chatService = fixture.service
                ActivityScenario.launch(MainActivity::class.java).use scenario@{ activity ->
                    fun selector(title: String) = By.pkg(app.packageName).text(title)
                    fun text(title: String) = checkNotNull(device.wait(Until.findObject(selector(title)), 15_000)) {
                        "Missing list entry $title"
                    }
                    val filter = By.pkg(app.packageName).desc(app.getString(R.string.chat_filter))
                    fun openFilter() = checkNotNull(device.wait(Until.findObject(filter), 10_000)).click()
                    val emptyLabel = app.getString(R.string.chat_empty_unread)
                    if (shortEmpty) {
                        text(app.getString(R.string.chat_empty))
                        openFilter()
                        text(app.getString(R.string.chat_unread)).click()
                        val compact = text(emptyLabel).visibleBounds
                        ScreenshotCapture.capture("$prefix-compact.png")
                        check(kotlin.math.abs(compact.centerX() - 215) <= 2) {
                            "Expected the centered compact state, got $compact in ${device.displayWidth}x${device.displayHeight}"
                        }
                        device.executeShellCommand("wm size 430x375")
                        val textOnly = device.wait(object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice): Boolean {
                                val label = device.findObject(selector(emptyLabel)) ?: return false
                                return label.visibleBounds.left < 70
                            }
                        }, 10_000)
                        check(textOnly) { "Text fallback did not align to the start" }
                        text(app.getString(R.string.chat_back_to_inbox))
                        text(app.getString(R.string.composer_new))
                        ScreenshotCapture.capture("$prefix-text.png")
                        return@scenario
                    }
                    fun rowBounds(node: UiObject2): Rect = generateSequence(node) { it.parent }
                        .first { it.isClickable }.visibleBounds
                    fun listRow(title: String): Rect? = device.findObjects(selector(title))
                        .filter { it.visibleBounds.centerX() < 320 }
                        .map(::rowBounds)
                        .firstOrNull { it.centerX() < 320 }
                    fun bounds(title: String) = checkNotNull(listRow(title)) { "No row for $title" }
                    fun pixel(x: Int, y: Int): Int {
                        val frame = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                        return try { frame.getPixel(x, y) } finally { frame.recycle() }
                    }
                    fun awaitPixel(x: Int, y: Int, expected: Int) {
                        val end = SystemClock.uptimeMillis() + 3000
                        var actual: Int
                        do {
                            actual = pixel(x, y)
                            if (actual == expected) return
                        } while (SystemClock.uptimeMillis() < end)
                        error("Pixel ($x, $y) expected ${expected.toUInt().toString(16)}, got ${actual.toUInt().toString(16)}")
                    }
                    val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark)
                    text(PROJECT).click()
                    text(PROJECT_PIN)
                    text(SELECTED).click()
                    check(device.wait(Until.hasObject(By.pkg(app.packageName).desc(app.getString(R.string.chat_actions))), 10_000))
                    val pinInside = bounds(PROJECT_PIN)
                    val ordinaryInside = bounds(PROJECT_ROW)
                    val pinOutside = bounds(OUTSIDE_PIN)
                    val selected = bounds(SELECTED)
                    val measuredFontScale = app.resources.configuration.fontScale
                    check(measuredFontScale == fontScale) { "Font scale $measuredFontScale" }
                    check(pinInside.left - pinOutside.left == 24) { "Incorrect Project inset: $pinInside / $pinOutside" }
                    check(pinInside.right == pinOutside.right) { "Trailing edges are misaligned" }
                    check(listOf(pinInside, ordinaryInside, pinOutside).all { it.height() == selected.height() })
                    check(if (fontScale > 1f) selected.height() > 56 else selected.height() == 56) {
                        "Unexpected row height ${selected.height()} px"
                    }
                    fun checkSeparator(pin: Rect, ordinary: Rect) {
                        check(ordinary.top - pin.bottom == 13) { "Pin gap $pin / $ordinary" }
                        val y = pin.bottom + 6
                        val surface = colors.surface.toArgb()
                        val line = colors.outlineVariant.toArgb()
                        awaitPixel(pin.left + 16, y, line)
                        check(pixel(pin.left + 15, y) == surface && pixel(pin.right - 16, y) == surface)
                        check(pixel(pin.right - 17, y) == line)
                        check(pixel(pin.centerX(), y - 1) == surface && pixel(pin.centerX(), y + 1) == surface)
                    }
                    checkSeparator(pinInside, ordinaryInside)
                    checkSeparator(pinOutside, selected)
                    TestStorage().openOutputFile("$prefix-geometry.txt").use {
                        it.write(("font scale: $measuredFontScale\nProject pinned: $pinInside\n" +
                            "Project ordinary: $ordinaryInside\nOutside pinned: $pinOutside\n" +
                            "Outside selected: $selected\nVerified both separator insets: 16px\n" +
                            "Verified both separators: 1px with 6px on either side\n").toByteArray())
                    }
                    val selectedColor = colors.secondaryContainer.toArgb()
                    awaitPixel(selected.right - 38, selected.centerY(), selectedColor)
                    ScreenshotCapture.capture("$prefix-inbox.png")

                    val pointer = MotionEvent.PointerProperties().apply {
                        id = 0
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                    val x = selected.exactCenterX()
                    val y = selected.exactCenterY()
                    fun send(down: Long, action: Int, screenX: Float) {
                        activity.onActivity { owner ->
                            val origin = IntArray(2)
                            owner.window.decorView.getLocationOnScreen(origin)
                            val coordinates = MotionEvent.PointerCoords().apply {
                                this.x = screenX - origin[0]
                                this.y = y - origin[1]
                                pressure = 1f
                                size = 1f
                            }
                            val event = MotionEvent.obtain(
                                down, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer), arrayOf(coordinates),
                                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
                            )
                            try { owner.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                    }
                    fun swipe(distance: Int, image: String, armed: Boolean) {
                        val down = SystemClock.uptimeMillis()
                        send(down, MotionEvent.ACTION_DOWN, x)
                        try {
                            send(down, MotionEvent.ACTION_MOVE, x + distance)
                            val moved = device.wait(object : Condition<UiDevice, Rect?> {
                                override fun apply(device: UiDevice): Rect? = listRow(SELECTED)?.takeIf {
                                    val exposure = if (distance > 0) it.left - selected.left else selected.right - it.right
                                    kotlin.math.abs(exposure - kotlin.math.abs(distance)) <= 3
                                }
                            }, 5_000)
                            checkNotNull(moved) { "Swipe $distance from $selected. Saw ${listRow(SELECTED)}" }
                            val probe = if (distance > 0) selected.left + 46 else selected.right - 46
                            awaitPixel(probe, selected.top + 6, if (armed) colors.primary.toArgb() else selectedColor)
                            ScreenshotCapture.capture("$prefix-$image.png")
                        } finally {
                            send(down, MotionEvent.ACTION_CANCEL, x + distance)
                        }
                        check(device.wait(object : Condition<UiDevice, Boolean> {
                            override fun apply(device: UiDevice) = listRow(SELECTED) == selected
                        }, 5_000))
                        awaitPixel(selected.right - 38, selected.centerY(), selectedColor)
                    }
                    if (fontScale == 1f) swipe(-60, "swipe-below", armed = false)
                    swipe(-104, "swipe-left", armed = true)
                    if (fontScale == 1f) {
                        swipe(104, "swipe-right", armed = true)
                        ScreenshotCapture.capture("$prefix-restored.png")
                    }

                    openFilter()
                    text(app.getString(R.string.chat_unread)).click()
                    text(ARCHIVED)
                    text(PROJECT_PIN)
                    check(listRow(MUTED) == null && listRow(PROJECT_ROW) == null && listRow(SELECTED) == null)
                    check(bounds(ARCHIVED).top == bounds(PROJECT_PIN).bottom) { "Unexpected divider in the filtered group" }
                    check(device.hasObject(By.pkg(app.packageName).desc(app.getString(R.string.chat_actions))))
                    text(app.getString(R.string.chat_back_to_inbox))
                    ScreenshotCapture.capture("$prefix-unread.png")
                    openFilter()
                    text(app.getString(R.string.chat_mark_all_read)).click()
                    val status = text(emptyLabel)
                    check(kotlin.math.abs(status.visibleBounds.centerX() - 160) <= 2)
                    val markedRead = app.resources.getQuantityString(R.plurals.chat_mark_all_read_success, 2, 2)
                    text(markedRead)
                    check(device.wait(Until.gone(selector(markedRead)), 10_000))
                    text(app.getString(R.string.chat_back_to_inbox))
                    text(emptyLabel)
                    check(device.hasObject(By.pkg(app.packageName).desc(app.getString(R.string.chat_actions))))
                    ScreenshotCapture.capture("$prefix-empty.png")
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
            device.executeShellCommand(if (priorFont == "null") "settings delete system font_scale" else "settings put system font_scale $priorFont")
            cache.restore()
        }
    }

    private fun seedList(fixture: ChatListApiFixture) {
        val projectOrdinary = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        val outsidePin = "bbbbbbbb-cccc-4ddd-8eee-aaaaaaaaaaaa"
        val muted = "10000000-dddd-4eee-8aaa-bbbbbbbbbbbb"
        val archived = "dddddddd-eeee-4aaa-8bbb-cccccccccccc"
        val events = buildList {
            fun event(thread: String, kind: String = "created", title: String = "", extra: String = "") {
                val seq = 17L + size
                add(chatEventWire(id = "00000000-0000-4000-8000-${seq.toString().padStart(12, '0')}",
                    seq = seq, thread = thread, kind = kind, title = title, extra = extra))
            }
            val project = ",\"projectId\":\"$CHAT_PROJECT\""
            event(CHAT_PERSONAL, title = SELECTED)
            event(CHAT_IN_PROJECT, title = PROJECT_PIN, extra = project)
            event(projectOrdinary, title = PROJECT_ROW, extra = project)
            event(outsidePin, title = OUTSIDE_PIN)
            event(muted, title = MUTED)
            event(archived, title = ARCHIVED)
            event(CHAT_IN_PROJECT, "pinned", extra = ",\"pinOrder\":\"a0\"")
            event(outsidePin, "pinned", extra = ",\"pinOrder\":\"a1\"")
            event(muted, "sort_touched", extra = ",\"muted\":true")
            event(archived, "archived")
        }.joinToString(",")
        fixture.events = { request ->
            val items = if (request.requestUrl?.queryParameter("sinceSeqId") == null) events else ""
            jsonResponse("""{"events":[$items],"hasMore":false}""")
        }
        val read = ConcurrentHashMap.newKeySet<String>()
        fixture.indicators = {
            val unread = listOf(CHAT_IN_PROJECT, muted, archived).filterNot(read::contains)
            val threads = (listOf("\"$projectOrdinary\":\"active\"") + unread.map { "\"$it\":\"unread\"" }).joinToString(",")
            val unreadAt = unread.joinToString(",") { "\"$it\":\"$CHAT_DATE\"" }
            jsonResponse("""{"threads":{$threads},"unreadAt":{$unreadAt}}""")
        }
        fixture.commandResponse = { request ->
            val path = request.requestUrl?.pathSegments.orEmpty()
            if (request.method == "POST" && path.lastOrNull() == "mark-read") {
                read.add(path[2])
                jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
            } else null
        }
        fixture.projects = {
            jsonResponse("""{"projects":[{"id":"$CHAT_PROJECT","name":"$PROJECT","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}""")
        }
    }

    private companion object {
        const val PROJECT = "品牌发布"
        const val PROJECT_PIN = "发布清单"
        const val PROJECT_ROW = "素材校对"
        const val OUTSIDE_PIN = "团队周会"
        const val SELECTED = "准备下周的团队分享"
        const val MUTED = "市场反馈汇总"
        const val ARCHIVED = "往期活动回顾"
    }
}

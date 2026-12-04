package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.awaitChatList
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.view.ViewConfiguration
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun inlineStopUsesCompletionTintInBothAppearances() {
        val auth = app.authentication as TestAuthentication
        val originalAuth = auth.state.value
        val originalService = app.chatService
        val originalPreferences = app.initialPreferences
        val apiPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val originalMode = mode.nightMode
        val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
        val originalLocales = locales.applicationLocales
        val fixture = ChatListApiFixture()
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        var appearance = "setup"
        try {
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            app.chatService = fixture.service
            app.initialPreferences = testPreferences().copy(locale = UserPreferencesLocale.ZH_HANS)
            val completedRun = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
            val reply =
                (1..24).joinToString("\n\n") { index ->
                    "第 ${index} 段：任务执行记录。"
                }
            val history =
                listOf(
                    historyEventWire(
                        id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1",
                        seq = 17,
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"请整理之前的任务结果。"}]}}""",
                        run = completedRun,
                    ),
                    historyEventWire(
                        id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2",
                        seq = 23,
                        payload = JSONObject().put("content", reply).toString(),
                        run = completedRun,
                    ),
                    historyEventWire(
                        id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa3",
                        seq = 34,
                        type = "run.completed",
                        payload = "null",
                        run = completedRun,
                    ),
                    historyEventWire(
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"请核对任务状态与回放记录。"}]}}""",
                    ),
                )
            val completedHistory =
                history +
                    listOf(
                        historyEventWire(
                            id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa4",
                            seq = 38,
                            payload = JSONObject().put("content", COMPLETED_REPLY).toString(),
                        ),
                        historyEventWire(
                            id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa5",
                            seq = 39,
                            type = "run.completed",
                            payload = "null",
                        ),
                    )
            fixture.runActivity = {
                jsonResponse(
                    """{"runId":"$HISTORY_RUN","status":"available","messages":[{"id":"activity","text":"$STATUS"}]}""",
                )
            }
            for (dark in listOf(false, true)) {
                appearance = if (dark) "dark" else "light"
                mode.nightMode =
                    if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
                fixture.setHistoryEvents(CHAT_PERSONAL, history)
                auth.state.value =
                    testAuthenticationState(user = "inline-stop-${UUID.randomUUID()}")
                activity = ActivityScenario.launch(MainActivity::class.java)
                awaitConfiguration(dark)
                device.awaitChatList(app)
                await(By.pkg(app.packageName).text("Personal chat")).click()
                captureInlineRow(appearance, dark)
                activity.close()
                activity = null

                fixture.setHistoryEvents(CHAT_PERSONAL, completedHistory)
                auth.state.value =
                    testAuthenticationState(user = "completion-mark-${UUID.randomUUID()}")
                activity = ActivityScenario.launch(MainActivity::class.java)
                awaitConfiguration(dark)
                device.awaitChatList(app)
                await(By.pkg(app.packageName).text("Personal chat")).click()
                await(By.pkg(app.packageName).text(COMPLETED_REPLY))
                ScreenshotCapture.capture("completion-mark-$appearance.png")
                activity.close()
                activity = null
            }
        } catch (failure: Throwable) {
            failures +=
                AssertionError(
                    "Failed to verify Stop tint or toolbar handoff in $appearance",
                    failure,
                )
            try {
                takeScreenshot().writeToTestStorage("inline-stop-failure.png")
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
        } finally {
            for (restore in
                listOf<() -> Unit>(
                    { activity?.close() },
                    { fixture.close() },
                    { app.chatService = originalService },
                    { auth.state.value = originalAuth },
                    { app.initialPreferences = originalPreferences },
                    { app.restoreApiPreferences(apiPreferences) },
                    { cache.restore() },
                    { locales.applicationLocales = originalLocales },
                    { mode.nightMode = originalMode },
                    { automation.dropShellPermissionIdentity() },
                )) {
                try {
                    restore()
                } catch (failure: Throwable) {
                    failures += failure
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun captureInlineRow(appearance: String, dark: Boolean) {
        val text = By.pkg(app.packageName).text(STATUS)
        val stop =
            By.pkg(app.packageName)
                .desc(app.getString(R.string.controls_stop))
                .enabled(true)
                .clickable(true)
        val density = app.resources.displayMetrics.density
        val targetSize = (48 * density).roundToInt()
        val row =
            checkNotNull(
                device.wait(
                    object : Condition<UiDevice, Pair<Rect, Rect>?> {
                        override fun apply(device: UiDevice): Pair<Rect, Rect>? {
                            return try {
                                val textBounds =
                                    device.findObject(text)?.visibleBounds ?: return null
                                val button = device.findObjects(stop).singleOrNull() ?: return null
                                val stopBounds = button.visibleBounds
                                if (
                                    stopBounds.width() == targetSize &&
                                        stopBounds.height() == targetSize &&
                                        stopBounds.left >= textBounds.right &&
                                        abs(stopBounds.centerY() - textBounds.centerY()) <= 1
                                ) {
                                    textBounds to stopBounds
                                } else null
                            } catch (_: StaleObjectException) {
                                null
                            }
                        }
                    },
                    WAIT,
                ),
            ) {
                "Expected the enabled Stop button to be centered beside the activity summary"
            }
        val (textBounds, stopBounds) = row
        val palette = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark)
        val expectedText = palette.onSurfaceVariant.toArgb()
        val expectedStop =
            palette.onSurface.copy(alpha = 0.6f).compositeOver(palette.background).toArgb()
        val bitmap = takeScreenshot()
        val (textPixels, stopPixels) =
            try {
                bitmap.countPixels(textBounds, expectedText) to
                    bitmap.countPixels(stopBounds, expectedStop)
            } finally {
                bitmap.recycle()
            }
        check(textPixels > 0 && stopPixels > 0) {
            "Text %s had %d pixels near %08X. Stop %s had %d pixels near %08X."
                .format(textBounds, textPixels, expectedText, stopBounds, stopPixels, expectedStop)
        }
        ScreenshotCapture.capture("inline-stop-$appearance.png")

        val transcript =
            checkNotNull(
                    device.findObjects(By.pkg(app.packageName).scrollable(true)).maxByOrNull {
                        it.visibleBounds.height()
                    },
                )
                .visibleBounds
        check(transcript.contains(stopBounds)) {
            "Transcript $transcript does not contain Stop $stopBounds"
        }
        val slop = ViewConfiguration.get(app).scaledTouchSlop
        val drag = transcript.bottom - stopBounds.bottom + (4 * density).roundToInt() + slop
        check(drag in 1..(transcript.height() / 2))
        val x = transcript.right - (32 * density).roundToInt()
        val y = transcript.centerY()
        val end = Point(x, y + drag)
        // Reach the offset before the long-press timeout, then release without a fling.
        check(device.swipe(arrayOf(Point(x, y), end, end), 12))

        val toolbarStop =
            checkNotNull(
                device.wait(
                    object : Condition<UiDevice, Rect?> {
                        override fun apply(device: UiDevice): Rect? =
                            try {
                                device.findObjects(stop).singleOrNull()?.visibleBounds?.takeIf {
                                    it.centerY() < transcript.top
                                }
                            } catch (_: StaleObjectException) {
                                null
                            }
                    },
                    WAIT,
                ),
            ) {
                "Expected the toolbar to take over. Transcript $transcript, initial Stop " +
                    "$stopBounds, drag $drag and current Stop " +
                    device.findObjects(stop).map { it.visibleBounds }
            }
        val clippedText = await(text).visibleBounds
        val glyphHalfSize = (10 * density).roundToInt()
        val retained =
            Rect(
                stopBounds.centerX() - glyphHalfSize,
                clippedText.centerY() - glyphHalfSize - 2,
                stopBounds.centerX() + glyphHalfSize,
                minOf(clippedText.centerY() + glyphHalfSize, transcript.bottom),
            )
        val menu =
            await(By.pkg(app.packageName).desc(app.getString(R.string.chat_actions))).visibleBounds
        val handoff = takeScreenshot()
        val retainedPixels: Int
        val toolbarPixels: Int
        val menuColor: Int
        try {
            retainedPixels = handoff.countPixels(retained, expectedStop)
            menuColor = handoff.dominantInk(menu, palette.background.toArgb())
            toolbarPixels = handoff.countPixels(toolbarStop, menuColor)
        } finally {
            handoff.recycle()
        }
        check(retainedPixels > 0 && toolbarPixels > 0) {
            "Retained Stop %s had %d pixels near %08X. Toolbar Stop %s had %d pixels near menu %08X."
                .format(
                    retained,
                    retainedPixels,
                    expectedStop,
                    toolbarStop,
                    toolbarPixels,
                    menuColor,
                )
        }
        ScreenshotCapture.capture("toolbar-stop-$appearance.png")

        TestStorage().openOutputFile("inline-stop-$appearance-pixels.json").use {
            val result =
                JSONObject()
                    .put("expectedText", "#%06X".format(expectedText and 0xFFFFFF))
                    .put("expectedInline", "#%06X".format(expectedStop and 0xFFFFFF))
                    .put("toolbarDefault", "#%06X".format(menuColor and 0xFFFFFF))
                    .put("textBounds", textBounds.flattenToString())
                    .put("stopBounds", stopBounds.flattenToString())
                    .put("retainedBounds", retained.flattenToString())
                    .put("toolbarBounds", toolbarStop.flattenToString())
                    .put("textPixels", textPixels)
                    .put("stopPixels", stopPixels)
                    .put("retainedPixels", retainedPixels)
                    .put("toolbarPixels", toolbarPixels)
            it.write(result.toString().encodeToByteArray())
        }
    }

    private fun Bitmap.countPixels(bounds: Rect, color: Int): Int =
        pixels(bounds).count { pixel ->
            listOf(0, 8, 16).all { shift ->
                abs(((pixel shr shift) and 0xff) - ((color shr shift) and 0xff)) <= 2
            }
        }

    private fun Bitmap.dominantInk(bounds: Rect, background: Int): Int =
        checkNotNull(
                pixels(bounds)
                    .filter { it != background }
                    .groupingBy { it }
                    .eachCount()
                    .maxByOrNull { it.value },
            )
            .key

    private fun Bitmap.pixels(bounds: Rect): IntArray {
        val pixels = IntArray(bounds.width() * bounds.height())
        getPixels(
            pixels,
            0,
            bounds.width(),
            bounds.left,
            bounds.top,
            bounds.width(),
            bounds.height(),
        )
        return pixels
    }

    private fun awaitConfiguration(dark: Boolean) {
        val nightMode =
            if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        check(
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(unused: UiDevice): Boolean {
                        val config = app.resources.configuration
                        return config.uiMode and Configuration.UI_MODE_NIGHT_MASK == nightMode &&
                            config.locales[0].toLanguageTag() == "zh-Hans"
                    }
                },
                WAIT,
            ) == true,
        ) {
            "Expected zh-Hans and system night mode $nightMode"
        }
    }

    private fun await(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), WAIT)) { "Missing $selector" }

    private companion object {
        const val STATUS = "正在核对任务状态与回放记录"
        const val COMPLETED_REPLY = "任务结果已准备好。"
        const val WAIT = 10_000L
    }
}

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
import android.graphics.Rect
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
    fun enabledInlineStopMatchesActivityText() {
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
            fixture.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"请核对任务状态与回放记录。"}]}}""",
                    ),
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
                auth.state.value =
                    testAuthenticationState(user = "inline-stop-${UUID.randomUUID()}")
                activity = ActivityScenario.launch(MainActivity::class.java)
                awaitConfiguration(dark)
                device.awaitChatList(app)
                await(By.pkg(app.packageName).text("Personal chat")).click()
                captureInlineRow(appearance, dark)
                activity.close()
                activity = null
            }
        } catch (failure: Throwable) {
            failures +=
                AssertionError("Failed to verify enabled inline Stop in $appearance", failure)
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
        val expected =
            resolvePalette(UserPreferencesColorTheme.DEFAULT, dark).onSurfaceVariant.toArgb()
        val bitmap = takeScreenshot()
        val (textPixels, stopPixels) =
            try {
                bitmap.countPixels(textBounds, expected) to bitmap.countPixels(stopBounds, expected)
            } finally {
                bitmap.recycle()
            }
        check(textPixels > 0 && stopPixels > 0) {
            "Expected both crops to render %08X. Text %s had %d pixels, Stop %s had %d."
                .format(expected, textBounds, textPixels, stopBounds, stopPixels)
        }
        TestStorage().openOutputFile("inline-stop-$appearance-pixels.json").use {
            val result =
                JSONObject()
                    .put("foreground", "#%06X".format(expected and 0xFFFFFF))
                    .put("textBounds", textBounds.flattenToString())
                    .put("stopBounds", stopBounds.flattenToString())
                    .put("textPixels", textPixels)
                    .put("stopPixels", stopPixels)
            it.write(result.toString().encodeToByteArray())
        }
        ScreenshotCapture.capture("inline-stop-$appearance.png")
    }

    private fun Bitmap.countPixels(bounds: Rect, color: Int): Int {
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
        return pixels.count { it == color }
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
        const val WAIT = 10_000L
    }
}

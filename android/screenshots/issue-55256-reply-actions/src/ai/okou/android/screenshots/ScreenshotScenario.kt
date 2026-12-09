package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.R
import ai.okou.android.USAGE_REPLY
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConversationUsageApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.historyEventWire
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import kotlin.math.roundToInt
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun lightPhone() = capture("light-phone", 390, 780)

    @Test fun darkFailed() = capture("dark-failed", 390, 780, dark = true)

    @Test fun wide() = capture("wide", 840, 760)

    @Test fun short() = capture("short", 412, 436)

    @Test fun narrowLargeText() = capture("narrow-large", 320, 780, fontScale = 2f)

    private fun capture(
        name: String,
        width: Int,
        height: Int,
        dark: Boolean = false,
        fontScale: Float = 1f,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val nav = ScreenshotNavigation(instrumentation)
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousChats = app.chatService
        val previousComposer = app.composerService
        val previousPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val previousSize =
            device.executeShellCommand("wm size").substringAfter("Override size: ", "reset").trim()
        val previousScale = device.executeShellCommand("settings get system font_scale").trim()
        val previousNight =
            device.executeShellCommand("cmd uimode night").substringAfter(":").trim().substringBefore(' ')
        val density = app.resources.displayMetrics.density
        val night = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO

        fun text(label: String) = By.pkg(app.packageName).text(label)
        fun contains(label: String) = By.pkg(app.packageName).textContains(label)
        fun action(label: String) = By.pkg(app.packageName).desc(label)
        val minTargetPx = (32 * density).roundToInt()
        fun fullAction(node: UiObject2): UiObject2? =
            generateSequence(node) { it.parent }.firstOrNull { candidate ->
                candidate.isEnabled && candidate.isClickable &&
                    candidate.visibleBounds.width() >= minTargetPx &&
                    candidate.visibleBounds.height() >= minTargetPx
            }
        fun tapAction(label: String) {
            val node = nav.await(action(label)) { fullAction(it) != null }
            checkNotNull(fullAction(node)).click()
        }
        fun awaitDisplay() {
            check(device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice): Boolean {
                        val config = app.resources.configuration
                        return config.fontScale == fontScale &&
                            config.screenWidthDp == width &&
                            (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == night &&
                            device.displayHeight == (height * density).roundToInt()
                    }
                },
                10_000,
            )) { "Expected $name window configuration" }
        }

        ChatListApiFixture().use { fixture ->
            val usage = ConversationUsageApiFixture(fixture)
            if (dark) {
                fixture.setHistoryEvents(
                    CHAT_PERSONAL,
                    listOf(
                        historyEventWire(
                            "51385000-0000-4000-8000-000000000011", 1,
                            type = "input.prompt",
                            payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"${(1..22).joinToString("\\n") { "Checklist line $it" }}"}]}}""",
                        ),
                        historyEventWire(HISTORY_LAST_EVENT, 2, type = "run.failed", payload = "null"),
                        historyEventWire(
                            "51385000-0000-4000-8000-000000000013", 3,
                            type = "usage.recorded", payload = "null",
                        ),
                    ),
                )
            }
            try {
                device.executeShellCommand(
                    "wm size ${(width * density).roundToInt()}x${(height * density).roundToInt()}",
                )
                device.executeShellCommand("settings put system font_scale $fontScale")
                device.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}")
                awaitDisplay()
                app.chatService = fixture.service
                app.composerService = fixture.service
                auth.state.value = testAuthenticationState()
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        nav.await(text("Personal chat")) { it.isEnabled }.click()
                        nav.await(contains(if (dark) app.getString(R.string.run_failure_unknown_title) else USAGE_REPLY))
                        nav.await(action("Credit usage")) { fullAction(it) != null }
                        check(usage.reads.size == 1)
                        if (name == "light-phone" || name == "dark-failed" || name == "narrow-large") {
                            if (!dark) nav.await(action("Copy reply"))
                            ScreenshotCapture.capture("$name-actions.png")
                        }
                        tapAction("Credit usage")
                        nav.await(contains("Total credits"))
                        nav.await(contains("Recorded model name"))
                        ScreenshotCapture.capture("$name-usage.png")
                        if (name == "light-phone") {
                            device.pressBack()
                            tapAction("Share reply")
                            nav.await(text("Preview"))
                            nav.await(contains("Only you can open this link."))
                            nav.await(text("Create link"))
                            ScreenshotCapture.capture("light-phone-share.png")
                        }
                    } catch (failure: Throwable) {
                        runCatching { ScreenshotCapture.capture("$name-failure.png") }
                            .onFailure(failure::addSuppressed)
                        runCatching {
                            TestStorage().openOutputFile("$name-failure.xml").use(device::dumpWindowHierarchy)
                        }.onFailure(failure::addSuppressed)
                        throw failure
                    }
                }
            } finally {
                auth.state.value = previousAuth
                app.chatService = previousChats
                app.composerService = previousComposer
                app.restoreApiPreferences(previousPreferences)
                cache.restore()
                device.executeShellCommand("wm size $previousSize")
                if (previousScale.toFloatOrNull() == null) {
                    device.executeShellCommand("settings delete system font_scale")
                } else {
                    device.executeShellCommand("settings put system font_scale $previousScale")
                }
                if (previousNight in setOf("yes", "no", "auto", "custom")) {
                    device.executeShellCommand("cmd uimode night $previousNight")
                }
            }
        }
    }
}

package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.testAuthenticationState
import android.app.UiModeManager
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val display = """\[\begin{aligned} x &= \frac{1}{2}+\sqrt{3} \\ y &= \alpha^2 + \beta^2 \end{aligned}\]"""
    private val example =
        "### Native math\n\nThe midpoint is \\(m=\\frac{a+b}{2}\\).\n\n$display\n\n" +
            "> The same notation works in quotes: \\(\\theta_1\\).\n\n" +
            "| Case | Value |\n| --- | --- |\n| Radius | \\(r^2\\) |"

    @Test
    fun light() = captureFormulas(dark = false, "light")

    @Test
    fun dark() = captureFormulas(dark = true, "dark")

    @Test
    fun wideWithLargeText() {
        val terms = (1..12).joinToString("+") { "x_$it" }
        val wide = "\\[\\underbrace{$terms}_{\\text{Total}}\\]"
        withChat("wide-320dp-200pct", "**Wide formula**\n\n$wide\n\nThe reply continues below.", dark = true, narrow = true) {
            val formula = navigation.await(By.pkg(app.packageName).desc(wide))
            val scroller = checkNotNull(generateSequence(formula) { it.parent }.firstOrNull { it.isScrollable })
            ScreenshotCapture.capture("wide-320dp-200pct.png")
            scroller.scroll(Direction.RIGHT, 0.7f)
            navigation.await(By.pkg(app.packageName).desc(wide))
            ScreenshotCapture.capture("wide-scrolled-320dp-200pct.png")
        }
    }

    @Test
    fun fallbackKeepsMalformedAndUnfinishedSource() {
        val invalid = """\[\frac{1}{\]"""
        val pending = """\sqrt{x_1 + x_2}"""
        val source = "**Invalid formula**\n\n$invalid\n\n**Unfinished math fence**\n\n```math\n$pending"
        withChat("fallback", source, dark = false) {
            text(invalid)
            text(pending)
            ScreenshotCapture.capture("fallback.png")
        }
    }

    private fun captureFormulas(dark: Boolean, name: String) {
        withChat(name, example, dark) {
            navigation.await(By.pkg(app.packageName).desc(display))
            text("Native math")
            ScreenshotCapture.capture("$name.png")
        }
    }

    private fun withChat(
        name: String,
        reply: String,
        dark: Boolean,
        narrow: Boolean = false,
        exercise: () -> Unit,
    ) {
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalChats = app.chatService
        val originalComposer = app.composerService
        val originalConnectors = app.connectorService
        val originalPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val uiMode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val nightMode = uiMode.nightMode
        val size = displayOverride("size")
        val density = displayOverride("density")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            if (narrow) {
                device.executeShellCommand("wm size 320x800")
                device.executeShellCommand("wm density 160")
            }
            val requestedFontScale = if (narrow) 2f else 1f
            device.executeShellCommand("settings put system font_scale $requestedFontScale")
            uiMode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO

            fixture.historyReply = reply
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.connectorService = fixture.service.connectors
            authentication.state.value = testAuthenticationState()
            activity = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            activity.onActivity {
                val configuration = it.resources.configuration
                val expected = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                assertEquals(expected, configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                assertEquals(requestedFontScale, configuration.fontScale, 0f)
                if (narrow) assertEquals(320, configuration.screenWidthDp)
            }
            text("Personal chat").click()
            exercise()
        } catch (failure: Throwable) {
            failures += failure
            runCatching { takeScreenshot().writeToTestStorage("$name-failure") }
                .exceptionOrNull()?.let(failure::addSuppressed)
            runCatching {
                TestStorage().openOutputFile("$name-hierarchy.xml").use { device.dumpWindowHierarchy(it) }
            }.exceptionOrNull()?.let(failure::addSuppressed)
        } finally {
            listOf<() -> Unit>(
                { activity?.close() },
                fixture::close,
                cache::restore,
                { app.restoreApiPreferences(originalPreferences) },
                { app.chatService = originalChats },
                { app.composerService = originalComposer },
                { app.connectorService = originalConnectors },
                { authentication.state.value = originalAuth },
                { uiMode.nightMode = nightMode },
                { device.executeShellCommand("wm size " + (size ?: "reset")) },
                { device.executeShellCommand("wm density " + (density ?: "reset")) },
                {
                    val command =
                        if (font.toFloatOrNull() == null) "settings delete system font_scale"
                        else "settings put system font_scale $font"
                    device.executeShellCommand(command)
                },
                { instrumentation.uiAutomation.dropShellPermissionIdentity() },
            ).forEach { restore -> runCatching(restore).exceptionOrNull()?.let(failures::add) }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun text(value: String) = navigation.await(By.pkg(app.packageName).text(value))

    private fun displayOverride(key: String): String? =
        device.executeShellCommand("wm $key").lineSequence()
            .firstOrNull { it.startsWith("Override $key:") }?.substringAfter(':')?.trim()
}

package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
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
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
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

    @Test fun lightPalette() = palette("palette-light", false)

    @Test fun darkPalette() = palette("palette-dark", true)

    @Test fun narrowPalette() = palette("palette-320dp", true, true)

    @Test fun lightWorkflow() = workflow("workflow-light", false)

    @Test fun darkWorkflow() = workflow("workflow-dark", true)

    @Test fun narrowWorkflow() = workflow("workflow-320dp", false, true)

    private fun label(value: String) = By.pkg(app.packageName).textContains(value)

    private fun palette(name: String, dark: Boolean, narrow: Boolean = false) =
        withHome(name, dark, narrow) {
            device.openChatListSettings(app)
            val panel = By.pkg(app.packageName).scrollable(true)
            val row = label("Color theme")
            navigation.reveal(panel, row)
            action(row).click()
            text("Golden hour")
            if (!narrow) text("Deep lagoon")
            ScreenshotCapture.capture("$name.png")
            if (name == "palette-light") {
                action(label("Golden hour")).click()
                action(row).click()
                text("Deep lagoon")
                ScreenshotCapture.capture("palette-selected.png")
            }
        }

    private fun workflow(name: String, dark: Boolean, narrow: Boolean = false) =
        withHome(name, dark, narrow) {
            action(By.pkg(app.packageName).desc("Search workspace")).click()
            action(label("Yours & shared")).click()
            val release = label("Release checklist")
            navigation.reveal(By.pkg(app.packageName).scrollable(true), release)
            action(release).click()
            text("/release-review")
            text("Only me")
            action(label("Use in chat"))
            ScreenshotCapture.capture("$name.png")
        }

    // Compose may expose the label on a child of the actionable touch target.
    private fun action(selector: BySelector): UiObject2 {
        val minSize = (48 * app.resources.displayMetrics.density).toInt()
        fun control(label: UiObject2) =
            generateSequence(label) { it.parent }.firstOrNull { it.isClickable }

        val label =
            navigation.await(selector) {
                val item = control(it)
                item != null && item.isEnabled && item.visibleBounds.height() >= minSize
            }
        return checkNotNull(control(label))
    }

    private fun withHome(
        name: String,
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
        val originalWorkflows = app.workflows
        val originalSearch = app.searchService
        val fixture = WorkflowApiFixture()
        val uiMode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val nightMode = uiMode.nightMode
        val size = displayOverride("size")
        val density = displayOverride("density")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            if (narrow) {
                device.executeShellCommand("wm size 320x800")
                device.executeShellCommand("wm density 160")
            }
            val requestedFontScale = if (narrow) 2f else 1f
            device.executeShellCommand("settings put system font_scale $requestedFontScale")
            uiMode.nightMode =
                if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO

            app.workflows = fixture.service
            app.searchService = fixture.service
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.connectorService = fixture.service.connectors
            authentication.state.value = testAuthenticationState(user = "colors-$name")
            activity = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            activity.onActivity {
                val configuration = it.resources.configuration
                val expected =
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                assertEquals(expected, configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                assertEquals(requestedFontScale, configuration.fontScale, 0f)
                if (narrow) assertEquals(320, configuration.screenWidthDp)
            }
            exercise()
        } catch (failure: Throwable) {
            failures += failure
            runCatching { takeScreenshot().writeToTestStorage("$name-failure") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage().openOutputFile("$name-hierarchy.xml").use {
                        device.dumpWindowHierarchy(it)
                    }
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
        } finally {
            listOf<() -> Unit>(
                    { activity?.close() },
                    fixture::close,
                    { app.workflows = originalWorkflows },
                    { app.searchService = originalSearch },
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
                )
                .forEach { restore -> runCatching(restore).exceptionOrNull()?.let(failures::add) }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun text(value: String) = navigation.await(By.pkg(app.packageName).text(value))

    private fun displayOverride(key: String): String? =
        device
            .executeShellCommand("wm $key")
            .lineSequence()
            .firstOrNull { it.startsWith("Override $key:") }
            ?.substringAfter(':')
            ?.trim()
}

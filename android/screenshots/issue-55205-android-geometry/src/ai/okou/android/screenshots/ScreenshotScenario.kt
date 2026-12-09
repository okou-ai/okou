package ai.okou.android.screenshots

import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ComposerApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.awaitChatList
import ai.okou.android.testAuthenticationState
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
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun wideAtDefaultScale() = capture("wide", 1200, 960, 1f)

    @Test fun compactAtLargeTextScale() = capture("large-text", 320, 900, 2f)

    private fun capture(suffix: String, width: Int, height: Int, fontScale: Float) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val navigation = ScreenshotNavigation(instrumentation)
        val auth = app.authentication as TestAuthentication
        val originalAuth = auth.state.value
        val originalChat = app.chatService
        val originalSearch = app.searchService
        val originalComposer = app.composerService
        val originalWorkflows = app.workflows
        val originalConnectors = app.connectorService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val originalSize = overrideValue(device.executeShellCommand("wm size"), "size")
        val originalDensity = overrideValue(device.executeShellCommand("wm density"), "density")
        val originalFont = device.executeShellCommand("settings get system font_scale").trim()
        val originalNight =
            device.executeShellCommand("cmd uimode night").substringAfter(':').trim()
        val failures = mutableListOf<Throwable>()
        var scenario: ActivityScenario<MainActivity>? = null
        var workflow: WorkflowApiFixture? = null
        var connector: ConnectorApiFixture? = null
        try {
            device.executeShellCommand("wm size ${width}x$height")
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("settings put system font_scale $fontScale")
            device.executeShellCommand("cmd uimode night no")
            val workflows =
                WorkflowApiFixture(chats = ComposerApiFixture(simulateHistory = false).chats).also {
                    workflow = it
                }
            val connectors = ConnectorApiFixture().also { connector = it }
            connectors.setAccountName(CONNECTOR_CALENDAR_PRIMARY, "Work calendar")
            connectors.setAccountName(CONNECTOR_CALENDAR_SECONDARY, "Team calendar")
            app.chatService = workflows.service
            app.searchService = workflows.service
            app.composerService = workflows.service
            app.workflows = workflows.service
            app.connectorService = connectors.service
            auth.state.value =
                testAuthenticationState(user = "android-geometry-${UUID.randomUUID()}")

            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            scenario.onActivity { activity ->
                val configuration = activity.resources.configuration
                assertEquals(width, configuration.screenWidthDp)
                assertEquals(160, configuration.densityDpi)
                assertEquals(fontScale, configuration.fontScale, 0.01f)
            }
            val ui = CaptureUi(app, navigation)
            val search = ui.description(R.string.chat_search_workspace)
            val back = ui.description(R.string.back)
            ui.tap(search)
            ui.tapDirectory(R.string.chat_search_workflows)
            ui.tap(ui.text(workflows.releaseTitle))
            navigation.await(ui.text(R.string.workflow_instructions_heading))
            navigation.await(ui.text(R.string.workflow_use_in_chat)) { it.isEnabled }
            ScreenshotCapture.capture("workflow-$suffix.png")
            ui.tap(back)
            check(device.wait(Until.gone(ui.text(R.string.workflow_instructions_heading)), 10_000))
            if (width < 840) ui.tap(back)
            ui.tap(search)

            ui.tapDirectory(R.string.connector_title)
            ui.tap(ui.text("Google Calendar"))
            navigation.await(ui.text(R.string.connector_accounts))
            navigation.await(ui.text("Work calendar"))
            ScreenshotCapture.capture("connector-$suffix.png")
            ui.tap(back)
            check(device.wait(Until.gone(ui.text(R.string.connector_accounts)), 10_000))
            if (width < 840) ui.tap(back)
            device.awaitChatList(app)

            val options = ui.description(R.string.chat_options_title)
            if (width < 840) ui.tap(ui.text(R.string.composer_new))
            ui.tap(options)
            navigation.await(ui.text(R.string.chat_options_title))
            navigation.await(ui.text(R.string.chat_attachment_photos))
            navigation.await(ui.text(R.string.connector_title))
            ScreenshotCapture.capture("chat-options-$suffix.png")
        } catch (failure: Throwable) {
            failures += failure
            runCatching { takeScreenshot().writeToTestStorage("geometry-$suffix-failure") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage()
                        .openOutputFile("geometry-$suffix-hierarchy.xml")
                        .use(device::dumpWindowHierarchy)
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
        } finally {
            val restoreFont =
                if (originalFont.toFloatOrNull() == null) "settings delete system font_scale"
                else "settings put system font_scale $originalFont"
            for (restore in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { app.chatService = originalChat },
                    { app.searchService = originalSearch },
                    { app.composerService = originalComposer },
                    { app.workflows = originalWorkflows },
                    { app.connectorService = originalConnectors },
                    { auth.state.value = originalAuth },
                    { app.restoreApiPreferences(preferences) },
                    { cache.restore() },
                    { workflow?.close() },
                    { connector?.close() },
                    { device.executeShellCommand("wm size $originalSize") },
                    { device.executeShellCommand("wm density $originalDensity") },
                    { device.executeShellCommand(restoreFont) },
                    { device.executeShellCommand("cmd uimode night $originalNight") },
                )) {
                runCatching(restore).exceptionOrNull()?.let(failures::add)
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun overrideValue(output: String, name: String) =
        output.substringAfter("Override $name:", "").trim().ifEmpty { "reset" }

    private class CaptureUi(
        private val app: TestOkouApplication,
        private val navigation: ScreenshotNavigation,
    ) {
        fun text(value: String): BySelector = By.pkg(app.packageName).text(value)

        fun text(id: Int): BySelector = text(app.getString(id))

        fun description(id: Int): BySelector = By.pkg(app.packageName).desc(app.getString(id))

        fun tap(selector: BySelector) {
            val label = navigation.await(selector) { action(it) != null }
            checkNotNull(action(label)).click()
        }

        fun tapDirectory(id: Int) {
            // The directory entry is a Button and the similarly named filter is a Tab.
            val label = navigation.await(text(id)) { action(it, directory = true) != null }
            checkNotNull(action(label, directory = true)).click()
        }

        private fun action(label: UiObject2, directory: Boolean = false): UiObject2? =
            generateSequence(label) { it.parent }
                .firstOrNull {
                    it.isEnabled &&
                        it.isClickable &&
                        it.visibleBounds.height() >= 48 &&
                        (!directory || it.className == "android.widget.Button")
                }
    }
}

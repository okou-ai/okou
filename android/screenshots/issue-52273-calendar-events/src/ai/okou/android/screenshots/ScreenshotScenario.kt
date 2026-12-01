package ai.okou.android.screenshots

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test
    fun phoneOffersAllCalendarEvents() =
        withAutomations("phone", width = 412) {
            action("Add automation").click()
            action("Event").click()
            action("Google Calendar · Event created").click()
            node(By.text("Calendar event updated"))
            node(By.text("Calendar event cancelled"))
            ScreenshotCapture.capture("calendar-event-picker.png")
        }

    @Test
    fun wideEditorShowsTheSavedCancellationEvent() =
        withAutomations("wide", width = 1180, dark = true) {
            val title = node(By.text("Calendar event cancelled"))
            val edit =
                device.findObjects(By.text("Edit").pkg(app.packageName)).single {
                    it.visibleBounds.top >= title.visibleBounds.bottom
                }
            clickable(edit).click()
            node(By.text("Calendar event cancelled"))
            node(By.text("launches@example.test"))
            ScreenshotCapture.capture("calendar-event-editor.png")
        }

    private fun withAutomations(
        name: String,
        width: Int,
        scale: Float = 1f,
        dark: Boolean = false,
        checkAutomations: () -> Unit,
    ) {
        val size = displayOverride("size", "\\d+x\\d+")
        val density = displayOverride("density", "\\d+")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val nightMode = device.executeShellCommand("cmd uimode night").substringAfter(":").trim()
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val chatService = app.chatService
        val composerService = app.composerService
        val workflowService = app.workflows
        val connectorService = app.connectorService
        val preferences = app.initialPreferences
        val preferenceData = app.snapshotApiPreferences()
        val failures = mutableListOf<Throwable>()
        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size ${width}x900")
            device.executeShellCommand("settings put system font_scale $scale")
            device.executeShellCommand(if (dark) "cmd uimode night yes" else "cmd uimode night no")
            WorkflowApiFixture().use { fixture ->
                ConnectorApiFixture().use { connectors ->
                    fixture.calendarId = "launches@example.test"
                    fixture.calendarEvent = "cancelled"
                    app.chatService = fixture.service
                    app.composerService = fixture.service
                    app.workflows = fixture.service
                    app.connectorService = connectors.service
                    app.restoreApiPreferences(emptyMap())
                    app.initialPreferences =
                        testPreferences()
                            .copy(
                                locale = UserPreferencesLocale.EN_US,
                                theme =
                                    if (dark) UserPreferencesTheme.DARK
                                    else UserPreferencesTheme.LIGHT,
                            )
                    auth.state.value =
                        testAuthenticationState(session = UUID.randomUUID().toString())
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        try {
                            awaitConfiguration(scenario, width, scale)
                            clickable(node(By.desc("Workflows").enabled(true))).click()
                            action(fixture.releaseTitle).click()
                            tab("Automations").click()
                            val selected =
                                object : Condition<UiDevice, Boolean> {
                                    override fun apply(device: UiDevice): Boolean =
                                        device
                                            .findObject(
                                                By.text("Automations").pkg(app.packageName),
                                            )
                                            ?.let {
                                                generateSequence(it) { it.parent }
                                                    .any { it.isSelected }
                                            } ?: false
                                }
                            assertTrue(device.wait(selected, 10_000))
                            node(By.text("Trigger rules"))
                            checkAutomations()
                        } catch (failure: Throwable) {
                            try {
                                TestStorage().openOutputFile("$name-hierarchy.xml").use {
                                    device.dumpWindowHierarchy(it)
                                }
                                ScreenshotCapture.capture("$name-failure.png")
                            } catch (diagnostic: Throwable) {
                                failure.addSuppressed(diagnostic)
                            }
                            throw failure
                        }
                    }
                }
            }
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            auth.state.value = oldAuth
            app.chatService = chatService
            app.composerService = composerService
            app.workflows = workflowService
            app.connectorService = connectorService
            app.initialPreferences = preferences
            app.restoreApiPreferences(preferenceData)
            for (command in
                listOf(
                    "wm size ${size ?: "reset"}",
                    "wm density ${density ?: "reset"}",
                    if (font == "null") "settings delete system font_scale"
                    else "settings put system font_scale $font",
                    "cmd uimode night $nightMode",
                )) {
                try {
                    device.executeShellCommand(command)
                } catch (failure: Throwable) {
                    failures += failure
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun displayOverride(setting: String, pattern: String): String? =
        Regex("Override $setting: ($pattern)")
            .find(device.executeShellCommand("wm $setting"))
            ?.groupValues
            ?.get(1)

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(
            device.wait(Until.findObject(By.copy(selector).pkg(app.packageName)), 10_000),
        ) {
            "Missing $selector"
        }

    private fun clickable(node: UiObject2): UiObject2 =
        checkNotNull(generateSequence(node) { it.parent }.firstOrNull { it.isClickable }) {
            "Missing native control for ${node.text ?: node.contentDescription}"
        }

    private fun action(label: String): UiObject2 = clickable(node(By.text(label)))

    private fun tab(label: String): UiObject2 =
        checkNotNull(
            generateSequence(node(By.text(label))) { it.parent }.firstOrNull { it.isFocusable },
        ) {
            "Missing native tab for $label"
        }

    private fun awaitConfiguration(
        scenario: ActivityScenario<MainActivity>,
        width: Int,
        scale: Float,
    ) {
        val condition =
            object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice): Boolean {
                    var ready = false
                    scenario.onActivity {
                        val bounds = it.windowManager.currentWindowMetrics.bounds
                        val config = it.resources.configuration
                        ready =
                            bounds.width() == width &&
                                bounds.height() == 900 &&
                                config.densityDpi == 160 &&
                                config.fontScale == scale
                    }
                    return ready
                }
            }
        assertTrue("Expected window and font scale", device.wait(condition, 10_000))
    }
}

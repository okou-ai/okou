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

    @Test fun standard320() = capture("320-en-standard", 900, 1f)
    @Test fun large320() = capture("320-en-large", 900, 2f)
    @Test fun standard344Spanish() = capture("344-es-standard", 1180, 1f, spanish = true)
    @Test fun large344Spanish() = capture("344-es-large", 1180, 2f, spanish = true)
    @Test fun large344English() = capture("344-en-large", 1180, 2f)

    private fun capture(name: String, width: Int, scale: Float, spanish: Boolean = false) {
        val size = displayOverride("size", "\\d+x\\d+")
        val density = displayOverride("density", "\\d+")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val chats = app.chatService
        val composer = app.composerService
        val workflows = app.workflows
        val connectors = app.connectorService
        val preferences = app.initialPreferences
        val preferenceData = app.snapshotApiPreferences()
        val failures = mutableListOf<Throwable>()
        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size ${width}x820")
            device.executeShellCommand("settings put system font_scale $scale")
            WorkflowApiFixture().use { workflow ->
                ConnectorApiFixture().use { connector ->
                    app.chatService = workflow.service
                    app.composerService = workflow.service
                    app.workflows = workflow.service
                    app.connectorService = connector.service
                    app.restoreApiPreferences(emptyMap())
                    app.initialPreferences = testPreferences().copy(
                        locale = if (spanish) UserPreferencesLocale.ES_ES else UserPreferencesLocale.EN_US,
                        theme = if (scale == 1f) UserPreferencesTheme.LIGHT else UserPreferencesTheme.DARK,
                    )
                    auth.state.value = testAuthenticationState(session = UUID.randomUUID().toString())
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        try {
                            awaitConfiguration(scenario, width, scale)
                            navigation(if (spanish) "Flujos de trabajo" else "Workflows")
                            node(By.text(workflow.releaseTitle))
                            val create = node(By.text(if (spanish) "Nuevo" else "New"))
                            assertTrue(create.isEnabled)
                            ScreenshotCapture.capture("$name-workflows.png")
                            device.pressBack()
                            navigation(if (spanish) "Conectores" else "Connectors")
                            node(By.text("Google Calendar"))
                            val connected = if (spanish) "Conectados" else "Connected"
                            node(By.text(connected)).click()
                            awaitSelectedTab(connected)
                            node(By.text("Google Calendar"))
                            device.waitForIdle()
                            ScreenshotCapture.capture("$name-connectors.png")
                        } catch (error: Throwable) {
                            try {
                                TestStorage().openOutputFile("$name-hierarchy.xml").use {
                                    device.dumpWindowHierarchy(it)
                                }
                                ScreenshotCapture.capture("$name-failure.png")
                            } catch (diagnostic: Throwable) {
                                error.addSuppressed(diagnostic)
                            }
                            throw error
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            failures += error
        } finally {
            auth.state.value = oldAuth
            app.chatService = chats
            app.composerService = composer
            app.workflows = workflows
            app.connectorService = connectors
            app.initialPreferences = preferences
            app.restoreApiPreferences(preferenceData)
            for (command in listOf(
                "wm size ${size ?: "reset"}",
                "wm density ${density ?: "reset"}",
                if (font == "null") "settings delete system font_scale" else "settings put system font_scale $font",
            )) {
                try {
                    device.executeShellCommand(command)
                } catch (error: Throwable) {
                    failures += error
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun displayOverride(setting: String, pattern: String): String? =
        Regex("Override $setting: ($pattern)").find(device.executeShellCommand("wm $setting"))
            ?.groupValues?.get(1)

    private fun node(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(By.copy(selector).pkg(app.packageName)), 10_000)) {
            "Missing $selector"
        }

    private fun navigation(label: String) {
        val item = node(By.desc(label).enabled(true))
        val target = generateSequence(item) { it.parent }.firstOrNull { it.isClickable }
        checkNotNull(target) { "Missing navigation for $label" }.click()
    }

    private fun awaitSelectedTab(label: String) {
        val condition = object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice): Boolean {
                val tab = device.findObject(By.text(label).pkg(app.packageName)) ?: return false
                return tab.parent?.isSelected == true
            }
        }
        assertTrue("Expected the selected tab for $label", device.wait(condition, 10_000))
    }

    private fun awaitConfiguration(scenario: ActivityScenario<MainActivity>, width: Int, scale: Float) {
        val condition = object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice): Boolean {
                var ready = false
                scenario.onActivity {
                    val bounds = it.windowManager.currentWindowMetrics.bounds
                    val config = it.resources.configuration
                    ready = bounds.width() == width && bounds.height() == 820 &&
                        config.densityDpi == 160 && config.fontScale == scale
                }
                return ready
            }
        }
        assertTrue("Expected window and font scale", device.wait(condition, 10_000))
    }
}

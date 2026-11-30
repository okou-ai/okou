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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    fun phoneWorkflows() = capture("phone", 412, 892, 1f, workflows = true)

    @Test
    fun wideWorkflows() = capture("wide", 1180, 820, 2f, workflows = true)

    @Test
    fun phoneConnectors() = capture("phone", 412, 892, 1f, workflows = false)

    @Test
    fun wideConnectors() = capture("wide", 1180, 820, 2f, workflows = false)

    private fun capture(window: String, width: Int, height: Int, scale: Float, workflows: Boolean) {
        val size = displayOverride("size", "\\d+x\\d+")
        val density = displayOverride("density", "\\d+")
        val originalScale = device.executeShellCommand("settings get system font_scale").trim()
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldWorkflows = app.workflows
        val oldConnectors = app.connectorService
        val oldPreferences = app.initialPreferences
        val oldPreferenceData = app.snapshotApiPreferences()
        val gate = CountDownLatch(1)
        val failures = mutableListOf<Throwable>()
        val label = if (workflows) "Workflows" else "Connectors"
        val file = "$window-${label.lowercase()}"
        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size ${width}x$height")
            device.executeShellCommand("settings put system font_scale $scale")
            WorkflowApiFixture().use { workflow ->
                ConnectorApiFixture().use { connector ->
                    if (workflows) workflow.beforeCatalog = { check(gate.await(18, TimeUnit.SECONDS)) }
                    else connector.discoveryGate = gate
                    app.chatService = workflow.service
                    app.composerService = workflow.service
                    app.workflows = workflow.service
                    app.connectorService = connector.service
                    app.restoreApiPreferences(emptyMap())
                    app.initialPreferences = testPreferences().copy(
                        locale = UserPreferencesLocale.EN_US,
                        theme = if (scale == 1f) UserPreferencesTheme.LIGHT else UserPreferencesTheme.DARK,
                    )
                    auth.state.value =
                        testAuthenticationState(user = "user-a", session = UUID.randomUUID().toString())
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        try {
                            awaitConfiguration(scenario, width, height, scale)
                            clickNavigation(label)
                            val loading =
                                if (workflows) By.desc(label).clazz("android.widget.ProgressBar")
                                else By.desc("Loading connectors…")
                            node(loading)
                            ScreenshotCapture.capture("$file-loading.png")
                            gate.countDown()
                            node(By.text(if (workflows) workflow.releaseTitle else "Google Calendar"))
                            ScreenshotCapture.capture("$file-loaded.png")
                        } catch (error: Throwable) {
                            try {
                                TestStorage().openOutputFile("$file-hierarchy.xml").use {
                                    device.dumpWindowHierarchy(it)
                                }
                                ScreenshotCapture.capture("$file-failure.png")
                            } catch (diagnostic: Throwable) {
                                error.addSuppressed(diagnostic)
                            }
                            throw error
                        } finally {
                            gate.countDown()
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            failures += error
        } finally {
            gate.countDown()
            auth.state.value = oldAuth
            app.chatService = oldChats
            app.composerService = oldComposer
            app.workflows = oldWorkflows
            app.connectorService = oldConnectors
            app.initialPreferences = oldPreferences
            app.restoreApiPreferences(oldPreferenceData)
            for (command in listOf(
                "wm size ${size ?: "reset"}",
                "wm density ${density ?: "reset"}",
                if (originalScale == "null") "settings delete system font_scale"
                else "settings put system font_scale $originalScale",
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

    private fun clickNavigation(label: String) {
        val target = node(By.desc(label).enabled(true))
        val clickable = generateSequence(target) { it.parent }.firstOrNull { it.isClickable }
        checkNotNull(clickable) { "Missing clickable navigation item for $label" }.click()
    }

    private fun awaitConfiguration(
        scenario: ActivityScenario<MainActivity>,
        width: Int,
        height: Int,
        scale: Float,
    ) {
        val condition = object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice): Boolean {
                var ready = false
                scenario.onActivity {
                    val bounds = it.windowManager.currentWindowMetrics.bounds
                    val config = it.resources.configuration
                    ready = bounds.width() == width && bounds.height() == height &&
                        config.densityDpi == 160 && config.fontScale == scale
                }
                return ready
            }
        }
        assertTrue("Expected window and font scale", device.wait(condition, 10_000))
    }
}

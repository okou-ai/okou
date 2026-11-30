package ai.okou.android.screenshots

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
import org.junit.Assert.assertEquals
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
    fun standardPhone() =
        withDetail("phone", width = 412, scale = 1f) {
            val use = action("Use in chat")
            val footer = use.visibleBounds
            val labels = listOf("Instructions", "Automations", "Run history")
            val widths = labels.map { tab(it).visibleBounds.width() }
            assertTrue(widths.all { it == widths.first() })
            assertTrue(labels.all { tab(it).visibleBounds.height() >= 48 })
            awaitSelected("Instructions")
            node(By.text("Workflow instructions"))
            ScreenshotCapture.capture("phone-instructions.png")

            tab("Automations").click()
            awaitSelected("Automations")
            node(By.text("Trigger rules"))
            assertEquals(footer, action("Use in chat").visibleBounds)
            ScreenshotCapture.capture("phone-automations.png")

            tab("Run history").click()
            awaitSelected("Run history")
            node(By.textContains("Running"))
            assertEquals(footer, action("Use in chat").visibleBounds)
            ScreenshotCapture.capture("phone-history.png")
        }

    @Test
    fun narrowSpanishAtLargeText() =
        withDetail("narrow-es", width = 320, scale = 2f, spanish = true) { scenario ->
            val footerLabel = "Usar en el chat"
            val footerText = node(By.text(footerLabel)).visibleBounds
            tab("Automatizaciones").click()
            awaitSelected("Automatizaciones")
            node(By.text("Reglas de activación"))
            scrollDetail("Automatizaciones", footerLabel)
            assertEquals(footerText, node(By.text(footerLabel)).visibleBounds)
            val use = action(footerLabel)
            assertTrue(use.isEnabled && use.visibleBounds.height() >= 48)
            ScreenshotCapture.capture("narrow-es-automations.png")

            revealNextTabFrom("Automatizaciones")
            tab("Historial").click()
            awaitSelected("Historial")
            readLargeSpanishHistory()
            assertEquals(footerText, node(By.text(footerLabel)).visibleBounds)
            device.executeShellCommand("wm size 1180x820")
            awaitConfiguration(scenario, 1180, 2f)
            awaitSelected("Historial")
            device.executeShellCommand("wm size 320x820")
            awaitConfiguration(scenario, 320, 2f)
            awaitSelected("Historial")
            readLargeSpanishHistory()
            ScreenshotCapture.capture("narrow-es-history.png")
        }

    @Test
    fun widePanePinsTabsDuringReading() =
        withDetail("wide", width = 1180, scale = 1f) {
            val tabs = tab("Instructions").visibleBounds
            val footer = action("Use in chat").visibleBounds
            val x = (tabs.left + footer.right) / 2
            assertTrue(device.swipe(x, footer.top - 32, x, tabs.bottom + 64, 30))
            val pinned = tab("Instructions").visibleBounds
            assertTrue("The tab strip reached the top of the reading pane", pinned.top < tabs.top)
            assertEquals(footer, action("Use in chat").visibleBounds)
            awaitSelected("Instructions")
            ScreenshotCapture.capture("wide-pinned-instructions.png")
        }

    private fun revealNextTabFrom(label: String) {
        val y = tab(label).visibleBounds.centerY()
        assertTrue(device.swipe(device.displayWidth - 28, y, 28, y, 24))
        device.waitForIdle()
    }

    private fun scrollDetail(tabLabel: String, footerLabel: String) {
        val x = device.displayWidth / 2
        val top = tab(tabLabel).visibleBounds.bottom + 24
        val bottom = action(footerLabel).visibleBounds.top - 24
        assertTrue(bottom > top)
        assertTrue(device.swipe(x, bottom, x, top, 24))
    }

    private fun readLargeSpanishHistory() {
        node(By.textContains("2026"))
        val running = By.textContains("En ejecución")
        if (!device.hasObject(By.copy(running).pkg(app.packageName))) {
            scrollDetail("Historial", "Usar en el chat")
        }
        node(running)
    }

    private fun withDetail(
        name: String,
        width: Int,
        scale: Float,
        spanish: Boolean = false,
        checkDetail: (ActivityScenario<MainActivity>) -> Unit,
    ) {
        val size = displayOverride("size", "\\d+x\\d+")
        val density = displayOverride("density", "\\d+")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val chats = app.chatService
        val composer = app.composerService
        val workflows = app.workflows
        val preferences = app.initialPreferences
        val preferenceData = app.snapshotApiPreferences()
        val failures = mutableListOf<Throwable>()
        try {
            device.executeShellCommand("wm density 160")
            device.executeShellCommand("wm size ${width}x820")
            device.executeShellCommand("settings put system font_scale $scale")
            WorkflowApiFixture().use { fixture ->
                if (spanish) {
                    fixture.releaseTitle = "Revisión"
                    fixture.releasePurpose = "Planea el lanzamiento."
                    fixture.instruction = "Revisa las notas y confirma a los responsables."
                }
                if (width >= 840) {
                    fixture.instruction =
                        (1..44).joinToString("\n") {
                            "Step $it. Review the release checklist and confirm the owner."
                        }
                }
                app.chatService = fixture.service
                app.composerService = fixture.service
                app.workflows = fixture.service
                app.restoreApiPreferences(emptyMap())
                app.initialPreferences =
                    testPreferences()
                        .copy(
                            locale =
                                if (spanish) UserPreferencesLocale.ES_ES
                                else UserPreferencesLocale.EN_US,
                            theme =
                                if (spanish) UserPreferencesTheme.DARK
                                else UserPreferencesTheme.LIGHT,
                        )
                auth.state.value = testAuthenticationState(session = UUID.randomUUID().toString())
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    try {
                        awaitConfiguration(scenario, width, scale)
                        val directory = if (spanish) "Flujos de trabajo" else "Workflows"
                        clickable(node(By.desc(directory).enabled(true))).click()
                        action(fixture.releaseTitle).click()
                        node(
                            By.text(
                                if (spanish) "Instrucciones del flujo" else "Workflow instructions",
                            ),
                        )
                        checkDetail(scenario)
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
        } catch (error: Throwable) {
            failures += error
        } finally {
            auth.state.value = oldAuth
            app.chatService = chats
            app.composerService = composer
            app.workflows = workflows
            app.initialPreferences = preferences
            app.restoreApiPreferences(preferenceData)
            for (command in
                listOf(
                    "wm size ${size ?: "reset"}",
                    "wm density ${density ?: "reset"}",
                    if (font == "null") "settings delete system font_scale"
                    else "settings put system font_scale $font",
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

    private fun awaitSelected(label: String) {
        val condition =
            object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice): Boolean {
                    val layout =
                        device.findObject(By.text(label).pkg(app.packageName)) ?: return false
                    return generateSequence(layout) { it.parent }.any { it.isSelected }
                }
            }
        assertTrue("Expected the selected tab for $label", device.wait(condition, 10_000))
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
                                bounds.height() == 820 &&
                                config.densityDpi == 160 &&
                                config.fontScale == scale
                    }
                    return ready
                }
            }
        assertTrue("Expected window and font scale", device.wait(condition, 10_000))
    }
}

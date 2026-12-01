package ai.okou.android.screenshots

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.api.generated.WorkflowAutomationVariant11Warning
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

private const val GMAIL_SENDER = "Sender contains release@example.test"
private const val GMAIL_GUIDANCE = "Connect Gmail to resume this rule."
private const val CALENDAR_ID = "launches@example.test"
private const val CALENDAR_GUIDANCE = "Connect Google Calendar to enable this rule."

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test
    fun phoneShowsBothAffectedRulesAndKeepsPauseAvailable() =
        withAutomations("phone", width = 412) {
            assertBothRules()
            ScreenshotCapture.capture("phone-recovery.png")

            val pause = action("Pause")
            assertTrue(pause.isEnabled)
            pause.click()
            node(By.text("Connect Gmail to enable this rule."))
            node(By.text(GMAIL_SENDER))
        }

    @Test
    fun widePaneShowsBothAffectedRules() =
        withAutomations("wide", width = 1180) {
            assertBothRules()
            ScreenshotCapture.capture("wide-recovery.png")
        }

    @Test
    fun narrowDarkPhoneKeepsTheGmailRuleReadableAtLargeText() =
        withAutomations("large-text", width = 360, scale = 2f, dark = true) {
            revealGmailRule()
            assertConditionAndGuidance(GMAIL_SENDER, GMAIL_GUIDANCE)
            node(By.text("Enabled · Needs connection"))
            assertTrue(action("Pause").isEnabled)
            ScreenshotCapture.capture("large-text-recovery.png")
        }

    private fun assertBothRules() {
        node(By.text("Enabled · Needs connection"))
        node(By.text("Paused · Needs connection"))
        assertConditionAndGuidance(GMAIL_SENDER, GMAIL_GUIDANCE)
        assertConditionAndGuidance(CALENDAR_ID, CALENDAR_GUIDANCE)
        assertTrue(action("Pause").isEnabled)
        val recoveryActions = device.findObjects(By.text("View connections").pkg(app.packageName))
        assertTrue(recoveryActions.count { clickable(it).isEnabled } == 2)
    }

    private fun assertConditionAndGuidance(condition: String, guidance: String) {
        val savedText = node(By.text(condition)).visibleBounds
        val helpText = node(By.text(guidance)).visibleBounds
        assertTrue("The condition precedes recovery guidance", savedText.bottom <= helpText.top)
    }

    private fun revealGmailRule() {
        val labels = listOf("Enabled · Needs connection", GMAIL_SENDER, GMAIL_GUIDANCE, "Pause")
        repeat(5) {
            val tabsBottom = tab("Automations").visibleBounds.bottom
            val footerTop = action("Use in chat").visibleBounds.top
            if (
                labels.all { label ->
                    device.findObject(By.text(label).pkg(app.packageName))?.visibleBounds?.let {
                        it.top > tabsBottom && it.bottom < footerTop
                    } == true
                }
            )
                return
            val x = device.displayWidth / 2
            val from = footerTop - 24
            val to = maxOf(tabsBottom + 24, from - 250)
            assertTrue("The work area can scroll", from > to && device.swipe(x, from, x, to, 30))
            device.waitForIdle()
        }
        error("Could not fully reveal the Gmail rule and its Pause action")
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
                    fixture.gmailEnabled.set(true)
                    fixture.gmailSenderContains = "release@example.test"
                    fixture.calendarId = CALENDAR_ID
                    fixture.calendarWarning = WorkflowAutomationVariant11Warning.RECONNECT_REQUIRED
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

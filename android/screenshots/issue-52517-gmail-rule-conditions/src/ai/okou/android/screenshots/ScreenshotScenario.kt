package ai.okou.android.screenshots

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatch
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchBody
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchCc
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchFrom
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchSubject
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchTo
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

private val conditions =
    listOf(
        "Gmail message · Subject contains Release",
        "Sender contains release@example.test",
        "Recipient contains “team@example.test”",
        "Recipient contains any of “release@example.test”, “ops@example.test”",
        "Cc does not contain “archive@example.test”",
        "Subject does not contain “newsletter”",
        "Body does not contain any of “draft, only”, “internal”",
        "Thread ID is “release-thread-64”",
    )

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test
    fun phoneShowsTheWholeRuleDuringConnectionRecovery() =
        withAutomations("phone", width = 412, chinese = true) {
            val guidance = "连接 Gmail 后恢复触发。"
            val labels =
                listOf(
                    "收到邮件 · 标题包含发布",
                    "发件人包含release@example.test",
                    "收件人包含“team@example.test”",
                    "收件人包含“release@example.test”, “ops@example.test”中的任一项",
                    "抄送不包含“archive@example.test”",
                    "标题不包含“newsletter”",
                    "正文不包含“draft, only”, “internal”中的任何一项",
                    "会话 ID 为“release-thread-64”",
                )
            reveal(labels + guidance, listOf("查看连接", "暂停"), chinese = true)
            labels.forEach { node(By.text(it)) }
            assertTrue(action("查看连接").isEnabled)
            assertTrue(action("暂停").isEnabled)
            node(By.text("已启用 · 需连接"))
            assertTrue(
                node(By.text(labels.last())).visibleBounds.bottom <=
                    node(By.text(guidance)).visibleBounds.top,
            )
            ScreenshotCapture.capture("phone-gmail-recovery.png")
        }

    @Test
    fun wideDarkPaneShowsAllConditionsAndTheConfirmedStatus() =
        withAutomations("wide", width = 1180, dark = true, connected = true) {
            node(By.text("Enabled"))
            reveal(conditions, listOf("Pause"))
            for ((first, second) in conditions.drop(1).zipWithNext()) {
                val firstBounds = node(By.text(first)).visibleBounds
                val secondBounds = node(By.text(second)).visibleBounds
                assertTrue(
                    "Expected 4 dp between conditions",
                    secondBounds.top - firstBounds.bottom == 4,
                )
            }
            assertTrue(action("Pause").isEnabled)
            assertTrue(!device.hasObject(By.text("View connections").pkg(app.packageName)))
            ScreenshotCapture.capture("wide-gmail-conditions.png")
        }

    @Test
    fun largeTextKeepsLowerConditionsAndRecoveryReadable() =
        withAutomations("large-text", width = 360, scale = 2f, dark = true) {
            val labels = conditions.takeLast(4) + "Connect Gmail to resume this rule."
            reveal(labels, listOf("View connections", "Pause"))
            labels.forEach { node(By.text(it)) }
            assertTrue(action("View connections").isEnabled)
            assertTrue(action("Pause").isEnabled)
            ScreenshotCapture.capture("large-text-gmail-recovery.png")
        }

    private fun reveal(labels: List<String>, controls: List<String>, chinese: Boolean = false) {
        for (swipeCount in 0..8) {
            val tabsBottom = tab(if (chinese) "自动化" else "Automations").visibleBounds.bottom
            val footerTop = action(if (chinese) "在聊天中使用" else "Use in chat").visibleBounds.top
            // The footer starts with a 1 dp divider and 8 dp of padding at density 160.
            val bodyBottom = footerTop - 9
            if (
                (labels + controls).all { label ->
                    val node = device.findObject(By.text(label).pkg(app.packageName))
                    val target = if (node != null && label in controls) clickable(node) else node
                    target?.visibleBounds?.let {
                        it.top >= tabsBottom && it.bottom < bodyBottom && it.height() > 0
                    } == true
                }
            )
                return
            if (swipeCount == 8) break
            val x = device.displayWidth / 2
            val from = bodyBottom - 32
            val to = maxOf(tabsBottom + 24, from - 140)
            assertTrue("The detail can scroll", from > to && device.swipe(x, from, x, to, 30))
            device.waitForIdle()
        }
        error("The tested conditions and actions did not all fit in the detail viewport")
    }

    private fun withAutomations(
        name: String,
        width: Int,
        scale: Float = 1f,
        dark: Boolean = false,
        connected: Boolean = false,
        chinese: Boolean = false,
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
            WorkflowApiFixture(chinese = chinese).use { fixture ->
                ConnectorApiFixture().use { connectors ->
                    fixture.gmailEnabled.set(true)
                    fixture.gmailConnected.set(connected)
                    fixture.gmailConfig =
                        fixture.gmailConfig.copy(
                            threadId = "release-thread-64",
                            match =
                                WorkflowAutomationVariant3EventConfigMatch(
                                    from =
                                        WorkflowAutomationVariant3EventConfigMatchFrom(
                                            contains = "release@example.test",
                                        ),
                                    subject =
                                        WorkflowAutomationVariant3EventConfigMatchSubject(
                                            contains = if (chinese) "发布" else "Release",
                                            doesNotContain = "newsletter",
                                        ),
                                    body =
                                        WorkflowAutomationVariant3EventConfigMatchBody(
                                            doesNotContainAny = listOf("draft, only", "internal"),
                                        ),
                                    to =
                                        WorkflowAutomationVariant3EventConfigMatchTo(
                                            contains = "team@example.test",
                                            containsAny =
                                                listOf("release@example.test", "ops@example.test"),
                                        ),
                                    cc =
                                        WorkflowAutomationVariant3EventConfigMatchCc(
                                            doesNotContain = "archive@example.test",
                                        ),
                                ),
                        )
                    app.chatService = fixture.service
                    app.composerService = fixture.service
                    app.workflows = fixture.service
                    app.connectorService = connectors.service
                    app.restoreApiPreferences(emptyMap())
                    app.initialPreferences =
                        testPreferences()
                            .copy(
                                locale =
                                    if (chinese) UserPreferencesLocale.ZH_HANS
                                    else UserPreferencesLocale.EN_US,
                                theme =
                                    if (dark) UserPreferencesTheme.DARK
                                    else UserPreferencesTheme.LIGHT,
                            )
                    auth.state.value =
                        testAuthenticationState(session = UUID.randomUUID().toString())
                    ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                        try {
                            awaitConfiguration(scenario, width, scale)
                            val workflows = if (chinese) "工作流" else "Workflows"
                            val automations = if (chinese) "自动化" else "Automations"
                            clickable(node(By.desc(workflows).enabled(true))).click()
                            action(fixture.releaseTitle).click()
                            tab(automations).click()
                            val selected =
                                object : Condition<UiDevice, Boolean> {
                                    override fun apply(device: UiDevice): Boolean =
                                        device
                                            .findObject(
                                                By.text(automations).pkg(app.packageName),
                                            )
                                            ?.let {
                                                generateSequence(it) { it.parent }
                                                    .any { it.isSelected }
                                            } ?: false
                                }
                            assertTrue(device.wait(selected, 10_000))
                            node(By.text(if (chinese) "触发规则" else "Trigger rules"))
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

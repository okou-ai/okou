package ai.okou.android.screenshots

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.WorkflowGithubRuleFixtures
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

private val pullRequestConditions =
    listOf(
        "GitHub pull request changed",
        "Repository · example/release",
        "Action · Closed without merging",
        "Base branches · main, release/2026",
        "Authors · octocat",
        "Pull request numbers · 42",
        "Labels · ready-to-merge",
    )

private val workflowRunConditions =
    listOf(
        "GitHub workflow run completed",
        "Repositories · example/release",
        "GitHub workflows · Android",
        "Conclusions · Failure, Cancelled",
        "Branches · main",
        "Triggering events · push, workflow_dispatch",
        "Actors · octocat",
    )

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test
    fun compactPhoneShowsLocalizedPullRequestConditions() =
        withAutomations("phone", width = 412, chinese = true) {
            val labels =
                listOf(
                    "GitHub 拉取请求变更",
                    "仓库 · example/release",
                    "动作 · 仅关闭未合并",
                    "目标分支 · main, release/2026",
                    "作者 · octocat",
                    "Pull Request 编号 · 42",
                    "标签 · ready-to-merge",
                    "已启用",
                )
            reveal(labels, listOf("暂停"), chinese = true)
            assertTrue(action("暂停").isEnabled)
            ScreenshotCapture.capture("phone-github-pull-request.png")
        }

    @Test
    fun widePaneShowsBothRulesWithConfirmedStatus() =
        withAutomations("wide", width = 1180, dark = true, includeWorkflowRun = true) {
            reveal(pullRequestConditions + workflowRunConditions + "Enabled", listOf("Pause"))
            for (conditions in listOf(pullRequestConditions, workflowRunConditions)) {
                for ((first, second) in conditions.drop(1).zipWithNext()) {
                    val firstBounds = node(By.text(first)).visibleBounds
                    val secondBounds = node(By.text(second)).visibleBounds
                    assertTrue(
                        "Expected 4 dp between conditions",
                        secondBounds.top - firstBounds.bottom == 4,
                    )
                }
            }
            assertTrue(action("Pause").isEnabled)
            ScreenshotCapture.capture("wide-github-conditions.png")
        }

    @Test
    fun largeTextKeepsConditionsAndPauseReachable() =
        withAutomations("large-text", width = 360, scale = 2f, dark = true) {
            reveal(pullRequestConditions.drop(1), listOf("Pause"))
            assertTrue(action("Pause").isEnabled)
            ScreenshotCapture.capture("large-text-github-conditions.png")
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
        includeWorkflowRun: Boolean = false,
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
                    fixture.additionalGithubRules =
                        if (includeWorkflowRun)
                            listOf(
                                WorkflowGithubRuleFixtures.closedPr,
                                WorkflowGithubRuleFixtures.run,
                            )
                        else listOf(WorkflowGithubRuleFixtures.closedPr)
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

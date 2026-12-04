package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import ai.okou.android.ComposerWorkflowApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.historyEventWire
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.view.WindowInsets
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private fun text(label: String) = By.pkg(app.packageName).text(label)
    private fun description(label: String) = By.pkg(app.packageName).desc(label)

    private fun await(selector: BySelector) =
        checkNotNull(device.wait(Until.findObject(selector), 15_000)) { "Missing $selector" }

    private fun capture(file: String) {
        device.waitForIdle()
        ScreenshotCapture.capture(file)
    }

    private fun withWorkspace(
        setup: (ComposerApiFixture, ArtifactApiFixture) -> Unit = { _, _ -> },
        visit: (ActivityScenario<MainActivity>, ArtifactApiFixture, WorkflowApiFixture) -> Unit,
    ) {
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousChat = app.chatService
        val previousComposer = app.composerService
        val previousWorkflow = app.workflows
        val previousPreferences = app.initialPreferences
        val saved = app.snapshotApiPreferences()
        ComposerApiFixture(simulateHistory = false).use { composer ->
            val artifacts = ArtifactApiFixture(composer.chats, chinese = true).also { it.install() }
            ComposerWorkflowApiFixture(composer)
            val workflows = WorkflowApiFixture(chinese = true, chats = composer.chats)
            try {
                setup(composer, artifacts)
                app.chatService = composer.service
                app.composerService = composer.service
                app.workflows = workflows.service
                app.initialPreferences = testPreferences().copy(
                    locale = UserPreferencesLocale.ZH_HANS,
                    theme = UserPreferencesTheme.DARK,
                )
                auth.state.value = testAuthenticationState(user = "screens-${UUID.randomUUID()}")
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    device.awaitChatList(app)
                    visit(scenario, artifacts, workflows)
                }
            } finally {
                app.chatService = previousChat
                app.composerService = previousComposer
                app.workflows = previousWorkflow
                app.initialPreferences = previousPreferences
                app.restoreApiPreferences(saved)
                auth.state.value = previousAuth
            }
        }
    }

    @Test
    fun wideCatalogAndRule() {
        val size = device.executeShellCommand("wm size")
        val density = device.executeShellCommand("wm density")
        val originalSize = Regex("Override size: (\\d+x\\d+)").find(size)?.groupValues?.get(1)
        val originalDensity = Regex("Override density: (\\d+)").find(density)?.groupValues?.get(1)
        try {
            device.executeShellCommand("wm size 1600x1800")
            device.executeShellCommand("wm density 320")
            withWorkspace { scenario, _, workflows ->
                await(description(app.getString(R.string.workspace_workflows))).click()
                await(description("搜索工作流"))
                await(text(workflows.releaseTitle))
                await(text("新建"))
                val shared = await(text(workflows.sharedTitle))
                scenario.onActivity { check(it.resources.configuration.screenWidthDp == 800) }
                capture("workflow-800dp.png")
                shared.click()
                await(text("自动化")).click()
                await(text("添加自动化")).click()
                await(text("定时"))
                await(text("事件"))
                await(text("执行频率"))
                capture("trigger-selection.png")
            }
        } finally {
            device.executeShellCommand("wm size ${originalSize ?: "reset"}")
            device.executeShellCommand("wm density ${originalDensity ?: "reset"}")
        }
    }

    @Test
    fun conversationSurfaces() {
        val prompt = "请核对 Okou 的发布文案与素材。"
        val reply = "Okou 的发布文案、产品截图和上线清单已经整理好了。"
        withWorkspace(setup = { composer, _ ->
            composer.chats.setHistoryEvents(CHAT_PERSONAL, listOf(
                historyEventWire("input", 17, CHAT_PERSONAL, "input.prompt",
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$prompt"}]}}"""),
                historyEventWire("output", 23, CHAT_PERSONAL, payload = """{"content":"$reply"}"""),
                historyEventWire(HISTORY_LAST_EVENT, 37, CHAT_PERSONAL, "run.completed", "null"),
            ))
        }) { scenario, artifacts, _ ->
            await(text(artifacts.sourceTitle)).click()
            await(text(reply))
            await(description("聊天操作")).click()
            await(text("对话资料")).click()
            await(text(artifacts.checklist.title))
            capture("conversation-resources.png")
            await(description("返回")).click()
            await(description("聊天操作")).click()
            await(text("查找消息")).click()
            await(text("按轮次浏览"))
            val query = await(By.pkg(app.packageName).clazz("android.widget.EditText"))
            query.text = "Okou"
            await(text("2 条匹配消息"))
            scenario.onActivity { it.window.insetsController?.hide(WindowInsets.Type.ime()) }
            capture("find-in-conversation.png")
            await(description("返回")).click()
            await(description("聊天选项")).click()
            await(text("工作流")).click()
            await(description("搜索工作流"))
            await(text("最近使用"))
            await(text("/release-check"))
            capture("composer-workflows.png")
        }
    }
}

package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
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
    @Test
    fun workflowCatalog() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousChat = app.chatService
        val previousWorkflow = app.workflows
        val previousConnector = app.connectorService
        val previousPreferences = app.initialPreferences
        val savedPreferences = app.snapshotApiPreferences()

        fun await(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing $selector" }

        ConnectorApiFixture().use { connectors ->
            val chats = ChatListApiFixture()
            val artifacts = ArtifactApiFixture(chats, chinese = true).also { it.install() }
            WorkflowApiFixture(chinese = true, chats = chats).use { fixture ->
                try {
                    app.chatService = fixture.service
                    app.workflows = fixture.service
                    app.connectorService = connectors.service
                    app.initialPreferences =
                        testPreferences()
                            .copy(
                                locale = UserPreferencesLocale.ZH_HANS,
                                theme = UserPreferencesTheme.DARK,
                            )
                    auth.state.value =
                        testAuthenticationState(user = "workflow-capture-${UUID.randomUUID()}")
                    ActivityScenario.launch(MainActivity::class.java).use {
                        device.awaitChatList(app)
                        await(
                                By.pkg(app.packageName)
                                    .desc(app.getString(R.string.workspace_workflows)),
                            )
                            .click()
                        await(By.pkg(app.packageName).desc("搜索工作流"))
                        await(By.pkg(app.packageName).text(fixture.releaseTitle))
                        await(By.pkg(app.packageName).text(fixture.sharedTitle))
                        ScreenshotCapture.capture("workflow-catalog.png")
                        await(By.pkg(app.packageName).desc("返回")).click()
                        device.awaitChatList(app)
                        await(By.pkg(app.packageName).desc("成果")).click()
                        await(By.pkg(app.packageName).desc("搜索成果"))
                        await(By.pkg(app.packageName).text(artifacts.checklist.title))
                        ScreenshotCapture.capture("artifact-catalog.png")
                        await(By.pkg(app.packageName).desc("返回工作区")).click()
                        device.awaitChatList(app)
                        await(By.pkg(app.packageName).desc("连接器")).click()
                        await(By.pkg(app.packageName).desc("搜索连接器"))
                        await(By.pkg(app.packageName).text("发现"))
                        await(By.pkg(app.packageName).text("Google Calendar"))
                        ScreenshotCapture.capture("connector-catalog.png")
                        await(By.pkg(app.packageName).desc("返回")).click()
                        device.awaitChatList(app)
                        await(By.pkg(app.packageName).desc("搜索工作区")).click()
                        await(By.pkg(app.packageName).text("全部")).click()
                        await(By.pkg(app.packageName).text("最近聊天"))
                        device.waitForIdle()
                        ScreenshotCapture.capture("workspace-search.png")
                    }
                } finally {
                    app.chatService = previousChat
                    app.workflows = previousWorkflow
                    app.connectorService = previousConnector
                    app.initialPreferences = previousPreferences
                    app.restoreApiPreferences(savedPreferences)
                    auth.state.value = previousAuth
                }
            }
        }
    }
}

package ai.okou.android.capture

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CaptureNavigation
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.awaitChatList
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.io.ByteArrayOutputStream
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun chatAutomations() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val existing = app.chatService
        val composer = app.composerService
        val search = app.searchService
        val workflows = app.workflows
        val preferences = app.snapshotApiPreferences()
        val nav = CaptureNavigation(instrumentation)
        val fixture = WorkflowApiFixture(chats = ComposerApiFixture(simulateHistory = false).chats)
        val originalScale = device.executeShellCommand("settings get system font_scale").trim()
        val originalNight =
            device.executeShellCommand("cmd uimode night").substringAfterLast(": ").trim()
        val originalDensity =
            device
                .executeShellCommand("wm density")
                .substringAfter("Override density: ", "reset")
                .trim()
        fun text(label: String) = By.pkg(app.packageName).text(label)
        fun shot(name: String) {
            instrumentation.waitForIdleSync()
            device.waitForIdle(1000)
            ScreenCapture.takeScreenshot("$name.png")
        }
        try {
            fixture.gmailEnabled.set(true)
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.searchService = fixture.service
            app.workflows = fixture.service.workflowService
            auth.state.value = testAuthenticationState(user = "capture-${UUID.randomUUID()}")
            ActivityScenario.launch(MainActivity::class.java).use {
                try {
                    device.awaitChatList(app)
                    nav.await(text("Personal chat")).click()
                    nav.await(By.pkg(app.packageName).desc("Chat actions")).click()
                    nav.await(text("Automations"))
                    shot("menu")
                    nav.await(text("Automations")).click()
                    nav.await(text("Release checklist"))
                    nav.await(text("Run now"))
                    shot("rules")
                    nav.await(text("Run now")).click()
                    nav.await(text("Added to queue"))
                    shot("queue")
                    val respond = fixture.chats.commandResponse
                    fixture.chats.commandResponse = { request ->
                        if (
                            request.requestUrl?.encodedPath ==
                                "/api/workflow-automations/weekday/run"
                        )
                            jsonResponse(
                                    """{"error":{"code":"FORBIDDEN","message":"Not allowed"}}""",
                                )
                                .setResponseCode(403)
                        else respond(request)
                    }
                    nav.await(text("Run now")).click()
                    nav.await(text("Couldn’t run this automation."))
                    nav.await(text("Release checklist"))
                    shot("rejected")
                    fixture.chats.commandResponse = respond
                    nav.await(text("View rule")).click()
                    nav.await(text("Trigger rules"))
                    shot("manage")
                    check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                    nav.await(text("Run now"))
                    device.executeShellCommand("cmd uimode night yes")
                    device.executeShellCommand("settings put system font_scale 1.55")
                    device.waitForIdle(2500)
                    nav.await(text("Release checklist"))
                    shot("large-dark")
                    device.executeShellCommand("settings put system font_scale 1.0")
                    device.executeShellCommand("cmd uimode night no")
                    device.executeShellCommand("wm density 160")
                    device.waitForIdle(2500)
                    device.awaitChatList(app)
                    nav.await(text("Run now"))
                    shot("wide")
                    check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                    nav.await(By.pkg(app.packageName).desc("Chat actions"))
                    fixture.chats.commandResponse = { request ->
                        if (
                            request.requestUrl?.encodedPath ==
                                "/api/chat-threads/$CHAT_PERSONAL/workflow-automations"
                        )
                            jsonResponse("[]")
                        else respond(request)
                    }
                    nav.await(By.pkg(app.packageName).desc("Chat actions")).click()
                    nav.await(text("Automations")).click()
                    nav.await(text("No automations yet"))
                    shot("empty")
                } catch (failure: Throwable) {
                    runCatching { shot("failure") }.exceptionOrNull()?.let(failure::addSuppressed)
                    runCatching {
                            val tree = ByteArrayOutputStream()
                            device.dumpWindowHierarchy(tree)
                            tree.toString().chunked(3000).forEach { line ->
                                android.util.Log.i("ChatRules", line)
                            }
                        }
                        .exceptionOrNull()
                        ?.let(failure::addSuppressed)
                    throw failure
                }
            }
        } finally {
            device.executeShellCommand("wm density $originalDensity")
            device.executeShellCommand("cmd uimode night $originalNight")
            device.executeShellCommand("settings put system font_scale $originalScale")
            auth.state.value = oldAuth
            app.chatService = existing
            app.composerService = composer
            app.searchService = search
            app.workflows = workflows
            app.restoreApiPreferences(preferences)
            fixture.close()
        }
    }
}

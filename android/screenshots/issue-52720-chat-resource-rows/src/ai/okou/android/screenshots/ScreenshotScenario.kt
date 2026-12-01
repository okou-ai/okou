package ai.okou.android.screenshots

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.awaitChatList
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlin.math.abs
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun compactResources() = capture(wide = false)

    @Test fun wideResourcesWithLargerText() = capture(wide = true)

    private fun capture(wide: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val oldWorkflow = app.workflows
        val prefs = app.snapshotApiPreferences()
        val oldSize = device.executeShellCommand("wm size").substringAfter("Override size:", "").trim()
        val oldNight = device.executeShellCommand("cmd uimode night").substringAfterLast(":").trim()
        val oldFont = device.executeShellCommand("settings get system font_scale").trim()
        fun node(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) {
                runCatching {
                    ScreenshotCapture.capture(if (wide) "wide-diagnostic.png" else "compact-diagnostic.png")
                    TestStorage().openOutputFile("resources-${if (wide) "wide" else "compact"}.xml").use {
                        device.dumpWindowHierarchy(it)
                    }
                }
                "Missing $selector"
            }
        fun text(text: String) = By.pkg(app.packageName).text(text)
        fun action(desc: String) = By.pkg(app.packageName).desc(desc)
        val relatedTitle = "Handoff conversation"
        ChatListApiFixture().use { fixture ->
            val artifacts = ArtifactApiFixture(fixture)
            artifacts.removedCatalogIds = artifacts.allItems.drop(2).map { it.id }.toSet()
            artifacts.install()
            val workflows = WorkflowApiFixture(chats = fixture)
            workflows.releaseTitle = "Review the release across channels"
            val events = fixture.events
            fixture.events = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                    val source = chatEventWire(title = artifacts.sourceTitle)
                    val peer = chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 23,
                        thread = CHAT_IN_PROJECT,
                        title = relatedTitle,
                    )
                    jsonResponse("""{"events":[$source,$peer],"hasMore":false}""")
                } else events(request)
            }
            val respond = fixture.commandResponse
            fixture.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/chat-threads/$CHAT_PERSONAL/relations/children" ->
                        jsonResponse("""{"items":[]}""")
                    "/api/chat-threads/$CHAT_PERSONAL/relations/communications" ->
                        jsonResponse(
                            """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"$relatedTitle","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}""",
                        )
                    else -> respond(request)
                }
            }
            fixture.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        id = HISTORY_RUN,
                        seq = 1,
                        type = "input.automation",
                        payload = """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"Review the release"},{"type":"source","kind":"slack"}]}}""",
                    ),
                    historyEventWire(id = HISTORY_LAST_EVENT, type = "run.completed", payload = "null"),
                ),
            )
            try {
                app.chatService = fixture.service
                app.workflows = workflows.service
                auth.state.value = testAuthenticationState(user = "resource-rows-${UUID.randomUUID()}")
                device.executeShellCommand("cmd uimode night ${if (wide) "yes" else "no"}")
                if (wide) {
                    device.executeShellCommand("wm size 2520x1920")
                    device.executeShellCommand("settings put system font_scale 1.3")
                }
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    device.awaitChatList(app)
                    node(text(artifacts.sourceTitle)).click()
                    node(action("Chat actions")).click()
                    node(text("Chat resources")).click()
                    val artifact = node(text(artifacts.checklist.title))
                    node(text("Slack"))
                    node(text(workflows.releaseTitle))
                    val related = node(text(relatedTitle))
                    scenario.onActivity {
                        val scale = it.resources.configuration.fontScale
                        check(abs(scale - if (wide) 1.3f else 1f) <= 0.05f) { "Font scale $scale" }
                    }
                    val density = app.resources.displayMetrics.density
                    val artifactRow = checkNotNull(generateSequence(artifact) { it.parent }.firstOrNull { it.isClickable })
                    val relatedRow = checkNotNull(generateSequence(related) { it.parent }.firstOrNull { it.isClickable })
                    check(artifactRow.visibleBounds.height() / density >= 71f)
                    check(relatedRow.visibleBounds.height() / density >= 55f)
                    if (wide) device.awaitChatList(app)
                    ScreenshotCapture.capture(if (wide) "resources-wide.png" else "resources-compact.png")
                }
            } finally {
                app.chatService = oldChat
                app.workflows = oldWorkflow
                app.restoreApiPreferences(prefs)
                auth.state.value = oldAuth
                device.executeShellCommand("wm size ${oldSize.ifEmpty { "reset" }}")
                device.executeShellCommand(
                    if (oldFont.toFloatOrNull() == null) "settings delete system font_scale"
                    else "settings put system font_scale $oldFont",
                )
                device.executeShellCommand("cmd uimode night ${oldNight.takeIf { it in setOf("yes", "no", "auto", "custom") } ?: "auto"}")
            }
        }
    }
}

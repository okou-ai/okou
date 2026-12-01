package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlin.math.abs
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test fun regularReadingEdge() = captureReadingEdge(short = false)

    @Test fun shortReadingEdgeAndFeedback() = captureReadingEdge(short = true)

    private fun captureReadingEdge(short: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChat = app.chatService
        val prefs = app.snapshotApiPreferences()
        val oldSize =
            device.executeShellCommand("wm size").substringAfter("Override size:", "").trim()
        val oldNight = device.executeShellCommand("cmd uimode night").substringAfterLast(":").trim()
        val density = app.resources.displayMetrics.density
        fun node(selector: BySelector) =
            checkNotNull(device.wait(Until.findObject(selector), 10_000)) {
                runCatching {
                    ScreenshotCapture.capture("reading-edge-diagnostic.png")
                    TestStorage().openOutputFile("reading-edge-diagnostic.xml").use {
                        device.dumpWindowHierarchy(it)
                    }
                }
                "Missing $selector"
            }
        fun text(value: String) = By.pkg(app.packageName).text(value)
        fun description(id: Int) = By.pkg(app.packageName).desc(app.getString(id))

        ChatListApiFixture().use { fixture ->
            fixture.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
            fixture.commandResponse = { request ->
                if (
                    request.requestUrl?.encodedPath ==
                        "/api/chat-threads/$CHAT_PERSONAL/mark-unread"
                )
                    MockResponse().setResponseCode(400)
                else null
            }
            fixture.setHistoryEvents(
                CHAT_PERSONAL,
                (1..12).map { i ->
                    historyEventWire(
                        id = "10000000-0000-4000-8000-${i.toString().padStart(12, '0')}",
                        seq = i.toLong(),
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Review item $i in the rollout checklist."}]}}""",
                    )
                } +
                    listOf(
                        historyEventWire(
                            id = "10000000-0000-4000-8000-000000000013",
                            seq = 13,
                            payload = """{"content":"The checklist is ready."}""",
                        ),
                        historyEventWire(seq = 14, type = "run.completed", payload = "null"),
                    ),
            )
            try {
                app.chatService = fixture.service
                auth.state.value =
                    testAuthenticationState(user = "reading-edge-${UUID.randomUUID()}")
                device.executeShellCommand("cmd uimode night ${if (short) "yes" else "no"}")
                if (short)
                    device.executeShellCommand(
                        "wm size ${device.displayWidth}x${(460 * density).toInt()}",
                    )
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    device.awaitChatList(app)
                    node(text("Personal chat")).click()
                    val latest = text("The checklist is ready.")
                    node(latest)
                    val timeline = By.pkg(app.packageName).scrollable(true).hasDescendant(latest)
                    val list = node(timeline)
                    val viewport = list.visibleBounds
                    list.scroll(Direction.UP, 0.85f)
                    val feedback = text(app.getString(R.string.chat_read_action_failed))
                    if (short) {
                        scenario.onActivity {
                            val chats =
                                checkNotNull(
                                        ViewModelProvider(it)[SessionModel::class.java]
                                            .uiState
                                            .value
                                            .ready,
                                    )
                                    .chats
                            check(
                                chats.performRowAction(
                                    CHAT_PERSONAL,
                                    ChatRowAction.MarkUnread,
                                    fromConversation = true,
                                ),
                            )
                        }
                        node(feedback)
                    }
                    val jump = node(description(R.string.conversation_jump_latest))
                    val bounds = jump.visibleBounds
                    check(abs(bounds.height() / density - 48f) <= 1f) { bounds.toString() }
                    check(abs(bounds.width() / density - 48f) <= 1f) { bounds.toString() }
                    if (short)
                        check(abs((device.displayWidth - bounds.right) / density - 12f) <= 1f) {
                            bounds.toString()
                        }
                    else
                        check(abs(bounds.centerX() - device.displayWidth / 2) <= 2) {
                            bounds.toString()
                        }
                    if (!short)
                        check(abs((viewport.bottom - bounds.bottom) / density - 4f) <= 1f) {
                            bounds.toString()
                        }
                    ScreenshotCapture.capture(if (short) "short.png" else "regular.png")

                    jump.click()
                    node(latest)
                    if (short) {
                        check(node(latest).visibleBounds.bottom <= node(feedback).visibleBounds.top)
                        ScreenshotCapture.capture("feedback.png")
                    }
                }
            } finally {
                app.chatService = oldChat
                app.restoreApiPreferences(prefs)
                auth.state.value = oldAuth
                device.executeShellCommand("wm size ${oldSize.ifEmpty { "reset" }}")
                device.executeShellCommand(
                    "cmd uimode night ${oldNight.takeIf { it in setOf("yes", "no", "auto", "custom") } ?: "auto"}",
                )
            }
        }
    }
}

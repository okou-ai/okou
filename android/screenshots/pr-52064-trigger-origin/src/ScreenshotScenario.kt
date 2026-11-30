package ai.okou.android.screenshots

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.HISTORY_RUN
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.WorkflowApiFixture
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.chatEventWire
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import android.os.LocaleList
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun scheduledAndLoop() = inConversation(
        listOf(
            Turn("This workflow started on schedule.", workflow(), "发布清单已更新，剩下两项需要负责人确认。"),
            Turn("The next recurring run started.", workflow(), "本轮检查完成，社区文案已齐。"),
        ),
    ) { ui ->
        ui.text("定时触发 · 发布检查流程")
        ui.text("循环触发 · 发布检查流程")
        ui.text("定时任务已启动。")
        ui.text("新一轮任务已启动。")
        ScreenshotCapture.capture("01-schedule.png")
    }

    @Test
    fun manualAndDebug() = inConversation(
        listOf(
            Turn("A manual run of this workflow was requested.", workflow(), "已检查官网和邮件素材。"),
            Turn("A one-off Morning Brief was requested from Debug.", workflow(debug = true), "本次简报已生成。"),
        ),
    ) { ui ->
        ui.text("手动触发 · 发布检查流程")
        ui.text("调试触发 · 晨间简报")
        ui.text("手动运行已启动。")
        ui.text("已请求调试简报。")
        ScreenshotCapture.capture("02-schedule-modes.png")
    }

    @Test
    fun onceAndSourceOnlyLegacy() = inConversation(
        listOf(
            Turn("The one-time scheduled run started.", workflow(), "已汇总今天的上线安排。"),
            Turn("", """{"type":"automation","workflowName":"历史工作流"}""", "已保留历史流程结果。"),
        ),
    ) { ui ->
        ui.text("单次定时触发 · 发布检查流程")
        ui.text("单次定时任务已启动。")
        ui.text("工作流触发 · 历史工作流")
        ScreenshotCapture.capture("06-once-and-legacy.png")
    }

    @Test
    fun watchedRunAndForwardedAttachment() = inConversation(
        listOf(
            Turn("A run in the watched chat thread completed.", sourceChat(), "我已把确认项带到当前对话。"),
            Turn(
                "按附件里的清单核对三项发布材料。",
                sourceChat(),
                "已核对附件，官网和邮件材料齐全。",
                type = "input.prompt",
                attachment = true,
            ),
        ),
    ) { ui ->
        ui.text("来源对话的任务已完成。")
        ui.text("来自对话 · 发布前，还有哪些事要做？")
        ui.text("按附件里的清单核对三项发布材料。")
        ui.text("发布准备.txt")
        ScreenshotCapture.capture("03-source-chat.png")
    }

    @Test
    fun serviceEvents() = inConversation(
        listOf(
            Turn("A new email arrived with subject \"发布安排已确认，附件里有最新会议纪要与清单\".", workflow(), "邮件确认了上线时间。"),
            Turn("A signed webhook request was received.", workflow(), "我已记录本次请求。"),
        ),
    ) { ui ->
        ui.text("事件触发 · 发布检查流程")
        ui.text("收到已签名的 Webhook 请求。")
        ScreenshotCapture.capture("04-service-events.png")
    }

    @Test
    fun externalSources() = inConversation(
        listOf(
            Turn("上线时间改到周四下午两点。", """{"type":"source","kind":"slack"}""", "已更新发布安排。", "input.prompt"),
            Turn("请检查发布前的确认清单。", """{"type":"source","kind":"mcp","clientName":"发布工具"}""", "已列出两项待确认事项。", "input.prompt"),
        ),
    ) { ui ->
        ui.text("来自 Slack")
        ui.text("来自 MCP · 发布工具")
        ScreenshotCapture.capture("05-integrations.png")
    }

    private data class Turn(
        val body: String,
        val origin: String,
        val reply: String,
        val type: String = "input.automation",
        val attachment: Boolean = false,
    )

    private fun workflow(debug: Boolean = false) =
        if (debug) """{"type":"automation","workflowName":"晨间简报"}"""
        else """{"type":"automation","workflowName":"发布检查流程","workflowId":"$WORKFLOW_RELEASE","automationBrief":"Fallback summary"}"""

    private fun sourceChat() =
        """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"发布前，还有哪些事要做？","runId":"$HISTORY_RUN"}"""

    private fun eventId(kind: String, index: Int) =
        UUID.nameUUIDFromBytes("trigger-$kind-$index".toByteArray()).toString()

    private fun events(turns: List<Turn>) = turns.flatMapIndexed { index, turn ->
        val run = eventId("run", index)
        val seq = 1L + index * 3
        val text = """{"type":"text","text":${JsonPrimitive(turn.body)}}"""
        val file = """{"type":"file","fileId":"55555555-1111-4111-8111-555555555555","filenameSnapshot":"发布准备.txt","contentType":"text/plain"}"""
        val parts = listOfNotNull(text.takeIf { turn.body.isNotEmpty() }, turn.origin, file.takeIf { turn.attachment })
        listOf(
            historyEventWire(run, seq, type = turn.type,
                payload = """{"userMessage":{"version":1,"parts":[${parts.joinToString(",")}]}}""",
                run = run,
            ),
            historyEventWire(eventId("reply", index), seq + 1, payload = """{"content":${JsonPrimitive(turn.reply)}}""", run = run),
            historyEventWire(eventId("completed", index), seq + 2, type = "run.completed", payload = "null", run = run),
        )
    }

    private fun inConversation(turns: List<Turn>, capture: (NativeView) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val ui = NativeView(app, device)
        val authentication = app.authentication as TestAuthentication
        val oldAuth = authentication.state.value
        val oldChats = app.chatService
        val oldWorkflows = app.workflows
        val oldTheme = app.initialPreferences
        val oldPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val localeManager = checkNotNull(app.getSystemService(LocaleManager::class.java))
        val oldLocales = localeManager.applicationLocales
        fun override(name: String) =
            device.executeShellCommand("wm $name").lineSequence()
                .firstOrNull { it.startsWith("Override") }?.substringAfter(": ")?.trim() ?: "reset"
        val oldSize = override("size")
        val oldDensity = override("density")
        val oldFont = device.executeShellCommand("settings get system font_scale").trim()
        WorkflowApiFixture(chinese = true).use { fixture ->
            val listEvents = fixture.chats.events
            fixture.chats.events = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") != null) listEvents(request)
                else {
                    val chat = chatEventWire(title = "触发消息示例")
                    val source = chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 23,
                        thread = CHAT_IN_PROJECT,
                        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                        title = "发布前，还有哪些事要做？",
                    )
                    jsonResponse("""{"events":[$chat,$source],"hasMore":false}""")
                }
            }
            fixture.chats.setHistoryEvents(CHAT_PERSONAL, events(turns))
            var scenario: ActivityScenario<MainActivity>? = null
            try {
                device.executeShellCommand("wm size 412x892")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 1.0")
                localeManager.applicationLocales = LocaleList.forLanguageTags("zh-Hans")
                app.chatService = fixture.service
                app.workflows = fixture.service
                app.restoreApiPreferences(emptyMap())
                app.initialPreferences = testPreferences().copy(
                    locale = UserPreferencesLocale.ZH_HANS,
                    theme = UserPreferencesTheme.LIGHT,
                )
                authentication.state.value = testAuthenticationState()
                scenario = ActivityScenario.launch(MainActivity::class.java)
                device.awaitChatList(app)
                ui.text("触发消息示例").click()
                ui.text(turns.last().reply)
                capture(ui)
            } finally {
                scenario?.close()
                authentication.state.value = oldAuth
                app.chatService = oldChats
                app.workflows = oldWorkflows
                app.initialPreferences = oldTheme
                cache.restore()
                app.restoreApiPreferences(oldPreferences)
                localeManager.applicationLocales = oldLocales
                device.executeShellCommand("wm size $oldSize")
                device.executeShellCommand("wm density $oldDensity")
                if (oldFont == "null") device.executeShellCommand("settings delete system font_scale")
                else device.executeShellCommand("settings put system font_scale $oldFont")
            }
        }
    }

    private class NativeView(val app: TestOkouApplication, val device: UiDevice) {
        fun text(value: String) =
            checkNotNull(device.wait(Until.findObject(By.pkg(app.packageName).text(value)), 10_000)) {
                "Missing text: $value"
            }
    }
}

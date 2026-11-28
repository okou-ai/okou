package ai.okou.android.screenshots

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.awaitChatList
import ai.okou.android.chat.RunOutputSignal
import ai.okou.android.historyEventWire
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.content.ClipboardManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val diagram = By.desc("Mermaid 图表")
    private val viewport = By.copy(diagram).focusable(true).clickable(false)
    private val code = By.textContains("flowchart LR")
    private val flow = """
        flowchart LR
            A["收到回复"] --> B{"正式回复？"}
            B -->|是| C["发送提醒"]
            B -->|否| D["跳过"]
    """.trimIndent() + "\n"

    @Test
    fun streamsThenRendersWithSourceAndSingleImageZoom() =
        withChat(prompt = "画一下收到邮件后的跟进流程。") { activity, realtime ->
            waitUntil("live output subscription") { realtime.target.value != null }
            val time = Instant.now().toString()
            delta(realtime, time, 0, "收到邮件后，先判断它是不是正式回复。\n\n```mermaid\n$flow")
            item(By.textContains("B -->|否|"))
            check(!device.hasObject(diagram) && !device.hasObject(By.text("暂时无法渲染此图表")))
            ScreenshotCapture.capture("01-streaming-source.png")

            delta(realtime, time, 1, "```")
            checkChart()
            item(By.text("查看源码"))
            check(!device.hasObject(code))
            ScreenshotCapture.capture("02-flowchart.png")

            item(By.text("查看源码")).click()
            item(By.text("收起源码"))
            item(By.textContains("B -->|否|"))
            ScreenshotCapture.capture("03-expanded-source.png")
            item(By.desc("复制代码")).click()
            waitUntil("exact Mermaid clipboard source") {
                var value: String? = null
                activity.onActivity { current ->
                    value = current.getSystemService(ClipboardManager::class.java)
                        ?.primaryClip?.getItemAt(0)?.text?.toString()
                }
                value == flow
            }
            item(By.text("收起源码")).click()
            check(device.wait(Until.gone(code), 10_000))

            action(diagram).click()
            val image = item(viewport)
            check(!device.hasObject(By.text("1 / 1")))
            ScreenshotCapture.capture("04-single-image-fit.png")
            var fitLabel = ""
            activity.onActivity { fitLabel = it.getString(R.string.artifact_image_fit) }
            device.pressKeyCode(KeyEvent.KEYCODE_EQUALS)
            waitUntil("shared zoom action") {
                instrumentation.uiAutomation.rootInActiveWindow?.hasAction(fitLabel) == true
            }
            image.setGestureMargin(40)
            image.swipe(Direction.LEFT, 0.35f)
            ScreenshotCapture.capture("05-single-image-zoom.png")
            device.pressBack()
            waitUntil("focus returned to the originating diagram") {
                device.hasObject(By.copy(diagram).focused(true).clickable(true)) ||
                    device.hasObject(By.focused(true).clickable(true).hasDescendant(By.copy(diagram)))
            }
        }

    @Test
    fun preservesSourceFocusWhenAClosedDiagramFinishes() =
        withChat(prompt = "画一下发布检查。") { _, realtime ->
            waitUntil("live output subscription") { realtime.target.value != null }
            val time = Instant.now().toString()
            delta(realtime, time, 0, "```mermaid\n$flow")
            item(code).click()
            item(By.copy(code).focused(true))
            delta(realtime, time, 1, "```")
            checkChart()
            item(By.text("收起源码"))
            item(By.copy(code).focused(true))
        }

    @Test
    fun completeSourceReaderStaysOpenWhenTheFenceCloses() =
        withChat(prompt = "给发布流程加注释。") { _, realtime ->
            waitUntil("live output subscription") { realtime.target.value != null }
            val time = Instant.now().toString()
            val notes = (1..13).joinToString("", transform = { "%% 发布注释 $it\n" })
            delta(realtime, time, 0, "```mermaid\n$flow$notes")
            item(By.text("显示 12 / 17 行"))
            item(By.text("查看完整代码")).click()
            item(By.text("完整代码"))
            delta(realtime, time, 1, "```")
            item(By.textContains("%% 发布注释 13"))
            device.pressBack()
            item(By.text("收起源码"))
            item(By.text("查看完整代码"))
        }

    @Test
    fun showsSequenceLabelsInDarkMode() =
        withChat(
            prompt = "把客户支持的交接画成时序图。",
            theme = UserPreferencesTheme.DARK,
            width = 1180,
            height = 820,
            reply = """
                先确认请求，再发送处理结果。

                ```mermaid
                sequenceDiagram
                  participant A as 顾客
                  participant B as 客服
                  A->>B: 需要帮助
                  B-->>A: 收到请求
                  A->>B: 补充信息
                  B-->>A: 处理完成
                ```
            """.trimIndent(),
        ) { _, _ ->
            checkChart()
            item(By.text("查看源码"))
            ScreenshotCapture.capture("06-dark-sequence.png")
            action(diagram).click()
            val pane = item(viewport).visibleBounds
            item(By.desc("展开图片查看器")).click()
            check(item(viewport).visibleBounds.left < pane.left)
            device.pressBack()
            item(By.desc("展开图片查看器"))
            check(item(viewport).visibleBounds.left == pane.left)
            device.pressBack()
            action(diagram)
        }

    @Test
    fun retainsInvalidSourceAndCopy() =
        withChat(
            prompt = "展示无法解析的 Mermaid 示例。",
            reply = "这段图表的箭头缺少目标。\n\n```mermaid\nflowchart LR\n    A -->\n```",
        ) { _, _ ->
            item(By.text("暂时无法渲染此图表"))
            item(By.textContains("A -->"))
            item(By.desc("复制代码"))
            check(!device.hasObject(diagram))
            ScreenshotCapture.capture("07-invalid-source.png")
        }

    private fun AccessibilityNodeInfo.hasAction(label: String): Boolean =
        actionList.any { it.label?.toString() == label } ||
            (0 until childCount).any { getChild(it)?.hasAction(label) == true }

    private fun checkChart() {
        val bounds = action(diagram).visibleBounds
        val left = item(By.text("Mermaid")).visibleBounds.left - 12
        val right = action(By.desc("复制代码")).visibleBounds.right + 4
        check(bounds.width() in 48..480 && bounds.height() in 48..240) { "Unexpected chart bounds $bounds" }
        check(bounds.left - left >= 12 && right - bounds.right >= 12)
        check(kotlin.math.abs(bounds.centerX() - (left + right) / 2) <= 1)
    }

    private fun item(selector: BySelector) =
        checkNotNull(device.wait(Until.findObject(By.copy(selector).pkg(app.packageName)), 12_000)) {
            "Missing $selector"
        }

    private fun action(selector: BySelector) =
        checkNotNull(generateSequence(item(selector)) { it.parent }.firstOrNull { it.isClickable }) {
            "No clickable ancestor for $selector"
        }

    private fun waitUntil(description: String, predicate: () -> Boolean) {
        check(device.wait(object : Condition<UiDevice, Boolean> {
            override fun apply(device: UiDevice) = predicate()
        }, 12_000) == true) { "Timed out waiting for $description" }
    }

    private fun delta(realtime: TestRealtimeService, time: String, index: Long, content: String) {
        realtime.output(
            RunOutputSignal.Delta(
                SessionOutputDelta(CHAT_PERSONAL, HISTORY_RUN, ReplyId, "mermaid", time, index, content),
            ),
        )
    }

    private fun withChat(
        prompt: String,
        reply: String? = null,
        theme: UserPreferencesTheme = UserPreferencesTheme.LIGHT,
        width: Int = 412,
        height: Int = 892,
        accept: (ActivityScenario<MainActivity>, TestRealtimeService) -> Unit,
    ) {
        val priorService = app.chatService
        val priorRealtime = app.realtimeService
        val priorPreferences = app.snapshotApiPreferences()
        val priorLocales = AppCompatDelegate.getApplicationLocales()
        val auth = app.authentication as TestAuthentication
        val priorAuthentication = auth.state.value
        val priorSize = overrideValue("size")
        val priorDensity = overrideValue("density")
        val priorFontScale = device.executeShellCommand("settings get system font_scale").trim()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val realtime = TestRealtimeService()
        ChatListApiFixture().use { fixture ->
            try {
                device.executeShellCommand("wm size ${width}x$height")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 1.0")
                app.chatService = fixture.service
                app.realtimeService = realtime
                val user = "mermaid-${UUID.randomUUID()}"
                val preferences = testPreferences().copy(
                    locale = UserPreferencesLocale.ZH_HANS,
                    theme = theme,
                )
                app.restoreApiPreferences(priorPreferences + (Triple(BuildConfig.API_ORIGIN, user, "org-a") to preferences))
                auth.state.value = testAuthenticationState(user = user)
                val input = historyEventWire(
                    "51773000-0000-4000-8000-000000000001",
                    1, type = "input.prompt",
                    payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(prompt)}}]}}""",
                    createdAt = Instant.now().toString(),
                )
                fixture.setHistoryEvents(
                    CHAT_PERSONAL,
                    if (reply == null) listOf(input) else listOf(
                        input,
                        historyEventWire(ReplyId, 2, payload = """{"content":${JsonPrimitive(reply)}}"""),
                        historyEventWire("51773000-0000-4000-8000-000000000003", 3, type = "run.completed", payload = "null"),
                    ),
                )
                ActivityScenario.launch(MainActivity::class.java).use { activity ->
                    waitUntil("screenshot screen configuration") {
                        device.displayWidth == width && device.displayHeight == height &&
                            app.resources.configuration.densityDpi == 160
                    }
                    device.awaitChatList(app)
                    item(By.text("Personal chat")).click()
                    try {
                        accept(activity, realtime)
                    } catch (error: Throwable) {
                        runCatching { ScreenshotCapture.capture("diagnostic-${reply.hashCode()}.png") }
                            .exceptionOrNull()?.let(error::addSuppressed)
                        throw error
                    }
                }
            } finally {
                auth.state.value = priorAuthentication
                app.chatService = priorService
                app.realtimeService = priorRealtime
                app.restoreApiPreferences(priorPreferences)
                instrumentation.runOnMainSync { AppCompatDelegate.setApplicationLocales(priorLocales) }
                device.executeShellCommand("wm size ${priorSize ?: "reset"}")
                device.executeShellCommand("wm density ${priorDensity ?: "reset"}")
                device.executeShellCommand(
                    if (priorFontScale == "null") "settings delete system font_scale"
                    else "settings put system font_scale $priorFontScale",
                )
                cache.restore()
            }
        }
    }

    private fun overrideValue(setting: String): String? =
        device.executeShellCommand("wm $setting")
            .lineSequence().firstOrNull { it.startsWith("Override ") }
            ?.substringAfter(": ")?.trim()

    private companion object {
        const val ReplyId = "51773000-0000-4000-8000-000000000002"
    }
}

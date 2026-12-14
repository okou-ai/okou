package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.MainActivity
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ConversationActionBlock
import ai.okou.android.chat.ConversationActionContext
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.ElicitationActionCard
import ai.okou.android.chat.ElicitationActionModel
import ai.okou.android.chat.InputObservation
import ai.okou.android.chat.LocalElicitationActions
import ai.okou.android.chat.classifyConversationActionUrl
import android.content.res.Configuration
import android.os.LocaleList
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.io.IOException
import java.util.UUID
import java.util.regex.Pattern
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

private val examples = mapOf(
    "drive" to """{"v":1,"source":"Google Drive","message":"将「项目草稿.pdf」移至回收站。","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","title":"允许移动这个文件吗？","enum":["ALLOW_ONCE","DENY_ONCE"],"enumNames":["仅允许一次","拒绝"]}},"required":["approval_choice"]}}""",
    "gmail" to """{"v":1,"source":"Gmail","message":"收件人：lin@example.com\n主题：周五的项目周报","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","title":"允许发送这封邮件吗？","enum":["ALLOW_ONCE","ALLOW_AUDIENCE_ALWAYS","ALLOW_TOOL_ALWAYS","DENY_ONCE"],"enumNames":["仅允许一次","始终允许向此收件人发送","始终允许此工具","拒绝"]}},"required":["approval_choice"]}}""",
    "resource" to """{"v":1,"source":"Google Drive","message":"文件：2026 年度预算.xlsx","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","title":"允许查看这个文件吗？","enum":["ALLOW_ONCE","ALLOW_RESOURCE_ALWAYS","ALLOW_TOOL_ALWAYS","DENY_ONCE"],"enumNames":["仅允许一次","始终允许访问此文件","始终允许此工具","拒绝"]}},"required":["approval_choice"]}}""",
    "owner" to """{"v":1,"source":"Google Drive","message":"所有者：mei@example.com","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","title":"允许读取此人共享的文件吗？","enum":["ALLOW_ONCE","ALLOW_OWNER_ALWAYS","ALLOW_TOOL_ALWAYS","DENY_ONCE"],"enumNames":["仅允许一次","始终允许访问此所有者的数据","始终允许此工具","拒绝"]}},"required":["approval_choice"]}}""",
    "all" to """{"v":1,"source":"MCP Demo","message":"此示例将六种值放在同一张表单中。","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","title":"请选择授权范围","enum":["ALLOW_ONCE","ALLOW_RESOURCE_ALWAYS","ALLOW_AUDIENCE_ALWAYS","ALLOW_OWNER_ALWAYS","ALLOW_TOOL_ALWAYS","DENY_ONCE"],"enumNames":["仅允许一次","始终允许访问此文件","始终允许向此收件人发送","始终允许访问此所有者的数据","始终允许此工具","拒绝"]}},"required":["approval_choice"]}}""",
    "calendar" to """{"v":1,"source":"Google Calendar","message":"**Architecture Review**  \nTue, Oct 20 · 10:00 - 10:30 AM PDT · 🟢 No calendar conflicts  \nYou, dana@example.com, sam@example.com  \n**Conferencing:** Google Meet","requestedSchema":{"type":"object","required":["approval_choice"],"properties":{"approval_choice":{"type":"string","title":"Allow Cymbal Agent to use create_event for these recipients?","enum":["ALLOW_ONCE","ALLOW_AUDIENCE_ALWAYS","ALLOW_TOOL_ALWAYS","DENY_ONCE"],"enumNames":["Allow once","Always allow for these recipients","Always allow this tool","Don't allow"]}}}}""",
    "mixed" to """{"v":1,"source":"Project Hub","title":"创建项目","message":"填写新项目的信息。","requestedSchema":{"type":"object","required":["name","scope"],"properties":{"name":{"type":"string","title":"项目名称"},"scope":{"type":"string","title":"可见范围","oneOf":[{"const":"private","title":"仅自己"},{"const":"team","title":"团队成员"}],"default":"private"},"notify":{"type":"boolean","title":"通知团队成员","default":true}}}}""",
    "confirm" to """{"v":1,"source":"Project Hub","title":"归档项目","message":"将「秋季发布」移至归档。你可以稍后恢复。","requestedSchema":{"type":"object","properties":{}}}""",
    "default" to """{"v":1,"source":"Reports","title":"导出报告","message":"请选择下载文件的格式。","requestedSchema":{"type":"object","required":["format"],"properties":{"format":{"type":"string","title":"文件格式","oneOf":[{"const":"pdf","title":"PDF 文档"},{"const":"xlsx","title":"Excel 工作簿"},{"const":"csv","title":"CSV 文件"}],"default":"pdf"}}}}""",
    "wide" to """{"v":1,"source":"Google Workspace","message":"收件人：product-development-updates@example.com\n主题：项目验收清单","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","title":"允许向此收件人发送吗？","enum":["ALLOW_ONCE","ALLOW_AUDIENCE_ALWAYS","ALLOW_TOOL_ALWAYS","DENY_ONCE"],"enumNames":["仅允许一次","始终允许向此收件人发送","始终允许此工具","拒绝"]}},"required":["approval_choice"]}}""",
)

private class Composer(val mode: String) : ChatComposerService by TestChatComposerService() {
    val gate = CompletableDeferred<Unit>()
    @Volatile var response = ""
    override suspend fun observeInput(threadId: String, eventId: String): InputObservation {
        when (mode) {
            "loading" -> gate.await()
            "loadError" -> throw ApiFailure.Http(422, null, null, null)
        }
        return InputObservation(threadId, eventId, null)
    }
    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
        check(response.isEmpty())
        response = request.prompt.orEmpty()
        when (mode) {
            "sending" -> gate.await()
            "writeError" -> throw ApiFailure.Http(400, null, null, null)
            "unconfirmed" -> throw ApiFailure.Network(IOException("Lost response"))
        }
        return AcceptedInput(checkNotNull(request.threadId))
    }
}

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val owner = ViewModelStore()
    private val failures = mutableListOf<Throwable>()
    private val evidence = mutableListOf<String>()
    @Volatile private var bounds = ""
    private lateinit var screen: ActivityScenario<MainActivity>

    private fun text(label: String) =
        navigation.await(By.text(Pattern.compile(label)))

    private fun tap(label: String) {
        val box = text(label).visibleBounds
        check(device.click(box.centerX(), box.centerY()))
        device.waitForIdle()
    }

    private fun shot(name: String, label: String) {
        text(label)
        save(name)
    }

    private fun save(name: String) {
        instrumentation.waitForIdleSync()
        device.waitForIdle()
        evidence += "$name $bounds"
        ScreenshotCapture.capture("$name.png")
    }

    private fun show(
        id: String, fixture: String, mode: String = "pending", dark: Boolean = false,
        zoom: Boolean = false, run: Composer.() -> Unit,
    ) {
        val composer = Composer(mode)
        try {
            val encoded = examples.getValue(fixture).encodeUtf8().base64Url().trimEnd('=')
            val url = "/elicitation/${UUID.randomUUID()}?payload=$encoded&threadId=$CHAT_PERSONAL"
            val request = (classifyConversationActionUrl(
                url, ConversationActionContext(CHAT_PERSONAL)
            ) as ConversationActionBlock.Elicitation).request
            screen.onActivity { activity ->
                val switches = WorkspaceFeatureSwitches({
                    if (mode == "off") emptySet() else setOf("mcpFormElicitation")
                })
                owner.put("switches-$id", switches)
                val model = ElicitationActionModel(
                    composer, switches, MutableStateFlow(ConversationUiState()), {}, { throw it }
                )
                owner.put("model-$id", model)
                val config = Configuration(activity.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(if (fixture == "calendar") "en-US" else "zh-Hans"))
                    fontScale = if (zoom) 2f else 1f
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                        (if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
                }
                val resources = activity.createConfigurationContext(config).resources
                activity.setContent {
                    key(request.requestId) {
                        CompositionLocalProvider(
                            LocalConfiguration provides config,
                            LocalResources provides resources,
                            LocalDensity provides Density(LocalDensity.current.density, config.fontScale),
                            LocalElicitationActions provides model,
                        ) {
                            OkouTheme(dark = dark) {
                                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                                    Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.TopCenter) {
                                        Column(
                                            Modifier.widthIn(max = if (zoom) 320.dp else 412.dp)
                                                .fillMaxWidth().verticalScroll(rememberScrollState())
                                                .padding(horizontal = 16.dp, vertical = 24.dp)
                                        ) {
                                            ElicitationActionCard(request, id, Modifier.onGloballyPositioned {
                                                bounds = it.boundsInWindow().toString()
                                            })
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            instrumentation.waitForIdleSync()
            device.waitForIdle()
            run.invoke(composer)
        } catch (error: Throwable) {
            failures.add(AssertionError("Failed $id", error))
            runCatching { ScreenshotCapture.capture("diagnostic-$id.png") }
            runCatching {
                TestStorage().openOutputFile("diagnostic-$id.xml").use { device.dumpWindowHierarchy(it) }
            }
        } finally {
            composer.gate.complete(Unit)
        }
    }

    @Test fun capture() {
        screen = ActivityScenario.launch(MainActivity::class.java)
        try {
            show("drive", "drive", "sending") {
                shot("drive", "仅允许一次")
                tap("仅允许一次")
                check(response.isEmpty())
                shot("once", "提交")
                tap("提交")
                shot("sending", "正在提交.*")
                check(response.contains("ALLOW_ONCE"))
                gate.complete(Unit)
                shot("submitted", "已提交回复")
            }
            show("gmail", "gmail") {
                shot("gmail", "始终允许向此收件人发送")
                tap("始终允许向此收件人发送")
                shot("audience", "提交")
                tap("拒绝")
                check(response.isEmpty())
                shot("denied", "提交")
                tap("提交")
                shot("denied-sent", "已提交回复")
                check(response.contains("DENY_ONCE"))
            }
            show("file", "resource") {
                tap("始终允许访问此文件")
                shot("file", "提交")
                tap("拒绝回答")
                shot("declined", "已提交回复")
                check(response.contains("\"decline\"") && !response.contains("\"content\""))
            }
            show("owner", "owner", dark = true) {
                tap("始终允许访问此所有者的数据")
                shot("owner", "提交")
                tap("取消请求")
                shot("canceled", "已提交回复")
                check(response.contains("\"cancel\"") && !response.contains("\"content\""))
            }
            show("tool", "gmail", dark = true) {
                tap("始终允许此工具")
                shot("tool", "提交")
            }
            show("calendar", "calendar") { shot("calendar", "Allow once") }
            show("default", "default") { shot("default", "PDF 文档") }
            show("confirm", "confirm") { shot("confirm", "提交") }
            show("writeError", "drive", "writeError") {
                tap("仅允许一次")
                tap("提交")
                shot("writeError", "无法提交.*")
            }
            show("unconfirmed", "drive", "unconfirmed") {
                tap("仅允许一次")
                tap("提交")
                shot("unconfirmed", "检查状态")
            }
            show("unavailable", "drive", "off") { shot("unavailable", "操作不可用") }
            show("loadError", "drive", "loadError") { shot("loadError", "无法检查.*") }
            show("loading", "drive", "loading") {
                navigation.await(By.descContains("正在检查"))
                save("loading")
            }
            show("large", "wide", zoom = true) {
                shot("large", "仅允许一次")
                navigation.scrollToEnd(By.scrollable(true))
                shot("large-end", "取消请求")
            }
            show("mixed", "mixed") {
                shot("mixed", "回答")
                tap("回答")
                shot("sheet", "提交|Submit")
                tap("提交|Submit")
                shot("invalid", "此项为必填.*|This field is required.*")
                tap("取消|Cancel")
                text("回答")
                check(response.isEmpty())
            }
            show("all", "all") {
                shot("all", "回答")
                tap("回答")
                shot("select", "请选择一项|Select an option")
                tap("请选择一项|Select an option")
                shot("menu", "始终允许访问此文件")
            }
        } finally {
            TestStorage().openOutputFile("card-bounds.txt").bufferedWriter().use { out ->
                evidence.forEach { out.appendLine(it) }
            }
            screen.close()
            instrumentation.runOnMainSync { owner.clear() }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

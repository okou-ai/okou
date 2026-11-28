package ai.okou.android.screenshots

import ai.okou.android.CHAT_DATE
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.awaitChatList
import ai.okou.android.chatEventWire
import ai.okou.android.chatListRegion
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.time.Instant
import java.util.UUID
import java.util.regex.Pattern
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test
    fun sharedReplySummaryOnNativeConversation() {
        val auth = app.authentication as TestAuthentication
        val originalAuth = auth.state.value
        val originalService = app.chatService
        val originalPreferences = app.initialPreferences
        val apiPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val originalMode = mode.nightMode
        val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
        val originalLocales = locales.applicationLocales
        val terminalCases =
            listOf(
                    "success" to "run.completed",
                    "failure" to "run.failed",
                    "stopped" to "run.cancelled",
                )
                .flatMap { (name, phase) ->
                    listOf(
                        Example("$name-static", phase = phase, label = "已完成"),
                        Example(
                            "$name-metrics",
                            phase = phase,
                            hasInput = true,
                            earlierReply = true,
                            label = "共工作 46 秒 · 1 个步骤",
                        ),
                    )
                }
        val lightCases =
            listOf(
                Example("no-body", hasInput = true, hasBody = false, label = "正在处理"),
                Example("working", label = "正在工作"),
                Example("elapsed", hasInput = true, label = "已工作 "),
                Example("duration", phase = "run.completed", hasInput = true, label = "共工作 46 秒"),
                Example("steps", phase = "run.completed", earlierReply = true, label = "1 个步骤"),
                Example("continued", continued = true, label = "已完成"),
            ) + terminalCases
        val failures = mutableListOf<Throwable>()
        val fixture = ChatListApiFixture()
        var activity: ActivityScenario<MainActivity>? = null
        var step = "configure fixture"
        try {
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            app.chatService = fixture.service
            app.initialPreferences = testPreferences().copy(locale = UserPreferencesLocale.ZH_HANS)
            fixture.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
            for ((appearance, night, cases) in
                listOf(
                    Triple("light", UiModeManager.MODE_NIGHT_NO, lightCases),
                    Triple("dark", UiModeManager.MODE_NIGHT_YES, terminalCases),
                )) {
                step = "open $appearance chat list"
                mode.nightMode = night
                auth.state.value = testAuthenticationState(user = "summary-$appearance-${UUID.randomUUID()}")
                for (case in cases) fixture.setHistoryEvents(case.threadId, case.history())
                fixture.historyThreadIds = cases.mapTo(mutableSetOf()) { it.threadId }
                fixture.events = { request ->
                    val events =
                        if (request.requestUrl?.queryParameter("sinceSeqId") != null) ""
                        else
                            cases.mapIndexed { index, case ->
                                    chatEventWire(
                                        id = uid("list-${case.name}"),
                                        seq = index + 1L,
                                        thread = case.threadId,
                                        title = case.name,
                                    )
                                }
                                .joinToString(",")
                    jsonResponse("""{"events":[$events],"hasMore":false}""")
                }
                activity = ActivityScenario.launch(MainActivity::class.java)
                awaitConfig(appearance == "dark")
                device.awaitChatList(app)
                for (case in cases) {
                    step = "$appearance / ${case.name}"
                    openChat(case.name)
                    captureConversation(case, appearance)
                    step = "$appearance / ${case.name} / return to chat list"
                    await(By.pkg(app.packageName).desc(app.getString(R.string.back))).click()
                    device.awaitChatList(app)
                }
                activity.close()
                activity = null
            }
        } catch (failure: Throwable) {
            val error = AssertionError("Native reply summary failed at $step", failure)
            failures += error
            try {
                takeScreenshot().writeToTestStorage("reply-summary-failure")
                TestStorage().openOutputFile("reply-summary-failure.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            for (restore in
                listOf<() -> Unit>(
                    { activity?.close() },
                    { fixture.close() },
                    { app.chatService = originalService },
                    { auth.state.value = originalAuth },
                    { app.initialPreferences = originalPreferences },
                    { app.restoreApiPreferences(apiPreferences) },
                    { cache.restore() },
                    { locales.applicationLocales = originalLocales },
                    { mode.nightMode = originalMode },
                    { automation.dropShellPermissionIdentity() },
                )) {
                try {
                    restore()
                } catch (failure: Throwable) {
                    failures += failure
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun captureConversation(case: Example, appearance: String) {
        if (case.hasBody) await(text(case.body))
        val label =
            if (case.name == "elapsed") By.pkg(app.packageName).textStartsWith(case.label)
            else text(case.label)
        val summary = await(label)
        if (case.hasBody) {
            check(isAction(summary) == case.earlierReply) {
                "Unexpected disclosure action for ${case.name}"
            }
        } else {
            check(!device.hasObject(text("正在工作")))
            check(!device.hasObject(text("已完成")))
        }
        if (case.phase == "run.failed") await(text(app.getString(R.string.run_failure_unknown_title)))
        if (case.phase == "run.cancelled") await(text(app.getString(R.string.history_cancelled)))
        if (case.earlierReply) check(!device.hasObject(text(EARLIER)))
        ScreenshotCapture.capture("${case.name}-$appearance.png")
        if (case.name == "success-metrics" && appearance == "light") {
            summary.click()
            await(text(EARLIER))
            await(text(case.body))
            ScreenshotCapture.capture("expanded-light.png")
            await(label).click()
            check(device.wait(Until.gone(text(EARLIER)), WAIT) == true)
        }
    }

    private fun awaitConfig(dark: Boolean) {
        val nightMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        check(
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(unused: UiDevice): Boolean {
                        val config = app.resources.configuration
                        return config.uiMode and Configuration.UI_MODE_NIGHT_MASK == nightMode &&
                            config.locales[0].toLanguageTag() == "zh-Hans"
                    }
                },
                WAIT,
            ) == true,
        ) { "Expected zh-Hans and system night mode $nightMode" }
    }

    private fun openChat(title: String) {
        val target = text(title)
        if (!device.hasObject(target)) {
            val found =
                object : Condition<UiObject2, Boolean> {
                    override fun apply(unused: UiObject2) = device.hasObject(target)
                }
            if (!device.awaitChatList(app).scrollUntil(Direction.UP, found)) {
                device.awaitChatList(app).scrollUntil(Direction.DOWN, found)
            }
        }
        await(target).click()
        check(device.wait(Until.gone(chatListRegion(app)), WAIT) == true)
    }

    private fun text(value: String): BySelector =
        By.pkg(app.packageName).text(Pattern.compile(Pattern.quote(value) + "\\n*"))

    private fun await(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), WAIT)) { "Missing $selector" }

    private fun isAction(node: UiObject2): Boolean =
        node.isClickable || node.parent?.isClickable == true

    private data class Example(
        val name: String,
        val phase: String? = null,
        val hasInput: Boolean = false,
        val hasBody: Boolean = true,
        val earlierReply: Boolean = false,
        val continued: Boolean = false,
        val label: String,
    ) {
        val threadId = uid("thread-$name")
        val body = "发布清单已核对。"

        fun history(): List<String> {
            val run = uid("run-$name")
            val prompt =
                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"请核对发布清单。"}]}}"""
            return buildList {
                if (hasInput) {
                    add(
                        event(
                            1,
                            run,
                            "input.prompt",
                            prompt,
                            if (name == "elapsed") Instant.now().minusSeconds(46).toString() else CHAT_DATE,
                        ),
                    )
                }
                if (earlierReply) add(event(2, run, "output.message", content(EARLIER)))
                val historicalCompletionBody = name == "success-static"
                if (hasBody && !historicalCompletionBody) {
                    add(event(3, run, "output.message", content(body)))
                }
                if (phase != null) {
                    val payload = if (historicalCompletionBody) content(body) else "null"
                    add(event(4, run, phase, payload, "2026-11-13T00:00:46.000Z"))
                }
                if (continued) {
                    add(event(5, uid("next-$name"), "input.prompt", prompt))
                }
            }
        }

        private fun event(
            seq: Long,
            run: String,
            type: String,
            payload: String,
            date: String = CHAT_DATE,
        ) = historyEventWire(uid("$name-$seq"), seq, threadId, type, payload, run = run, createdAt = date)

        private fun content(text: String) = """{"content":${JsonPrimitive(text)}}"""
    }

    private companion object {
        const val WAIT = 10_000L
        const val EARLIER = "已读取发布说明。"
        fun uid(value: String) = UUID.nameUUIDFromBytes(value.encodeToByteArray()).toString()
    }
}

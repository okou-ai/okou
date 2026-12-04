package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatListModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun modelChangeNotices() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val device = UiDevice.getInstance(instrumentation)
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldService = app.chatService
        val oldPreferences = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        DefaultModelApiFixture(fixture, gptLabel = "Gemini 4 Carbon")
        val previousCommand = fixture.commandResponse
        val release = CountDownLatch(1)
        val requested = AtomicBoolean()
        fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath?.endsWith("/model-selection") == true) {
                requested.set(true)
                check(release.await(15, TimeUnit.SECONDS))
                jsonResponse("""{"code":"BAD_REQUEST","message":"Unavailable"}""")
                    .setResponseCode(400)
            } else previousCommand(request)
        }
        fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") != null)
                jsonResponse("""{"events":[],"hasMore":false}""")
            else
                jsonResponse(
                    """{"events":[${chatEventWire(title = "Plan the product launch").replace("\"selectedModel\":null", "\"selectedModel\":\"gpt-test\"")}],"hasMore":false}""",
                )
        }
        fun event(seq: Long, run: String, type: String, payload: String = "null") =
            historyEventWire(
                "aaaaaaaa-aaaa-4aaa-8aaa-${seq.toString().padStart(12, '0')}",
                seq,
                type = type,
                payload = payload,
                run =
                    if (run == "first") "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb1"
                    else "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb2",
                createdAt =
                    java.time.Instant.now().minusSeconds(if (run == "first") 90 else 30).toString(),
            )
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                event(
                    1,
                    "first",
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Help me plan the launch."},{"type":"model","selectedModel":"auto"}]}}""",
                ),
                event(
                    2,
                    "first",
                    "output.message",
                    """{"content":"Start with the audience, launch date and the result you want."}""",
                ),
                event(3, "first", "run.completed"),
                event(
                    4,
                    "second",
                    "input.automation",
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Draft a short launch checklist."},{"type":"model","selectedModel":"gpt-test"},{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"Launch checklist"}]}}""",
                ),
                event(
                    5,
                    "second",
                    "output.message",
                    """{"content":"I’ll organize the audience, message and launch channels into a checklist."}""",
                ),
            ),
        )
        app.chatService = fixture.service
        val originalSize =
            device.executeShellCommand("wm size").substringAfter("Override size: ", "").trim()
        val originalScale = device.executeShellCommand("settings get system font_scale").trim()
        val restoreScale =
            if (originalScale.toFloatOrNull() == null) "settings delete system font_scale"
            else "settings put system font_scale $originalScale"
        val originalHeight = device.displayHeight
        val density = app.resources.displayMetrics.density
        var scenario: ActivityScenario<MainActivity>? = null
        var chats: ChatListModel? = null
        var job: Job? = null
        val failures = mutableListOf<Throwable>()
        fun await(description: String, condition: () -> Boolean) {
            check(device.wait(Condition<UiDevice, Boolean> { condition() }, 10_000)) { description }
        }
        fun text(value: String) =
            checkNotNull(
                device.wait(Until.findObject(By.pkg(app.packageName).text(value)), 10_000),
            ) {
                value
            }
        fun closeActivity() {
            scenario?.close()
            scenario = null
            runBlocking { withTimeout(10_000) { job?.join() } }
        }
        fun launch(theme: UserPreferencesTheme) {
            app.initialPreferences = testPreferences().copy(theme = theme)
            auth.state.value = testAuthenticationState(user = "model-notice-${UUID.randomUUID()}")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            text("Plan the product launch").click()
            text("Model changed to Gemini 4 Carbon")
            scenario?.onActivity { activity ->
                val state = ViewModelProvider(activity)[SessionModel::class.java].uiState.value
                chats = state.ready?.chats ?: (state.opening as? OpeningWorkspace.Authorized)?.chats
                job = chats?.viewModelScope?.coroutineContext?.get(Job)
            }
            checkNotNull(chats)
        }
        try {
            launch(UserPreferencesTheme.LIGHT)
            ScreenshotCapture.capture("confirmed-light.png")
            instrumentation.runOnMainSync {
                checkNotNull(chats)
                    .saveConversationModel(CHAT_PERSONAL, null, null, false, selectingModel = true)
            }
            text("Next run will use Auto")
            await("Model save reached fixture") { requested.get() }
            ScreenshotCapture.capture("active-preview.png")
            release.countDown()
            text(app.getString(R.string.chat_model_save_failed))
            check(
                device.wait(
                    Until.gone(By.pkg(app.packageName).text("Next run will use Auto")),
                    10_000,
                ),
            )
            ScreenshotCapture.capture("save-rollback.png")
            closeActivity()
            launch(UserPreferencesTheme.DARK)
            ScreenshotCapture.capture("confirmed-dark.png")
            closeActivity()
            device.executeShellCommand("wm size ${(320 * density).roundToInt()}x$originalHeight")
            launch(UserPreferencesTheme.LIGHT)
            await("320dp width applied") {
                var width = 0
                scenario?.onActivity { width = it.resources.configuration.screenWidthDp }
                width == 320
            }
            text("Model changed to Gemini 4 Carbon")
            ScreenshotCapture.capture("narrow.png")
            device.executeShellCommand("settings put system font_scale 2.0")
            await("200% font scale applied") {
                var scale = 0f
                scenario?.onActivity { scale = it.resources.configuration.fontScale }
                scale == 2f
            }
            val notice = By.pkg(app.packageName).text("Model changed to Gemini 4 Carbon")
            val transcript =
                checkNotNull(
                    device.findObjects(By.pkg(app.packageName).scrollable(true)).maxByOrNull {
                        it.visibleBounds.height()
                    },
                )
            val visible =
                Condition<UiObject2, Boolean> { container ->
                    check(instrumentation.uiAutomation.clearCache())
                    val bounds = device.findObject(notice)?.visibleBounds
                    val viewport = container.visibleBounds
                    val inset = (8 * density).roundToInt()
                    bounds != null &&
                        bounds.height() > 0 &&
                        bounds.top >= viewport.top + inset &&
                        bounds.bottom <= viewport.bottom - inset
                }
            check(transcript.scrollUntil(Direction.UP, visible)) {
                "Model notice is not visible within the transcript at 200% fonts"
            }
            text("Model changed to Gemini 4 Carbon")
            ScreenshotCapture.capture("large-font.png")
        } catch (error: Throwable) {
            failures += error
        } finally {
            release.countDown()
            for (cleanup in
                listOf<() -> Unit>(
                    { closeActivity() },
                    { device.executeShellCommand("wm size ${originalSize.ifBlank { "reset" }}") },
                    { device.executeShellCommand(restoreScale) },
                    { fixture.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    { app.initialPreferences = oldPreferences },
                    { app.chatService = oldService },
                    { auth.state.value = oldAuth },
                )) {
                try {
                    cleanup()
                } catch (error: Throwable) {
                    failures += error
                }
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

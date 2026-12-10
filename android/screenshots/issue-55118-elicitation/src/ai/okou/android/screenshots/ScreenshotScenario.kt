package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
import android.os.ParcelFileDescriptor
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okio.ByteString.Companion.encodeUtf8
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @get:Rule val testName = TestName()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test
    fun lightForm() = capture {
        shot("card-pending.png", "Answer")
        tap("Answer")
        shot("form-light.png", "Display name (required)")
        tap("Submit")
        shot("validation.png", "This field is required")
    }

    @Test
    fun darkForm() =
        capture(dark = true) {
            tap("Answer")
            shot("form-dark.png", "Display name (required)")
        }

    @Test
    fun narrowLargeText() =
        capture(width = 960, height = 2160, density = 480, fontScale = 2f) {
            tap("Answer")
            shot("form-narrow.png", "Display name (required)")
            verifyScrollableForm("narrow-footer.png")
        }

    @Test
    fun compactHeight() =
        capture(width = 960, height = 1380, density = 480) {
            tap("Answer")
            shot("form-compact.png", "Display name (required)")
            verifyScrollableForm("compact-footer.png")
        }

    @Test
    fun explicitDecline() = capture { fixture ->
        tap("Decline")
        shot("response-submitted.png", "Response submitted")
        val answer = fixture.inputs.getValue(RequestId)
        check(answer.getValue("prompt").jsonPrimitive.content.contains(""""action":"decline"}"""))
    }

    @Test
    fun inlineConfirmation() =
        capture(fields = "") { fixture ->
            shot("inline-confirmation.png", "Submit")
            tap("Submit")
            awaitText("Response submitted")
            val answer = fixture.inputs.getValue(RequestId)
            check(
                answer
                    .getValue("prompt")
                    .jsonPrimitive
                    .content
                    .contains(""""action":"accept","content":{}"""),
            )
        }

    private fun verifyScrollableForm(image: String) {
        val body = By.pkg(app.packageName).scrollable(true)
        navigation.scrollToEnd(body)
        val minimumTouchHeight = (48 * app.resources.displayMetrics.density).toInt()
        navigation.await(By.pkg(app.packageName).text("Include a CSV copy")) { label ->
            var row = label
            while (!row.isCheckable) row = row.parent ?: return@await false
            row.isEnabled && row.visibleBounds.height() >= minimumTouchHeight
        }
        awaitText("Submit")
        awaitText("Cancel")
        shot(image, "Include a CSV copy")
    }

    private fun tap(label: String) {
        val button =
            navigation.reveal(
                By.pkg(app.packageName).scrollable(true),
                By.pkg(app.packageName).text(label),
            )
        var clickable = button
        while (!clickable.isClickable) clickable = checkNotNull(clickable.parent)
        check(clickable.isEnabled && !clickable.visibleBounds.isEmpty)
        clickable.click()
    }

    private fun awaitText(text: String) =
        navigation.await(By.pkg(app.packageName).textContains(text))

    private fun shot(name: String, text: String) {
        awaitText(text)
        instrumentation.waitForIdleSync()
        ScreenshotCapture.capture(name)
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(command),
            )
            .bufferedReader()
            .use { it.readText().trim() }

    private fun capture(
        dark: Boolean = false,
        width: Int? = null,
        height: Int? = null,
        density: Int? = null,
        fontScale: Float = 1f,
        fields: String = FormFields,
        body: (ComposerApiFixture) -> Unit,
    ) {
        val previousSize =
            Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))?.groupValues?.get(1)
        val previousDensity =
            Regex("Override density: (\\d+)").find(shell("wm density"))?.groupValues?.get(1)
        val previousFont = shell("settings get system font_scale")
        val authentication = app.authentication as TestAuthentication
        val previousAuth = authentication.state.value
        val previousChats = app.chatService
        val previousComposer = app.composerService
        val previousRealtime = app.realtimeService
        val previousInitial = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ComposerApiFixture(simulateHistory = false)
        val realtime = TestRealtimeService()
        var scenario: ActivityScenario<MainActivity>? = null
        val failures = mutableListOf<Throwable>()
        try {
            if (width != null && height != null) shell("wm size ${width}x$height")
            if (density != null) shell("wm density $density")
            shell("settings put system font_scale $fontScale")
            val previousResponse = fixture.chats.commandResponse
            fixture.chats.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/feature-switches/enabled") {
                    jsonResponse("""{"enabled":["mcpFormElicitation"]}""")
                } else previousResponse(request)
            }
            val required = if (fields.isEmpty()) "" else "\"name\",\"access\""
            val payload =
                """{"v":1,"title":"Review export request","source":"Example reporting tool","message":"Choose how to prepare this month's report.","requestedSchema":{"type":"object","properties":{$fields},"required":[$required]}}"""
            val encoded = payload.encodeUtf8().base64Url().trimEnd('=')
            val link = "/elicitation/$RequestId?payload=$encoded&threadId=$CHAT_PERSONAL"
            fixture.chats.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        "elicitation-request",
                        23,
                        CHAT_PERSONAL,
                        payload = """{"content":${JsonPrimitive(link)}}""",
                    ),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        37,
                        CHAT_PERSONAL,
                        "run.completed",
                        "null",
                    ),
                ),
            )
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.realtimeService = realtime
            app.initialPreferences =
                testPreferences()
                    .copy(
                        theme = if (dark) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                    )
            authentication.state.value =
                testAuthenticationState(user = "elicitation-screenshot-${UUID.randomUUID()}")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            navigation.await(By.pkg(app.packageName).text("Personal chat")).click()
            awaitText(if (fields.isEmpty()) "Submit" else "Answer")
            body(fixture)
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("${testName.methodName}-failure.png")
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
            try {
                TestStorage().openOutputFile("${testName.methodName}-hierarchy.xml").use {
                    device.dumpWindowHierarchy(it)
                }
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    {
                        val jobs = mutableSetOf<Job>()
                        try {
                            scenario?.onActivity { activity ->
                                val session = ViewModelProvider(activity)[SessionModel::class.java]
                                val ready = session.uiState.value.ready
                                for (model in
                                    listOfNotNull(
                                        session,
                                        ready?.chats,
                                        ready?.composer,
                                        ready?.elicitationActions,
                                    )) {
                                    model.viewModelScope.coroutineContext[Job]?.let(jobs::add)
                                }
                            }
                        } finally {
                            scenario?.close()
                            runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } }
                        }
                    },
                    { fixture.close() },
                    {
                        app.chatService = previousChats
                        app.composerService = previousComposer
                        app.realtimeService = previousRealtime
                        app.initialPreferences = previousInitial
                    },
                    {
                        authentication.state.value = previousAuth
                        app.restoreApiPreferences(preferences)
                    },
                    { cache.restore() },
                    { shell("wm size ${previousSize ?: "reset"}") },
                    { shell("wm density ${previousDensity ?: "reset"}") },
                    {
                        if (previousFont == "null") shell("settings delete system font_scale")
                        else shell("settings put system font_scale $previousFont")
                    },
                )) try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

private const val RequestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val FormFields =
    """
    "name":{"type":"string","title":"Display name","description":"Use the name that should appear on the report."},
    "access":{"type":"string","title":"Sharing","oneOf":[{"const":"private","title":"Keep private"},{"const":"team","title":"Share with the team"}]},
    "sections":{"type":"array","title":"Sections","items":{"type":"string","enum":["Overview","Trends","Next steps"]}},
    "months":{"type":"integer","title":"Months","minimum":1,"maximum":12,"default":3},
    "deadline":{"type":"string","title":"Deadline","format":"date-time"},
    "csv":{"type":"boolean","title":"Include a CSV copy"}
    """

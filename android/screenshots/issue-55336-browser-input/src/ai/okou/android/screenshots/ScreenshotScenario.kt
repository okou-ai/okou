package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import ai.okou.android.api.generated.BrowserUserActionResponseState as ActionState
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
    fun lightForm() = capture { _, _ ->
        shot("pending.png", "Enter input")
        openEditor()
        shot("form-light.png", "Display name (required)")
    }

    @Test
    fun darkForm() =
        capture(dark = true) { _, _ ->
            openEditor()
            shot("form-dark.png", "Display name (required)")
        }

    @Test
    fun narrowLargeText() =
        capture(width = 960, height = 2160, density = 480, fontScale = 2f) { _, _ ->
            openEditor()
            shot("form-narrow.png", "Display name (required)")
            verifyScrollableForm()
        }

    @Test
    fun compactHeight() =
        capture(width = 960, height = 1380, density = 480) { _, _ ->
            openEditor()
            shot("form-compact.png", "Display name (required)")
            verifyScrollableForm()
        }

    @Test
    fun canonicalStatusCards() = capture { fixture, realtime ->
        for ((state, message, image) in
            listOf(
                Triple(ActionState.APPLYING, "Applying input…", "applying.png"),
                Triple(ActionState.SUCCEEDED, "Input applied", "applied.png"),
                Triple(ActionState.CANCELLED, "Request canceled", "cancelled.png"),
                Triple(ActionState.STALE, "The website changed.", "stale.png"),
                Triple(ActionState.UNCERTAIN, "The input may have been applied.", "uncertain.png"),
            )) {
            fixture.response = fixture.response.copy(state = state)
            realtime.invalidate(ChatChanges(browserUserActionThreads = setOf(CHAT_PERSONAL)))
            shot(image, message)
        }
        fixture.readFailure =
            jsonResponse("""{"error":{"code":"EXPIRED","message":"Expired"}}""")
                .setResponseCode(410)
        realtime.invalidate(ChatChanges(browserUserActionThreads = setOf(CHAT_PERSONAL)))
        shot("expired.png", "This browser input request expired.")
        fixture.readFailure =
            jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Missing"}}""")
                .setResponseCode(404)
        realtime.invalidate(ChatChanges(browserUserActionThreads = setOf(CHAT_PERSONAL)))
        shot("unavailable.png", "Action unavailable")
    }

    private fun verifyScrollableForm() {
        navigation.reveal(
            By.pkg(app.packageName).scrollable(true),
            By.pkg(app.packageName).text("Send a monthly newsletter"),
        )
        awaitText("Apply input")
        awaitText("Cancel")
    }

    private fun openEditor() {
        var button =
            navigation.reveal(
                By.pkg(app.packageName).scrollable(true),
                By.pkg(app.packageName).text("Enter input"),
            )
        while (!button.isClickable) button = checkNotNull(button.parent)
        check(button.isEnabled && !button.visibleBounds.isEmpty)
        button.click()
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
        body: (BrowserUserActionFixture, TestRealtimeService) -> Unit,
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
        val fixture = BrowserUserActionFixture(simulateHistory = false)
        val realtime = TestRealtimeService()
        var scenario: ActivityScenario<MainActivity>? = null
        val failures = mutableListOf<Throwable>()
        try {
            if (width != null && height != null) shell("wm size ${width}x$height")
            if (density != null) shell("wm density $density")
            shell("settings put system font_scale $fontScale")
            fixture.response =
                browserInputResponse(
                    fields =
                        listOf(
                            browserInputField("name", label = "Display name"),
                            browserInputField(
                                "birthday",
                                FieldKind.DATE_TIME,
                                InputType.DATE,
                                required = false,
                                label = "Birthday",
                            ),
                            browserInputField(
                                "newsletter",
                                FieldKind.CHECKBOX,
                                InputType.CHECKBOX,
                                required = false,
                                label = "Send a monthly newsletter",
                            ) {
                                it.copy(checked = false)
                            },
                        ),
                )
            fixture.composer.chats.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        "browser-input",
                        23,
                        CHAT_PERSONAL,
                        payload = """{"content":${JsonPrimitive(browserInputLink)}}""",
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
            app.chatService = fixture.composer.service
            app.composerService = fixture.composer.service
            app.realtimeService = realtime
            app.initialPreferences =
                testPreferences()
                    .copy(
                        theme = if (dark) UserPreferencesTheme.DARK else UserPreferencesTheme.LIGHT,
                    )
            authentication.state.value =
                testAuthenticationState(user = "browser-input-screenshot-${UUID.randomUUID()}")
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            navigation.await(By.pkg(app.packageName).text("Personal chat")).click()
            awaitText("Enter input")
            body(fixture, realtime)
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
                                        ready?.browserUserActions,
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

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
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test
    fun lightReview() = capture { fixture, _ ->
        shot("banking-light.png", "Select accounts")
        tap("Select accounts")
        shot("banking-accounts.png", "Business checking")
        tap("7 days")
        shot("banking-duration.png", "24 hours")
        tap("24 hours")
        tap("Allow access")
        awaitText("Change")
        shot("banking-active.png", "Accounts with access: 1")
        tap("Revoke")
        shot("banking-revoke.png", "Revoke banking access?")
    }

    @Test
    fun darkRepair() =
        capture(dark = true, initial = bankingStatusFixture(granted = true, repair = true)) { _, _
            ->
            shot("banking-dark.png", "Manage")
            tap("Manage")
            shot("banking-repair.png", "Other Bank")
        }

    @Test
    fun narrowLargeText() =
        capture(width = 960, height = 2160, density = 480, fontScale = 2f) { _, _ ->
            tap("Select accounts")
            shot("banking-narrow.png", "Business checking")
            navigation.reveal(
                By.pkg(app.packageName).scrollable(true),
                By.pkg(app.packageName).text("Access duration"),
            )
            awaitText("Allow access")
        }

    @Test
    fun compactReview() =
        capture(width = 960, height = 1380, density = 480) { _, _ ->
            tap("Select accounts")
            shot("banking-compact.png", "Business checking")
            awaitText("Allow access")
        }

    @Test
    fun connectionAndUnavailableStates() =
        capture(initial = bankingStatusFixture(connected = false)) { fixture, reopen ->
            shot("banking-connect.png", "Connect bank")
            fixture.status = bankingStatusFixture(connected = false, pending = true)
            reopen()
            shot("banking-pending.png", "Waiting for bank connection…")
            fixture.readStatus = 400
            reopen()
            shot("banking-read-failed.png", "Couldn’t load banking access.")
            fixture.readStatus = 403
            reopen()
            shot("banking-unavailable.png", "Action unavailable")
        }

    private fun tap(text: String) {
        var target =
            navigation.reveal(
                By.pkg(app.packageName).scrollable(true),
                By.pkg(app.packageName).text(text),
            )
        while (!target.isClickable) target = checkNotNull(target.parent)
        check(target.isEnabled && !target.visibleBounds.isEmpty)
        target.click()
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
        initial: ai.okou.android.api.generated.BankingWorkspaceStatus = bankingStatusFixture(),
        body: (BankingApiFixture, () -> Unit) -> Unit,
    ) {
        val oldSize =
            Regex("Override size: (\\d+x\\d+)").find(shell("wm size"))?.groupValues?.get(1)
        val oldDensity =
            Regex("Override density: (\\d+)").find(shell("wm density"))?.groupValues?.get(1)
        val oldFont = shell("settings get system font_scale")
        val authentication = app.authentication as TestAuthentication
        val oldAuth = authentication.state.value
        val oldChats = app.chatService
        val oldComposer = app.composerService
        val oldRealtime = app.realtimeService
        val oldInitial = app.initialPreferences
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = BankingApiFixture(simulateHistory = false)
        val realtime = TestRealtimeService()
        var scenario: ActivityScenario<MainActivity>? = null
        val jobs = mutableSetOf<Job>()
        val failures = mutableListOf<Throwable>()
        fun closeActivity() {
            scenario?.onActivity { activity ->
                val session = ViewModelProvider(activity)[SessionModel::class.java]
                val ready = session.uiState.value.ready
                listOfNotNull(session, ready?.chats, ready?.composer, ready?.bankingActions)
                    .forEach { model -> model.viewModelScope.coroutineContext[Job]?.let(jobs::add) }
            }
            scenario?.close()
            scenario = null
            runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } }
        }
        fun open() {
            scenario = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            navigation.await(By.pkg(app.packageName).text("Personal chat")).click()
        }
        try {
            if (width != null && height != null) shell("wm size ${width}x$height")
            if (density != null) shell("wm density $density")
            shell("settings put system font_scale $fontScale")
            fixture.status = initial
            fixture.composer.chats.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        "banking-request",
                        23,
                        CHAT_PERSONAL,
                        payload = """{"content":${JsonPrimitive(bankingBlock.originalUrl)}}""",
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
                testAuthenticationState(user = "banking-screenshot-${UUID.randomUUID()}")
            open()
            body(fixture) {
                closeActivity()
                open()
            }
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("banking-failure.png")
            } catch (diagnostic: Throwable) {
                error.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { closeActivity() },
                    { fixture.close() },
                    {
                        app.chatService = oldChats
                        app.composerService = oldComposer
                        app.realtimeService = oldRealtime
                        app.initialPreferences = oldInitial
                    },
                    {
                        authentication.state.value = oldAuth
                        app.restoreApiPreferences(preferences)
                    },
                    { cache.restore() },
                    { shell("wm size ${oldSize ?: "reset"}") },
                    { shell("wm density ${oldDensity ?: "reset"}") },
                    {
                        if (oldFont == "null") shell("settings delete system font_scale")
                        else shell("settings put system font_scale $oldFont")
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

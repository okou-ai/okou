package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.generated.SaveBankingGrantRequest
import ai.okou.android.api.generated.SaveBankingGrantRequestDuration
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
import android.os.ParcelFileDescriptor
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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
    fun explicitSelection() = capture { fixture ->
        tap("Select accounts")
        shot("empty.png", "Business checking")
        tap("7 days")
        tap("24 hours")
        tap("Business checking")
        fixture.mutationStatus = 400
        tap("Allow access")
        shot("failed.png", "Couldn’t update access.")
        fixture.mutationStatus = 200
        tap("Allow access")
        awaitText("Change")
        shot("saved.png", "Accounts with access: 1")
        val post = fixture.requests.last { it.path == "/api/banking/workspace/grant" }
        val grant = Json.decodeFromString<SaveBankingGrantRequest>(post.body.clone().readUtf8())
        check(grant.accountIds == listOf(BANK_ACCOUNT))
        check(grant.duration == SaveBankingGrantRequestDuration.VALUE_24H)
        check(fixture.composer.inputs.isEmpty())
    }

    @Test
    fun reduceScope() {
        val initial = bankingStatusFixture(granted = true)
        val connection = checkNotNull(initial.connection)
        val checking = connection.accounts.single()
        val savings = checking.copy(id = BANK_REPAIR_ACCOUNT, name = "Savings")
        val both =
            initial.copy(
                connection = connection.copy(accounts = listOf(checking, savings)),
                grant =
                    checkNotNull(initial.grant).copy(accountIds = listOf(checking.id, savings.id)),
            )
        capture(initial = both) { fixture ->
            tap("Manage")
            tap("Change")
            shot("both.png", "Savings")
            tap("Savings")
            tap("Allow access")
            awaitText("Change")
            val post = fixture.requests.single { it.path == "/api/banking/workspace/grant" }
            val grant = Json.decodeFromString<SaveBankingGrantRequest>(post.body.clone().readUtf8())
            check(grant.accountIds == listOf(checking.id))
            check(fixture.composer.inputs.isEmpty())
            tap("Change")
            shot("reduced.png", "Savings")
        }
    }

    @Test
    fun revokeWhileEditing() {
        val initial = bankingStatusFixture(granted = true)
        val connection = checkNotNull(initial.connection)
        val checking = connection.accounts.single()
        val savings = checking.copy(id = BANK_REPAIR_ACCOUNT, name = "Savings", last4 = "4567")
        val status =
            initial.copy(connection = connection.copy(accounts = listOf(checking, savings)))
        capture(initial = status) { fixture ->
            tap("Manage")
            tap("Change")
            awaitText("Savings")
            fun revoke() {
                tap("Revoke")
                awaitText("Revoke banking access?")
                tap("Revoke")
            }
            fixture.mutationStatus = 400
            revoke()
            awaitText("Couldn’t update access.")
            shot("revoke-failed.png", "Allow access")
            fixture.mutationStatus = 502
            fixture.applyBeforeFailure = true
            revoke()
            check(device.wait(Until.gone(By.pkg(app.packageName).text("Revoke")), 10_000))
            shot("revoked.png", "Allow access")
            check(fixture.requests.count { it.path == "/api/banking/workspace/grant/revoke" } == 2)
            fixture.mutationStatus = 200
            tap("Savings")
            tap("Allow access")
            awaitText("Change")
            val post = fixture.requests.single { it.path == "/api/banking/workspace/grant" }
            val grant = Json.decodeFromString<SaveBankingGrantRequest>(post.body.clone().readUtf8())
            check(grant.accountIds == listOf(savings.id))
            check(fixture.composer.inputs.isEmpty())
        }
    }

    @Test
    fun darkRepair() =
        capture(dark = true, initial = bankingStatusFixture(granted = true, repair = true)) {
            tap("Manage")
            tap("Change")
            shot("prefill.png", "Business checking")
        }

    @Test
    fun selectAfterExpiry() {
        val initial = bankingStatusFixture(granted = true)
        val connection = checkNotNull(initial.connection)
        val checking = connection.accounts.single()
        val savings = checking.copy(id = BANK_REPAIR_ACCOUNT, name = "Savings", last4 = "4567")
        val status =
            initial.copy(connection = connection.copy(accounts = listOf(checking, savings)))
        capture(initial = status, expireAfterSeconds = 8) { fixture ->
            tap("Manage")
            awaitText("Change")
            check(
                device.wait(
                    Until.hasObject(By.pkg(app.packageName).text("Access expired")),
                    20_000,
                ),
            )
            shot("after-expiry.png", "Savings")
            check(fixture.requests.none { it.method == "POST" })
            tap("Savings")
            tap("Allow access")
            awaitText("Change")
            val post = fixture.requests.single { it.path == "/api/banking/workspace/grant" }
            val grant = Json.decodeFromString<SaveBankingGrantRequest>(post.body.clone().readUtf8())
            check(grant.accountIds == listOf(savings.id))
            check(fixture.composer.inputs.isEmpty())
            tap("Change")
            shot("renewed.png", "Savings")
        }
    }

    @Test
    fun visibleExpiry() =
        capture(initial = bankingStatusFixture(granted = true), expireAfterSeconds = 12) { fixture
            ->
            tap("Manage")
            shot("active.png", "Change")
            tap("Revoke")
            shot("revoke-open.png", "Revoke banking access?")
            check(
                device.wait(
                    Until.hasObject(By.pkg(app.packageName).text("Access expired")),
                    30_000,
                ),
            )
            check(
                device.wait(
                    Until.gone(By.pkg(app.packageName).text("Revoke banking access?")),
                    5_000,
                ),
            )
            shot("expired.png", "Allow access")
            check(fixture.requests.none { it.method == "POST" })
            check(fixture.composer.inputs.isEmpty())
            tap("Cancel")
            shot("card.png", "Select accounts")
        }

    @Test
    fun pausedExpiry() =
        capture(initial = bankingStatusFixture(granted = true), expireAfterSeconds = 12) { fixture
            ->
            tap("Manage")
            tap("Change")
            awaitText("Revoke")
            lateinit var model: BankingActionModel
            onActivity { activity ->
                val session = ViewModelProvider(activity)[SessionModel::class.java]
                model = checkNotNull(session.uiState.value.ready?.bankingActions)
            }
            val reads = fixture.requests.size
            try {
                moveToState(Lifecycle.State.STARTED)
                check(state == Lifecycle.State.STARTED && model.state.value.activeGrant != null)
                runBlocking { withTimeout(20_000) { model.state.first { it.grantExpired } } }
                instrumentation.waitForIdleSync()
                instrumentation.uiAutomation.waitForIdle(300, 5_000)
                check(state == Lifecycle.State.STARTED)
                check(fixture.requests.size == reads)
                ScreenshotCapture.capture("paused.png")
            } finally {
                moveToState(Lifecycle.State.RESUMED)
            }
            shot("resumed.png", "Access expired")
            check(fixture.composer.inputs.isEmpty())
        }

    @Test
    fun narrowLargeText() =
        capture(width = 960, height = 2160, density = 480, fontScale = 2f) {
            tap("Select accounts")
            shot("narrow.png", "Business checking")
            navigation.reveal(
                By.pkg(app.packageName).scrollable(true),
                By.pkg(app.packageName).text("Access duration"),
            )
            shot("duration.png", "Allow access")
        }

    @Test
    fun compactReview() =
        capture(width = 960, height = 1380, density = 480) {
            tap("Select accounts")
            tap("Business checking")
            shot("compact.png", "Allow access")
        }

    private fun tap(text: String) {
        val label = By.pkg(app.packageName).text(text)
        navigation.reveal(By.pkg(app.packageName).scrollable(true), label)
        val target =
            navigation.await(label) { item ->
                var row = item
                while (!row.isClickable) row = row.parent ?: return@await false
                row.isEnabled &&
                    row.visibleBounds.height() >=
                        (48 * app.resources.displayMetrics.density).toInt()
            }
        var row = target
        while (!row.isClickable) row = checkNotNull(row.parent)
        row.click()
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
        expireAfterSeconds: Int? = null,
        body: ActivityScenario<MainActivity>.(BankingApiFixture) -> Unit,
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
            if (expireAfterSeconds != null) {
                fixture.beforeRead = {
                    fixture.status =
                        initial.copy(
                            grant =
                                initial.grant!!.copy(
                                    expiresAt =
                                        (Clock.System.now() + expireAfterSeconds.seconds)
                                            .toString(),
                                ),
                        )
                    fixture.beforeRead = {}
                }
            }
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
            checkNotNull(scenario).body(fixture)
        } catch (error: Throwable) {
            failures += error
            try {
                ScreenshotCapture.capture("banking-failure.png")
                device.dumpWindowHierarchy(System.out)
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

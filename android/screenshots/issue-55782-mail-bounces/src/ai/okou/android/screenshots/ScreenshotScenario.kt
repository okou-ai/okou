package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.awaitKeyboardFocus
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chatListRegion
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun batch() {
        withMail("batch", false) { ui, device ->
            ui.text("1 bounced")
            ui.text("1 queued")
            ScreenshotCapture.capture("batch.png")
            ui.action("Launch").click()
            ui.text("Reminder")
            ui.text("Bounced")
            ScreenshotCapture.capture("rows.png")
            ui.action("Update").click()
            ui.text("lead@example.com · Mailbox full")
            ui.text("team@example.com · Address not found")
            ScreenshotCapture.capture("partial.png")
            device.pressBack()
            ui.text("Reminder")
        }
    }

    @Test
    fun bounceWhileBatchLoads() {
        withMail("early", false) { ui, _ ->
            ui.text("1 bounced")
            ui.text("1 queued")
            ScreenshotCapture.capture("early-batch.png")
        }
    }

    @Test
    fun batchBouncePrecedesFirstDetail() {
        withMail("late", false) { ui, _ ->
            ui.text("Bounced")
            ui.text("1 bounced")
            ScreenshotCapture.capture("late-cards.png")
            ui.action("Update").click()
            ui.text("Sent email")
            ui.text("Cc")
            ui.text(longAddress)
            ui.revealText("$longAddress · Address not found")
            ScreenshotCapture.capture("late-detail.png")
        }
    }

    @Test
    fun recoverOnReview() {
        withMail("recovery", false) { ui, device ->
            ui.text("Sent")
            ScreenshotCapture.capture("retry-card.png")
            ui.action("Update").click()
            ui.text("Sent email")
            ui.text("Bounced")
            ui.text("Cc")
            ui.text(longAddress)
            ui.revealText("$longAddress · Address not found")
            ScreenshotCapture.capture("retry-detail.png")
            device.pressBack()
            ui.action("Update")
            ui.text("Bounced")
            ScreenshotCapture.capture("retry-restored.png")
        }
    }

    @Test
    fun returnToMailWithBounceDisplayOff() {
        withMail("return", false) { ui, device ->
            ui.text("Sent email")
            ui.text("Cc")
            ui.text(longAddress)
            ui.text("Launch notes.")
            check(!device.hasObject(By.pkg(ui.app.packageName).textContains("Address not found")))
            ScreenshotCapture.capture("return-detail.png")
        }
    }

    @Test
    fun folded() {
        withMail("all", true) { ui, device ->
            ui.text("Bounced")
            ui.action("Update").click()
            ui.text("All 4 recipients bounced · Mailbox full")
            val show = By.text("Show addresses")
            ui.text("Show addresses")
            ScreenshotCapture.capture("all.png")
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.setInTouchMode(false)
            val focused = By.pkg(ui.app.packageName).focused(true)
            val button = ui.action("Show addresses").visibleBounds
            var previous = device.findObject(focused)?.visibleBounds
            for (step in 1..4) {
                if (previous == button) break
                check(device.pressKeyCode(android.view.KeyEvent.KEYCODE_TAB))
                previous =
                    ui.navigation.await(focused) { it.visibleBounds != previous }.visibleBounds
            }
            device.awaitKeyboardFocus(show)
            check(device.pressEnter())
            ui.text("Show less")
            ui.revealText("team@example.com · Mailbox full")
            ScreenshotCapture.capture("expanded.png")
        }
    }

    @Test
    fun missing() {
        withMail("missing", false) { ui, _ ->
            ui.text("Bounced")
            ui.action("Update").click()
            ui.text("Email details are unavailable.")
            ui.text("2 more bounced addresses")
            ScreenshotCapture.capture("missing.png")
        }
    }

    @Test
    fun narrowLight() {
        withMail("narrow", false, "320x800") { ui, _ ->
            ui.text("1 bounced")
            ui.text("1 queued")
            ScreenshotCapture.capture("narrow-card.png")
            ui.action("Launch").click()
            ui.text("Update")
            ui.text("1 bounced")
            ScreenshotCapture.capture("narrow-batch.png")
            ui.action("Update").click()
            ui.text("Sent email")
            ui.revealText("$longAddress · Address not found")
            ScreenshotCapture.capture("narrow-detail.png")
        }
    }

    @Test
    fun shortDark() {
        withMail("short", true, "320x460") { ui, _ ->
            ui.text("Bounced")
            ui.action("Bounced").click()
            ui.text("Sent email")
            ui.navigation.reveal(
                By.pkg(ui.app.packageName).scrollable(true),
                By.pkg(ui.app.packageName).text("Subject"),
            )
            val line = ui.text("$longAddress · Address not found")
            check(line.visibleBounds.height() >= 140)
            ScreenshotCapture.capture("short-detail.png")
        }
    }

    private class MailUi(val app: TestOkouApplication, val navigation: ScreenshotNavigation) {
        fun text(value: String) = navigation.await(By.pkg(app.packageName).text(value))

        fun openChat() {
            val chat =
                By.pkg(app.packageName)
                    .clickable(true)
                    .enabled(true)
                    .hasDescendant(By.text("Personal chat"))
            navigation.reveal(chatListRegion(app), chat, requireFullAction = true).click()
        }

        fun action(value: String) =
            navigation.reveal(
                By.pkg(app.packageName).scrollable(true),
                By.pkg(app.packageName).clickable(true).enabled(true).hasDescendant(By.text(value)),
                requireFullAction = true,
            )

        fun revealText(value: String) {
            navigation.reveal(
                By.pkg(app.packageName).scrollable(true),
                By.pkg(app.packageName).text(value),
            )
            val scroll = By.pkg(app.packageName).scrollable(true)
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            if (device.hasObject(scroll)) {
                val item = navigation.await(By.pkg(app.packageName).text(value))
                if (
                    item.visibleBounds.bottom >= navigation.await(scroll).visibleBounds.bottom - 2
                ) {
                    navigation.await(scroll).scroll(androidx.test.uiautomator.Direction.DOWN, 0.32f)
                    text(value)
                }
            }
        }
    }

    private fun withMail(
        name: String,
        dark: Boolean,
        size: String? = null,
        exercise: (MailUi, UiDevice) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalRealtime = app.realtimeService
        val realtime = TestRealtimeService()
        val originalChats = app.chatService
        val originalComposer = app.composerService
        val originalConnectors = app.connectorService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val device = UiDevice.getInstance(instrumentation)
        val ui = MailUi(app, ScreenshotNavigation(instrumentation))
        val originalSize =
            device.executeShellCommand("wm size").substringAfter("Override size:", "").trim()
        val density =
            device.executeShellCommand("wm density").substringAfter("Override density:", "").trim()
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val night = device.executeShellCommand("cmd uimode night").substringAfter(':').trim()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            if (size != null) {
                device.executeShellCommand("wm size $size")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 2.0")
            }
            device.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}")
            fixture.historyReply =
                when {
                    name == "late" -> "/mail/drafts/$first\n\n/mail/drafts/batch?batch=$batch"
                    name == "batch" || name == "early" || size != null && !dark ->
                        "/mail/drafts/batch?batch=$batch"
                    else -> "/mail/drafts/$first"
                }
            val failSwitch = AtomicBoolean(name == "recovery")
            val disabled = AtomicBoolean(false)
            fixture.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/feature-switches/enabled" ->
                        if (failSwitch.get()) jsonResponse("{}").setResponseCode(400)
                        else if (disabled.get()) jsonResponse("""{"enabled":[]}""")
                        else jsonResponse("""{"enabled":["mailBatchSend","mailBounceStatus"]}""")
                    "/api/mail/batches/$batch" -> {
                        val summary =
                            """{"title":"Launch","drafts":[{"mailDraftId":"$first","provider":"gmail","status":"sent","bounced":true},{"mailDraftId":"$second","provider":"gmail","status":"queued"},{"mailDraftId":"$third","provider":"gmail","status":"sent"}]}"""
                        if (name == "early" && entered.count > 0) {
                            entered.countDown()
                            release.await()
                            jsonResponse(summary.replace(""","bounced":true""", ""))
                        } else jsonResponse(summary)
                    }
                    "/api/mail/drafts/$first" ->
                        if (name == "late" && entered.count > 0) {
                            entered.countDown()
                            release.await()
                            draft(first, "Update", "sent", "stale")
                        } else draft(first, "Update", "sent", name)
                    "/api/mail/drafts/$second" -> draft(second, "Reminder", "queued", "plain")
                    "/api/mail/drafts/$third" -> draft(third, "Follow up", "sent", "plain")
                    else -> null
                }
            }
            if (name == "early") app.realtimeService = realtime
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.connectorService = fixture.service.connectors
            authentication.state.value = testAuthenticationState()
            activity = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            activity.onActivity {
                val configuration = it.resources.configuration
                assertEquals(
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO,
                    configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
                )
                if (size != null) {
                    assertEquals(320, configuration.screenWidthDp)
                    assertEquals(2f, configuration.fontScale, 0.01f)
                }
            }
            ui.openChat()
            if (name == "early") {
                check(entered.await(10, TimeUnit.SECONDS))
                lateinit var session: SessionModel
                activity.onActivity { session = ViewModelProvider(it)[SessionModel::class.java] }
                runBlocking {
                    withTimeout(10_000) {
                        val chats = checkNotNull(session.uiState.value.ready?.chats)
                        val observed =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                chats.mailDraftInvalidations.first { first in it.mailDraftIds }
                            }
                        realtime.invalidate(ChatChanges(mailDraftIds = setOf(first)))
                        observed.await()
                    }
                }
                instrumentation.waitForIdleSync()
                release.countDown()
            }
            if (name == "late") {
                check(entered.await(10, TimeUnit.SECONDS))
                ui.text("1 bounced")
                release.countDown()
            }
            if (name == "recovery" || name == "return") {
                lateinit var session: SessionModel
                activity.onActivity { session = ViewModelProvider(it)[SessionModel::class.java] }
                val mail = runBlocking {
                    withTimeout(10_000) {
                        val state = session.uiState.first { it.ready?.mailDrafts != null }
                        checkNotNull(state.ready?.mailDrafts)
                    }
                }
                if (name == "return") {
                    ui.text("Bounced")
                    device.pressBack()
                    device.awaitChatList(app)
                    runBlocking { withTimeout(10_000) { mail.state.first { first !in it } } }
                    failSwitch.set(true)
                    disabled.set(true)
                    ui.openChat()
                }
                runBlocking { withTimeout(10_000) { mail.switches.first { it.failed } } }
                failSwitch.set(false)
                if (name == "return") {
                    ui.text("Sent")
                    check(!device.hasObject(By.pkg(app.packageName).text("Bounced")))
                    ScreenshotCapture.capture("return-card.png")
                    ui.action("Update").click()
                    runBlocking {
                        withTimeout(10_000) { mail.switches.first { it.batchEnabled == false } }
                    }
                }
            }
            exercise(ui, device)
        } catch (failure: Throwable) {
            failures += failure
            runCatching { takeScreenshot().writeToTestStorage("$name-failure") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage()
                        .openOutputFile("$name-hierarchy.xml")
                        .use(device::dumpWindowHierarchy)
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
        } finally {
            release.countDown()
            val originalFont =
                if (font.toFloatOrNull() == null) "settings delete system font_scale"
                else "settings put system font_scale $font"
            for (cleanup in
                listOf<() -> Unit>(
                    { activity?.close() },
                    { instrumentation.resetInTouchMode() },
                    fixture::close,
                    cache::restore,
                    { app.restoreApiPreferences(preferences) },
                    { app.realtimeService = originalRealtime },
                    { app.chatService = originalChats },
                    { app.composerService = originalComposer },
                    { app.connectorService = originalConnectors },
                    { authentication.state.value = originalAuth },
                    { device.executeShellCommand(originalFont) },
                    { device.executeShellCommand("wm density ${density.ifBlank { "reset" }}") },
                    { device.executeShellCommand("wm size ${originalSize.ifBlank { "reset" }}") },
                    { device.executeShellCommand("cmd uimode night ${night.ifBlank { "auto" }}") },
                )) {
                runCatching(cleanup).exceptionOrNull()?.let(failures::add)
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun draft(
        id: String,
        subject: String,
        status: String,
        name: String,
    ): okhttp3.mockwebserver.MockResponse {
        val available = name != "missing"
        val recipients =
            when (name) {
                "all",
                "missing" ->
                    listOf(
                        "alex@example.com",
                        "editor@example.com",
                        "lead@example.com",
                        "team@example.com",
                    )
                "batch" -> listOf("lead@example.com", "team@example.com")
                "plain",
                "stale" -> emptyList()
                else -> listOf(longAddress)
            }
        val bounces = recipients.mapIndexed { index, address ->
            val reason =
                if (name == "all" || index == 0 && name == "batch") "mailbox_full"
                else "address_not_found"
            """{"recipient":"$address","reason":"$reason","bouncedAt":"2026-12-10T12:00:00.000Z"}"""
        }
        val to =
            when (name) {
                "missing" -> "[]"
                "all" -> """["alex@example.com","editor@example.com"]"""
                else -> """["alex@example.com"]"""
            }
        val cc =
            when (name) {
                "all",
                "batch" -> """["lead@example.com"]"""
                "late",
                "stale",
                "narrow",
                "recovery",
                "return",
                "short" -> """["$longAddress"]"""
                else -> "[]"
            }
        val bcc = if (name == "batch" || name == "all") """["team@example.com"]""" else "[]"
        val body = if (available) "Launch notes." else ""
        return jsonResponse(
            """{"mailDraftId":"$id","mailDraft":{"provider":"gmail","from":"sales@example.com","to":$to,"cc":$cc,"bcc":$bcc,"subject":"$subject","body":"$body","status":"$status","detailAvailable":$available,"attachments":[],"bounces":$bounces}}""",
        )
    }

    private companion object {
        const val longAddress = "international.partnerships@example.com"
        const val third = "aa9b63e4-1b2c-41c3-8b45-3fc523c23114"
        const val first = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
        const val second = "aa9b63e4-1b2c-41c3-8b45-3fc523c23112"
        const val batch = "aa9b63e4-1b2c-41c3-8b45-3fc523c23113"
    }
}

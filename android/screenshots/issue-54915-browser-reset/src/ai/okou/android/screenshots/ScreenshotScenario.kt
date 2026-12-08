package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun allowCloudBrowserAndContinueWithTheServerActionId() {
        val token = "vm0_browser_authorization_request_${"A".repeat(43)}"
        val id = "22222222-2222-4222-8222-222222222222"
        val readPath = "/api/browser/authorization-requests/$token"
        val approvals = AtomicInteger()
        val enabled = AtomicBoolean()
        val sends = CopyOnWriteArrayList<Pair<String, String>>()
        val prompt = "Continue researching the report"
        val link =
            "/browser/authorize/$token?threadId=$CHAT_PERSONAL&callbackPrompt=Continue+researching+the+report"
        withChat(
            "cloud-browser",
            "Cloud Browser needs your permission before I can open the report.\n\n[Review access]($link)",
            prepare = { fixture ->
                fixture.commandResponse = { request ->
                    when (request.path) {
                        readPath -> {
                            val completed =
                                if (enabled.get()) "\"2026-12-08T00:00:00Z\"" else "null"
                            jsonResponse(
                                """{"id":"$id","chatThreadId":"$CHAT_PERSONAL","expiresAt":"2026-12-08T01:00:00Z","completedAt":$completed,"cloudBrowserEnabled":${enabled.get()}}""",
                            )
                        }
                        "$readPath/apply" -> {
                            assertEquals("POST", request.method)
                            assertEquals("{}", request.body.readUtf8())
                            approvals.incrementAndGet()
                            enabled.set(true)
                            jsonResponse("""{"ok":true,"cloudBrowserEnabled":true}""")
                        }
                        "/api/chat-threads/$CHAT_PERSONAL/inputs/$id/status" ->
                            jsonResponse(
                                """{"threadId":"$CHAT_PERSONAL","eventId":"$id","input":null,"replacement":null,"status":"unavailable","runId":null,"terminal":null}""",
                            )
                        "/api/chat/events" -> {
                            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                            assertEquals(
                                CHAT_PERSONAL,
                                body.getValue("threadId").jsonPrimitive.content,
                            )
                            assertEquals(
                                id,
                                body.getValue("chatThreadSortEventId").jsonPrimitive.content,
                            )
                            sends +=
                                body.getValue("clientEventId").jsonPrimitive.content to
                                    body.getValue("prompt").jsonPrimitive.content
                            jsonResponse("""{"threadId":"$CHAT_PERSONAL"}""").setResponseCode(201)
                        }
                        else -> null
                    }
                }
            },
        ) { ui ->
            ui.text(R.string.conversation_browser_title)
            val allow = ui.action(R.string.conversation_browser_allow)
            assertEquals(0, approvals.get())
            ScreenshotCapture.capture("cloud-browser-request.png")
            allow.click()
            ui.text(R.string.chat_remote_followup_sent)
            assertEquals(1, approvals.get())
            assertEquals(listOf(id to prompt), sends.toList())
            ScreenshotCapture.capture("cloud-browser-continued.png")
        }
    }

    @Test
    fun reviewAndConfirmTheCodexReset() {
        val account = "33333333-3333-4333-8333-333333333333"
        val key = "44444444-4444-4444-8444-444444444444"
        val email = "research@example.test"
        val writes = CopyOnWriteArrayList<String>()
        val link = "/subscriptions/$account/reset?idempotencyKey=$key"
        withChat(
            "codex-reset",
            "Your Codex account can use one reset credit to restore usage.\n\n[Review the reset]($link)",
            prepare = { fixture ->
                fixture.commandResponse = { request ->
                    when (request.path) {
                        "/api/me/subscriptions/$account" ->
                            jsonResponse(
                                """{"id":"$account","type":"codex-oauth-token","framework":"codex","accountEmail":"$email","createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-07T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":1,"subscriptionUsage":{"weekly":{"remainingPercent":24,"usedPercent":76,"resetAt":null,"windowSeconds":604800},"fiveHour":{"remainingPercent":0,"usedPercent":100,"resetAt":null,"windowSeconds":18000}}}""",
                            )
                        "/api/me/model-provider-accounts/$account/subscription-reset" -> {
                            assertEquals("POST", request.method)
                            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                            writes += body.getValue("idempotencyKey").jsonPrimitive.content
                            jsonResponse("""{"outcome":"alreadyRedeemed"}""")
                        }
                        else -> null
                    }
                }
            },
        ) { ui ->
            ui.text(email)
            val reset = ui.action(R.string.recovery_reset_title)
            ScreenshotCapture.capture("codex-reset-request.png")
            reset.click()
            val dialogCopy = ui.app.getString(R.string.recovery_reset_confirmation, email)
            ui.text(dialogCopy)
            assertEquals(emptyList<String>(), writes.toList())
            ScreenshotCapture.capture("codex-reset-confirmation.png")
            ui.action(R.string.settings_cancel).click()
            ui.text(email)
            assertEquals(emptyList<String>(), writes.toList())
            ui.action(R.string.recovery_reset_title).click()
            ui.text(dialogCopy)
            ui.action(R.string.recovery_reset_title).click()
            ui.text(R.string.conversation_reset_already_redeemed)
            assertEquals(listOf(key), writes.toList())
            ScreenshotCapture.capture("codex-reset-already-redeemed.png")
        }
    }

    private class NativeChat(val app: TestOkouApplication, val navigation: ScreenshotNavigation) {
        fun text(id: Int) = text(app.getString(id))

        fun text(value: String) = navigation.await(By.pkg(app.packageName).text(value))

        fun action(id: Int) =
            navigation.await(
                By.pkg(app.packageName)
                    .clickable(true)
                    .enabled(true)
                    .hasDescendant(By.text(app.getString(id))),
            )
    }

    private fun withChat(
        name: String,
        reply: String,
        prepare: (ChatListApiFixture) -> Unit,
        exercise: (NativeChat) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalChats = app.chatService
        val originalComposer = app.composerService
        val originalPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val device = UiDevice.getInstance(instrumentation)
        val ui = NativeChat(app, ScreenshotNavigation(instrumentation))
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            fixture.historyReply = reply
            prepare(fixture)
            app.chatService = fixture.service
            app.composerService = fixture.service
            authentication.state.value = testAuthenticationState()
            activity = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            ui.text("Personal chat").click()
            exercise(ui)
        } catch (failure: Throwable) {
            failures += failure
            runCatching { takeScreenshot().writeToTestStorage("$name-failure") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage().openOutputFile("$name-hierarchy.xml").use {
                        device.dumpWindowHierarchy(it)
                    }
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { activity?.close() },
                    fixture::close,
                    cache::restore,
                    { app.restoreApiPreferences(originalPreferences) },
                    { app.chatService = originalChats },
                    { app.composerService = originalComposer },
                    { authentication.state.value = originalAuth },
                )) {
                runCatching(cleanup).exceptionOrNull()?.let(failures::add)
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

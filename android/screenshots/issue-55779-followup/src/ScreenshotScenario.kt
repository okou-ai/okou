package ai.okou.android.screenshots

import ai.okou.android.*
import ai.okou.android.api.generated.BrowserUserActionResponseState
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)

    @Test
    fun outcomes() {
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val previousChat = app.chatService
        val previousComposer = app.composerService
        val previousPreferences = app.snapshotApiPreferences()
        val initial = app.initialPreferences
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val scale = device.executeShellCommand("settings get system font_scale").trim()
        try {
            capture("rejected", UserPreferencesTheme.LIGHT, "rejected.png")
            capture("revoked", UserPreferencesTheme.DARK, "revoked.png")
            capture("queued", UserPreferencesTheme.LIGHT, "queued.png")
            captureBrowser()
            captureBrowserHistory(holdSend = false)
            captureBrowserHistory(holdSend = true)
            device.executeShellCommand("wm size 1080x2688")
            captureBatches()
            device.executeShellCommand("wm density 480")
            device.executeShellCommand("wm size 1080x1392")
            capture("revoked", UserPreferencesTheme.LIGHT, "sheet.png")
            device.executeShellCommand("wm size 960x3200")
            device.executeShellCommand("settings put system font_scale 2.0")
            capture("rejected", UserPreferencesTheme.DARK, "narrow.png")
        } catch (failure: Throwable) {
            runCatching {
                    ScreenshotCapture.capture("failure.png")
                    device.dumpWindowHierarchy(System.out)
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            throw failure
        } finally {
            device.executeShellCommand(
                "settings put system font_scale " + (scale.toFloatOrNull() ?: 1f),
            )
            device.executeShellCommand("wm density reset")
            device.executeShellCommand("wm size reset")
            app.chatService = previousChat
            app.composerService = previousComposer
            app.initialPreferences = initial
            auth.state.value = oldAuth
            app.restoreApiPreferences(previousPreferences)
            cache.restore()
        }
    }

    private fun openChat() {
        device.awaitChatList(app)
        val row = By.pkg(app.packageName).clickable(true).hasDescendant(By.text("Personal chat"))
        val item = By.pkg(app.packageName).clickable(true).text("Personal chat")
        navigation.await(By.pkg(app.packageName).text("Personal chat"))
        navigation
            .reveal(
                chatListRegion(app),
                if (device.hasObject(item)) item else row,
                requireFullAction = true,
            )
            .click()
    }

    private fun captureBrowser() {
        BrowserUserActionFixture(simulateHistory = false).use { api ->
            val auth = app.authentication as TestAuthentication
            val response =
                browserInputResponse(state = BrowserUserActionResponseState.SUCCEEDED)
                    .copy(callbackDelivered = true)
            api.response = response.copy(callbackDelivered = false)
            api.composer.chats.historyReply = browserInputLink
            api.composer.rejectSend = true
            app.chatService = api.composer.service
            app.composerService = api.composer.service
            app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
            auth.state.value = testAuthenticationState(user = "followup-" + UUID.randomUUID())
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            try {
                openChat()
                navigation.await(By.pkg(app.packageName).text("Continue").enabled(true)).click()
                navigation.await(By.pkg(app.packageName).text("Follow-up rejected"))
                instrumentation.waitForIdleSync()
                check(!device.hasObject(By.pkg(app.packageName).text("Continue")))
                check(api.composer.inputs.isEmpty())
                ScreenshotCapture.capture("refused.png")

                // A competing client queues the original input while this activity is paused.
                scenario.moveToState(Lifecycle.State.STARTED)
                api.composer.rejectSend = false
                api.composer.inputs[response.callbackIds.success.clientEventId] =
                    JsonObject(mapOf("threadId" to JsonPrimitive(CHAT_PERSONAL)))
                api.composer.inputDisposition = "queued"
                api.response = response
                scenario.moveToState(Lifecycle.State.RESUMED)
                navigation.await(By.pkg(app.packageName).text("Follow-up sent"))
                scenario.moveToState(Lifecycle.State.STARTED)
                api.composer.inputDisposition = "revoked"
                scenario.moveToState(Lifecycle.State.RESUMED)
                navigation.await(By.pkg(app.packageName).text("Follow-up revoked"))

                scenario.moveToState(Lifecycle.State.STARTED)
                val handler = api.composer.chats.commandResponse
                api.composer.chats.commandResponse = { call ->
                    val path = call.requestUrl?.encodedPath.orEmpty()
                    if (path.contains("/inputs/") && path.endsWith("/status"))
                        MockResponse().setResponseCode(503)
                    else handler(call)
                }
                // The changed title lets the test wait for the refreshed action, not the old frame.
                api.response = response.copy(title = "Review your profile")
                scenario.moveToState(Lifecycle.State.RESUMED)
                navigation.await(By.pkg(app.packageName).text("Review your profile"))
                navigation.await(By.pkg(app.packageName).text("Follow-up revoked"))
                instrumentation.waitForIdleSync()
                check(!device.hasObject(By.pkg(app.packageName).text("Check status")))
                check(!device.hasObject(By.pkg(app.packageName).text("Continue")))
                check(api.requests.all { it.method == "GET" })
                check(
                    api.composer.requests.count {
                        it.method == "POST" && it.requestUrl?.encodedPath == "/api/chat/events"
                    } == 1,
                )
                ScreenshotCapture.capture("browser.png")
            } catch (failure: Throwable) {
                runCatching {
                        ScreenshotCapture.capture("browser-diagnostic.png")
                        device.dumpWindowHierarchy(System.out)
                    }
                    .exceptionOrNull()
                    ?.let(failure::addSuppressed)
                throw failure
            } finally {
                scenario.close()
            }
        }
    }

    private fun captureBrowserHistory(holdSend: Boolean) {
        BrowserUserActionFixture(simulateHistory = false).use { api ->
            val response =
                browserInputResponse(state = BrowserUserActionResponseState.SUCCEEDED)
                    .copy(
                        callbackDelivered = !holdSend,
                        title = if (holdSend) "Check your profile" else "Review your profile",
                    )
            api.response = response
            val id = response.callbackIds.success.clientEventId
            val handler = api.composer.chats.commandResponse
            api.composer.chats.commandResponse = { call ->
                val path = call.requestUrl?.encodedPath.orEmpty()
                if (!holdSend && path.contains("/inputs/") && path.endsWith("/status"))
                    MockResponse().setResponseCode(503)
                else handler(call)
            }
            val posted = CountDownLatch(1)
            val reply = CountDownLatch(1)
            if (holdSend) {
                api.composer.beforeSendReturn = {
                    posted.countDown()
                    check(reply.await(25, TimeUnit.SECONDS))
                }
            }
            val events =
                listOf(
                    historyEventWire(
                        "input",
                        17,
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Check my profile"}]}}""",
                    ),
                    historyEventWire(
                        "output",
                        23,
                        payload = """{"content":${JsonPrimitive(browserInputLink)}}""",
                    ),
                    historyEventWire(
                        "aaaaaaaa-1111-4111-8111-111111111111",
                        27,
                        type = "run.completed",
                        payload = "null",
                    ),
                    historyEventWire(
                        id,
                        30,
                        type = "input.prompt",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Continue browser task"}]}}""",
                        run = null,
                    ),
                    historyEventWire(
                        type = "control.revoke",
                        payload = "null",
                        run = null,
                        revoke = id,
                    ),
                )
            api.composer.chats.setHistoryEvents(
                CHAT_PERSONAL,
                if (holdSend) events.take(3) else events,
            )
            app.chatService = api.composer.service
            app.composerService = api.composer.service
            app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.DARK)
            (app.authentication as TestAuthentication).state.value =
                testAuthenticationState(user = "followup-" + UUID.randomUUID())
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            try {
                openChat()
                if (holdSend) {
                    navigation.await(By.pkg(app.packageName).text("Continue").enabled(true)).click()
                    check(posted.await(10, TimeUnit.SECONDS))
                    check(api.composer.inputs.keys == setOf(id))
                    api.composer.chats.setHistoryEvents(CHAT_PERSONAL, events)
                    lateinit var actions: BrowserUserActionModel
                    scenario.onActivity {
                        val workspace =
                            checkNotNull(
                                ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                            )
                        actions = checkNotNull(workspace.browserUserActions)
                        workspace.chats.history.invalidate(CHAT_PERSONAL)
                    }
                    navigation.await(By.pkg(app.packageName).text("Follow-up revoked"))
                    check(reply.count == 1L)
                    reply.countDown()
                    val result = runBlocking {
                        withTimeout(10_000) {
                            actions.observe(browserInputRequest).first {
                                it != null && it.operation == null
                            }
                        }
                    }
                    check(result?.followup == BrowserFollowup.Revoked)
                } else {
                    navigation.await(By.pkg(app.packageName).text("Review your profile"))
                }
                navigation.await(By.pkg(app.packageName).text("Follow-up revoked"))
                instrumentation.waitForIdleSync()
                check(!device.hasObject(By.pkg(app.packageName).text("Check status")))
                check(!device.hasObject(By.pkg(app.packageName).text("Continue")))
                check(api.requests.all { it.method == "GET" })
                val expected = if (holdSend) 1 else 0
                check(api.composer.requests.count { it.method == "POST" } == expected)
                ScreenshotCapture.capture(if (holdSend) "inflight.png" else "history.png")
            } catch (failure: Throwable) {
                runCatching {
                        ScreenshotCapture.capture("history-diagnostic.png")
                        device.dumpWindowHierarchy(System.out)
                    }
                    .exceptionOrNull()
                    ?.let(failure::addSuppressed)
                throw failure
            } finally {
                reply.countDown()
                scenario.close()
            }
        }
    }

    private fun captureBatches() {
        val previousConnectors = app.connectorService
        ConnectorApiFixture().use { connectors ->
            ComposerApiFixture(simulateHistory = false).use { api ->
                connectors.authorizeGmail()
                val link =
                    "https://app.okou.ai/connectors/permissions/batch?orgId=org-a&userId=followup-batch&items=%5B%7B%22connectorSlug%22%3A%22google-calendar%22%2C%22permission%22%3A%22%E8%AF%BB%E5%8F%96%E6%97%A5%E5%8E%86%E4%B8%8E%E6%97%A5%E7%A8%8B%22%7D%2C%7B%22connectorSlug%22%3A%22gmail%22%2C%22permission%22%3A%22%E8%AF%BB%E5%8F%96%E9%82%AE%E4%BB%B6%22%7D%5D&action=allow&threadId=11111111-1111-4111-8111-111111111111&callbackPrompt=Check+meetings+and+mail"
                // Computed by the Web cardCallbackIds helper for this URL and each output event.
                val first = "fbc6635a-eeaa-3f21-bcad-55c102e5db52"
                val second = "321c464c-67d0-3465-a894-4d4c7433cd2a"
                // The transcript still has a queued input, but the status service has
                // already recorded the revocation for that input only.
                api.inputs[first] = JsonObject(mapOf("threadId" to JsonPrimitive(CHAT_PERSONAL)))
                api.inputDisposition = "revoked"
                // Only the final response of each run is visible outside the work steps.
                val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
                api.chats.setHistoryEvents(
                    CHAT_PERSONAL,
                    listOf(
                        historyEventWire(
                            "input",
                            17,
                            type = "input.prompt",
                            payload =
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Check meetings and mail"}]}}""",
                        ),
                        historyEventWire(
                            "output",
                            22,
                            payload = """{"content":${JsonPrimitive(link)}}""",
                        ),
                        historyEventWire("end", 23, type = "run.completed", payload = "null"),
                        historyEventWire(
                            first,
                            30,
                            type = "input.prompt",
                            run = null,
                            payload =
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Check meetings and mail"}]}}""",
                        ),
                        historyEventWire(
                            "input-2",
                            32,
                            type = "input.prompt",
                            run = nextRun,
                            payload =
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Check meetings and mail"}]}}""",
                        ),
                        historyEventWire(
                            "output-2",
                            34,
                            run = nextRun,
                            payload = """{"content":${JsonPrimitive(link)}}""",
                        ),
                        historyEventWire(
                            type = "run.completed",
                            payload = "null",
                            run = nextRun,
                        ),
                    ),
                )
                app.chatService = api.service
                app.composerService = api.service
                app.connectorService = connectors.service
                app.initialPreferences = testPreferences().copy(theme = UserPreferencesTheme.LIGHT)
                (app.authentication as TestAuthentication).state.value =
                    testAuthenticationState(user = "followup-batch", workspace = "org-a")
                try {
                    val scenario = ActivityScenario.launch(MainActivity::class.java)
                    try {
                        openChat()
                        navigation.await(By.pkg(app.packageName).text("Follow-up revoked"))
                        navigation.await(By.pkg(app.packageName).text("Review").enabled(true))
                        instrumentation.waitForIdleSync()
                        check(
                            device
                                .findObjects(
                                    By.pkg(app.packageName).text("Requested permissions: 2"),
                                )
                                .size == 2,
                        )
                        check(device.findObjects(By.pkg(app.packageName).text("Review")).size == 1)
                        for (id in listOf(first, second)) {
                            check(
                                api.requests.any {
                                    it.method == "GET" &&
                                        it.requestUrl?.pathSegments?.contains(id) == true
                                },
                            )
                        }
                        check(
                            api.requests.none {
                                it.method == "POST" &&
                                    it.requestUrl?.encodedPath == "/api/chat/events"
                            },
                        )
                        check(connectors.firewallWrites.isEmpty())
                        ScreenshotCapture.capture("batch.png")
                    } catch (failure: Throwable) {
                        runCatching {
                                ScreenshotCapture.capture("batch-diagnostic.png")
                                device.dumpWindowHierarchy(System.out)
                            }
                            .exceptionOrNull()
                            ?.let(failure::addSuppressed)
                        throw failure
                    } finally {
                        scenario.close()
                    }
                } finally {
                    app.connectorService = previousConnectors
                }
            }
        }
    }

    private fun capture(status: String, theme: UserPreferencesTheme, name: String) {
        BankingApiFixture(simulateHistory = false).use { api ->
            val auth = app.authentication as TestAuthentication
            api.status = bankingStatusFixture(granted = true)
            api.composer.chats.historyReply = bankingBlock.originalUrl
            val key = BankingCardKey.forCard(bankingRequest, "output/0", bankingBlock.originalUrl)
            api.composer.inputs[key.clientEventId] =
                JsonObject(mapOf("threadId" to JsonPrimitive(CHAT_PERSONAL)))
            if (status == "revoked") {
                // A cached queue acknowledgement precedes the persisted cancellation.
                api.composer.inputDisposition = "queued"
                api.composer.chats.setHistoryEvents(
                    CHAT_PERSONAL,
                    listOf(
                        historyEventWire(
                            "input",
                            17,
                            type = "input.prompt",
                            payload =
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello history"}]}}""",
                        ),
                        historyEventWire(
                            "output",
                            23,
                            payload = """{"content":${JsonPrimitive(bankingBlock.originalUrl)}}""",
                        ),
                        historyEventWire("end", 27, type = "run.completed", payload = "null"),
                        historyEventWire(
                            key.clientEventId,
                            30,
                            type = "input.prompt",
                            payload =
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Continue"}]}}""",
                            run = null,
                        ),
                        historyEventWire(
                            type = "control.revoke",
                            payload = "null",
                            run = null,
                            revoke = key.clientEventId,
                        ),
                    ),
                )
            } else {
                api.composer.inputDisposition = status
            }
            app.chatService = api.composer.service
            app.composerService = api.composer.service
            app.initialPreferences = testPreferences().copy(theme = theme)
            auth.state.value = testAuthenticationState(user = "followup-" + UUID.randomUUID())
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            try {
                openChat()
                val outcome =
                    when (status) {
                        "rejected" -> "Follow-up rejected"
                        "revoked" -> "Follow-up revoked"
                        else -> "Follow-up sent"
                    }
                navigation.await(By.pkg(app.packageName).text(outcome))
                instrumentation.waitForIdleSync()
                check(!device.hasObject(By.pkg(app.packageName).text("Continue")))
                check(
                    api.composer.requests.none {
                        it.method == "POST" && it.requestUrl?.encodedPath == "/api/chat/events"
                    },
                )
                check(api.requests.all { it.method == "GET" })
                if (name == "sheet.png") {
                    navigation.await(By.pkg(app.packageName).text("Manage").enabled(true)).click()
                    navigation.await(By.pkg(app.packageName).text("Cancel"))
                    navigation.await(By.pkg(app.packageName).text(outcome))
                    device.pressKeyCode(android.view.KeyEvent.KEYCODE_TAB)
                    instrumentation.waitForIdleSync()
                    check(!device.hasObject(By.pkg(app.packageName).text("Continue")))
                }
                ScreenshotCapture.capture(name)
            } catch (failure: Throwable) {
                runCatching {
                        ScreenshotCapture.capture("diagnostic.png")
                        device.dumpWindowHierarchy(System.out)
                    }
                    .exceptionOrNull()
                    ?.let(failure::addSuppressed)
                throw failure
            } finally {
                scenario.close()
            }
        }
    }
}

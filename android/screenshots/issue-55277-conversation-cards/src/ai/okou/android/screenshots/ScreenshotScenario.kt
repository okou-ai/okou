package ai.okou.android.screenshots

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.UserModels
import ai.okou.android.api.generated.UserModelsPreference
import ai.okou.android.awaitChatList
import ai.okou.android.chat.AssistantRecoveryService
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.InputObservation
import ai.okou.android.chatEventWire
import ai.okou.android.chatListRegion
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val auth = app.authentication as TestAuthentication

    @Test
    fun conversationCards() {
        val previousAuth = auth.state.value
        val previousService = app.chatService
        val previousRecovery = app.recoveryService
        val previousComposer = app.composerService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val night = shell("cmd uimode night").substringAfter("Night mode: ").trim()
        val size = shell("wm size").lineSequence().firstOrNull { it.startsWith("Override size: ") }
        val density =
            shell("wm density").lineSequence().firstOrNull { it.startsWith("Override density: ") }
        val fontScale = shell("settings get system font_scale")
        val animatorScale = shell("settings get global animator_duration_scale")
        try {
            shell("settings put system font_scale 1.0")
            for ((suffix, dark, narrow) in
                listOf(
                    Triple("light", false, false),
                    Triple("dark", true, false),
                    Triple("320dp-200pct", true, true),
                )) {
                shell("cmd uimode night ${if (dark) "yes" else "no"}")
                if (narrow) {
                    shell("wm size 320x900")
                    shell("wm density 160")
                    shell("settings put system font_scale 2.0")
                    shell("settings put global animator_duration_scale 0")
                }
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(value: UiDevice): Boolean {
                                val config = app.resources.configuration
                                val nightMode = config.uiMode and Configuration.UI_MODE_NIGHT_MASK
                                val expectedNight =
                                    if (dark) Configuration.UI_MODE_NIGHT_YES
                                    else Configuration.UI_MODE_NIGHT_NO
                                return nightMode == expectedNight &&
                                    config.fontScale == (if (narrow) 2f else 1f) &&
                                    (!narrow || config.screenWidthDp == 320)
                            }
                        },
                        10_000,
                    ),
                ) { "Display configuration did not settle for $suffix" }
                captureCards(suffix)
            }
        } finally {
            auth.state.value = previousAuth
            app.chatService = previousService
            app.recoveryService = previousRecovery
            app.composerService = previousComposer
            app.restoreApiPreferences(preferences)
            shell("cmd uimode night $night")
            shell("wm size ${size?.substringAfter(": ") ?: "reset"}")
            shell("wm density ${density?.substringAfter(": ") ?: "reset"}")
            restoreSetting("system", "font_scale", fontScale)
            restoreSetting("global", "animator_duration_scale", animatorScale)
            cache.restore()
        }
    }

    private fun captureCards(suffix: String) {
        ChatListApiFixture().use { api ->
            val consent = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            val approval = "https://app.link.com/activity/approve/example?signature=fixture_"
            val identity = "11111111-2222-4333-8444-555555555555"
            val authorized = """{"status":"authorized","authorizationId":"$identity"}"""
            val statusReady = CountDownLatch(1)
            val verificationReady = CountDownLatch(1)
            val recoveryReady = CompletableDeferred<Unit>()
            val verifying = AtomicBoolean(false)
            val readChat = "First reads"
            val copyChat = "Action copy"

            fun output(thread: String, link: String) =
                historyEventWire(
                    id = UUID.randomUUID().toString(),
                    seq = 2,
                    thread = thread,
                    payload = """{"content":${JsonPrimitive(link)}}""",
                )

            api.events = { request ->
                val first = chatEventWire(title = readChat)
                val second = chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 23,
                    thread = CHAT_IN_PROJECT,
                    title = copyChat,
                )
                if (request.requestUrl?.queryParameter("sinceSeqId") == null)
                    jsonResponse("""{"events":[$first,$second],"hasMore":false}""")
                else jsonResponse("""{"events":[],"hasMore":false}""")
            }
            api.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    RecoveryApiFixture.input(),
                    output(CHAT_PERSONAL, "[Authorize Link Wallet]($consent)"),
                    RecoveryApiFixture.failure("provider_rate_limited", seq = 3),
                ),
            )
            api.setHistoryEvents(
                CHAT_IN_PROJECT,
                listOf(
                    RecoveryApiFixture.input().replace(CHAT_PERSONAL, CHAT_IN_PROJECT),
                    output(CHAT_IN_PROJECT, "[Review purchase]($approval)"),
                    RecoveryApiFixture.failure("invalid_credentials", seq = 3)
                        .replace(CHAT_PERSONAL, CHAT_IN_PROJECT),
                ),
            )
            api.commandResponse = { request ->
                when (request.path) {
                    "/api/wallet/connect/status" -> {
                        val ready = if (verifying.get()) verificationReady else statusReady
                        check(ready.await(25, TimeUnit.SECONDS))
                        jsonResponse(authorized)
                    }
                    "/api/wallet/spend/status" -> jsonResponse("""{"status":"unavailable"}""")
                    else -> null
                }
            }
            app.chatService = api.service
            app.recoveryService =
                object : AssistantRecoveryService by api.service {
                    override suspend fun userModels(): UserModels {
                        recoveryReady.await()
                        return UserModels(UserModelsPreference(null, null, emptyMap()), emptyList())
                    }
                }
            app.composerService =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun observeInput(threadId: String, eventId: String) =
                        InputObservation(threadId, eventId, null)

                    override suspend fun sendInput(request: SendRequestVariant1) =
                        AcceptedInput(checkNotNull(request.threadId))
                }
            auth.state.value = testAuthenticationState(user = "conversation-cards-$suffix")

            val checking = app.getString(R.string.chat_remote_checking)
            val loading = app.getString(R.string.recovery_loading)
            val continueLabel = app.getString(R.string.recovery_continue)
            fun text(value: String) = By.pkg(app.packageName).text(value)
            fun description(value: String) = By.pkg(app.packageName).desc(value)
            fun openChat(title: String) {
                device.awaitChatList(app)
                val row = By.pkg(app.packageName).clickable(true).hasChild(text(title))
                navigation.reveal(chatListRegion(app), row, requireFullAction = true).click()
            }
            fun action(label: String, enabled: Boolean = true): UiObject2 {
                var control: UiObject2? = null
                navigation.await(text(label)) { item ->
                    control = generateSequence(item) { it.parent }.firstOrNull {
                        it.className == "android.widget.Button" &&
                            it.isEnabled == enabled &&
                            (!enabled || it.isClickable) &&
                            it.visibleBounds.height() >= (48 * app.resources.displayMetrics.density).toInt()
                    }
                    control != null
                }
                return checkNotNull(control)
            }

            ActivityScenario.launch(MainActivity::class.java).use {
                try {
                    openChat(readChat)
                    navigation.await(description(checking))
                    navigation.await(description(loading))
                    check(!device.hasObject(text(checking)) && !device.hasObject(text(loading)))
                    ScreenshotCapture.capture("first-read-$suffix.png")

                    if (suffix == "light") {
                        statusReady.countDown()
                        recoveryReady.complete(Unit)
                        val button = action(continueLabel)
                        verifying.set(true)
                        button.click()
                        navigation.await(text(checking))
                        action(continueLabel, enabled = false)
                        check(!device.hasObject(description(checking)))
                        ScreenshotCapture.capture("link-checking-light.png")
                    }

                    navigation.await(description(app.getString(R.string.back))).click()
                    openChat(copyChat)
                    navigation.await(text(app.getString(R.string.handoff_wallet_check_failed)))
                    action(app.getString(R.string.handoff_wallet_open_link))
                    navigation.await(text(app.getString(R.string.run_failure_invalid_credentials_description)))
                    action(app.getString(R.string.recovery_open_model_accounts))
                    ScreenshotCapture.capture("card-copy-$suffix.png")
                } catch (error: Throwable) {
                    runCatching {
                        takeScreenshot().writeToTestStorage("failure-$suffix.png")
                        val hierarchy = app.cacheDir.resolve("conversation-cards-$suffix.xml")
                        device.dumpWindowHierarchy(hierarchy)
                        TestStorage().openOutputFile("failure-$suffix.xml").use { output ->
                            hierarchy.inputStream().use { it.copyTo(output) }
                        }
                    }.exceptionOrNull()?.let(error::addSuppressed)
                    throw error
                } finally {
                    statusReady.countDown()
                    verificationReady.countDown()
                    recoveryReady.complete(Unit)
                }
            }
        }
    }

    private fun shell(command: String) = device.executeShellCommand(command).trim()

    private fun restoreSetting(namespace: String, name: String, value: String) {
        if (value.toFloatOrNull() == null) shell("settings delete $namespace $name")
        else shell("settings put $namespace $name $value")
    }
}

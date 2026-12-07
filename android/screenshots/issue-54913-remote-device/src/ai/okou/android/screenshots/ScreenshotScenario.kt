package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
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
    fun remoteDeviceApprovalUsesTheChatCardAndCanonicalGrant() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalChats = app.chatService
        val originalPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val deviceId = "11111111-1111-4111-8111-222222222222"
        val actionId = "33333333-3333-4333-8333-222222222222"
        val name = "Studio desktop"
        val reason = "Open the design file on the studio desktop."
        val approval =
            "/chats/$CHAT_PERSONAL?remoteDeviceApproval=$deviceId&actionId=$actionId" +
                "&reason=Open+the+design+file+on+the+studio+desktop%2E"
        val grants = AtomicInteger()
        fixture.historyReply = "I need temporary access to your remote device.\n\n$approval"
        fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/remote-devices/directory" ->
                    jsonResponse(
                        """{"devices":[{"id":"$deviceId","displayName":"$name","accessAllowed":false,"accessExpiresAt":null,"connections":[]}]}""",
                    )
                "/api/chat-threads/$CHAT_PERSONAL/remote-device-approval" -> {
                    assertEquals("POST", request.method)
                    val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    assertEquals(deviceId, body["deviceId"]?.jsonPrimitive?.content)
                    grants.incrementAndGet()
                    jsonResponse(
                        """{"id":"$deviceId","displayName":"$name","accessAllowed":true,"accessExpiresAt":"2026-12-08T01:00:00Z"}""",
                    )
                }
                else -> null
            }
        }
        app.chatService = fixture.service
        authentication.state.value = testAuthenticationState()
        val device = UiDevice.getInstance(instrumentation)
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            activity = ActivityScenario.launch(MainActivity::class.java)
            fun text(value: String) =
                checkNotNull(
                    device.wait(Until.findObject(By.pkg(app.packageName).text(value)), 10_000),
                ) {
                    "Expected to see \"$value\" in the Android app"
                }
            device.awaitChatList(app)
            text("Personal chat").click()
            text(name)
            text(reason)
            val allow = text(app.getString(R.string.chat_remote_allow))
            check(allow.isEnabled)
            text(app.getString(R.string.settings_cancel))
            ScreenshotCapture.capture("remote-device-request.png")
            allow.click()
            text(app.getString(R.string.chat_remote_allowed))
            assertEquals(1, grants.get())
            ScreenshotCapture.capture("remote-device-allowed.png")
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { activity?.close() },
                    fixture::close,
                    cache::restore,
                    { app.restoreApiPreferences(originalPreferences) },
                    { app.chatService = originalChats },
                    { authentication.state.value = originalAuth },
                )) {
                runCatching(cleanup).exceptionOrNull()?.let(failures::add)
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

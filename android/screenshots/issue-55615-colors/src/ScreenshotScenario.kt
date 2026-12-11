package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.awaitChatList
import ai.okou.android.chat.BrowserUserActionFixture
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.browserInputLink
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import android.app.UiModeManager
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import okhttp3.mockwebserver.MockResponse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)
    private val mailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"

    @Test
    fun lightActionStatuses() = capture("light", UiModeManager.MODE_NIGHT_NO)

    @Test
    fun darkActionStatuses() = capture("dark", UiModeManager.MODE_NIGHT_YES)

    private fun capture(appearance: String, nightMode: Int) {
        val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val originalMode = mode.nightMode
        val authentication = app.authentication as TestAuthentication
        val originalAuthentication = authentication.state.value
        val originalChats = app.chatService
        val originalRealtime = app.realtimeService
        val originalPreferences = app.initialPreferences
        val savedPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        BrowserUserActionFixture(simulateHistory = false).use { api ->
            val realtime = TestRealtimeService()
            val chats = api.composer.chats
            val browserCommand = chats.commandResponse
            chats.historyReply = "$browserInputLink\n\n/mail/drafts/$mailId"
            chats.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/mail/drafts/$mailId") {
                    bouncedDraft()
                } else {
                    browserCommand(request)
                }
            }
            try {
                instrumentation.uiAutomation.adoptShellPermissionIdentity(
                    "android.permission.MODIFY_DAY_NIGHT_MODE",
                )
                mode.nightMode = nightMode
                app.restoreApiPreferences(emptyMap())
                app.initialPreferences = testPreferences()
                app.chatService = api.composer.service
                app.realtimeService = realtime
                authentication.state.value = testAuthenticationState()
                api.readFailure = MockResponse().setResponseCode(422)
                ActivityScenario.launch(MainActivity::class.java).use {
                    try {
                        device.awaitChatList(app)
                        tap("Personal chat")
                        await(R.string.chat_remote_check_failed)
                        navigation.await(By.pkg(app.packageName).textContains("Bounced"))
                        val expectedNightMode =
                            if (nightMode == UiModeManager.MODE_NIGHT_YES)
                                Configuration.UI_MODE_NIGHT_YES
                            else Configuration.UI_MODE_NIGHT_NO
                        check(
                            app.resources.configuration.uiMode and
                                Configuration.UI_MODE_NIGHT_MASK == expectedNightMode,
                        )
                        ScreenshotCapture.capture("$appearance-read.png")

                        api.readFailure = null
                        api.cancel = { MockResponse().setResponseCode(400) }
                        realtime.invalidate(ChatChanges(browserUserActionThreads = setOf(CHAT_PERSONAL)))
                        tap(app.getString(R.string.settings_cancel))
                        await(R.string.browser_input_write_failed)
                        ScreenshotCapture.capture("$appearance-rejected.png")

                        api.cancel = { MockResponse().setResponseCode(503) }
                        tap(app.getString(R.string.settings_cancel))
                        await(R.string.browser_input_write_unconfirmed)
                        action(app.getString(R.string.banking_check))
                        ScreenshotCapture.capture("$appearance-unconfirmed.png")

                        api.readFailure = MockResponse().setResponseCode(410)
                        tap(app.getString(R.string.banking_check))
                        await(R.string.browser_input_expired)
                        ScreenshotCapture.capture("$appearance-expired.png")
                    } catch (failure: Throwable) {
                        runCatching {
                            ScreenshotCapture.capture("$appearance-failure.png")
                            TestStorage().openOutputFile("$appearance-failure.xml").use {
                                device.dumpWindowHierarchy(it)
                            }
                        }.exceptionOrNull()?.let(failure::addSuppressed)
                        throw failure
                    }
                }
            } finally {
                app.chatService = originalChats
                app.realtimeService = originalRealtime
                app.initialPreferences = originalPreferences
                app.restoreApiPreferences(savedPreferences)
                authentication.state.value = originalAuthentication
                try {
                    mode.nightMode = originalMode
                } finally {
                    instrumentation.uiAutomation.dropShellPermissionIdentity()
                    cache.restore()
                }
            }
        }
    }

    private fun bouncedDraft() = jsonResponse(
        """{"mailDraftId":"$mailId","mailDraft":{
          "from":"sender@example.test","to":["recipient@example.test"],"cc":[],"bcc":[],
          "subject":"Release follow-up","body":"Delivery update","status":"sent",
          "detailAvailable":true,"attachments":[],"provider":"gmail",
          "bounces":[{"recipient":"recipient@example.test","reason":"mailbox_full","bouncedAt":"2026-12-10T12:00:00.000Z"}]
        }}""",
    )

    private fun await(label: Int) =
        navigation.await(By.pkg(app.packageName).text(app.getString(label)))

    private fun action(label: String): UiObject2 {
        val target = navigation.await(By.pkg(app.packageName).text(label)) {
            clickableAncestor(it) != null
        }
        return checkNotNull(clickableAncestor(target))
    }

    private fun clickableAncestor(label: UiObject2): UiObject2? {
        val minimumHeight = (48 * app.resources.displayMetrics.density).toInt()
        return generateSequence(label) { it.parent }.firstOrNull {
            it.isClickable && it.isEnabled && it.visibleBounds.height() >= minimumHeight
        }
    }

    private fun tap(label: String) = action(label).click()
}

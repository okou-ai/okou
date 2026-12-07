package ai.okou.android.screenshots

import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.openChatListSettings
import ai.okou.android.push.AndroidPushPayload
import ai.okou.android.push.AndroidPushRunStatus
import ai.okou.android.push.OkouFirebaseMessagingService
import ai.okou.android.push.PushNotificationRenderer
import ai.okou.android.push.PushRegistrationState
import ai.okou.android.testAuthenticationState
import android.Manifest
import android.app.NotificationManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication

    @Test
    fun pushDiagnosticsWithAndWithoutObservedEvents() {
        val auth = app.authentication as TestAuthentication
        val previousAuth = auth.state.value
        val previousService = app.chatService
        val manager = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val fixtureState =
            testAuthenticationState(user = "capture-user", session = "capture-session")
        val session = requireNotNull(fixtureState.session)
        instrumentation.uiAutomation.grantRuntimePermission(
            app.packageName,
            Manifest.permission.POST_NOTIFICATIONS,
        )
        PushNotificationRenderer.ensureChatRunsChannel(app)

        ChatListApiFixture().use { fixture ->
            SettingsApiFixture(fixture).enabledFeatureSwitches = listOf("_debug")
            app.chatService = fixture.service
            auth.state.value = fixtureState
            try {
                ActivityScenario.launch(MainActivity::class.java).use {
                    device.awaitChatList(app)
                    device.openChatListSettings(app)
                    openDeveloperOptions()
                    awaitText(R.string.settings_developer_build_commit)
                    awaitText(R.string.settings_push_diagnostics)
                    awaitText(R.string.settings_push_diagnostics_registration)
                    awaitText(R.string.settings_push_diagnostics_receipt)
                    await(
                        By.pkg(app.packageName).textContains(
                            app.getString(
                                R.string.settings_push_diagnostics_channel,
                                app.getString(R.string.settings_notifications_on),
                            ),
                        ),
                    )
                    check(
                        device.wait(
                            Until.hasObject(label(R.string.settings_push_diagnostics_no_event)),
                            10_000,
                        ),
                    )
                    check(
                        device.findObjects(label(R.string.settings_push_diagnostics_no_event)).size ==
                            2,
                    )
                    ScreenshotCapture.capture("push-diagnostics-empty.png")

                    app.pushDiagnostics.recordRegistration(
                        session,
                        PushRegistrationState.Registered("capture-installation", 1L),
                    )
                    val payload =
                        AndroidPushPayload(
                            version = 1,
                            userId = session.userId,
                            workspaceId = "org-b",
                            threadId = "capture-thread",
                            runId = "capture-run",
                            status = AndroidPushRunStatus.Completed,
                            notificationId = "capture-run:completed",
                            title = "Okou",
                            body = "Screenshot fixture",
                        )
                    check(runBlocking { OkouFirebaseMessagingService.handleRunNotification(app, payload) })
                    manager.cancelAll()
                    awaitDetail(R.string.settings_push_diagnostics_registered)
                    awaitDetail(R.string.settings_push_diagnostics_posted)
                    ScreenshotCapture.capture("push-diagnostics-posted.png")
                }
            } finally {
                manager.cancelAll()
                auth.state.value = previousAuth
                app.chatService = previousService
            }
        }
    }

    private fun openDeveloperOptions() {
        val selector = label(R.string.settings_developer_options)
        repeat(7) {
            device.wait(Until.findObject(selector), 1_500)?.let { entry ->
                entry.click()
                return
            }
            val x = device.displayWidth / 2
            device.swipe(x, device.displayHeight * 4 / 5, x, device.displayHeight / 3, 24)
        }
        await(selector).click()
    }

    private fun label(id: Int): BySelector = By.pkg(app.packageName).text(app.getString(id))

    private fun awaitText(id: Int) = await(label(id))

    private fun awaitDetail(id: Int) =
        await(By.pkg(app.packageName).textContains(app.getString(id)))

    private fun await(selector: BySelector) =
        checkNotNull(device.wait(Until.findObject(selector), 10_000)) {
            "Expected native control: $selector"
        }
}

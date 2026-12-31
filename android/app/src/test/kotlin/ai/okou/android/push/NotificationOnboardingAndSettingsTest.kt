package ai.okou.android.push

import ai.okou.android.*
import ai.okou.android.auth.NativeSession
import android.Manifest
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h731dp-notnight",
    application = ComposerRootApplication::class,
)
internal class NotificationOnboardingAndSettingsTest : ComposeRuleFixture {
    @get:Rule override val compose = createEmptyComposeRule()
    @get:Rule val temporary = TemporaryFolder()
    private val app: ComposerRootApplication
        get() = ApplicationProvider.getApplicationContext()

    private val pushJob = SupervisorJob()

    @After
    fun closeFixture() {
        app.contextGate.countDown()
        app.sendGate.countDown()
        app.pushRegistrarOverride = null
        runAllCleanups(
            { runBlocking { cancelAndJoinFixtureJobs(listOf(pushJob)) } },
            { runBlocking { withTimeout(5_000) { checkNotNull(app.journalStore).close() } } },
            { app.fixture.close() },
            { app.cacheSnapshot.restore() },
        )
    }

    private fun settleUi() {
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun installPushRegistrar(
        available: () -> Boolean = { true },
        applicationId: PushApplicationId? = PushApplicationId.AI_OKOU_ANDROID_DEBUG,
        notificationsEnabled: () -> Boolean = { false },
        denyPostNotifications: Boolean = false,
        onRegister: () -> Unit = {},
        tokenProvider: PushTokenProvider? = null,
    ): AndroidPushRegistrar {
        if (denyPostNotifications)
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val scope = CoroutineScope(pushJob + Dispatchers.IO)
        val store =
            AndroidPushStore.create(scope, { "install-test" }) {
                temporary.newFolder().resolve("push-onboarding.preferences_pb")
            }
        val provider =
            tokenProvider
                ?: object : PushTokenProvider {
                    override suspend fun isAvailable(): Boolean = available()

                    override suspend fun fetchToken(): PushTokenResult =
                        if (available()) PushTokenResult.Available("fcm-token")
                        else PushTokenResult.Unavailable
                }
        val registrar =
            AndroidPushRegistrar(
                authentication = app.authentication,
                updatesRequired = app.updates.required,
                store = store,
                service =
                    object : TestAndroidPushService() {
                        override suspend fun register(
                            session: NativeSession,
                            request: PushRegistrationRequest,
                        ) {
                            onRegister()
                        }
                    },
                tokenProvider = provider,
                apiOrigin = "https://api.okou.ai",
                applicationId = applicationId,
                notificationsEnabled = notificationsEnabled,
                ensureChannel = {},
                scope = scope,
            )
        app.pushRegistrarOverride = registrar
        return registrar
    }

    private fun waitNode(matcher: SemanticsMatcher) = waitMainIdle(5_000) { hasAny(matcher) }

    private fun withMainActivity(
        onFinally: () -> Unit = {},
        block: (ActivityScenario<MainActivity>) -> Unit,
    ) {
        app.contextGate.countDown()
        app.sendGate.countDown()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            block(scenario)
        } finally {
            try {
                onFinally()
            } finally {
                scenario.close()
            }
        }
    }

    private fun typeMessageUntilSendReady(text: String, openNewChat: Boolean = false) {
        if (openNewChat) {
            waitNode(hasText("New Message"))
            text("New Message").performClick()
        } else {
            waitNode(hasSetTextAction())
        }
        node(hasSetTextAction()).performTextInput(text)
        waitNode(hasContentDescription("Send") and isEnabled())
    }

    private fun tapSend() {
        desc("Send").performClick()
    }

    private fun ActivityScenario<MainActivity>.awaitPermissionRequested(): Any? {
        var captured: Any? = null
        waitMainIdle(5_000) {
            var requested = false
            onActivity { activity ->
                val request = shadowOf(activity).lastRequestedPermission
                captured = request
                requested =
                    request != null &&
                        Manifest.permission.POST_NOTIFICATIONS in request.requestedPermissions
            }
            requested
        }
        return captured
    }

    private fun ActivityScenario<MainActivity>.assertNoPermissionRequested() {
        onActivity { activity -> assertNull(shadowOf(activity).lastRequestedPermission) }
    }

    @Test
    fun scrollingReusesNotificationStatusUntilResumeOrANewSettingsVisit() {
        val enabled = AtomicBoolean(false)
        var uiReads = 0
        installPushRegistrar(
            notificationsEnabled = {
                // The registrar also checks permission on its background sync worker.
                if (Looper.getMainLooper().isCurrentThread) uiReads++
                enabled.get()
            },
        )
        withMainActivity { scenario ->
            waitNode(hasContentDescription("Settings"))
            compose.openChatListSettings()
            text("Credit balance").assertIsDisplayed()
            assertEquals(0, uiReads)
            compose.settingsRow("Notifications").assert(hasText("Off"))
            assertEquals(1, uiReads)

            node(hasScrollToIndexAction()).performScrollToIndex(0)
            text("Notifications").assertDoesNotExist()
            compose.settingsRow("Notifications").assert(hasText("Off"))
            assertEquals(1, uiReads)

            scenario.moveToState(Lifecycle.State.STARTED)
            enabled.set(true)
            scenario.moveToState(Lifecycle.State.RESUMED)
            text("Notifications").assert(hasText("On"))

            clickBack()
            waitNode(hasContentDescription("Settings"))
            enabled.set(false)
            compose.openChatListSettings()
            compose.settingsRow("Notifications").assert(hasText("Off"))
        }
    }

    @Test
    fun firstAcceptedSendPromptsPostNotificationsAtMostOnceAndNeverOnColdLaunch() {
        val registrar = installPushRegistrar(denyPostNotifications = true)
        withMainActivity { scenario ->
            waitNode(hasText("New Message"))
            // Cold launch must never prompt for POST_NOTIFICATIONS.
            assertFalse(registrar.permissionPrompted.value)
            scenario.assertNoPermissionRequested()
            // Rejected send must never prompt for POST_NOTIFICATIONS.
            app.fixture.rejectSend = true
            typeMessageUntilSendReady("Rejected message", openNewChat = true)
            tapSend()
            waitMainIdle(5_000) {
                app.fixture.requests.any {
                    it.method == "POST" && it.requestUrl?.encodedPath == "/api/chat/events"
                }
            }
            waitNode(hasContentDescription("Send") and isEnabled())
            settleUi()
            assertFalse(registrar.permissionPrompted.value)
            scenario.assertNoPermissionRequested()
            // First accepted message requests POST_NOTIFICATIONS once.
            app.fixture.rejectSend = false
            tapSend()
            waitMainIdle(5_000) { registrar.permissionPrompted.value }
            val firstPermissionRequest = scenario.awaitPermissionRequested()
            // Second accepted send must not re-prompt.
            typeMessageUntilSendReady("Second message")
            tapSend()
            waitMainIdle(5_000) { app.fixture.inputs.size >= 2 }
            settleUi()
            scenario.onActivity { activity ->
                assertSame(firstPermissionRequest, shadowOf(activity).lastRequestedPermission)
            }
        }
    }

    @Test
    fun acceptedSendDoesNotPromptWhenPushIsUnavailable() {
        val registrar =
            installPushRegistrar(
                available = { false },
                applicationId = null,
                denyPostNotifications = true,
            )
        withMainActivity { scenario ->
            typeMessageUntilSendReady("No GMS send", openNewChat = true)
            tapSend()
            waitMainIdle(5_000) { app.fixture.inputs.isNotEmpty() }
            settleUi()
            assertFalse(registrar.permissionPrompted.value)
            scenario.assertNoPermissionRequested()
        }
    }
}

class NotificationSettingStatusTest {
    @Test
    fun resolveNotificationSettingStatusCoversAllRegistrarStates() {
        val cases =
            listOf(
                Triple(false, PushRegistrationState.Idle, true) to
                    NotificationSettingStatus.Unavailable,
                Triple(true, PushRegistrationState.Unavailable, false) to
                    NotificationSettingStatus.Unavailable,
                Triple(true, PushRegistrationState.TransientFailure, true) to
                    NotificationSettingStatus.On,
                Triple(true, PushRegistrationState.PermissionDenied, false) to
                    NotificationSettingStatus.Off,
            )
        for ((input, expected) in cases) {
            val actual =
                resolveNotificationSettingStatus(
                    pushAvailable = input.first,
                    registrationState = input.second,
                    notificationsEnabled = input.third,
                )
            assertEquals(expected, actual)
        }
    }
}

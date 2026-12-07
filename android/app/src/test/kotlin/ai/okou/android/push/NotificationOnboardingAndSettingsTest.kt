package ai.okou.android.push

import ai.okou.android.ComposerRootApplication
import ai.okou.android.MainActivity
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.SettingsGroup
import ai.okou.android.TestAndroidPushService
import ai.okou.android.api.generated.RegisterAndroidPushRequest
import ai.okou.android.api.generated.RegisterAndroidPushRequestApplicationId
import ai.okou.android.auth.NativeSession
import android.Manifest
import android.app.NotificationManager
import android.content.res.Configuration
import android.os.LocaleList
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h731dp-notnight",
    application = ComposerRootApplication::class,
)
class NotificationOnboardingAndSettingsTest {
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val temporary = TemporaryFolder()

    private val app: ComposerRootApplication
        get() = ApplicationProvider.getApplicationContext()

    private var pushScope: CoroutineScope? = null

    @After
    fun closeFixture() {
        app.contextGate.countDown()
        app.sendGate.countDown()
        app.pushRegistrarOverride = null
        pushScope?.cancel()
        pushScope = null
        val failures = mutableListOf<Throwable>()
        for (cleanup in
            listOf<() -> Unit>(
                { runBlocking { checkNotNull(app.journalStore).close() } },
                { app.fixture.close() },
                { app.cacheSnapshot.restore() },
            )) {
            try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun waitUntilIdle(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun installPushRegistrar(
        available: () -> Boolean = { true },
        applicationId: RegisterAndroidPushRequestApplicationId? =
            RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
        notificationsEnabled: () -> Boolean,
        onRegister: () -> Unit = {},
        tokenProvider: PushTokenProvider? = null,
    ): AndroidPushRegistrar {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { pushScope = it }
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
                store = store,
                service =
                    object : TestAndroidPushService() {
                        override suspend fun register(
                            session: NativeSession,
                            request: RegisterAndroidPushRequest,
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

    @Test
    fun firstAcceptedSendPromptsPostNotificationsAtMostOnceAndNeverOnColdLaunch() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val registrar = installPushRegistrar(available = { true }, notificationsEnabled = { false })
        app.contextGate.countDown()
        app.sendGate.countDown()

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntilIdle {
                compose.onAllNodes(hasText("New chat")).fetchSemanticsNodes().isNotEmpty()
            }
            // Cold launch must never prompt for POST_NOTIFICATIONS.
            assertFalse(registrar.permissionPrompted.value)
            scenario.onActivity { activity ->
                assertNull(shadowOf(activity).lastRequestedPermission)
            }

            // Rejected send must never prompt for POST_NOTIFICATIONS.
            app.fixture.rejectSend = true
            compose.onNodeWithText("New chat").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("Rejected message")
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Send") and isEnabled())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("Send").performClick()
            waitUntilIdle {
                app.fixture.requests.any {
                    it.method == "POST" && it.requestUrl?.encodedPath == "/api/chat/events"
                }
            }
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Send") and isEnabled())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(registrar.permissionPrompted.value)
            scenario.onActivity { activity ->
                assertNull(shadowOf(activity).lastRequestedPermission)
            }

            // First accepted message requests POST_NOTIFICATIONS once.
            app.fixture.rejectSend = false
            compose.onNodeWithContentDescription("Send").performClick()

            waitUntilIdle { registrar.permissionPrompted.value }
            var firstPermissionRequest: Any? = null
            waitUntilIdle {
                var requested = false
                scenario.onActivity { activity ->
                    val request = shadowOf(activity).lastRequestedPermission
                    firstPermissionRequest = request
                    requested =
                        request != null &&
                            Manifest.permission.POST_NOTIFICATIONS in request.requestedPermissions
                }
                requested
            }

            // Second accepted send must not re-prompt.
            waitUntilIdle {
                compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasSetTextAction()).performTextInput("Second message")
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Send") and isEnabled())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("Send").performClick()
            waitUntilIdle { app.fixture.inputs.size >= 2 }
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            scenario.onActivity { activity ->
                assertSame(firstPermissionRequest, shadowOf(activity).lastRequestedPermission)
            }
        } finally {
            scenario.close()
        }
    }

    @Test
    fun acceptedSendDoesNotPromptWhenPushIsUnavailable() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val registrar =
            installPushRegistrar(
                available = { false },
                applicationId = null,
                notificationsEnabled = { false },
            )
        app.contextGate.countDown()
        app.sendGate.countDown()

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntilIdle {
                compose.onAllNodes(hasText("New chat")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("New chat").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("No GMS send")
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Send") and isEnabled())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("Send").performClick()
            waitUntilIdle { app.fixture.inputs.isNotEmpty() }
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(registrar.permissionPrompted.value)
            scenario.onActivity { activity ->
                assertNull(shadowOf(activity).lastRequestedPermission)
            }
        } finally {
            scenario.close()
        }
    }

    @Test
    fun settingsNotificationsRowRequestsPermissionThenOpensSystemSettingsAndRefreshesOnResume() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        var enabled = false
        var registrations = 0
        val registrar =
            installPushRegistrar(
                available = { true },
                notificationsEnabled = { enabled },
                onRegister = { registrations++ },
            )
        app.contextGate.countDown()
        app.sendGate.countDown()

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("More actions"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Settings").performClick()
            compose.onNodeWithText("Notifications").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Off").assertIsDisplayed()

            // First click while unprompted requests POST_NOTIFICATIONS runtime permission.
            compose.onNodeWithText("Notifications").performClick()
            waitUntilIdle {
                var requested = false
                scenario.onActivity { activity ->
                    val request = shadowOf(activity).lastRequestedPermission
                    requested =
                        request != null &&
                            Manifest.permission.POST_NOTIFICATIONS in request.requestedPermissions
                }
                requested
            }
            assertTrue(registrar.permissionPrompted.value)

            // Subsequent click after prompt without rationale opens Android notification settings.
            compose.onNodeWithText("Notifications").performClick()
            waitUntilIdle {
                var openedSettings = false
                scenario.onActivity { activity ->
                    val next = shadowOf(activity).nextStartedActivity
                    openedSettings =
                        next?.action == Settings.ACTION_APP_NOTIFICATION_SETTINGS &&
                            next.getStringExtra(Settings.EXTRA_APP_PACKAGE) == app.packageName
                }
                openedSettings
            }
            val nm = app.getSystemService(NotificationManager::class.java)
            assertTrue(
                nm.getNotificationChannel(PushNotificationRenderer.CHANNEL_ID_CHAT_RUNS) != null,
            )

            // Enabling notifications in system settings and resuming refreshes row to On and syncs.
            enabled = true
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitUntilIdle {
                compose.onAllNodes(hasText("On")).fetchSemanticsNodes().isNotEmpty()
            }
            waitUntilIdle { registrations >= 1 }

            // Recreating while Settings is open keeps On on the first frame without blinking Off.
            scenario.recreate()
            compose.onNodeWithText("Notifications").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("On").assertIsDisplayed()
        } finally {
            scenario.close()
        }
    }

    @Test
    @Config(sdk = [28])
    fun preAndroid13OpensSystemNotificationSettingsDirectlyWithoutRuntimePrompt() {
        val registrar = installPushRegistrar(available = { true }, notificationsEnabled = { false })
        app.contextGate.countDown()
        app.sendGate.countDown()

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("More actions"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Settings").performClick()
            compose.onNodeWithText("Notifications").performScrollTo().performClick()
            waitUntilIdle {
                var openedSettings = false
                scenario.onActivity { activity ->
                    val next = shadowOf(activity).nextStartedActivity
                    openedSettings =
                        next?.action == Settings.ACTION_APP_NOTIFICATION_SETTINGS &&
                            next.getStringExtra(Settings.EXTRA_APP_PACKAGE) == app.packageName
                }
                openedSettings
            }
            assertFalse(registrar.permissionPrompted.value)
        } finally {
            scenario.close()
        }
    }

    @Test
    fun stoppingActivityDuringPostSendCheckDoesNotBurnPermissionPrompted() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val firstCheckEntered = CompletableDeferred<Unit>()
        val releaseFirstCheck = CompletableDeferred<Boolean>()
        val holdNextCheck = AtomicBoolean(false)
        val registrar =
            installPushRegistrar(
                notificationsEnabled = { false },
                tokenProvider =
                    object : PushTokenProvider {
                        override suspend fun isAvailable(): Boolean {
                            return if (holdNextCheck.compareAndSet(true, false)) {
                                firstCheckEntered.complete(Unit)
                                releaseFirstCheck.await()
                            } else {
                                true
                            }
                        }

                        override suspend fun fetchToken(): PushTokenResult =
                            PushTokenResult.Available("fcm-token")
                    },
            )
        app.contextGate.countDown()
        app.sendGate.countDown()

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntilIdle {
                compose.onAllNodes(hasText("New chat")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("New chat").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("Backgrounded send")
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Send") and isEnabled())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            waitUntilIdle { registrar.state.value == PushRegistrationState.PermissionDenied }
            holdNextCheck.set(true)
            compose.onNodeWithContentDescription("Send").performClick()
            waitUntilIdle { firstCheckEntered.isCompleted }

            // Stop Activity while isPushAvailable() is suspended: repeatOnLifecycle(STARTED) must
            // cancel the automatic prompt.
            scenario.moveToState(Lifecycle.State.CREATED)
            releaseFirstCheck.complete(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(registrar.permissionPrompted.value)
            assertFalse(runBlocking { registrar.hasPromptedPermission() })
            scenario.onActivity { activity ->
                assertNull(shadowOf(activity).lastRequestedPermission)
            }

            // Returning to foreground and sending another message still shows the one-time prompt.
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitUntilIdle {
                compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasSetTextAction()).performTextInput("Foreground follow-up")
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Send") and isEnabled())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("Send").performClick()
            waitUntilIdle { registrar.permissionPrompted.value }
            waitUntilIdle {
                var requested = false
                scenario.onActivity { activity ->
                    val request = shadowOf(activity).lastRequestedPermission
                    requested =
                        request != null &&
                            Manifest.permission.POST_NOTIFICATIONS in request.requestedPermissions
                }
                requested
            }
        } finally {
            releaseFirstCheck.complete(false)
            scenario.close()
        }
    }

    @Test
    fun settingsRowUpdatesToUnavailableWhenPushTargetBecomesUnavailableOnNonGmsDevice() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val explanation = app.getString(R.string.settings_notifications_unavailable_detail)
        var playServicesAvailable = true
        val registrar =
            installPushRegistrar(
                available = { playServicesAvailable },
                notificationsEnabled = { false },
            )
        app.contextGate.countDown()
        app.sendGate.countDown()

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("More actions"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Settings").performClick()
            compose.onNodeWithText("Notifications").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Off").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText(explanation).assertDoesNotExist()

            // Play Services becomes unavailable before the next click: tapping updates row to
            // disabled Unavailable without launching permission or system settings.
            playServicesAvailable = false
            compose.onNodeWithText("Notifications").performClick()
            waitUntilIdle { !registrar.pushAvailable.value }
            waitUntilIdle {
                compose.onAllNodes(hasText("Unavailable")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Unavailable").assertIsNotEnabled()
            compose.onNodeWithText(explanation).assertIsDisplayed()
            scenario.onActivity { activity ->
                assertNull(shadowOf(activity).lastRequestedPermission)
                assertNull(shadowOf(activity).nextStartedActivity)
            }
        } finally {
            scenario.close()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationSettingsRowLayoutAndLocaleTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun notificationsRowStatesAndThemesNarrowWidthAndLargeFontRenderCleanly() {
        var clicks = 0
        compose.setContent {
            OkouTheme(dark = true) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 2f, fontScale = 2.0f),
                ) {
                    Box(Modifier.width(320.dp)) {
                        SettingsGroup {
                            NotificationsSettings(
                                status = NotificationSettingStatus.On,
                                onClick = { clicks++ },
                            )
                            NotificationsSettings(
                                status = NotificationSettingStatus.Unavailable,
                                onClick = { clicks += 100 },
                            )
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("On").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, clicks)
        compose.onNodeWithText("Unavailable").assertIsDisplayed().assertIsNotEnabled()
        compose
            .onNodeWithText("Push notifications require Google Play services.")
            .assertIsDisplayed()
        assertEquals(1, clicks)
    }

    @Test
    fun resolveNotificationSettingStatusCoversAllRegistrarStates() {
        assertEquals(
            NotificationSettingStatus.Unavailable,
            resolveNotificationSettingStatus(
                pushAvailable = false,
                registrationState = PushRegistrationState.Idle,
                notificationsEnabled = true,
            ),
        )
        assertEquals(
            NotificationSettingStatus.Unavailable,
            resolveNotificationSettingStatus(
                pushAvailable = true,
                registrationState = PushRegistrationState.Unavailable,
                notificationsEnabled = false,
            ),
        )
        assertEquals(
            NotificationSettingStatus.On,
            resolveNotificationSettingStatus(
                pushAvailable = true,
                registrationState = PushRegistrationState.TransientFailure,
                notificationsEnabled = true,
            ),
        )
        assertEquals(
            NotificationSettingStatus.Off,
            resolveNotificationSettingStatus(
                pushAvailable = true,
                registrationState = PushRegistrationState.PermissionDenied,
                notificationsEnabled = false,
            ),
        )
    }

    @Test
    fun notificationSettingsStringsAreLocalizedAcrossAllTwelveLocales() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val locales =
            listOf(
                "en-US",
                "zh-Hans",
                "zh-Hant",
                "de-DE",
                "es-ES",
                "fr-FR",
                "hi-IN",
                "id-ID",
                "it-IT",
                "ja-JP",
                "ko-KR",
                "pt-BR",
            )
        for (tag in locales) {
            val config =
                Configuration(context.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(tag))
                }
            val res = context.createConfigurationContext(config).resources
            val title = res.getString(R.string.settings_notifications)
            val on = res.getString(R.string.settings_notifications_on)
            val off = res.getString(R.string.settings_notifications_off)
            val unavailable = res.getString(R.string.settings_notifications_unavailable)
            val explanation = res.getString(R.string.settings_notifications_unavailable_detail)
            assertTrue(tag, title.isNotBlank())
            assertTrue(tag, on.isNotBlank())
            assertTrue(tag, off.isNotBlank())
            assertTrue(tag, unavailable.isNotBlank())
            assertTrue(tag, explanation.isNotBlank())
            assertEquals(tag, 3, setOf(on, off, unavailable).size)
        }
    }
}

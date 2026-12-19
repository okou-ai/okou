package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_AUTHORIZATION_URL
import ai.okou.android.CONNECTOR_FALLBACK_OAUTH_ATTEMPT
import ai.okou.android.CONNECTOR_OAUTH_ATTEMPT
import ai.okou.android.CONNECTOR_STRAVA_ACCOUNT
import ai.okou.android.CONNECTOR_STRAVA_MOBILE_URL
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.os.PatternMatcher
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.job
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class StravaNativeAuthorizerTest {
    @Test
    fun stravaAvailableAndLaunchTargetStravaPackageWithNonBrowserFlag() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertFalse(AndroidStravaNativeAuthorizer.isAvailable(activity))

            registerStravaHandler(activity)
            assertTrue(AndroidStravaNativeAuthorizer.isAvailable(activity))

            val url = CONNECTOR_STRAVA_MOBILE_URL.toHttpUrl()
            assertTrue(AndroidStravaNativeAuthorizer.launch(activity, url))
            val started = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, started.action)
            assertEquals(STRAVA_PACKAGE_NAME, started.`package`)
            assertEquals(CONNECTOR_STRAVA_MOBILE_URL, started.dataString)
            assertTrue((started.flags and Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER) != 0)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun stravaLaunchRejectsNonMobileOrUntrustedAuthorizationUrls() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            registerStravaHandler(activity)
            val rejectedUrls =
                listOf(
                    "https://www.strava.com/oauth/authorize?response_type=code&state=s",
                    "https://evil.example/oauth/mobile/authorize?response_type=code&state=s",
                    "https://www.strava.com/oauth/mobile/authorize?response_type=token&state=s",
                    "https://www.strava.com/oauth/mobile/authorize?response_type=code",
                    "https://www.strava.com/oauth/mobile/authorize?response_type=code&state=s#frag",
                )
            for (raw in rejectedUrls) {
                assertFalse(
                    "Expected rejection for $raw",
                    AndroidStravaNativeAuthorizer.launch(activity, raw.toHttpUrl()),
                )
            }
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun stravaUnavailableReturnsFalseAndDoesNotLaunchActivity() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertFalse(
                AndroidStravaNativeAuthorizer.launch(
                    activity,
                    CONNECTOR_STRAVA_MOBILE_URL.toHttpUrl(),
                ),
            )
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.destroy()
        }
    }

    private fun registerStravaHandler(context: Context) {
        val pm = shadowOf(context.packageManager)
        val component = ComponentName(STRAVA_PACKAGE_NAME, "$STRAVA_PACKAGE_NAME.OAuthActivity")
        pm.addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = component.packageName
                name = component.className
                exported = true
                applicationInfo = ApplicationInfo().apply { packageName = STRAVA_PACKAGE_NAME }
            },
        )
        pm.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("https")
                addDataAuthority("www.strava.com", null)
                addDataPath("/oauth/mobile/authorize", PatternMatcher.PATTERN_LITERAL)
            },
        )
    }
}

internal class StravaNativeModelTest : ConnectorModelTestFixture() {
    @Test
    fun stravaNativeAddCompletesViaAppLinkReturnAndReceipt() =
        withModel(
            "strava",
            includeStravaExample = true,
            configure = { it.enableAndroidStravaNative = true },
        ) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.StravaNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.StravaNative
            assertEquals(CONNECTOR_OAUTH_ATTEMPT, step.attemptId)
            assertEquals(CONNECTOR_STRAVA_MOBILE_URL, step.url.toString())
            assertEquals(
                listOf("strava" to "android"),
                fixture.oauthStartNativeAuthorizations.toList(),
            )

            val launchedUrl = AtomicReference<HttpUrl>()
            model.openStravaNative(step.attemptId) { url ->
                launchedUrl.set(url)
                true
            }
            assertEquals(CONNECTOR_STRAVA_MOBILE_URL, launchedUrl.get()?.toString())
            assertTrue(requireNotNull(model.uiState.value.action).browserOpened)

            fixture.authorizeStrava()
            assertTrue(model.onNativeAuthorizationReturn(step.attemptId))
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_STRAVA_ACCOUNT, authorized.action?.target?.connectionId)
            assertTrue(requireNotNull(authorized.action).addedAccount)
        }

    @Test
    fun stravaNativeReconnectCompletesViaAppLinkReturnForExistingAccount() =
        withModel(
            "strava",
            includeStravaExample = true,
            configure = {
                it.enableAndroidStravaNative = true
                it.seedStravaReconnectAccount()
            },
        ) { fixture, model ->
            model.startAuthorization(CONNECTOR_STRAVA_ACCOUNT, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.StravaNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.StravaNative
            model.openStravaNative(step.attemptId) { true }

            fixture.authorizeStrava()
            assertTrue(model.onNativeAuthorizationReturn(step.attemptId))
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_STRAVA_ACCOUNT, authorized.action?.target?.connectionId)
            assertFalse(requireNotNull(authorized.action).addedAccount)
        }

    @Test
    fun stravaNativeLaunchFailureFallsBackToFreshBrowserAttemptWithoutReverifyingAgain() {
        val reverifyCalls = AtomicInteger()
        withModel(
            "strava",
            includeStravaExample = true,
            configure = {
                it.enableAndroidStravaNative = true
                it.onReverify = { reverifyCalls.incrementAndGet() }
            },
        ) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.StravaNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.StravaNative
            assertEquals(1, reverifyCalls.get())

            model.openStravaNative(step.attemptId) { false }
            val fallback = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.Browser &&
                    !it.action.browserOpened
            }
            val browserStep = fallback.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(1, reverifyCalls.get())
            assertEquals(
                listOf("strava" to "android", "strava" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )

            model.openBrowser { url ->
                assertEquals(CONNECTOR_AUTHORIZATION_URL, url.toString())
                true
            }
            fixture.authorizeStrava()
            assertTrue(model.onNativeAuthorizationReturn(browserStep.attemptId))
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_STRAVA_ACCOUNT, authorized.action?.target?.connectionId)
            assertTrue(requireNotNull(authorized.action).addedAccount)
        }
    }

    @Test
    fun unavailableStravaStartsBrowserDirectlyWithoutNativeNegotiation() =
        withModel(
            "strava",
            includeStravaExample = true,
            configure = { it.enableAndroidStravaNative = true },
        ) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap(), allowNativeApp = false)
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.Browser
            }
            val browserStep = pending.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(listOf("strava" to null), fixture.oauthStartNativeAuthorizations.toList())
        }

    @Test
    fun stravaNativeRejectsUntrustedUrlOrUnexpectedProviderPayload() {
        withModel(
            "strava",
            includeStravaExample = true,
            configure = {
                it.enableAndroidStravaNative = true
                it.stravaNativeAuthorizationUrlOverride =
                    "https://evil.example/oauth/mobile/authorize?response_type=code&state=s"
            },
        ) { _, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val failed = model.await { it.action?.busy == false && it.action.problem != null }
            assertEquals(ConnectorProblem.Failed, failed.action?.problem)
            assertNull(failed.action?.authorization)
        }

        withModel(
            "strava",
            includeStravaExample = true,
            configure = {
                it.enableAndroidStravaNative = true
                it.stravaNativeProviderOverride = "dropbox"
            },
        ) { _, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val failed = model.await { it.action?.busy == false && it.action.problem != null }
            assertEquals(ConnectorProblem.Failed, failed.action?.problem)
            assertNull(failed.action?.authorization)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class StravaNativeSheetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun sheetLaunchesStravaNativeAuthorizerOnceAndCompletesOnAppLinkReturn() {
        val launchCalls = AtomicInteger()
        val launchedUrl = AtomicReference<HttpUrl>()
        runSheetScenario(
            authorizer =
                FakeStravaNativeAuthorizer(
                    available = true,
                    onLaunch = { url ->
                        launchCalls.incrementAndGet()
                        launchedUrl.set(url)
                        true
                    },
                ),
        ) { fixture, model ->
            clickContinueToProvider()

            awaitCondition("Strava native app to launch once") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.StravaNative && action.browserOpened
            }
            assertEquals(1, launchCalls.get())
            assertEquals(CONNECTOR_STRAVA_MOBILE_URL, launchedUrl.get()?.toString())
            assertEquals(
                listOf("strava" to "android"),
                fixture.oauthStartNativeAuthorizations.toList(),
            )

            val step =
                model.uiState.value.action?.authorization as ConnectorAuthorization.StravaNative
            fixture.authorizeStrava()
            compose.runOnIdle { assertTrue(model.onNativeAuthorizationReturn(step.attemptId)) }
            awaitCondition("Strava native authorization to complete") {
                model.uiState.value.action?.result == ConnectorResult.Authorized
            }
            assertEquals(CONNECTOR_STRAVA_ACCOUNT, model.uiState.value.action?.target?.connectionId)
        }
    }

    @Test
    fun sheetFallsBackToFreshBrowserAttemptWhenStravaLaunchFails() {
        val launchCalls = AtomicInteger()
        runSheetScenario(
            authorizer =
                FakeStravaNativeAuthorizer(
                    available = true,
                    onLaunch = {
                        launchCalls.incrementAndGet()
                        false
                    },
                ),
        ) { fixture, model ->
            clickContinueToProvider()

            awaitCondition("fallback browser attempt after Strava launch failure") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.Browser &&
                    (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
            }
            assertEquals(1, launchCalls.get())
            val browserStep =
                model.uiState.value.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(
                listOf("strava" to "android", "strava" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
        }
    }

    @Test
    fun sheetSkipsStravaAvailabilityCheckForNonStravaConnector() {
        val availabilityChecks = AtomicInteger()
        val launchCalls = AtomicInteger()
        runSheetScenario(
            slug = "slack",
            authorizer =
                FakeStravaNativeAuthorizer(
                    onCheckAvailable = {
                        availabilityChecks.incrementAndGet()
                        true
                    },
                    onLaunch = {
                        launchCalls.incrementAndGet()
                        true
                    },
                ),
        ) { fixture, model ->
            clickContinueToProvider()

            awaitCondition("browser step to open directly for Slack") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.Browser &&
                    (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
            }
            assertEquals(0, availabilityChecks.get())
            assertEquals(0, launchCalls.get())
            assertEquals(listOf("slack" to null), fixture.oauthStartNativeAuthorizations.toList())
        }
    }

    private fun clickContinueToProvider() {
        val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
        compose
            .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
            .assertIsEnabled()
            .performClick()
    }

    private fun awaitCondition(description: String, predicate: () -> Boolean) {
        compose.waitUntil(description, 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.runOnIdle(predicate)
        }
    }

    private fun runSheetScenario(
        authorizer: StravaNativeAuthorizer,
        slug: String = "strava",
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture(includeStravaExample = true).use { fixture ->
            fixture.enableAndroidStravaNative = true
            val store = ViewModelStore()
            val model = compose.runOnUiThread {
                ViewModelProvider.create(
                        store,
                        viewModelFactory {
                            initializer {
                                ConnectorModel(fixture.service, { true }) {
                                    throw AssertionError("Unexpected session failure", it)
                                }
                            }
                        },
                    )[ConnectorModel::class]
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            try {
                compose.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(LocalStravaNativeAuthorizer provides authorizer) {
                            val state by model.uiState.collectAsState()
                            ConnectorAuthorizationSheet(
                                model = model,
                                service = state.detail.data?.entry?.name,
                                detail = state.detail,
                                account = null,
                                addingAccount = false,
                                canModify = state.canChangeAccounts,
                                action = state.action,
                                cancel = model::dismissAction,
                                readFeedback = remember { SnackbarHostState() },
                            )
                        }
                    }
                }
                compose.runOnIdle {
                    model.setOpen(true)
                    model.select(ConnectorTarget.Builtin(slug))
                }
                awaitCondition("$slug detail and accounts to load") {
                    val state = model.uiState.value
                    state.detail.data != null && state.accounts.data != null
                }
                exercise(fixture, model)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    compose.runOnUiThread { store.clear() }
                    compose.waitUntil("connector model cancellation to complete", 10_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }
}

private class FakeStravaNativeAuthorizer(
    private val available: Boolean = true,
    private val onCheckAvailable: (() -> Boolean)? = null,
    private val onLaunch: (HttpUrl) -> Boolean = { true },
) : StravaNativeAuthorizer {
    override fun isAvailable(context: Context): Boolean = onCheckAvailable?.invoke() ?: available

    override fun launch(context: Context, url: HttpUrl): Boolean = onLaunch(url)
}

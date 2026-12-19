package ai.okou.android.connectors

import ai.okou.android.CONNECTOR_AUTHORIZATION_URL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_FALLBACK_OAUTH_ATTEMPT
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.CONNECTOR_GOOGLE_NATIVE_CODE
import ai.okou.android.CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID
import ai.okou.android.CONNECTOR_GOOGLE_NATIVE_STATE
import ai.okou.android.CONNECTOR_OAUTH_ATTEMPT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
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
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal class GoogleNativeAuthorizationModelTest : ConnectorModelTestFixture() {
    @Test
    fun directGoogleNativeAuthorizationExchangesCodeViaCallbackAndConfirmsViaReceipt() =
        withModel("gmail", configure = { it.enableAndroidGoogleNative = true }) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
            assertEquals("oauth", step.methodId)
            assertEquals(CONNECTOR_OAUTH_ATTEMPT, step.attemptId)
            assertEquals(CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID, step.serverClientId)
            assertEquals(CONNECTOR_GOOGLE_NATIVE_STATE, step.state)
            assertTrue(model.beginGoogleNativeAuthorization(step.attemptId))
            assertFalse(model.beginGoogleNativeAuthorization(step.attemptId))

            model.completeGoogleNativeAuthorization(step.attemptId, CONNECTOR_GOOGLE_NATIVE_CODE)
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, authorized.action?.target?.connectionId)
            assertEquals(1, fixture.googleNativeCallbackRequests.size)
            val (slug, query) = fixture.googleNativeCallbackRequests.single()
            assertEquals("gmail", slug)
            assertEquals("json", query["responseMode"])
            assertEquals(CONNECTOR_GOOGLE_NATIVE_STATE, query["state"])
            assertEquals(CONNECTOR_GOOGLE_NATIVE_CODE, query["code"])
            assertTrue(fixture.oauthCompletionRequests.get() >= 1)
            assertEquals(
                ConnectorAccountStatus.Connected,
                authorized.account("gmail", CONNECTOR_GMAIL_ACCOUNT).status,
            )
        }

    @Test
    fun resolutionDeliveredWhilePausedStillCompletesGoogleNativeReconnect() =
        withModel(CONNECTOR_CALENDAR, configure = { it.enableAndroidGoogleNative = true }) {
            fixture,
            model ->
            model.startAuthorization(CONNECTOR_CALENDAR_SECONDARY, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
            assertTrue(model.beginGoogleNativeAuthorization(step.attemptId))

            // Simulate Activity stopping for Play Services resolution and delivering the result
            // before ON_RESUME runs.
            model.pause()
            model.completeGoogleNativeAuthorization(step.attemptId, CONNECTOR_GOOGLE_NATIVE_CODE)
            val authorized = model.awaitAuthorized()
            model.resume()
            assertEquals(CONNECTOR_CALENDAR_SECONDARY, authorized.action?.target?.connectionId)
            assertEquals(1, fixture.googleNativeCallbackRequests.size)
            assertEquals(
                ConnectorAccountStatus.Connected,
                authorized.account(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY).status,
            )
        }

    @Test
    fun cancelledGoogleNativeAuthorizationReturnsIdleRetryableStateWithoutBrowser() =
        withModel("gmail", configure = { it.enableAndroidGoogleNative = true }) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
            assertTrue(model.beginGoogleNativeAuthorization(step.attemptId))

            model.cancelGoogleNativeAuthorization(step.attemptId)
            val idle = model.await { it.action == null }
            assertTrue(idle.canChangeAccounts)
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
            assertEquals(0, fixture.oauthCompletionRequests.get())

            // Starting a retry works immediately.
            model.startAuthorization(null, "oauth", emptyMap())
            val retried = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNative
            }
            assertFalse(requireNotNull(retried.action).googleNativeLaunched)
            assertEquals(2, fixture.oauthStartRequests.get())
        }

    @Test
    fun unavailablePlayServicesStartsBrowserDirectlyWithoutNativeNegotiation() =
        withModel("gmail", configure = { it.enableAndroidGoogleNative = true }) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap(), allowGoogleNative = false)
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.Browser
            }
            val browserStep = pending.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(listOf("gmail" to null), fixture.oauthStartNativeAuthorizations.toList())
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
        }

    @Test
    fun nonGoogleConnectorOmitsNativeAppAuthorization() =
        withModel("slack", configure = { it.enableAndroidGoogleNative = true }) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.Browser
            }
            val browserStep = pending.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(listOf("slack" to null), fixture.oauthStartNativeAuthorizations.toList())
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
        }

    @Test
    fun fallbackToBrowserStartsFreshNonNativeAttemptWithoutReverifyingAgain() {
        val reverifyCalls = AtomicInteger()
        withModel(
            "gmail",
            configure = {
                it.enableAndroidGoogleNative = true
                it.onReverify = { reverifyCalls.incrementAndGet() }
            },
        ) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
            assertEquals(1, reverifyCalls.get())
            assertTrue(model.beginGoogleNativeAuthorization(step.attemptId))

            model.fallbackGoogleNativeToBrowser(step.attemptId)
            val fallback = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.Browser &&
                    !it.action.browserOpened &&
                    !it.action.googleNativeLaunched
            }
            val browserStep = fallback.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(1, reverifyCalls.get())
            assertEquals(
                listOf("gmail" to "android", "gmail" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )

            model.openBrowser { url ->
                assertEquals(CONNECTOR_AUTHORIZATION_URL, url.toString())
                true
            }
            fixture.authorizeGmail()
            assertTrue(model.onNativeAuthorizationReturn(browserStep.attemptId))
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, authorized.action?.target?.connectionId)
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
        }
    }

    @Test
    fun uncertainGoogleNativeCallbackRecoversViaVerificationReceipt() =
        withModel(
            "gmail",
            configure = {
                it.enableAndroidGoogleNative = true
                it.loseFirstGoogleNativeCallbackReply = true
            },
        ) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
            assertTrue(model.beginGoogleNativeAuthorization(step.attemptId))

            model.completeGoogleNativeAuthorization(step.attemptId, CONNECTOR_GOOGLE_NATIVE_CODE)
            val verifying = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNativeVerification &&
                    it.action.problem == ConnectorProblem.VerificationPending
            }
            assertEquals(
                step.attemptId,
                (verifying.action?.authorization as ConnectorAuthorization.GoogleNativeVerification)
                    .attemptId,
            )

            model.checkAuthorization()
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, authorized.action?.target?.connectionId)
            assertEquals(1, fixture.googleNativeCallbackRequests.size)
            assertTrue(fixture.oauthCompletionRequests.get() >= 1)
        }

    @Test
    fun uncertainGoogleNativeCallbackAfterStartDeadlineStillRecoversViaReceipt() {
        val clock = TestTimeSource()
        withModel(
            "gmail",
            configure = {
                it.enableAndroidGoogleNative = true
                it.loseFirstGoogleNativeCallbackReply = true
            },
            clock = clock,
        ) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
            assertTrue(model.beginGoogleNativeAuthorization(step.attemptId))

            val started = CountDownLatch(1)
            fixture.googleNativeCallbackStarted = started
            withLatch({ fixture.googleNativeCallbackReplyGate = it }) { gate ->
                model.completeGoogleNativeAuthorization(
                    step.attemptId,
                    CONNECTOR_GOOGLE_NATIVE_CODE,
                )
                started.awaitReady()
                // Advance past the 15-minute client start deadline while the server reply is in
                // flight and lost after commit.
                clock += 16.minutes
                gate.countDown()
            }
            val verifying = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNativeVerification &&
                    it.action.problem == ConnectorProblem.VerificationPending
            }
            assertEquals(
                step.attemptId,
                (verifying.action?.authorization as ConnectorAuthorization.GoogleNativeVerification)
                    .attemptId,
            )

            model.checkAuthorization()
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, authorized.action?.target?.connectionId)
            assertTrue(fixture.oauthCompletionRequests.get() >= 1)
        }
    }

    @Test
    fun definitiveGoogleNativeCallbackErrorClearsStepToRetryableErrorState() =
        withModel(
            "gmail",
            configure = {
                it.enableAndroidGoogleNative = true
                it.googleNativeCallbackErrorMessage =
                    "Authorize all requested access to connect this account for background use."
            },
        ) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
            assertTrue(model.beginGoogleNativeAuthorization(step.attemptId))

            model.completeGoogleNativeAuthorization(step.attemptId, CONNECTOR_GOOGLE_NATIVE_CODE)
            val failed = model.awaitProblem(ConnectorProblem.Failed)
            assertNull(failed.action?.authorization)
            assertFalse(requireNotNull(failed.action).googleNativeLaunched)
            assertTrue(failed.canChangeAccounts)
            assertEquals(0, fixture.oauthCompletionRequests.get())
        }

    @Test
    fun onResumeDuringPendingGoogleNativeDoesNotPollOauthCompletion() =
        withModel("gmail", configure = { it.enableAndroidGoogleNative = true }) { fixture, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val pending = model.await {
                it.action?.busy == false &&
                    it.action.authorization is ConnectorAuthorization.GoogleNative
            }
            val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
            assertTrue(model.beginGoogleNativeAuthorization(step.attemptId))

            model.pauseAndResume()
            assertEquals(0, fixture.oauthCompletionRequests.get())
            assertTrue(
                model.uiState.value.action?.authorization is ConnectorAuthorization.GoogleNative,
            )
            assertTrue(model.uiState.value.action?.googleNativeLaunched == true)
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class GoogleNativeAuthorizationSheetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun sheetLaunchesGoogleNativeAuthorizerOnceAndCompletesAuthorization() {
        val authorizeCalls = AtomicInteger()
        runSheetScenario(
            authorizer =
                FakeGoogleNativeAuthorizer(
                    onAuthorize = {
                        authorizeCalls.incrementAndGet()
                        GoogleNativeAuthOutcome.Authorized(CONNECTOR_GOOGLE_NATIVE_CODE)
                    },
                ),
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("google native authorization to complete") {
                model.uiState.value.action?.result == ConnectorResult.Authorized
            }
            assertEquals(1, authorizeCalls.get())
            assertEquals(1, fixture.googleNativeCallbackRequests.size)
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, model.uiState.value.action?.target?.connectionId)
        }
    }

    @Test
    fun sheetSkipsNativeNegotiationWhenPlayServicesUnavailable() {
        val authorizeCalls = AtomicInteger()
        runSheetScenario(
            authorizer =
                FakeGoogleNativeAuthorizer(
                    available = false,
                    onAuthorize = {
                        authorizeCalls.incrementAndGet()
                        GoogleNativeAuthOutcome.FallbackToBrowser
                    },
                ),
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("browser step to open directly when Play Services is unavailable") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.Browser &&
                    (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
            }
            assertEquals(0, authorizeCalls.get())
            assertEquals(listOf("gmail" to null), fixture.oauthStartNativeAuthorizations.toList())
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
        }
    }

    @Test
    fun sheetSkipsPlayServicesCheckAndNativeNegotiationForNonGoogleConnector() {
        val availabilityChecks = AtomicInteger()
        val authorizeCalls = AtomicInteger()
        runSheetScenario(
            slug = "slack",
            authorizer =
                FakeGoogleNativeAuthorizer(
                    onCheckAvailable = {
                        availabilityChecks.incrementAndGet()
                        true
                    },
                    onAuthorize = {
                        authorizeCalls.incrementAndGet()
                        GoogleNativeAuthOutcome.FallbackToBrowser
                    },
                ),
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("browser step to open directly for non-Google connector") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.Browser &&
                    (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
            }
            assertEquals(0, availabilityChecks.get())
            assertEquals(0, authorizeCalls.get())
            assertEquals(listOf("slack" to null), fixture.oauthStartNativeAuthorizations.toList())
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
        }
    }

    @Test
    fun sheetReturnsToRetryableFormOnGoogleNativeCancellationWithoutOpeningBrowser() {
        val authorizeCalls = AtomicInteger()
        runSheetScenario(
            authorizer =
                FakeGoogleNativeAuthorizer(
                    onAuthorize = {
                        authorizeCalls.incrementAndGet()
                        GoogleNativeAuthOutcome.Cancelled
                    },
                ),
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            val submit =
                compose.onNode(hasText("Continue to provider") and hasClickAction() and inActions)
            submit.assertIsEnabled().performClick()

            awaitCondition("google native cancellation to reset sheet") {
                authorizeCalls.get() == 1 && model.uiState.value.action == null
            }
            submit.assertIsEnabled()
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
            assertEquals(0, fixture.oauthCompletionRequests.get())
        }
    }

    @Test
    fun sheetFallsBackToFreshBrowserAttemptOnGoogleNativeFallbackOutcome() {
        val authorizeCalls = AtomicInteger()
        runSheetScenario(
            authorizer =
                FakeGoogleNativeAuthorizer(
                    onAuthorize = {
                        authorizeCalls.incrementAndGet()
                        GoogleNativeAuthOutcome.FallbackToBrowser
                    },
                ),
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("google native fallback to open browser step") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.Browser &&
                    (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
            }
            val browserStep =
                model.uiState.value.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(1, authorizeCalls.get())
            assertEquals(
                listOf("gmail" to "android", "gmail" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
        }
    }

    @Test
    fun sheetHandlesNeedsResolutionOkViaActivityResultRegistry() {
        val authorizeCalls = AtomicInteger()
        val parseCalls = AtomicInteger()
        val launchCalls = AtomicInteger()
        val resolutionRegistry = testActivityResultRegistry { requestCode ->
            launchCalls.incrementAndGet()
            dispatchResult(requestCode, Activity.RESULT_OK, Intent())
        }
        runSheetScenario(
            authorizer =
                FakeGoogleNativeAuthorizer(
                    onAuthorize = {
                        authorizeCalls.incrementAndGet()
                        GoogleNativeAuthOutcome.NeedsResolution(testIntentSender())
                    },
                    onParseResolution = { resultCode, _ ->
                        parseCalls.incrementAndGet()
                        if (resultCode == Activity.RESULT_OK) {
                            GoogleNativeAuthOutcome.Authorized(CONNECTOR_GOOGLE_NATIVE_CODE)
                        } else {
                            GoogleNativeAuthOutcome.Cancelled
                        }
                    },
                ),
            activityResultRegistry = resolutionRegistry,
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("google native authorization to complete") {
                model.uiState.value.action?.result == ConnectorResult.Authorized
            }
            assertEquals(1, authorizeCalls.get())
            assertEquals(1, launchCalls.get())
            assertEquals(1, parseCalls.get())
            assertEquals(1, fixture.googleNativeCallbackRequests.size)
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, model.uiState.value.action?.target?.connectionId)
        }
    }

    @Test
    fun sheetHandlesNeedsResolutionCancelViaActivityResultRegistry() {
        val parseCalls = AtomicInteger()
        val resolutionRegistry = testActivityResultRegistry { requestCode ->
            dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
        }
        runSheetScenario(
            authorizer =
                FakeGoogleNativeAuthorizer(
                    onAuthorize = { GoogleNativeAuthOutcome.NeedsResolution(testIntentSender()) },
                    onParseResolution = { _, _ ->
                        parseCalls.incrementAndGet()
                        GoogleNativeAuthOutcome.Cancelled
                    },
                ),
            activityResultRegistry = resolutionRegistry,
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            val submit =
                compose.onNode(hasText("Continue to provider") and hasClickAction() and inActions)
            submit.assertIsEnabled().performClick()

            awaitCondition("google native resolution cancellation to reset sheet") {
                parseCalls.get() == 1 && model.uiState.value.action == null
            }
            submit.assertIsEnabled()
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
            assertEquals(0, fixture.oauthCompletionRequests.get())
        }
    }

    @Test
    fun sheetFallsBackToBrowserWhenResolutionLaunchThrows() {
        val resolutionRegistry = testActivityResultRegistry { _ ->
            throw ActivityNotFoundException("Resolution unavailable")
        }
        runSheetScenario(
            authorizer =
                FakeGoogleNativeAuthorizer(
                    onAuthorize = { GoogleNativeAuthOutcome.NeedsResolution(testIntentSender()) },
                ),
            activityResultRegistry = resolutionRegistry,
        ) { fixture, model ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            compose
                .onNode(hasText("Continue to provider") and hasClickAction() and inActions)
                .assertIsEnabled()
                .performClick()

            awaitCondition("google native fallback to open browser step") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.Browser &&
                    (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
            }
            val browserStep =
                model.uiState.value.action?.authorization as ConnectorAuthorization.Browser
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(
                listOf("gmail" to "android", "gmail" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
        }
    }

    private fun testIntentSender() =
        PendingIntent.getActivity(
                compose.activity,
                0,
                Intent(compose.activity, ComponentActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
            .intentSender

    private fun testActivityResultRegistry(
        onLaunchRequest: ActivityResultRegistry.(Int) -> Unit,
    ): ActivityResultRegistry =
        object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                onLaunchRequest(requestCode)
            }
        }

    private fun awaitCondition(description: String, predicate: () -> Boolean) {
        compose.waitUntil(description, 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.runOnIdle(predicate)
        }
    }

    private fun runSheetScenario(
        authorizer: GoogleNativeAuthorizer,
        slug: String = "gmail",
        activityResultRegistry: ActivityResultRegistry? = null,
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture().use { fixture ->
            fixture.enableAndroidGoogleNative = true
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
                        val content: @Composable () -> Unit = {
                            CompositionLocalProvider(
                                LocalGoogleNativeAuthorizer provides authorizer,
                            ) {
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
                        if (activityResultRegistry != null) {
                            val registry = activityResultRegistry
                            val owner =
                                remember(registry) {
                                    object : ActivityResultRegistryOwner {
                                        override val activityResultRegistry:
                                            ActivityResultRegistry =
                                            registry
                                    }
                                }
                            CompositionLocalProvider(
                                LocalActivityResultRegistryOwner provides owner,
                                content = content,
                            )
                        } else {
                            content()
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

private class FakeGoogleNativeAuthorizer(
    private val available: Boolean = true,
    private val onCheckAvailable: (() -> Boolean)? = null,
    private val onAuthorize:
        suspend (ConnectorAuthorization.GoogleNative) -> GoogleNativeAuthOutcome,
    private val onParseResolution: (Int, Intent?) -> GoogleNativeAuthOutcome = { _, _ ->
        GoogleNativeAuthOutcome.Cancelled
    },
) : GoogleNativeAuthorizer {
    override fun isAvailable(context: Context): Boolean = onCheckAvailable?.invoke() ?: available

    override suspend fun authorize(
        context: Context,
        request: ConnectorAuthorization.GoogleNative,
    ): GoogleNativeAuthOutcome = onAuthorize(request)

    override fun parseResolutionResult(
        context: Context,
        resultCode: Int,
        data: Intent?,
    ): GoogleNativeAuthOutcome = onParseResolution(resultCode, data)
}

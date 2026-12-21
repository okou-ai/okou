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
import ai.okou.android.CONNECTOR_STRAVA_ACCOUNT
import ai.okou.android.CONNECTOR_STRAVA_MOBILE_URL
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.os.PatternMatcher
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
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
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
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

internal class NativeAuthorizationModelTest : ConnectorModelTestFixture() {
    @Test
    fun directGoogleNativeAuthorizationExchangesCodeViaCallbackAndConfirmsViaReceipt() =
        withGoogleNativeModel { fixture, model ->
            val step = model.startGoogleNative(begin = false)
            assertEquals("oauth", step.methodId)
            assertEquals(CONNECTOR_OAUTH_ATTEMPT, step.attemptId)
            assertEquals(CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID, step.serverClientId)
            assertEquals(CONNECTOR_GOOGLE_NATIVE_STATE, step.state)
            assertTrue("https://www.googleapis.com/auth/gmail.modify" in step.scopes)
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
        withGoogleNativeModel(slug = CONNECTOR_CALENDAR) { fixture, model ->
            val step = model.startGoogleNative(accountId = CONNECTOR_CALENDAR_SECONDARY)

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
        withGoogleNativeModel { fixture, model ->
            val step = model.startGoogleNative()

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
    fun fallbackToBrowserStartsFreshNonNativeAttemptWithoutReverifyingAgain() {
        val reverifyCalls = AtomicInteger()
        withGoogleNativeModel(
            configure = { it.onReverify = { reverifyCalls.incrementAndGet() } },
        ) { fixture, model ->
            val step = model.startGoogleNative()
            assertEquals(1, reverifyCalls.get())

            model.fallbackNativeToBrowser(step.attemptId)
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
    fun uncertainGoogleNativeCallbackAfterStartDeadlineStillRecoversViaReceipt() {
        val clock = TestTimeSource()
        withGoogleNativeModel(
            configure = { it.loseFirstGoogleNativeCallbackReply = true },
            clock = clock,
        ) { fixture, model ->
            val step = model.startGoogleNative()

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
            assertEquals(1, fixture.googleNativeCallbackRequests.size)
            assertTrue(fixture.oauthCompletionRequests.get() >= 1)
        }
    }

    @Test
    fun definitiveGoogleNativeCallbackErrorClearsStepToRetryableErrorState() =
        withGoogleNativeModel(
            configure = {
                it.googleNativeCallbackErrorMessage =
                    "Authorize all requested access to connect this account for background use."
            },
        ) { fixture, model ->
            val step = model.startGoogleNative()

            model.completeGoogleNativeAuthorization(step.attemptId, CONNECTOR_GOOGLE_NATIVE_CODE)
            val failed = model.awaitProblem(ConnectorProblem.Failed)
            assertNull(failed.action?.authorization)
            assertFalse(requireNotNull(failed.action).googleNativeLaunched)
            assertTrue(failed.canChangeAccounts)
            assertEquals(0, fixture.oauthCompletionRequests.get())
        }

    @Test
    fun onResumeDuringPendingGoogleNativeDoesNotPollOauthCompletion() =
        withGoogleNativeModel { fixture, model ->
            model.startGoogleNative()

            model.pauseAndResume()
            assertEquals(0, fixture.oauthCompletionRequests.get())
            assertTrue(
                model.uiState.value.action?.authorization is ConnectorAuthorization.GoogleNative,
            )
            assertTrue(model.uiState.value.action?.googleNativeLaunched == true)
        }

    private fun withGoogleNativeModel(
        slug: String = "gmail",
        configure: (ConnectorApiFixture) -> Unit = {},
        clock: TimeSource = TimeSource.Monotonic,
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        withModel(
            slug,
            configure = {
                it.enableAndroidGoogleNative = true
                configure(it)
            },
            clock = clock,
            exercise = exercise,
        )

    private suspend fun ConnectorModel.startGoogleNative(
        accountId: String? = null,
        begin: Boolean = true,
    ): ConnectorAuthorization.GoogleNative {
        startAuthorization(accountId, "oauth", emptyMap())
        val pending = await {
            it.action?.busy == false &&
                it.action.authorization is ConnectorAuthorization.GoogleNative
        }
        val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
        if (begin) assertTrue(beginGoogleNativeAuthorization(step.attemptId))
        return step
    }

    @Test
    fun stravaNativeAddCompletesViaAppLinkReturnAndReceipt() =
        withStravaNativeModel { fixture, model ->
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
        withStravaNativeModel(configure = { it.seedStravaReconnectAccount() }) { fixture, model ->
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
        withStravaNativeModel(
            configure = { it.onReverify = { reverifyCalls.incrementAndGet() } },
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
        withStravaNativeModel { fixture, model ->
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
        withStravaNativeModel(
            configure = {
                it.stravaNativeAuthorizationUrlOverride =
                    "https://evil.example/oauth/mobile/authorize?response_type=code&state=s"
            },
        ) { _, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val failed = model.await { it.action?.busy == false && it.action.problem != null }
            assertEquals(ConnectorProblem.Failed, failed.action?.problem)
            assertNull(failed.action?.authorization)
        }

        withStravaNativeModel(
            configure = { it.stravaNativeProviderOverride = "dropbox" },
        ) { _, model ->
            model.startAuthorization(null, "oauth", emptyMap())
            val failed = model.await { it.action?.busy == false && it.action.problem != null }
            assertEquals(ConnectorProblem.Failed, failed.action?.problem)
            assertNull(failed.action?.authorization)
        }
    }

    private fun withStravaNativeModel(
        configure: (ConnectorApiFixture) -> Unit = {},
        exercise: suspend (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) =
        withModel(
            "strava",
            includeStravaExample = true,
            configure = {
                it.enableAndroidStravaNative = true
                configure(it)
            },
            exercise = exercise,
        )
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class NativeAuthorizationSheetTest {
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
            clickContinueToProvider()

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
            clickContinueToProvider()

            val browserStep =
                awaitBrowserStep(
                    model,
                    "browser step to open directly when Play Services is unavailable",
                )
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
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
            clickContinueToProvider()

            val browserStep =
                awaitBrowserStep(model, "browser step to open directly for non-Google connector")
            assertEquals(CONNECTOR_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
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
            val submit = clickContinueToProvider()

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
            clickContinueToProvider()

            val browserStep = awaitBrowserStep(model, "google native fallback to open browser step")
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
    fun sheetLaunchesStravaNativeAuthorizerOnceAndCompletesOnAppLinkReturn() {
        val launchCalls = AtomicInteger()
        val launchedUrl = AtomicReference<HttpUrl>()
        runSheetScenario(
            stravaAuthorizer =
                FakeStravaNativeAuthorizer(
                    available = true,
                    onLaunch = { url ->
                        launchCalls.incrementAndGet()
                        launchedUrl.set(url)
                        true
                    },
                ),
            slug = "strava",
            includeStravaExample = true,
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
            stravaAuthorizer =
                FakeStravaNativeAuthorizer(
                    available = true,
                    onLaunch = {
                        launchCalls.incrementAndGet()
                        false
                    },
                ),
            slug = "strava",
            includeStravaExample = true,
        ) { fixture, model ->
            clickContinueToProvider()

            val browserStep =
                awaitBrowserStep(model, "fallback browser attempt after Strava launch failure")
            assertEquals(1, launchCalls.get())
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
            stravaAuthorizer =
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
            slug = "slack",
            includeStravaExample = true,
        ) { fixture, model ->
            clickContinueToProvider()

            awaitBrowserStep(model, "browser step to open directly for Slack")
            assertEquals(0, availabilityChecks.get())
            assertEquals(0, launchCalls.get())
            assertEquals(listOf("slack" to null), fixture.oauthStartNativeAuthorizations.toList())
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
            clickContinueToProvider()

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
            val submit = clickContinueToProvider()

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
            clickContinueToProvider()

            val browserStep = awaitBrowserStep(model, "google native fallback to open browser step")
            assertEquals(CONNECTOR_FALLBACK_OAUTH_ATTEMPT, browserStep.attemptId)
            assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
            assertEquals(
                listOf("gmail" to "android", "gmail" to null),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
            assertEquals(0, fixture.googleNativeCallbackRequests.size)
        }
    }

    private fun clickContinueToProvider() =
        compose
            .onNode(
                hasText("Continue to provider") and
                    hasClickAction() and
                    hasAnyAncestor(hasTestTag("connector-authorization-actions")),
            )
            .assertIsEnabled()
            .performClick()

    private fun awaitBrowserStep(
        model: ConnectorModel,
        description: String,
    ): ConnectorAuthorization.Browser {
        awaitCondition(description) {
            val action = model.uiState.value.action
            action?.authorization is ConnectorAuthorization.Browser &&
                (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
        }
        return model.uiState.value.action?.authorization as ConnectorAuthorization.Browser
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
        authorizer: GoogleNativeAuthorizer? = null,
        stravaAuthorizer: StravaNativeAuthorizer? = null,
        slug: String = "gmail",
        includeStravaExample: Boolean = false,
        activityResultRegistry: ActivityResultRegistry? = null,
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture(includeStravaExample = includeStravaExample).use { fixture ->
            fixture.enableAndroidGoogleNative = authorizer != null
            fixture.enableAndroidStravaNative = stravaAuthorizer != null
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
                        val locals = buildList {
                            if (authorizer != null) {
                                add(LocalGoogleNativeAuthorizer provides authorizer)
                            }
                            if (stravaAuthorizer != null) {
                                add(LocalStravaNativeAuthorizer provides stravaAuthorizer)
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
                                add(LocalActivityResultRegistryOwner provides owner)
                            }
                        }
                        CompositionLocalProvider(*locals.toTypedArray()) {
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

private class FakeStravaNativeAuthorizer(
    private val available: Boolean = true,
    private val onCheckAvailable: (() -> Boolean)? = null,
    private val onLaunch: (HttpUrl) -> Boolean = { true },
) : StravaNativeAuthorizer {
    override fun isAvailable(context: Context): Boolean = onCheckAvailable?.invoke() ?: available

    override fun launch(context: Context, url: HttpUrl): Boolean = onLaunch(url)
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

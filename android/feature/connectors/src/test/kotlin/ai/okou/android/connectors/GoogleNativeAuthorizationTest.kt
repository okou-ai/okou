package ai.okou.android.connectors

import ai.okou.android.*
import android.app.*
import android.content.*
import android.content.Context
import android.content.pm.*
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.*
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.*
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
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
            val (slug, query) = fixture.googleNativeCallbackRequests.single()
            assertEquals("gmail", slug)
            assertEquals(setOf("code", "state"), query.keys)
            assertEquals(CONNECTOR_GOOGLE_NATIVE_STATE, query["state"])
            assertEquals(CONNECTOR_GOOGLE_NATIVE_CODE, query["code"])
            assertTrue(fixture.oauthCompletionRequests.get() >= 1)
            val actualStatus = authorized.account("gmail", CONNECTOR_GMAIL_ACCOUNT).status
            assertEquals(ConnectorAccountStatus.Connected, actualStatus)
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
            val actual = authorized.account(CONNECTOR_CALENDAR, CONNECTOR_CALENDAR_SECONDARY).status
            assertEquals(ConnectorAccountStatus.Connected, actual)
        }

    @Test
    fun cancelledGoogleNativeAuthorizationReturnsIdleRetryableStateWithoutBrowser() =
        withGoogleNativeModel { fixture, model ->
            model.cancelGoogleNativeAuthorization(model.startGoogleNative().attemptId)
            assertTrue(model.await { it.action == null }.canChangeAccounts)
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
            val expected = listOf("gmail" to "android", "gmail" to null)
            assertEquals(expected, fixture.oauthStartNativeAuthorizations.toList())
            assertEquals(2, fixture.oauthProofHashes.distinct().size)

            model.openBrowser { url ->
                assertEquals(CONNECTOR_AUTHORIZATION_URL, url.toString())
                true
            }
            val ticket = "t".repeat(43)
            assertFalse(model.onNativeAuthorizationReturn(step.attemptId, ticket))
            assertTrue(model.onNativeAuthorizationReturn(browserStep.attemptId, ticket))
            val authorized = model.awaitAuthorized()
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, authorized.action?.target?.connectionId)
            assertEquals(listOf(ticket), fixture.oauthReturnTickets.toList())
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
        fun assertStartFails(configure: (ConnectorApiFixture) -> Unit) =
            withStravaNativeModel(configure = configure) { _, model ->
                model.startAuthorization(null, "oauth", emptyMap())
                val failed = model.await { it.action?.busy == false && it.action.problem != null }
                assertEquals(ConnectorProblem.Failed, failed.action?.problem)
                assertNull(failed.action?.authorization)
            }
        assertStartFails {
            it.stravaNativeAuthorizationUrlOverride =
                "https://evil.example/oauth/mobile/authorize?response_type=code&state=s"
        }
        assertStartFails { it.stravaNativeProviderOverride = "dropbox" }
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
        val authorizer =
            FakeGoogleNativeAuthorizer(
                onAuthorize = { GoogleNativeAuthOutcome.Authorized(CONNECTOR_GOOGLE_NATIVE_CODE) },
            )
        runSheetScenario(authorizer = authorizer) { fixture, model ->
            assertGoogleNativeAuthorized(fixture, model, authorizer)
        }
    }

    @Test
    fun sheetSkipsNativeNegotiationWhenPlayServicesUnavailable() {
        val authorizer = FakeGoogleNativeAuthorizer(available = false)
        runSheetScenario(authorizer = authorizer) { fixture, model ->
            assertBrowserFallback(fixture, model, listOf("gmail" to null))
            assertEquals(0, authorizer.authorizeCalls.get())
        }
    }

    @Test
    fun sheetUsesServerNegotiatedBrowserFlowForUnrelatedOAuthConnector() {
        val google = FakeGoogleNativeAuthorizer()
        val strava = FakeStravaNativeAuthorizer()
        runSheetScenario(authorizer = google, stravaAuthorizer = strava, slug = "slack") {
            fixture,
            model ->
            assertBrowserFallback(
                fixture,
                model,
                listOf("slack" to "android"),
                CONNECTOR_OAUTH_ATTEMPT,
            )
            assertEquals(1, google.checkCalls.get())
            assertEquals(0, google.authorizeCalls.get())
            assertEachCount(0, strava.checkCalls.get(), strava.launchCalls.get())
        }
    }

    @Test
    fun sheetCompletesGoogleNativeConsentForChromeExtension() {
        val scopes =
            listOf(
                "https://www.googleapis.com/auth/chromewebstore",
                "https://www.googleapis.com/auth/userinfo.email",
            )
        val authorizer =
            FakeGoogleNativeAuthorizer(
                onAuthorize = { GoogleNativeAuthOutcome.Authorized(CONNECTOR_GOOGLE_NATIVE_CODE) },
            )
        runSheetScenario(
            authorizer = authorizer,
            slug = "chrome-extension",
            extraGoogleNativeConnectors = mapOf("chrome-extension" to scopes),
        ) { fixture, model ->
            awaitCondition("chrome-extension native authorization to complete") {
                model.uiState.value.action?.result == ConnectorResult.Authorized
            }
            assertEquals(1, authorizer.checkCalls.get())
            assertEquals(1, authorizer.authorizeCalls.get())
            val request = checkNotNull(authorizer.lastRequest.get())
            assertEquals(CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID, request.serverClientId)
            assertEquals(scopes, request.scopes)
            assertEquals(CONNECTOR_GOOGLE_NATIVE_STATE, request.state)
            assertEquals(
                listOf("chrome-extension" to "android"),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
            assertEquals("chrome-extension", fixture.googleNativeCallbackRequests.single().first)
            assertEquals(
                CONNECTOR_EXTRA_GOOGLE_ACCOUNT,
                model.uiState.value.action?.target?.connectionId,
            )
        }
    }

    @Test
    fun sheetCompletesGoogleNativeConsentForWorkspaceDriveMcp() {
        val scopes =
            listOf(
                "https://www.googleapis.com/auth/drive",
                "https://www.googleapis.com/auth/userinfo.email",
            )
        val authorizer =
            FakeGoogleNativeAuthorizer(
                onAuthorize = { GoogleNativeAuthOutcome.Authorized(CONNECTOR_GOOGLE_NATIVE_CODE) },
            )
        runSheetScenario(
            authorizer = authorizer,
            slug = "google-workspace-drive-mcp",
            extraGoogleNativeConnectors = mapOf("google-workspace-drive-mcp" to scopes),
        ) { fixture, model ->
            awaitCondition("google-workspace-drive-mcp native authorization to complete") {
                model.uiState.value.action?.result == ConnectorResult.Authorized
            }
            assertEquals(1, authorizer.checkCalls.get())
            assertEquals(1, authorizer.authorizeCalls.get())
            val request = checkNotNull(authorizer.lastRequest.get())
            assertEquals(CONNECTOR_GOOGLE_NATIVE_SERVER_CLIENT_ID, request.serverClientId)
            assertEquals(scopes, request.scopes)
            assertEquals(CONNECTOR_GOOGLE_NATIVE_STATE, request.state)
            assertEquals(
                listOf("google-workspace-drive-mcp" to "android"),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
            assertEquals(
                "google-workspace-drive-mcp",
                fixture.googleNativeCallbackRequests.single().first,
            )
            assertEquals(
                CONNECTOR_EXTRA_GOOGLE_ACCOUNT,
                model.uiState.value.action?.target?.connectionId,
            )
        }
    }

    @Test
    fun sheetSkipsNativeNegotiationForWorkspaceSlidesMcpWhenPlayServicesUnavailable() {
        val scopes =
            listOf(
                "https://www.googleapis.com/auth/presentations",
                "https://www.googleapis.com/auth/userinfo.email",
            )
        val authorizer = FakeGoogleNativeAuthorizer(available = false)
        runSheetScenario(
            authorizer = authorizer,
            slug = "google-workspace-slides-mcp",
            extraGoogleNativeConnectors = mapOf("google-workspace-slides-mcp" to scopes),
        ) { fixture, model ->
            assertBrowserFallback(fixture, model, listOf("google-workspace-slides-mcp" to null))
            assertEquals(1, authorizer.checkCalls.get())
            assertEquals(0, authorizer.authorizeCalls.get())
        }
    }

    @Test
    fun sheetFallsBackToBrowserForWorkspaceDocsMcpWhenNativeCannotLaunch() {
        val scopes =
            listOf(
                "https://www.googleapis.com/auth/documents",
                "https://www.googleapis.com/auth/userinfo.email",
            )
        val authorizer = FakeGoogleNativeAuthorizer()
        runSheetScenario(
            authorizer = authorizer,
            slug = "google-workspace-docs-mcp",
            extraGoogleNativeConnectors = mapOf("google-workspace-docs-mcp" to scopes),
        ) { fixture, model ->
            assertBrowserFallback(
                fixture,
                model,
                listOf(
                    "google-workspace-docs-mcp" to "android",
                    "google-workspace-docs-mcp" to null,
                ),
            )
            assertEquals(1, authorizer.authorizeCalls.get())
            assertEquals(scopes, authorizer.lastRequest.get()?.scopes)
        }
    }

    @Test
    fun sheetSkipsNativeAvailabilityChecksForManualConnector() {
        val google = FakeGoogleNativeAuthorizer()
        val strava = FakeStravaNativeAuthorizer()
        runSheetScenario(
            authorizer = google,
            stravaAuthorizer = strava,
            slug = CONNECTOR_MANUAL_EXAMPLE,
            includeGrantExamples = true,
        ) { fixture, model ->
            compose.onAllNodesWithTag("connector-input").onFirst().performTextInput("Workspace")
            compose
                .onNode(hasText("Connect account") and hasClickAction())
                .assertIsEnabled()
                .performClick()
            awaitCondition("manual connector submission to complete") {
                model.uiState.value.action?.result == ConnectorResult.Authorized
            }
            assertEquals(1, fixture.manualRequests.get())
            assertEachCount(0, google.checkCalls.get(), google.authorizeCalls.get())
            assertEachCount(0, strava.checkCalls.get(), strava.launchCalls.get())
        }
    }

    @Test
    fun sheetReturnsToRetryableFormOnGoogleNativeCancellationWithoutOpeningBrowser() {
        val authorizer =
            FakeGoogleNativeAuthorizer(onAuthorize = { GoogleNativeAuthOutcome.Cancelled })
        runSheetScenario(authorizer = authorizer) { fixture, model ->
            assertGoogleNativeCancelled(fixture, model, authorizer.authorizeCalls)
        }
    }

    @Test
    fun sheetFallsBackToFreshBrowserAttemptOnGoogleNativeFallbackOutcome() {
        val authorizer = FakeGoogleNativeAuthorizer()
        runSheetScenario(authorizer = authorizer) { fixture, model ->
            assertBrowserFallback(fixture, model)
            assertEquals(1, authorizer.authorizeCalls.get())
        }
    }

    @Test
    fun sheetLaunchesStravaNativeAuthorizerOnceAndCompletesOnAppLinkReturn() {
        val google = FakeGoogleNativeAuthorizer()
        val strava = FakeStravaNativeAuthorizer()
        runSheetScenario(authorizer = google, stravaAuthorizer = strava, slug = "strava") {
            fixture,
            model ->
            awaitCondition("Strava native app to launch once") {
                val action = model.uiState.value.action
                action?.authorization is ConnectorAuthorization.StravaNative && action.browserOpened
            }
            assertEachCount(0, google.checkCalls.get(), google.authorizeCalls.get())
            assertEquals(1, strava.checkCalls.get())
            assertEquals(1, strava.launchCalls.get())
            assertEquals(CONNECTOR_STRAVA_MOBILE_URL, strava.launchedUrl.get()?.toString())
            val expected = listOf("strava" to "android")
            assertEquals(expected, fixture.oauthStartNativeAuthorizations.toList())

            val step =
                model.uiState.value.action?.authorization as ConnectorAuthorization.StravaNative
            fixture.authorizeStrava()
            compose.runOnIdle { assertTrue(model.onNativeAuthorizationReturn(step.attemptId)) }
            awaitCondition("Strava native authorization to complete") {
                model.uiState.value.action?.result == ConnectorResult.Authorized
            }
            assertEquals(CONNECTOR_STRAVA_ACCOUNT, model.uiState.value.action?.target?.connectionId)
            assertTrue(requireNotNull(model.uiState.value.action).addedAccount)
        }
    }

    @Test
    fun sheetFallsBackToFreshBrowserAttemptWhenStravaLaunchFails() {
        val strava = FakeStravaNativeAuthorizer(onLaunch = { false })
        runSheetScenario(stravaAuthorizer = strava, slug = "strava") { fixture, model ->
            assertBrowserFallback(fixture, model, listOf("strava" to "android", "strava" to null))
            assertEquals(1, strava.launchCalls.get())
        }
    }

    @Test
    fun sheetHandlesNeedsResolutionOkViaActivityResultRegistry() {
        val launchCalls = AtomicInteger()
        runResolutionScenario(
            onLaunch = { requestCode ->
                launchCalls.incrementAndGet()
                dispatchResult(requestCode, Activity.RESULT_OK, Intent())
            },
            onParseResolution = { resultCode, _ ->
                if (resultCode == Activity.RESULT_OK)
                    GoogleNativeAuthOutcome.Authorized(CONNECTOR_GOOGLE_NATIVE_CODE)
                else GoogleNativeAuthOutcome.Cancelled
            },
        ) { fixture, model, authorizer ->
            assertGoogleNativeAuthorized(fixture, model, authorizer)
            assertEachCount(1, launchCalls.get(), authorizer.parseCalls.get())
        }
    }

    @Test
    fun revokedResolutionCannotStartBrowserBeforeRecomposition() {
        val accessLost = mutableStateOf(false)
        runResolutionScenario(
            accessLost = accessLost,
            onLaunch = { requestCode ->
                // Deliver both events in the same callback, without an intervening frame.
                accessLost.value = true
                dispatchResult(requestCode, Activity.RESULT_OK, Intent())
            },
            onParseResolution = { _, _ -> GoogleNativeAuthOutcome.FallbackToBrowser },
        ) { fixture, model, authorizer ->
            awaitCondition("revoked native resolution to settle") {
                authorizer.parseCalls.get() == 1 && model.uiState.value.action?.busy != true
            }
            assertNull(model.uiState.value.action)
            assertEquals(
                listOf("gmail" to "android"),
                fixture.oauthStartNativeAuthorizations.toList(),
            )
        }
    }

    @Test
    fun sheetHandlesNeedsResolutionCancelViaActivityResultRegistry() =
        runResolutionScenario(onLaunch = { dispatchResult(it, Activity.RESULT_CANCELED, null) }) {
            fixture,
            model,
            authorizer ->
            assertGoogleNativeCancelled(fixture, model, authorizer.parseCalls)
        }

    @Test
    fun sheetFallsBackToBrowserWhenResolutionLaunchThrows() =
        runResolutionScenario(
            onLaunch = { throw ActivityNotFoundException("Resolution unavailable") },
        ) { fixture, model, _ ->
            assertBrowserFallback(fixture, model)
        }

    @Test
    fun basicAuthHelperSyncsBase64RejectsColonClearsOnDirectSecretEditAndClearsOnDispose() =
        withBasicAuthSheet("custom-basic") { setVisible ->
            val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
            val submit =
                compose.onNode(hasText("Connect account") and hasClickAction() and inActions)
            val secretField = compose.onNode(hasTestTag("connector-input") and hasSetTextAction())
            val toggle = compose.onNodeWithTag("connector-basic-auth-toggle-basic_token")

            submit.assertIsNotEnabled()
            val toggleBounds = toggle.assertIsDisplayed().getUnclippedBoundsInRoot()
            assertAllTrue(toggleBounds.width >= 48.dp, toggleBounds.height >= 48.dp)
            toggle.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            toggle.assertIsFocused()
            toggle.performClick()

            val matcher =
                hasTestTag("connector-basic-auth-username-basic_token") and hasSetTextAction()
            val usernameField = compose.onNode(matcher)
            val passwordField =
                compose.onNode(
                    hasTestTag("connector-basic-auth-password-basic_token") and hasSetTextAction(),
                )
            usernameField.performTextReplacement("alice")
            passwordField.performTextReplacement("secret")
            submit.assertIsEnabled()

            // Colon in username displays an inline error without shifting the password field.
            val passwordTopBeforeError = passwordField.getUnclippedBoundsInRoot().top
            usernameField.performTextReplacement("alice:bob")
            compose.onNodeWithText("Username can’t contain a colon (:).").assertIsDisplayed()
            assertEquals(passwordTopBeforeError, passwordField.getUnclippedBoundsInRoot().top)
            submit.assertIsNotEnabled()

            // Fixing the username re-enables submit; directly editing the secret clears helper.
            usernameField.performTextReplacement("alice")
            submit.assertIsEnabled()
            secretField.performTextReplacement("manual-override-token")
            usernameField.assertTextContains("")
            submit.assertIsEnabled()

            // Disposing and reopening clears temporary secret and helper drafts.
            compose.runOnIdle { setVisible(false) }
            compose.waitForIdle()
            compose.runOnIdle { setVisible(true) }
            submit.assertIsNotEnabled()
            toggle.performClick()
            usernameField.assertTextContains("")
        }

    @Test
    fun directoryReadsOncePerOpeningAndForegroundReturn() =
        withDirectory(Lifecycle.State.CREATED) { fixture, model, owner, open ->
            compose.waitForIdle()
            assertFalse(model.isForeground)
            assertEquals(0, fixture.overviewRequests.get())
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            compose.waitForIdle()
            assertFalse(model.isForeground)
            assertEquals(0, fixture.overviewRequests.get())
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            awaitOverview(fixture, model, 1)
            compose.runOnIdle { open.value = false }
            compose.waitForIdle()
            assertFalse(model.isForeground)
            compose.runOnIdle { open.value = true }
            awaitOverview(fixture, model, 2)

            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            assertFalse(model.isForeground)
            assertEquals(2, fixture.overviewRequests.get())
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            awaitOverview(fixture, model, 3)

            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
            assertFalse(model.isForeground)
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            awaitOverview(fixture, model, 4)
        }

    private class LifecycleHost : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    private fun assertGoogleNativeAuthorized(
        fixture: ConnectorApiFixture,
        model: ConnectorModel,
        authorizer: FakeGoogleNativeAuthorizer,
    ) {
        awaitCondition("google native authorization to complete") {
            model.uiState.value.action?.result == ConnectorResult.Authorized
        }
        assertEquals(1, authorizer.authorizeCalls.get())
        assertEquals(1, fixture.googleNativeCallbackRequests.size)
        assertEquals(CONNECTOR_GMAIL_ACCOUNT, model.uiState.value.action?.target?.connectionId)
    }

    private fun assertGoogleNativeCancelled(
        fixture: ConnectorApiFixture,
        model: ConnectorModel,
        calls: AtomicInteger,
    ) {
        awaitCondition("google native cancellation to reset sheet") {
            calls.get() == 1 && model.uiState.value.action == null
        }
        compose.onNode(hasText("Continue to provider") and hasClickAction()).assertIsEnabled()
        assertEquals(0, fixture.googleNativeCallbackRequests.size)
        assertEquals(0, fixture.oauthCompletionRequests.get())
    }

    private fun assertBrowserFallback(
        fixture: ConnectorApiFixture,
        model: ConnectorModel,
        expectedNativeStarts: List<Pair<String, String?>> =
            listOf("gmail" to "android", "gmail" to null),
        expectedAttemptId: String = CONNECTOR_FALLBACK_OAUTH_ATTEMPT,
    ) {
        awaitCondition("browser fallback step") {
            val action = model.uiState.value.action
            action?.authorization is ConnectorAuthorization.Browser &&
                (action.browserOpened || action.problem == ConnectorProblem.BrowserUnavailable)
        }
        val browserStep =
            model.uiState.value.action?.authorization as ConnectorAuthorization.Browser
        assertEquals(expectedAttemptId, browserStep.attemptId)
        assertEquals(CONNECTOR_AUTHORIZATION_URL, browserStep.url.toString())
        assertEquals(expectedNativeStarts, fixture.oauthStartNativeAuthorizations.toList())
        assertEquals(0, fixture.googleNativeCallbackRequests.size)
    }

    private fun runResolutionScenario(
        onLaunch: ActivityResultRegistry.(Int) -> Unit,
        accessLost: State<Boolean>? = null,
        onParseResolution: (Int, Intent?) -> GoogleNativeAuthOutcome = { _, _ ->
            GoogleNativeAuthOutcome.Cancelled
        },
        exercise: (ConnectorApiFixture, ConnectorModel, FakeGoogleNativeAuthorizer) -> Unit,
    ) {
        val authorizer =
            FakeGoogleNativeAuthorizer(
                onAuthorize = { GoogleNativeAuthOutcome.NeedsResolution(testIntentSender()) },
                onParseResolution = onParseResolution,
            )
        runSheetScenario(
            authorizer = authorizer,
            activityResultRegistry = testActivityResultRegistry(onLaunch),
            accessLost = accessLost,
        ) { fixture, model ->
            exercise(fixture, model, authorizer)
        }
    }

    private fun withBasicAuthSheet(id: String, block: ((Boolean) -> Unit) -> Unit) =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            ConnectorApiFixture().use { fixture ->
                withFixtureScope(SupervisorJob() + Dispatchers.Main.immediate) { scope ->
                    val authorization =
                        CustomConnectorAuthorization(fixture.service, scope, { throw it })
                    val connector =
                        CustomConnectorDefinition(
                            id = id,
                            slug = "_basic",
                            displayName = "Basic API",
                            iconDataUrl = null,
                            authMode = CustomConnectorAuthMode.Manual,
                            fields =
                                listOf(
                                    CustomConnectorField(
                                        key = "basic_token",
                                        label = "Basic auth token",
                                        kind = CustomConnectorFieldKind.Secret,
                                        required = true,
                                    ),
                                ),
                            integrationManaged = false,
                            managedStatus = null,
                            updatedAt = Instant.parse("2026-12-14T00:00:00Z"),
                            headerInjections =
                                listOf(
                                    CustomConnectorHeaderInjection(
                                        name = "Authorization",
                                        valueTemplate = "Basic {{secrets.basic_token}}",
                                    ),
                                ),
                        )
                    val state =
                        CustomConnectorAuthorizationState(
                            connector = connector,
                            connectionId = null,
                            accountLabel = null,
                            missingRequiredFields = listOf("basic_token"),
                            configuredFieldKeys = emptyList(),
                        )
                    var visible by mutableStateOf(true)
                    compose.setContent {
                        OkouTheme(dark = false) {
                            if (visible)
                                CustomConnectorAuthorizationSheet(authorization, state, cancel = {})
                        }
                    }
                    block { visible = it }
                }
            }
        }

    private fun withDirectory(
        initialState: Lifecycle.State,
        exercise:
            (ConnectorApiFixture, ConnectorModel, LifecycleHost, MutableState<Boolean>) -> Unit,
    ): Unit =
        ConnectorApiFixture().use { fixture ->
            val owner = compose.runOnUiThread {
                LifecycleHost().apply { lifecycle.currentState = initialState }
            }
            val open = mutableStateOf(true)
            val model = compose.runOnUiThread {
                ConnectorModel(fixture.service, { true }) { throw it }
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            withConnectorModelCleanup(modelJob, { model.viewModelScope.cancel() }) {
                compose.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                        ConnectorVisibilityLifecycle(model, open.value)
                        if (open.value)
                            DisposableEffect(model) {
                                model.setOpen(true, loadBrowse = false)
                                onDispose { model.setOpen(false) }
                            }
                    }
                }
                exercise(fixture, model, owner, open)
            }
        }

    private fun awaitOverview(fixture: ConnectorApiFixture, model: ConnectorModel, count: Int) {
        compose.waitUntil("connector overview read $count to settle", 10_000) {
            compose.runOnIdle {
                val connected = model.uiState.value.connected
                fixture.overviewRequests.get() >= count &&
                    connected.data != null &&
                    connected.startedAt == null
            }
        }
        assertEquals(count, fixture.overviewRequests.get())
    }

    private fun withConnectorModelCleanup(modelJob: Job, clear: () -> Unit, block: () -> Unit) {
        try {
            block()
        } finally {
            try {
                compose.activityRule.scenario.close()
            } finally {
                compose.runOnUiThread(clear)
                compose.waitUntil("connector model cancellation to complete", 10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    modelJob.isCompleted
                }
            }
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
            ): Unit = onLaunchRequest(requestCode)
        }

    private fun awaitCondition(description: String, predicate: () -> Boolean) =
        compose.waitUntil(description, 10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.runOnIdle(predicate)
        }

    private fun runSheetScenario(
        authorizer: GoogleNativeAuthorizer? = null,
        stravaAuthorizer: StravaNativeAuthorizer? = null,
        slug: String = "gmail",
        includeGrantExamples: Boolean = false,
        extraGoogleNativeConnectors: Map<String, List<String>> = emptyMap(),
        activityResultRegistry: ActivityResultRegistry? = null,
        accessLost: State<Boolean>? = null,
        exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        val fixture =
            ConnectorApiFixture(
                includeGrantExamples = includeGrantExamples,
                includeStravaExample = stravaAuthorizer != null,
                extraGoogleNativeConnectors = extraGoogleNativeConnectors,
            )
        fixture.use {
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
            withConnectorModelCleanup(modelJob, { store.clear() }) {
                compose.setContent {
                    OkouTheme(dark = false) {
                        val locals = buildList {
                            if (authorizer != null)
                                add(LocalGoogleNativeAuthorizer provides authorizer)
                            if (stravaAuthorizer != null)
                                add(LocalStravaNativeAuthorizer provides stravaAuthorizer)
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
                                accessLost = accessLost,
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
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class StravaNativeAuthorizerTest {
    @Test
    fun stravaAvailableAndLaunchTargetStravaPackageWithNonBrowserFlag() = withActivity { activity ->
        val url = CONNECTOR_STRAVA_MOBILE_URL.toHttpUrl()
        assertFalse(AndroidStravaNativeAuthorizer.isAvailable(activity))
        assertFalse(AndroidStravaNativeAuthorizer.launch(activity, url))
        assertNull(shadowOf(activity).nextStartedActivity)

        registerStravaHandler(activity)
        assertTrue(AndroidStravaNativeAuthorizer.isAvailable(activity))

        assertTrue(AndroidStravaNativeAuthorizer.launch(activity, url))
        val started = checkNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(STRAVA_PACKAGE_NAME, started.`package`)
        assertEquals(CONNECTOR_STRAVA_MOBILE_URL, started.dataString)
        assertTrue((started.flags and Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER) != 0)
    }

    @Test
    fun stravaLaunchRejectsNonMobileOrUntrustedAuthorizationUrls() = withActivity { activity ->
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
            val diagnostic = "Expected rejection for $raw"
            assertFalse(diagnostic, AndroidStravaNativeAuthorizer.launch(activity, raw.toHttpUrl()))
        }
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun withActivity(block: (ComponentActivity) -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            block(controller.get())
        } finally {
            controller.destroy()
        }
    }

    private fun registerStravaHandler(context: Context) {
        val pm = shadowOf(context.packageManager)
        val component = ComponentName(STRAVA_PACKAGE_NAME, "$STRAVA_PACKAGE_NAME.OAuthActivity")
        val activityInfo =
            ActivityInfo().apply {
                packageName = component.packageName
                name = component.className
                exported = true
                applicationInfo = ApplicationInfo().apply { packageName = STRAVA_PACKAGE_NAME }
            }
        pm.addOrUpdateActivity(activityInfo)
        val intentFilter =
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addCategory(Intent.CATEGORY_BROWSABLE)
                addDataScheme("https")
                addDataAuthority("www.strava.com", null)
                addDataPath("/oauth/mobile/authorize", PatternMatcher.PATTERN_LITERAL)
            }
        pm.addIntentFilterForActivity(component, intentFilter)
    }
}

private class FakeStravaNativeAuthorizer(
    private val available: Boolean = true,
    private val onLaunch: (HttpUrl) -> Boolean = { true },
) : StravaNativeAuthorizer {
    val checkCalls = AtomicInteger()
    val launchCalls = AtomicInteger()
    val launchedUrl = AtomicReference<HttpUrl>()

    override fun isAvailable(context: Context) = available.also { checkCalls.incrementAndGet() }

    override fun launch(context: Context, url: HttpUrl): Boolean {
        launchCalls.incrementAndGet()
        launchedUrl.set(url)
        return onLaunch(url)
    }
}

internal class FakeGoogleNativeAuthorizer(
    private val available: Boolean = true,
    private val onAuthorize:
        suspend (ConnectorAuthorization.GoogleNative) -> GoogleNativeAuthOutcome =
        {
            GoogleNativeAuthOutcome.FallbackToBrowser
        },
    private val onParseResolution: (Int, Intent?) -> GoogleNativeAuthOutcome = { _, _ ->
        GoogleNativeAuthOutcome.Cancelled
    },
) : GoogleNativeAuthorizer {
    val checkCalls = AtomicInteger()
    val authorizeCalls = AtomicInteger()
    val parseCalls = AtomicInteger()
    val lastRequest = AtomicReference<ConnectorAuthorization.GoogleNative>()

    override fun isAvailable(context: Context) = available.also { checkCalls.incrementAndGet() }

    override suspend fun authorize(
        context: Context,
        request: ConnectorAuthorization.GoogleNative,
    ): GoogleNativeAuthOutcome {
        authorizeCalls.incrementAndGet()
        lastRequest.set(request)
        return onAuthorize(request)
    }

    override fun parseResolutionResult(
        context: Context,
        resultCode: Int,
        data: Intent?,
    ): GoogleNativeAuthOutcome {
        parseCalls.incrementAndGet()
        return onParseResolution(resultCode, data)
    }
}

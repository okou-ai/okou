package ai.okou.android.auth

import com.clerk.api.network.model.error.ClerkErrorResponse
import com.clerk.api.network.model.error.Error
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.signin.SignIn
import com.clerk.api.signup.SignUp
import com.clerk.api.sso.OAuthProvider
import com.clerk.api.sso.OAuthResult
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ClerkNativeAuthServiceTest {
    @Test
    fun googleOneTapCompletesSignInAndActivatesSessionWithoutBrowserOAuth() = runTest {
        val activated = mutableListOf<String>()
        var browserCalls = 0
        var activeSessionId: String? = null
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = {
                    ClerkResult.success(
                        OAuthResult(
                            signIn =
                                SignIn(
                                    id = "sia_complete",
                                    status = SignIn.Status.COMPLETE,
                                    createdSessionId = "sess_google",
                                ),
                        ),
                    )
                },
                signInWithOAuth = {
                    browserCalls++
                    error("Browser OAuth should not be called")
                },
                currentSessionId = { activeSessionId },
                activateSession = { sessionId ->
                    activated += sessionId
                    activeSessionId = sessionId
                    ClerkResult.success(Unit)
                },
            )

        assertEquals(NativeAuthResult.Complete, service.startProvider(GoogleProvider))
        assertEquals(listOf("sess_google"), activated)
        assertEquals(0, browserCalls)

        // When Clerk already switched to the created session, setActive is skipped.
        assertEquals(NativeAuthResult.Complete, service.startProvider(GoogleProvider))
        assertEquals(listOf("sess_google"), activated)
        assertEquals(0, browserCalls)
    }

    @Test
    fun googleOneTapRoutesNewSignUpAndIncompleteSignIn() = runTest {
        val outcomes =
            ArrayDeque(
                listOf(
                    OAuthResult(
                        signUp =
                            signUp(
                                status = SignUp.Status.MISSING_REQUIREMENTS,
                                missingFields = listOf("first_name"),
                            ),
                    ),
                    OAuthResult(
                        signUp =
                            signUp(
                                status = SignUp.Status.COMPLETE,
                                createdSessionId = "sess_new_user",
                            ),
                    ),
                    OAuthResult(
                        signIn =
                            SignIn(
                                id = "sia_mfa",
                                status = SignIn.Status.NEEDS_SECOND_FACTOR,
                            ),
                    ),
                ),
            )
        val activated = mutableListOf<String>()
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = { ClerkResult.success(outcomes.removeFirst()) },
                signInWithOAuth = { error("Browser OAuth should not be called") },
                currentSessionId = { null },
                activateSession = { sessionId ->
                    activated += sessionId
                    ClerkResult.success(Unit)
                },
            )

        assertEquals(
            NativeAuthResult.Profile(setOf(NativeAuthField.FirstName)),
            service.startProvider(GoogleProvider),
        )
        assertEquals(NativeAuthResult.Complete, service.startProvider(GoogleProvider))
        assertEquals(listOf("sess_new_user"), activated)
        assertEquals(NativeAuthResult.AdditionalVerification, service.startProvider(GoogleProvider))
    }

    @Test
    fun googleOneTapCancellationReturnsCancelledWithoutBrowserFallback() = runTest {
        var browserCalls = 0
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = {
                    ClerkResult.unknownFailure(IllegalStateException("cancelled"))
                },
                signInWithOAuth = {
                    browserCalls++
                    error("Browser OAuth should not be called on cancellation")
                },
                classifyGoogleOneTapFailure = { GoogleOneTapFailure.Cancelled },
            )

        assertEquals(NativeAuthResult.Cancelled, service.startProvider(GoogleProvider))
        assertEquals(0, browserCalls)
    }

    @Test
    fun googleOneTapLocalFallbackInvokesBrowserOAuthAndPropagatesOutcome() = runTest {
        val browserProviders = mutableListOf<OAuthProvider>()
        val browserResults =
            ArrayDeque<ClerkResult<OAuthResult, ClerkErrorResponse>>(
                listOf(
                    ClerkResult.success(
                        OAuthResult(
                            signIn =
                                SignIn(
                                    id = "sia_browser",
                                    status = SignIn.Status.COMPLETE,
                                    createdSessionId = "sess_browser",
                                ),
                        ),
                    ),
                    ClerkResult.apiFailure(
                        ClerkErrorResponse(
                            errors =
                                listOf(
                                    Error(
                                        message = "Browser error",
                                        longMessage = "Browser OAuth was rejected.",
                                    ),
                                ),
                        ),
                    ),
                    ClerkResult.success(OAuthResult()),
                ),
            )
        val activated = mutableListOf<String>()
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = {
                    ClerkResult.unknownFailure(IllegalStateException("provider unavailable"))
                },
                signInWithOAuth = { provider ->
                    browserProviders += provider
                    browserResults.removeFirst()
                },
                classifyGoogleOneTapFailure = { GoogleOneTapFailure.FallbackToOAuth },
                currentSessionId = { null },
                activateSession = { sessionId ->
                    activated += sessionId
                    ClerkResult.success(Unit)
                },
            )

        assertEquals(NativeAuthResult.Complete, service.startProvider(GoogleProvider))
        assertEquals(
            NativeAuthResult.Failed("Browser OAuth was rejected."),
            service.startProvider(GoogleProvider),
        )
        assertEquals(NativeAuthResult.Cancelled, service.startProvider(GoogleProvider))
        assertEquals(
            listOf(OAuthProvider.GOOGLE, OAuthProvider.GOOGLE, OAuthProvider.GOOGLE),
            browserProviders,
        )
        assertEquals(listOf("sess_browser"), activated)
    }

    @Test
    fun googleOneTapApiAndNetworkFailuresDoNotFallBackToBrowser() = runTest {
        val failures =
            ArrayDeque<ClerkResult<OAuthResult, ClerkErrorResponse>>(
                listOf(
                    ClerkResult.apiFailure(
                        ClerkErrorResponse(
                            errors =
                                listOf(
                                    Error(
                                        message = "Account locked",
                                        longMessage = "Your account is locked.",
                                        code = "user_locked",
                                    ),
                                ),
                        ),
                    ),
                    ClerkResult.unknownFailure(IOException("offline")),
                ),
            )
        var browserCalls = 0
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = { failures.removeFirst() },
                signInWithOAuth = {
                    browserCalls++
                    error("Browser OAuth must not run for Clerk API or network failures")
                },
            )

        assertEquals(
            NativeAuthResult.Failed("Your account is locked."),
            service.startProvider(GoogleProvider),
        )
        assertEquals(NativeAuthResult.Failed(null), service.startProvider(GoogleProvider))
        assertEquals(0, browserCalls)
    }

    @Test
    fun googleUsesBrowserOAuthDirectlyWhenOneTapIsDisabled() = runTest {
        var oneTapCalls = 0
        val browserProviders = mutableListOf<OAuthProvider>()
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { false },
                signInWithGoogleOneTap = {
                    oneTapCalls++
                    error("Google One Tap must not run when disabled")
                },
                signInWithOAuth = { provider ->
                    browserProviders += provider
                    ClerkResult.success(
                        OAuthResult(
                            signIn =
                                SignIn(
                                    id = "sia_google_browser",
                                    status = SignIn.Status.COMPLETE,
                                    createdSessionId = "sess_google_browser",
                                ),
                        ),
                    )
                },
                currentSessionId = { "sess_google_browser" },
            )

        assertEquals(NativeAuthResult.Complete, service.startProvider(GoogleProvider))
        assertEquals(0, oneTapCalls)
        assertEquals(listOf(OAuthProvider.GOOGLE), browserProviders)
    }

    @Test
    fun nonGoogleProvidersAlwaysUseBrowserOAuthDirectly() = runTest {
        var oneTapCalls = 0
        val browserProviders = mutableListOf<OAuthProvider>()
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = {
                    oneTapCalls++
                    error("Google One Tap must not run for non-Google providers")
                },
                signInWithOAuth = { provider ->
                    browserProviders += provider
                    ClerkResult.success(
                        OAuthResult(
                            signIn =
                                SignIn(
                                    id = "sia_${provider.strategy}",
                                    status = SignIn.Status.COMPLETE,
                                    createdSessionId = "sess_${provider.strategy}",
                                ),
                        ),
                    )
                },
                currentSessionId = { null },
                activateSession = { ClerkResult.success(Unit) },
            )

        val providers =
            listOf(
                NativeAuthProvider("oauth_apple", "Apple"),
                NativeAuthProvider("oauth_microsoft", "Microsoft"),
                NativeAuthProvider("oauth_slack", "Slack"),
            )
        for (provider in providers) {
            assertEquals(NativeAuthResult.Complete, service.startProvider(provider))
        }
        assertEquals(0, oneTapCalls)
        assertEquals(
            listOf(OAuthProvider.APPLE, OAuthProvider.MICROSOFT, OAuthProvider.SLACK),
            browserProviders,
        )
    }

    @Test
    fun classifyClerkGoogleOneTapFailurePrioritizesCancellationOverLocalFallback() {
        val unknownFailure = ClerkResult.unknownFailure(IllegalStateException("cancelled"))

        // Clerk's UserCancelled matches both shouldSuppressCredentialFlowError and
        // shouldSuppressAutomaticCredentialFlowError; cancellation must always win.
        assertEquals(
            GoogleOneTapFailure.Cancelled,
            classifyClerkGoogleOneTapFailure(
                failure = unknownFailure,
                isCancelled = true,
                isLocalFallback = true,
            ),
        )
        assertEquals(
            GoogleOneTapFailure.FallbackToOAuth,
            classifyClerkGoogleOneTapFailure(
                failure = unknownFailure,
                isCancelled = false,
                isLocalFallback = true,
            ),
        )

        val longMessageFailure =
            ClerkResult.apiFailure(
                ClerkErrorResponse(
                    errors = listOf(Error(message = "Short", longMessage = "Detailed message")),
                ),
            )
        assertEquals(
            GoogleOneTapFailure.Failed("Detailed message"),
            classifyClerkGoogleOneTapFailure(longMessageFailure),
        )

        val shortMessageFailure =
            ClerkResult.apiFailure(
                ClerkErrorResponse(errors = listOf(Error(message = "Short only"))),
            )
        assertEquals(
            GoogleOneTapFailure.Failed("Short only"),
            classifyClerkGoogleOneTapFailure(shortMessageFailure),
        )

        val emptyApiFailure = ClerkResult.apiFailure(ClerkErrorResponse(errors = emptyList()))
        assertEquals(
            GoogleOneTapFailure.Failed(null),
            classifyClerkGoogleOneTapFailure(emptyApiFailure),
        )

        val networkFailure = ClerkResult.unknownFailure(IOException("offline"))
        assertEquals(
            GoogleOneTapFailure.Failed(null),
            classifyClerkGoogleOneTapFailure(networkFailure),
        )
    }

    private companion object {
        val GoogleProvider = NativeAuthProvider("oauth_google", "Google")

        fun signUp(
            status: SignUp.Status,
            missingFields: List<String> = emptyList(),
            createdSessionId: String? = null,
        ) =
            SignUp(
                id = "sua_test",
                status = status,
                requiredFields = missingFields,
                optionalFields = emptyList(),
                missingFields = missingFields,
                unverifiedFields = emptyList(),
                verifications = emptyMap(),
                passwordEnabled = false,
                createdSessionId = createdSessionId,
            )
    }
}

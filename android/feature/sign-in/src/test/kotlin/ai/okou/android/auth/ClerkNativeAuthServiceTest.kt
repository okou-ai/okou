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
    private val activated = mutableListOf<String>()
    private val browserProviders = mutableListOf<OAuthProvider>()
    private var oneTapCalls = 0

    private fun completeSignIn(name: String) =
        ClerkResult.success(
            OAuthResult(
                signIn =
                    SignIn(
                        id = "sia_$name",
                        status = SignIn.Status.COMPLETE,
                        createdSessionId = "sess_$name",
                    ),
            ),
        )

    private fun apiFailure(vararg errors: Error) =
        ClerkResult.apiFailure(ClerkErrorResponse(errors = errors.toList()))

    private suspend fun unexpectedBrowser(provider: OAuthProvider): Nothing {
        browserProviders += provider
        error("Unexpected browser OAuth for $provider")
    }

    private suspend fun unexpectedOneTap(): Nothing {
        oneTapCalls++
        error("Unexpected Google One Tap")
    }

    private suspend fun activate(id: String): ClerkResult<Any, ClerkErrorResponse> {
        activated += id
        return ClerkResult.success(Unit)
    }

    @Test
    fun googleOneTapCompletesSignInAndActivatesSessionWithoutBrowserOAuth() = runTest {
        var activeSessionId: String? = null
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = {
                    completeSignIn("google")
                },
                signInWithOAuth = ::unexpectedBrowser,
                currentSessionId = { activeSessionId },
                activateSession = { sessionId ->
                    activated += sessionId
                    activeSessionId = sessionId
                    ClerkResult.success(Unit)
                },
            )

        assertEquals(NativeAuthResult.Complete, service.startProvider(GoogleProvider))
        assertEquals(listOf("sess_google"), activated)
        assertEquals(emptyList<OAuthProvider>(), browserProviders)

        // When Clerk already switched to the created session, setActive is skipped.
        assertEquals(NativeAuthResult.Complete, service.startProvider(GoogleProvider))
        assertEquals(listOf("sess_google"), activated)
        assertEquals(emptyList<OAuthProvider>(), browserProviders)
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
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = { ClerkResult.success(outcomes.removeFirst()) },
                signInWithOAuth = ::unexpectedBrowser,
                currentSessionId = { null },
                activateSession = ::activate,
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
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = {
                    ClerkResult.unknownFailure(IllegalStateException("cancelled"))
                },
                signInWithOAuth = ::unexpectedBrowser,
                classifyGoogleOneTapFailure = { GoogleOneTapFailure.Cancelled },
            )

        assertEquals(NativeAuthResult.Cancelled, service.startProvider(GoogleProvider))
        assertEquals(emptyList<OAuthProvider>(), browserProviders)
    }

    @Test
    fun googleOneTapLocalFallbackInvokesBrowserOAuthAndPropagatesOutcome() = runTest {
        val browserResults =
            ArrayDeque<ClerkResult<OAuthResult, ClerkErrorResponse>>(
                listOf(
                    completeSignIn("browser"),
                    apiFailure(
                        Error(
                            message = "Browser error",
                            longMessage = "Browser OAuth was rejected.",
                        ),
                    ),
                    ClerkResult.success(OAuthResult()),
                ),
            )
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
                activateSession = ::activate,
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
                    apiFailure(
                        Error(
                            message = "Account locked",
                            longMessage = "Your account is locked.",
                            code = "user_locked",
                        ),
                    ),
                    ClerkResult.unknownFailure(IOException("offline")),
                ),
            )
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = { failures.removeFirst() },
                signInWithOAuth = ::unexpectedBrowser,
            )

        assertEquals(
            NativeAuthResult.Failed("Your account is locked."),
            service.startProvider(GoogleProvider),
        )
        assertEquals(NativeAuthResult.Failed(null), service.startProvider(GoogleProvider))
        assertEquals(emptyList<OAuthProvider>(), browserProviders)
    }

    @Test
    fun googleUsesBrowserOAuthDirectlyWhenOneTapIsDisabled() = runTest {
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { false },
                signInWithGoogleOneTap = ::unexpectedOneTap,
                signInWithOAuth = { provider ->
                    browserProviders += provider
                    completeSignIn("google_browser")
                },
                currentSessionId = { "sess_google_browser" },
            )

        assertEquals(NativeAuthResult.Complete, service.startProvider(GoogleProvider))
        assertEquals(0, oneTapCalls)
        assertEquals(listOf(OAuthProvider.GOOGLE), browserProviders)
    }

    @Test
    fun nonGoogleProvidersAlwaysUseBrowserOAuthDirectly() = runTest {
        val service =
            ClerkNativeAuthService(
                googleOneTapEnabled = { true },
                signInWithGoogleOneTap = ::unexpectedOneTap,
                signInWithOAuth = { provider ->
                    browserProviders += provider
                    completeSignIn("${provider.strategy}")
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
            apiFailure(Error(message = "Short", longMessage = "Detailed message"))
        assertEquals(
            GoogleOneTapFailure.Failed("Detailed message"),
            classifyClerkGoogleOneTapFailure(longMessageFailure),
        )

        val shortMessageFailure = apiFailure(Error(message = "Short only"))
        assertEquals(
            GoogleOneTapFailure.Failed("Short only"),
            classifyClerkGoogleOneTapFailure(shortMessageFailure),
        )

        val emptyApiFailure = apiFailure()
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

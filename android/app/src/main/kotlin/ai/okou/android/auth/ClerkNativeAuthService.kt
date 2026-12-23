package ai.okou.android.auth

import com.clerk.api.Clerk
import com.clerk.api.auth.types.VerificationType
import com.clerk.api.network.model.error.ClerkErrorResponse
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.network.serialization.errorMessage
import com.clerk.api.signin.SignIn
import com.clerk.api.signin.attemptFirstFactor
import com.clerk.api.signin.sendEmailCode
import com.clerk.api.signup.SignUp
import com.clerk.api.signup.sendEmailCode
import com.clerk.api.signup.update
import com.clerk.api.signup.verifyCode
import com.clerk.api.sso.OAuthProvider
import com.clerk.api.sso.SSOCancellationException

private typealias ClerkFailure = ClerkResult.Failure<ClerkErrorResponse>

/** iOS `NativeAuthFlow`'s requests, on Clerk's Android SDK. */
internal class ClerkNativeAuthService : NativeAuthService {
    private var signIn: SignIn? = null
    private var signUp: SignUp? = null

    // Apple first, as on iOS.
    override val providers: List<NativeAuthProvider>
        get() =
            Clerk.socialProviders.values
                .filter { it.enabled && it.authenticatable && !it.notSelectable }
                .map { NativeAuthProvider(it.strategy, it.name) }
                .sortedWith(
                    compareBy(
                        { provider ->
                            PreferredProviders.indexOf(provider.id).let {
                                if (it < 0) PreferredProviders.size else it
                            }
                        },
                        NativeAuthProvider::name,
                    ),
                )

    override val termsUrl: String?
        get() = Clerk.termsUrl

    override val privacyUrl: String?
        get() = Clerk.privacyPolicyUrl

    override fun reset() {
        signIn = null
        signUp = null
    }

    override suspend fun startEmail(email: String): NativeAuthResult {
        reset()
        return when (val started = Clerk.auth.signIn { this.email = email }) {
            is ClerkResult.Success -> continueSignIn(started.value)
            is ClerkResult.Failure ->
                // No account for this email yet: the same Continue creates one.
                if (started.error?.errors.orEmpty().any { it.code in NewAccountCodes })
                    Clerk.auth.signUp { this.email = email }.then(::continueSignUp)
                else started.result()
        }
    }

    // A provider logs an existing account in or creates one (Clerk's transfer flow).
    override suspend fun startProvider(provider: NativeAuthProvider): NativeAuthResult {
        reset()
        val oauth = OAuthProvider.fromStrategy(provider.id)
        return Clerk.auth.signInWithOAuth(provider = oauth, transferable = true).then { result ->
            val created = result.signUp
            val attempt = result.signIn
            when {
                attempt?.status == SignIn.Status.COMPLETE -> finish(attempt.createdSessionId)
                created != null -> continueSignUp(created)
                attempt != null -> {
                    signIn = attempt
                    NativeAuthResult.AdditionalVerification
                }
                else -> NativeAuthResult.Cancelled
            }
        }
    }

    override suspend fun verify(code: String): NativeAuthResult {
        signUp?.let { attempt ->
            return attempt.verifyCode(code, VerificationType.EMAIL).then(::continueSignUp)
        }
        val attempt = signIn ?: return NativeAuthResult.Failed(null)
        return attempt
            .attemptFirstFactor(SignIn.AttemptFirstFactorParams.EmailCode(code))
            .then(::completeSignIn)
    }

    override suspend fun resendCode(): NativeAuthResult {
        signUp?.let { attempt ->
            return attempt.sendEmailCode().then {
                signUp = it
                NativeAuthResult.Code(canUsePassword = false)
            }
        }
        val attempt = signIn ?: return NativeAuthResult.Failed(null)
        return sendCode(attempt)
    }

    override suspend fun submitPassword(password: String): NativeAuthResult {
        val attempt = signIn ?: return NativeAuthResult.Failed(null)
        return attempt
            .attemptFirstFactor(SignIn.AttemptFirstFactorParams.Password(password))
            .then(::completeSignIn)
    }

    override suspend fun submitProfile(profile: NativeAuthProfile): NativeAuthResult {
        val attempt = signUp ?: return NativeAuthResult.Failed(null)
        return attempt
            .update {
                password = profile.password
                firstName = profile.firstName
                lastName = profile.lastName
                username = profile.username
                legalAccepted = profile.legalAccepted
            }
            .then(::continueSignUp)
    }

    private suspend fun continueSignIn(attempt: SignIn): NativeAuthResult {
        signIn = attempt
        return when {
            attempt.status == SignIn.Status.COMPLETE -> finish(attempt.createdSessionId)
            attempt.offers(EmailCode) -> sendCode(attempt)
            attempt.offers(Password) -> NativeAuthResult.Password
            else -> NativeAuthResult.AdditionalVerification
        }
    }

    private suspend fun sendCode(attempt: SignIn): NativeAuthResult =
        attempt.sendEmailCode().then {
            signIn = it
            NativeAuthResult.Code(canUsePassword = attempt.offers(Password))
        }

    private suspend fun completeSignIn(attempt: SignIn): NativeAuthResult {
        signIn = attempt
        return if (attempt.status == SignIn.Status.COMPLETE) finish(attempt.createdSessionId)
        else NativeAuthResult.AdditionalVerification
    }

    private suspend fun continueSignUp(attempt: SignUp): NativeAuthResult {
        signUp = attempt
        val missing = attempt.missingFields
        return when {
            attempt.status == SignUp.Status.COMPLETE -> finish(attempt.createdSessionId)
            missing.isNotEmpty() -> {
                val fields = missing.map(ProfileFields::get)
                if (null in fields) NativeAuthResult.AdditionalVerification
                else NativeAuthResult.Profile(fields.filterNotNull().toSet())
            }
            EmailAddress in attempt.unverifiedFields ->
                attempt.sendEmailCode().then {
                    signUp = it
                    NativeAuthResult.Code(canUsePassword = false)
                }
            else -> NativeAuthResult.AdditionalVerification
        }
    }

    private suspend fun finish(sessionId: String?): NativeAuthResult =
        when {
            sessionId == null -> NativeAuthResult.Failed(null)
            Clerk.session?.id == sessionId -> NativeAuthResult.Complete
            else -> Clerk.auth.setActive(sessionId).then { NativeAuthResult.Complete }
        }

    private fun SignIn.offers(strategy: String): Boolean =
        supportedFirstFactors.orEmpty().any { it.strategy == strategy }

    private suspend fun <T : Any> ClerkResult<T, ClerkErrorResponse>.then(
        next: suspend (T) -> NativeAuthResult,
    ): NativeAuthResult =
        when (this) {
            is ClerkResult.Success -> next(value)
            is ClerkResult.Failure -> result()
        }

    private fun ClerkFailure.result(): NativeAuthResult =
        if (throwable is SSOCancellationException) NativeAuthResult.Cancelled
        else NativeAuthResult.Failed(errorMessage.takeIf { error != null })

    private companion object {
        const val EmailCode = "email_code"
        const val Password = "password"
        const val EmailAddress = "email_address"
        val PreferredProviders =
            listOf("oauth_apple", "oauth_google", "oauth_microsoft", "oauth_slack")

        /** Clerk's answers for an email with no account yet. */
        val NewAccountCodes = setOf("form_identifier_not_found", "invitation_account_not_exists")

        val ProfileFields =
            mapOf(
                "first_name" to NativeAuthField.FirstName,
                "last_name" to NativeAuthField.LastName,
                "username" to NativeAuthField.Username,
                "password" to NativeAuthField.Password,
                "legal_accepted" to NativeAuthField.LegalAccepted,
            )
    }
}

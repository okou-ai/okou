package ai.okou.android.auth

import android.os.SystemClock
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A sign-in provider the workspace's Clerk instance offers. */
internal data class NativeAuthProvider(val id: String, val name: String)

internal enum class NativeAuthField {
    FirstName,
    LastName,
    Username,
    Password,
    LegalAccepted,
}

internal data class NativeAuthProfile(
    val firstName: String?,
    val lastName: String?,
    val username: String?,
    val password: String?,
    val legalAccepted: Boolean?,
)

/** Where an attempt stands after one request. */
internal sealed interface NativeAuthResult {
    data object Complete : NativeAuthResult

    data class Code(val canUsePassword: Boolean) : NativeAuthResult

    data object Password : NativeAuthResult

    data class Profile(val fields: Set<NativeAuthField>) : NativeAuthResult

    /** The account needs a step these pages do not have; Clerk's own flow has them all. */
    data object AdditionalVerification : NativeAuthResult

    data object Cancelled : NativeAuthResult

    data class Failed(val message: String?) : NativeAuthResult
}

/** The transport, verification and sessions under [NativeAuthModel], which Clerk's SDK owns. */
internal interface NativeAuthService {
    val providers: List<NativeAuthProvider>
    val termsUrl: String?
    val privacyUrl: String?

    /** Forgets the attempt in progress. */
    fun reset()

    /** Logs the email's account in, or creates one for an email that has none. */
    suspend fun startEmail(email: String): NativeAuthResult

    suspend fun startProvider(provider: NativeAuthProvider): NativeAuthResult

    suspend fun verify(code: String): NativeAuthResult

    suspend fun resendCode(): NativeAuthResult

    suspend fun submitPassword(password: String): NativeAuthResult

    suspend fun submitProfile(profile: NativeAuthProfile): NativeAuthResult
}

/**
 * iOS `NativeAuthFlow`: one way in for everyone. [Step.Options] holds the providers and the email
 * field, and the same Continue logs an existing account in or creates a new one. It outlives a
 * rotation, so a code already sent and a provider's page still open keep their attempt.
 */
@Stable
internal class NativeAuthModel(
    val service: NativeAuthService,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
) : ViewModel() {
    enum class Step {
        Options,
        Code,
        Password,
        Profile,
        AdditionalVerification,
    }

    val email = TextFieldState()
    val code = TextFieldState()
    val password = TextFieldState()
    val firstName = TextFieldState()
    val lastName = TextFieldState()
    val username = TextFieldState()
    var legalAccepted by mutableStateOf(false)

    var step by mutableStateOf(Step.Options)
        private set

    var requiredFields by mutableStateOf(emptySet<NativeAuthField>())
        private set

    /** The last request's failure; an empty message is one the service could not explain. */
    var error by mutableStateOf<String?>(null)
        private set

    var isWorking by mutableStateOf(false)
        private set

    var canUsePassword by mutableStateOf(false)
        private set

    /** When the code may be sent again, on [SystemClock.elapsedRealtime]. */
    var resendAvailableAt by mutableLongStateOf(0L)
        private set

    private var operation: Job? = null
    private var completed = false

    val canSubmitEmail: Boolean
        get() {
            val value = email.text.trim()
            return value.count { it == '@' } == 1 &&
                !value.startsWith('@') &&
                !value.endsWith('@') &&
                value.none(Char::isWhitespace)
        }

    val canSubmitProfile: Boolean
        get() = requiredFields.all { field ->
            when (field) {
                NativeAuthField.FirstName -> firstName.text.isNotBlank()
                NativeAuthField.LastName -> lastName.text.isNotBlank()
                NativeAuthField.Username -> username.text.isNotBlank()
                NativeAuthField.Password -> password.text.isNotEmpty()
                NativeAuthField.LegalAccepted -> legalAccepted
            }
        }

    /** The page is shown again: after a sign-out it starts over. */
    fun shown() {
        if (!completed) return
        retireOperation()
        reset()
        email.clearText()
    }

    /** Back to the first page; the email stays in its field to correct. */
    fun back() {
        if (!isWorking) reset()
    }

    fun startEmail() {
        if (!canSubmitEmail || isWorking) return
        email.setTextAndPlaceCursorAtEnd(email.text.trim().toString())
        run { service.startEmail(email.text.toString()) }
    }

    fun startProvider(provider: NativeAuthProvider) = run { service.startProvider(provider) }

    fun verify() {
        if (code.text.isNotEmpty()) run { service.verify(code.text.toString()) }
    }

    fun usePassword() {
        if (!canUsePassword || isWorking) return
        completed = false
        code.clearText()
        error = null
        step = Step.Password
    }

    fun submitPassword() {
        if (password.text.isNotEmpty()) run { service.submitPassword(password.text.toString()) }
    }

    fun submitProfile() {
        if (!canSubmitProfile) return
        fun value(field: NativeAuthField, state: TextFieldState) =
            state.text.toString().takeIf { field in requiredFields }
        val profile =
            NativeAuthProfile(
                firstName = value(NativeAuthField.FirstName, firstName),
                lastName = value(NativeAuthField.LastName, lastName),
                username = value(NativeAuthField.Username, username),
                password = value(NativeAuthField.Password, password),
                legalAccepted =
                    legalAccepted.takeIf { NativeAuthField.LegalAccepted in requiredFields },
            )
        run { service.submitProfile(profile) }
    }

    fun resendCode() {
        if (elapsedRealtime() >= resendAvailableAt) run { service.resendCode() }
    }

    private fun reset() {
        completed = false
        service.reset()
        code.clearText()
        password.clearText()
        firstName.clearText()
        lastName.clearText()
        username.clearText()
        legalAccepted = false
        requiredFields = emptySet()
        canUsePassword = false
        error = null
        step = Step.Options
    }

    private fun retireOperation() {
        val active = operation
        operation = null
        isWorking = false
        active?.cancel()
    }

    private fun run(request: suspend () -> NativeAuthResult) {
        if (isWorking) return
        completed = false
        error = null
        isWorking = true
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = currentCoroutineContext()[Job]
                try {
                    val result = request()
                    if (operation !== owner) return@launch
                    show(result)
                    // The session replaces this page; its controls stay busy until it does.
                    if (result == NativeAuthResult.Complete) delay(CompletionPatience)
                } finally {
                    if (operation === owner) {
                        operation = null
                        isWorking = false
                    }
                }
            }
        operation = job
        job.start()
    }

    private fun show(result: NativeAuthResult) {
        when (result) {
            NativeAuthResult.Complete -> {
                password.clearText()
                completed = true
            }
            is NativeAuthResult.Code -> {
                code.clearText()
                canUsePassword = result.canUsePassword
                resendAvailableAt = elapsedRealtime() + ResendDelay.inWholeMilliseconds
                step = Step.Code
            }
            NativeAuthResult.Password -> step = Step.Password
            is NativeAuthResult.Profile -> {
                password.clearText()
                requiredFields = result.fields
                step = Step.Profile
            }
            NativeAuthResult.AdditionalVerification -> {
                password.clearText()
                step = Step.AdditionalVerification
            }
            NativeAuthResult.Cancelled -> Unit
            is NativeAuthResult.Failed -> error = result.message.orEmpty()
        }
    }

    private companion object {
        val ResendDelay = 30.seconds
        val CompletionPatience = 10.seconds
    }
}

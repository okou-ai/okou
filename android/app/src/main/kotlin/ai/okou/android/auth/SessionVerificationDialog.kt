package ai.okou.android.auth

import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.R
import ai.okou.android.okouFormInputStyle
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val VerificationCodeLength = 6

private val VerificationCodeTransformation = InputTransformation {
    val text = asCharSequence()
    val digits =
        buildString(minOf(text.length, VerificationCodeLength)) {
            for (ch in text) {
                if (ch.isDigit()) {
                    append(ch)
                    if (length == VerificationCodeLength) break
                }
            }
        }
    if (!text.contentEquals(digits)) {
        replace(0, length, digits)
    }
}

internal class SessionVerificationPrompt {
    class Request(val source: VerificationSource) {
        private val input = CompletableDeferred<String?>()

        fun submit(code: String?) {
            input.complete(code)
        }

        suspend fun awaitCode(): String = input.await() ?: throw VerificationCancelled()
    }

    private class VerificationCancelled : Exception()

    private val active = MutableStateFlow<Request?>(null)
    private val lock = Mutex()
    val request = active.asStateFlow()

    suspend fun verify(authentication: Authentication, session: NativeSession) {
        lock.withLock {
            authentication.reverify(session) { source ->
                val challenge = Request(source)
                active.value = challenge
                try {
                    challenge.awaitCode()
                } finally {
                    active.value = null
                }
            }
        }
    }
}

@Composable
internal fun SessionVerificationDialog(prompt: SessionVerificationPrompt) {
    val pending by prompt.request.collectAsStateWithLifecycle()
    val request = pending ?: return
    val code = remember(request) { TextFieldState() }
    val focus = remember(request) { FocusRequester() }
    DisposableEffect(request) { onDispose { code.clearText() } }
    val title =
        when (request.source) {
            VerificationSource.Email -> R.string.verification_email
            VerificationSource.Sms -> R.string.verification_sms
            VerificationSource.Authenticator -> R.string.verification_authenticator
        }
    val titleText = stringResource(title)
    fun submit() {
        val value = code.text.toString()
        if (value.length != VerificationCodeLength) return
        code.clearText()
        request.submit(value)
    }
    OkouConfirmationDialog(
        title = titleText,
        confirm = stringResource(R.string.conversation_action_continue),
        onDismiss = {
            code.clearText()
            request.submit(null)
        },
        onConfirm = ::submit,
        confirmEnabled = code.text.length == VerificationCodeLength,
        secure = true,
    ) {
        OutlinedTextField(
            state = code,
            modifier =
                Modifier.fillMaxWidth()
                    .focusRequester(focus)
                    .testTag("session_verification_code_input")
                    .semantics {
                        contentDescription = titleText
                        if (request.source == VerificationSource.Sms) {
                            contentType = ContentType.SmsOtpCode
                        }
                    },
            textStyle = okouFormInputStyle(),
            lineLimits = TextFieldLineLimits.SingleLine,
            inputTransformation = VerificationCodeTransformation,
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = KeyboardType.NumberPassword,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
            onKeyboardAction = { submit() },
        )
        LaunchedEffect(request) { focus.requestFocus() }
    }
}

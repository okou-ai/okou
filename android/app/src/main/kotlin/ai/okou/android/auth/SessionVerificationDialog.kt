package ai.okou.android.auth

import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    var code by remember(request) { mutableStateOf("") }
    val title =
        when (request.source) {
            VerificationSource.Email -> R.string.verification_email
            VerificationSource.Sms -> R.string.verification_sms
            VerificationSource.Authenticator -> R.string.verification_authenticator
        }
    AlertDialog(
        onDismissRequest = { request.submit(null) },
        title = { Text(stringResource(title)) },
        text = {
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.filter(Char::isDigit).take(6) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            )
        },
        confirmButton = {
            TextButton(onClick = { request.submit(code) }, enabled = code.length == 6) {
                Text(stringResource(R.string.conversation_action_continue))
            }
        },
        dismissButton = {
            TextButton(onClick = { request.submit(null) }) {
                Text(stringResource(UiR.string.settings_cancel))
            }
        },
    )
}

package ai.okou.android.chat

import ai.okou.android.connectors.ConnectorAuthGrantKind
import ai.okou.android.connectors.ConnectorAuthMethod
import ai.okou.android.connectors.ConnectorOAuthLaunch
import ai.okou.android.connectors.ConnectorProblem
import ai.okou.android.connectors.ConnectorResult
import ai.okou.android.connectors.ConnectorServiceDetail
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.OAUTH_AUTHORIZATION_WINDOW
import ai.okou.android.connectors.canStartWithoutForm
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

sealed interface GmailSignIn {
    data class Connected(val connectionId: String) : GmailSignIn

    data object Cancelled : GmailSignIn

    data object Failed : GmailSignIn
}

private val gmailOwner = ConversationAuthorizationOwner.Gmail
private const val GMAIL = "gmail"

internal fun ConnectorServiceDetail.gmailOAuthMethod(): ConnectorAuthMethod? {
    if (entry.target != ConnectorTarget.Builtin(GMAIL)) return null
    return methods.singleOrNull()?.takeIf {
        it.id == "oauth" &&
            it.grantKind == ConnectorAuthGrantKind.AuthCode &&
            it.canStartWithoutForm()
    }
}

/** Reserves the conversation overlay for one approval and returns only its verified account. */
suspend fun ConversationConnectorAuthorization?.authorizeGmail(
    reconnectId: String?,
): GmailSignIn {
    if (this == null) return GmailSignIn.Failed
    return withTimeoutOrNull(OAUTH_AUTHORIZATION_WINDOW) { runGmailSignIn(reconnectId) }
        ?: GmailSignIn.Failed
}

private suspend fun ConversationConnectorAuthorization.runGmailSignIn(
    reconnectId: String?,
): GmailSignIn {
    if (owner.value != null || !tryAcquire(gmailOwner, GMAIL)) return GmailSignIn.Failed
    try {
        val state =
            connector.uiState.first {
                (it.detail.data != null && it.accounts.data != null) ||
                    it.detail.failure != null ||
                    it.accounts.failure != null
            }
        val method = state.detail.data?.gmailOAuthMethod() ?: return GmailSignIn.Failed
        if (
            !state.canChangeAccounts ||
                state.action != null ||
                (reconnectId != null &&
                    state.accountsFor(GMAIL).none {
                        it.id == reconnectId && it.authMethod == method.id
                    })
        )
            return GmailSignIn.Failed

        connector.startAuthorization(reconnectId, method.id, emptyMap())
        // A started attempt publishes its action synchronously. A later dismissal is cancellation.
        if (connector.uiState.value.action == null) return GmailSignIn.Failed
        val result =
            connector.uiState
                .first { snapshot ->
                    val action = snapshot.action
                    // The native runner owns verification after an ambiguous provider callback.
                    // Wait for its receipt, never start the provider or submit the code again.
                    when {
                        action == null -> true
                        action.busy || action.reconciling -> false
                        action.problem == ConnectorProblem.VerificationPending ||
                            action.problem == ConnectorProblem.VerificationNetwork -> false
                        else -> action.result != null || action.problem != null
                    }
                }
                .action ?: return GmailSignIn.Cancelled
        val id = result.target.connectionId
        return if (
            isOwnedBy(gmailOwner) &&
                result.target.slug == GMAIL &&
                result.result == ConnectorResult.Authorized &&
                id != null
        )
            GmailSignIn.Connected(id)
        else GmailSignIn.Failed
    } finally {
        release(gmailOwner)
    }
}

@Composable
fun GmailAuthorizationHost(authorization: ConversationConnectorAuthorization) {
    val owner by authorization.owner.collectAsStateWithLifecycle()
    if (owner != gmailOwner) return
    val connector = authorization.connector
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { connector.resume() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { connector.pause() }
    val state by connector.uiState.collectAsStateWithLifecycle()
    ConnectorOAuthLaunch(connector, state.action)
}

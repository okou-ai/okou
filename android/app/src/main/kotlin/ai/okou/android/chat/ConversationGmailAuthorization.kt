package ai.okou.android.chat

import ai.okou.android.connectors.ConnectorAuthGrantKind
import ai.okou.android.connectors.ConnectorOAuthLaunch
import ai.okou.android.connectors.ConnectorProblem
import ai.okou.android.connectors.ConnectorResult
import ai.okou.android.connectors.ConnectorTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal const val GmailReviewSwitch = "_googleOAuthRemediation"

internal sealed interface GmailSignIn {
    data class Connected(val connectionId: String) : GmailSignIn

    data object Cancelled : GmailSignIn

    data object Failed : GmailSignIn
}

private val gmailOwner = ConversationAuthorizationOwner.Gmail

internal suspend fun ConversationConnectorAuthorization?.authorizeGmailWithTimeout(
    mailbox: GmailTriggerMailbox?,
): GmailSignIn {
    if (this == null) return GmailSignIn.Failed
    return withTimeoutOrNull(15.minutes) {
        authorizeGmail(mailbox?.reconnectId, mailbox?.connectorSlug ?: "google-gmail-mcp")
    } ?: GmailSignIn.Failed
}

/** Only this attempt can consume the verified account result. No default-account lookup. */
internal suspend fun ConversationConnectorAuthorization.authorizeGmail(
    reconnectId: String?,
    slug: String,
): GmailSignIn {
    if (owner.value != null || !tryAcquire(gmailOwner, slug)) return GmailSignIn.Failed
    try {
        val state =
            connector.uiState.first {
                (it.detail.data != null && it.accounts.data != null) ||
                    it.detail.failure != null ||
                    it.accounts.failure != null
            }
        val detail = state.detail.data ?: return GmailSignIn.Failed
        val method = detail.methods.singleOrNull() ?: return GmailSignIn.Failed
        if (
            detail.entry.target != ConnectorTarget.Builtin(slug) ||
                method.manualFields.isNotEmpty() ||
                method.startOptions.isNotEmpty() ||
                method.id != "oauth" ||
                method.grantKind != ConnectorAuthGrantKind.AuthCode ||
                !state.canChangeAccounts ||
                state.action != null ||
                (reconnectId != null &&
                    state.accountsFor(slug).none {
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
                result.target.slug == slug &&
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
internal fun GmailAuthorizationHost(authorization: ConversationConnectorAuthorization) {
    val owner by authorization.owner.collectAsStateWithLifecycle()
    if (owner != gmailOwner) return
    val connector = authorization.connector
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { connector.resume() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { connector.pause() }
    val state by connector.uiState.collectAsStateWithLifecycle()
    ConnectorOAuthLaunch(connector, state.action)
}

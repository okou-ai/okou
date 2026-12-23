package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.FeatureSwitchSnapshot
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal const val GmailActionSwitch = "_googleOAuthRemediation"

internal class ConversationGmailActions(
    attachmentService: GmailAttachmentService?,
    triggerService: GmailTriggerService?,
    composer: ChatComposerService,
    history: StateFlow<ConversationUiState>,
    val switches: StateFlow<FeatureSwitchSnapshot>,
    val authorization: ConversationConnectorAuthorization?,
    scope: CoroutineScope,
    onAccepted: (String) -> Unit,
    onSessionFailure: (ApiFailure) -> Unit,
) {
    private fun enabled() = switches.value[GmailActionSwitch] == true

    private suspend fun authorize(reconnectId: String?) =
        withTimeoutOrNull(15.minutes) { authorization?.authorizeGmail(reconnectId) }

    val attachments = attachmentService?.let {
        GmailAttachmentModel(
            it,
            scope,
            enabled = ::enabled,
            authorize = { access -> authorize(access.reconnectId) },
            onAccepted = onAccepted,
            onSessionFailure = onSessionFailure,
            recorded = { card -> history.value.recordedInput(card.threadId, card.inputId) },
        )
    }

    val triggers = triggerService?.let {
        GmailTriggerModel(
            it,
            composer,
            history,
            scope,
            ::enabled,
            ::authorize,
            onAccepted,
            onSessionFailure,
        )
    }

    init {
        scope.launch {
            switches.collect { if (it[GmailActionSwitch] != true) clear() }
        }
        scope.launch { history.collect { attachments?.onHistoryChanged() } }
    }

    fun clear() {
        attachments?.clear()
        triggers?.clear()
    }
}

private val gmailOwner = ConversationAuthorizationOwner.Gmail

/** Only this attempt can consume the verified account result. No default-account lookup. */
internal suspend fun ConversationConnectorAuthorization.authorizeGmail(
    reconnectId: String?,
): String? {
    if (owner.value != null || !tryAcquire(gmailOwner, "gmail")) return null
    try {
        val state =
            connector.uiState.first {
                (it.detail.data != null && it.accounts.data != null) ||
                    it.detail.failure != null ||
                    it.accounts.failure != null
            }
        val detail = state.detail.data ?: return null
        val method = detail.methods.singleOrNull() ?: return null
        if (
            detail.entry.target != ConnectorTarget.Builtin("gmail") ||
                method.manualFields.isNotEmpty() ||
                method.startOptions.isNotEmpty() ||
                method.id != "oauth" ||
                method.grantKind != ConnectorAuthGrantKind.AuthCode ||
                !state.canChangeAccounts ||
                state.action != null ||
                (reconnectId != null &&
                    state.accountsFor("gmail").none {
                        it.id == reconnectId && it.authMethod == method.id
                    })
        )
            return null

        connector.startAuthorization(reconnectId, method.id, emptyMap())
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
                .action
        return result
            ?.takeIf {
                isOwnedBy(gmailOwner) &&
                    it.target.slug == "gmail" &&
                    it.result == ConnectorResult.Authorized
            }
            ?.target
            ?.connectionId
    } finally {
        release(gmailOwner)
    }
}

@Composable
internal fun GmailAuthorizationHost(cards: ConversationGmailActions) {
    val authorization = cards.authorization ?: return
    val owner by authorization.owner.collectAsStateWithLifecycle()
    if (owner != gmailOwner) return
    val connector = authorization.connector
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { connector.resume() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { connector.pause() }
    val state by connector.uiState.collectAsStateWithLifecycle()
    ConnectorOAuthLaunch(connector, state.action)
}

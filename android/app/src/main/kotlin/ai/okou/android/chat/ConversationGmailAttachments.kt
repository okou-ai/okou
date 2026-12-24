package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.FeatureSwitchSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal class ConversationGmailAttachments(
    service: GmailAttachmentService,
    history: StateFlow<ConversationUiState>,
    val switches: StateFlow<FeatureSwitchSnapshot>,
    authorization: ConversationConnectorAuthorization?,
    scope: CoroutineScope,
    onAccepted: (String) -> Unit,
    onSessionFailure: (ApiFailure) -> Unit,
) {
    val model =
        GmailAttachmentModel(
            service,
            scope,
            enabled = { switches.value[GmailReviewSwitch] == true },
            authorize = { access ->
                val signIn = authorization.authorizeGmailWithTimeout(access.reconnectId)
                (signIn as? GmailSignIn.Connected)?.connectionId
            },
            onAccepted = onAccepted,
            onSessionFailure = onSessionFailure,
            recorded = { card -> history.value.recordedInput(card.threadId, card.inputId) },
        )

    init {
        scope.launch {
            switches.collect { if (it[GmailReviewSwitch] != true) model.clear() }
        }
        scope.launch { history.collect { model.onHistoryChanged() } }
    }
}

package ai.okou.android.chat

import ai.okou.android.connectors.ConnectorModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class ConversationAuthorizationOwner {
    ConnectorCard,
    MailDraft,
}

/**
 * Coordinates exclusive ownership of the single chat-overlay [ConnectorModel] shared by connector
 * conversation cards and mail draft reconnect sheets, leaving the Connectors tab isolated.
 */
internal class ConversationConnectorAuthorization(internal val connector: ConnectorModel) {
    private val mutableOwner = MutableStateFlow<ConversationAuthorizationOwner?>(null)
    val owner: StateFlow<ConversationAuthorizationOwner?> = mutableOwner.asStateFlow()

    val canDismiss: Boolean
        get() = connector.uiState.value.action?.canDismissConversationPanel != false

    fun isOwnedBy(requester: ConversationAuthorizationOwner): Boolean =
        mutableOwner.value == requester

    fun isAvailableFor(requester: ConversationAuthorizationOwner): Boolean {
        val current = mutableOwner.value
        return current == null || current == requester
    }

    fun tryAcquire(requester: ConversationAuthorizationOwner, slug: String): Boolean {
        if (!isAvailableFor(requester)) return false
        mutableOwner.value = requester
        connector.dismissAction()
        connector.setOpen(true, loadBrowse = false)
        connector.select(slug)
        return true
    }

    fun release(requester: ConversationAuthorizationOwner) {
        if (mutableOwner.value != requester) return
        mutableOwner.value = null
        connector.dismissAction()
        connector.setOpen(false)
        connector.select(null)
    }
}

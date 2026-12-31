package ai.okou.android.chat

import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The host arbitrates the conversation's single overlay slot, including mail reconnect. */
interface ConnectorCardOverlays {
    fun showAuthorization(owner: ConversationAuthorizationOwner): Boolean

    fun closeAuthorization(owner: ConversationAuthorizationOwner, returnFocus: Boolean = false)
}

enum class ConversationAuthorizationOwner {
    MailDraft,
}

class ConversationConnectorAuthorization(
    val connector: ConnectorModel,
    val overlays: ConnectorCardOverlays,
) {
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
        if (!isAvailableFor(requester) || !overlays.showAuthorization(requester)) return false
        mutableOwner.update { requester }
        connector.dismissAction()
        connector.setOpen(true, loadBrowse = false)
        connector.select(ConnectorTarget.Builtin(slug))
        return true
    }

    fun release(requester: ConversationAuthorizationOwner, returnFocus: Boolean = false) {
        if (mutableOwner.value != requester) return
        mutableOwner.update { null }
        connector.setOpen(false)
        connector.dismissAction()
        connector.select(null)
        overlays.closeAuthorization(requester, returnFocus = returnFocus)
    }
}

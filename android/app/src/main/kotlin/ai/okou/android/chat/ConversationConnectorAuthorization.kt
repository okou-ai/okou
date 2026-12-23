package ai.okou.android.chat

import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal enum class ConversationAuthorizationOwner : ConversationCardOverlay {
    ConnectorCard,
    MailDraft,
    GmailAttachment,
}

/**
 * Coordinates exclusive ownership of the single chat-overlay [ConnectorModel] shared by connector
 * conversation cards and mail draft reconnect sheets, leaving the Connectors tab isolated.
 */
internal class ConversationConnectorAuthorization(
    internal val connector: ConnectorModel,
    internal val overlays: ConversationCardOverlaySlot,
) {
    private val mutableOwner = MutableStateFlow<ConversationAuthorizationOwner?>(null)
    val owner: StateFlow<ConversationAuthorizationOwner?> = mutableOwner.asStateFlow()
    private var customCanDismiss: (() -> Boolean)? = null

    val canDismiss: Boolean
        get() =
            (customCanDismiss?.invoke() ?: true) &&
                connector.uiState.value.action?.canDismissConversationPanel != false

    fun isOwnedBy(requester: ConversationAuthorizationOwner): Boolean =
        mutableOwner.value == requester

    fun isAvailableFor(requester: ConversationAuthorizationOwner): Boolean {
        val current = mutableOwner.value
        return current == null || current == requester
    }

    fun tryAcquire(requester: ConversationAuthorizationOwner, slug: String): Boolean {
        if (!isAvailableFor(requester) || !overlays.show(requester)) return false
        mutableOwner.update { requester }
        customCanDismiss = null
        connector.dismissAction()
        connector.setOpen(true, loadBrowse = false)
        connector.select(ConnectorTarget.Builtin(slug))
        return true
    }

    fun tryAcquireCustom(
        requester: ConversationAuthorizationOwner,
        canDismiss: () -> Boolean,
    ): Boolean {
        if (!isAvailableFor(requester) || !overlays.show(requester)) return false
        mutableOwner.update { requester }
        customCanDismiss = canDismiss
        connector.setOpen(false)
        connector.dismissAction()
        connector.select(null)
        return true
    }

    fun release(requester: ConversationAuthorizationOwner, returnFocus: Boolean = false) {
        if (mutableOwner.value != requester) return
        mutableOwner.update { null }
        customCanDismiss = null
        connector.setOpen(false)
        connector.dismissAction()
        connector.select(null)
        overlays.close(requester, returnFocus = returnFocus)
    }
}

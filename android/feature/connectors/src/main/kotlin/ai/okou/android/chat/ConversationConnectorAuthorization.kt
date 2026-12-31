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

    fun isReviewingPermissions(id: String): Boolean
}

enum class ConversationAuthorizationOwner {
    ConnectorCard,
    MailDraft,
    Gmail,
}

/**
 * Coordinates exclusive ownership of the single chat-overlay [ConnectorModel] shared by connector
 * conversation cards and mail draft reconnect sheets, leaving the Connectors tab isolated.
 */
class ConversationConnectorAuthorization(
    val connector: ConnectorModel,
    val overlays: ConnectorCardOverlays,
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
        if (!isAvailableFor(requester) || !overlays.showAuthorization(requester)) return false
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
        if (!isAvailableFor(requester) || !overlays.showAuthorization(requester)) return false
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
        // A retired inline approval has no panel to resume. Its in-flight start or receipt
        // must not reach the next card that selects Gmail on this model.
        if (requester == ConversationAuthorizationOwner.Gmail) connector.clearInlineAuthorization()
        else connector.dismissAction()
        connector.select(null)
        overlays.closeAuthorization(requester, returnFocus = returnFocus)
    }
}

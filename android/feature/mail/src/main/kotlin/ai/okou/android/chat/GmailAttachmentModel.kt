package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAuthorizationLostOrNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

sealed interface GmailAttachmentState {
    data object Checking : GmailAttachmentState

    data class Review(val access: GmailAccess) : GmailAttachmentState

    data object Working : GmailAttachmentState

    data object Submitted : GmailAttachmentState

    data object Closed : GmailAttachmentState

    data object Unavailable : GmailAttachmentState

    data object Unconfirmed : GmailAttachmentState
}

/**
 * Workspace-owned, main-thread operations. A row remount or provider return never replays a POST.
 */
class GmailAttachmentModel(
    private val service: GmailAttachmentService,
    private val scope: CoroutineScope,
    private val enabled: () -> Boolean,
    private val authorize: suspend (GmailAccess.Connect) -> String?,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val recorded: (GmailAttachmentRequest) -> FollowupDelivery? = { null },
) {
    private val mutable =
        MutableStateFlow<Map<GmailAttachmentRequest, GmailAttachmentState>>(emptyMap())
    val states = mutable.asStateFlow()
    private val cards = ConversationCardTracker<GmailAttachmentRequest>(scope)
    private val reads = mutableMapOf<GmailAttachmentRequest, CoalescedRead<GmailAccess>>()

    fun activate(card: GmailAttachmentRequest) {
        if (cards.activate(card)) refresh(card)
    }

    fun deactivate(card: GmailAttachmentRequest) {
        if (cards.deactivate(card)) reads.remove(card)?.cancel()
    }

    fun onConversationChanged(threadId: String?) {
        for (card in states.value.keys) {
            if (card.threadId.equals(threadId, ignoreCase = true)) continue
            reads.remove(card)?.cancel()
            cards.cancel(card)
            mutable.update { it - card }
        }
    }

    fun onConversationReopened(threadId: String) {
        for (card in cards.visibleKeys) {
            if (card.threadId.equals(threadId, ignoreCase = true)) {
                reads[card]?.replace(keepScheduledRetry = true) ?: refresh(card)
            }
        }
    }

    fun onChatChanges(changes: ChatChanges) {
        if (
            changes.resync ||
                changes.connectorAccountAccess ||
                "gmail" in changes.mailConnectorSlugs
        ) {
            for (card in cards.visibleKeys) refresh(card)
        }
    }

    private fun refresh(card: GmailAttachmentRequest) {
        if (states.value[card] != GmailAttachmentState.Unconfirmed) check(card, refresh = true)
    }

    fun onHistoryChanged() {
        for (card in states.value.keys) {
            if (reconcile(card)) cards.cancel(card)
        }
    }

    private fun reconcile(card: GmailAttachmentRequest): Boolean {
        val state =
            when (recorded(card)) {
                FollowupDelivery.Sent -> GmailAttachmentState.Submitted
                FollowupDelivery.Rejected,
                FollowupDelivery.Revoked -> GmailAttachmentState.Closed
                null -> return false
            }
        reads.remove(card)?.cancel()
        if (states.value[card] != state) set(card, state)
        return true
    }

    private fun set(card: GmailAttachmentRequest, state: GmailAttachmentState) {
        mutable.update { it + (card to state) }
    }

    fun check(card: GmailAttachmentRequest, refresh: Boolean = false) {
        val state = states.value[card]
        if (
            state == GmailAttachmentState.Submitted ||
                state == GmailAttachmentState.Closed ||
                (state != null && !refresh)
        )
            return
        if (!enabled() || cards.hasJob(card) || reconcile(card)) return
        if (state !is GmailAttachmentState.Review) set(card, GmailAttachmentState.Checking)
        reads
            .getOrPut(card) {
                CoalescedRead(
                    scope = scope,
                    canRead = {
                        enabled() &&
                            states.value[card] != GmailAttachmentState.Submitted &&
                            !reconcile(card)
                    },
                    read = { service.check(card) },
                    onSuccess = { set(card, review(it)) },
                    onFailure = { error, _ ->
                        if (error !is ApiFailure) throw error
                        set(card, GmailAttachmentState.Unavailable)
                        onSessionFailure(error)
                    },
                    isAccessDenied = Throwable::isAuthorizationLostOrNotFound,
                    onFinish = { reads.remove(card) },
                )
            }
            .refresh()
    }

    fun cancel(card: GmailAttachmentRequest) {
        if (states.value[card] is GmailAttachmentState.Review) {
            reads.remove(card)?.cancel()
            set(card, GmailAttachmentState.Closed)
        }
    }

    fun approve(card: GmailAttachmentRequest, reviewed: GmailAttachmentState?) {
        if (reviewed !is GmailAttachmentState.Review || states.value[card] != reviewed) return
        run(card) {
            var access = service.check(card)
            checkOwner(card)
            if (access != reviewed.access) return@run review(access)
            if (access == GmailAccess.Ready) {
                access = submit(card) ?: return@run GmailAttachmentState.Unconfirmed
                checkOwner(card)
            }
            if (access is GmailAccess.Connect) {
                val confirmed = authorize(access) ?: return@run reviewed
                checkOwner(card)
                if (
                    !isStrictUuid(confirmed) ||
                        (access.reconnectId != null && !confirmed.equals(access.reconnectId, true))
                )
                    return@run GmailAttachmentState.Unavailable
                // The server compares the receipt to the Google subject of the original MCP
                // account.
                access = submit(card, confirmed) ?: return@run GmailAttachmentState.Unconfirmed
                checkOwner(card)
            }
            if (access == GmailAccess.Submitted) onAccepted(card.threadId)
            review(access)
        }
    }

    // Only a failure while writing can mean that the server accepted an input without a receipt.
    private suspend fun submit(
        card: GmailAttachmentRequest,
        connectionId: String? = null,
    ): GmailAccess? =
        try {
            service.approve(card, connectionId)
        } catch (error: ApiFailure) {
            checkOwner(card)
            if (error is ApiFailure.Http && error.status in 400..499) throw error
            onSessionFailure(error)
            null
        }

    fun clear() {
        reads.values.toList().forEach { it.cancel() }
        cards.clear()
        mutable.value = emptyMap()
    }

    private fun review(access: GmailAccess) =
        if (access == GmailAccess.Submitted) GmailAttachmentState.Submitted
        else GmailAttachmentState.Review(access)

    private suspend fun checkOwner(card: GmailAttachmentRequest) {
        currentCoroutineContext().ensureActive()
        // A receipt may already be in history before its collector or an OAuth return runs.
        if (!enabled() || reconcile(card))
            throw CancellationException("Attachment approval is no longer active")
    }

    private fun run(
        card: GmailAttachmentRequest,
        operation: suspend () -> GmailAttachmentState,
    ) {
        if (!enabled() || reconcile(card)) return
        reads.remove(card)?.cancel()
        cards.launchExclusive(card, onStarted = { set(card, GmailAttachmentState.Working) }) {
            checkOwner(card)
            val next =
                try {
                    operation()
                } catch (error: ApiFailure) {
                    checkOwner(card)
                    onSessionFailure(error)
                    GmailAttachmentState.Unavailable
                }
            checkOwner(card)
            set(card, next)
        }
    }
}

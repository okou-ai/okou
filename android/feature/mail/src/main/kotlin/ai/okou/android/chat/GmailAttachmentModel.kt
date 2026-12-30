package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAuthorizationLostOrNotFound
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.api.writeDidNotExecute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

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
    // Only receipt IDs survive a chat switch. The card contains the sender, filenames and URL.
    private val pendingInputs = mutableSetOf<String>()

    fun activate(card: GmailAttachmentRequest) {
        if (cards.activate(card)) refresh(card)
    }

    fun deactivate(card: GmailAttachmentRequest) {
        if (cards.deactivate(card)) reads[card]?.cancel(keepScheduledRetry = true)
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
            if (card.threadId.equals(threadId, ignoreCase = true)) refresh(card, reopen = true)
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

    private fun refresh(card: GmailAttachmentRequest, reopen: Boolean = false) {
        val read = reads[card]
        when {
            card.inputId in pendingInputs ->
                if (canRead(card) && read == null) set(card, GmailAttachmentState.Unconfirmed)
            reopen && read != null -> read.replace(keepScheduledRetry = true)
            else -> check(card, refresh = true)
        }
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
        pendingInputs.remove(card.inputId)
        reads.remove(card)?.cancel()
        if (states.value[card] != state) set(card, state)
        return true
    }

    private fun set(card: GmailAttachmentRequest, state: GmailAttachmentState) {
        mutable.update { it + (card to state) }
    }

    private fun canRead(card: GmailAttachmentRequest): Boolean {
        val state = states.value[card]
        return scope.isActive &&
            cards.isVisible(card) &&
            enabled() &&
            !cards.hasJob(card) &&
            state != GmailAttachmentState.Submitted &&
            state != GmailAttachmentState.Closed &&
            !reconcile(card)
    }

    fun check(card: GmailAttachmentRequest, refresh: Boolean = false) {
        val state = states.value[card]
        if ((state != null && !refresh) || !canRead(card)) return
        if (state !is GmailAttachmentState.Review) set(card, GmailAttachmentState.Checking)
        val slot =
            reads.getOrPut(card) {
                lateinit var created: CoalescedRead<GmailAccess>
                created =
                    CoalescedRead(
                        scope = scope,
                        canRead = { canRead(card) },
                        read = { service.check(card) },
                        onSuccess = {
                            pendingInputs.remove(card.inputId)
                            set(card, review(it))
                        },
                        onFailure = { error, denied ->
                            if (error !is ApiFailure) throw error
                            if (denied) pendingInputs.remove(card.inputId)
                            set(card, failureState(card))
                            onSessionFailure(error)
                        },
                        isAccessDenied = Throwable::isAuthorizationLostOrNotFound,
                        rerunPendingOnFailure = ::rerunWhileRetriesRemain,
                        onFinish = { reads.remove(card, created) },
                    )
                created
            }
        slot.refresh()
        if (!slot.running) reads.remove(card, slot)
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
            if (access == GmailAccess.Ready) access = submit(card)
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
                access = submit(card, confirmed)
            }
            if (access == GmailAccess.Submitted) onAccepted(card.threadId)
            review(access)
        }
    }

    // Leaving during the POST cancels the local job without proving the server rejected it.
    private suspend fun submit(
        card: GmailAttachmentRequest,
        connectionId: String? = null,
    ): GmailAccess {
        pendingInputs.add(card.inputId)
        val access = service.approve(card, connectionId)
        checkOwner(card)
        pendingInputs.remove(card.inputId)
        return access
    }

    private fun failureState(card: GmailAttachmentRequest) =
        if (card.inputId in pendingInputs) GmailAttachmentState.Unconfirmed
        else GmailAttachmentState.Unavailable

    fun clear() {
        reads.values.toList().forEach { it.cancel() }
        cards.clear()
        pendingInputs.clear()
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
                    if (
                        error.writeDidNotExecute() ||
                            error is ApiFailure.Http && error.status == 409
                    )
                        pendingInputs.remove(card.inputId)
                    onSessionFailure(error)
                    failureState(card)
                }
            checkOwner(card)
            set(card, next)
        }
    }
}

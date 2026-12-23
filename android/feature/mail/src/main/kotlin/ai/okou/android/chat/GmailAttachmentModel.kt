package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
) {
    private val mutable =
        MutableStateFlow<Map<GmailAttachmentRequest, GmailAttachmentState>>(emptyMap())
    val states = mutable.asStateFlow()
    private val jobs = mutableMapOf<GmailAttachmentRequest, Job>()

    fun check(card: GmailAttachmentRequest, refresh: Boolean = false) {
        val state = states.value[card]
        if (
            state == GmailAttachmentState.Submitted ||
                state == GmailAttachmentState.Closed ||
                (state != null && !refresh)
        )
            return
        run(card, GmailAttachmentState.Checking) {
            review(service.check(card))
        }
    }

    fun cancel(card: GmailAttachmentRequest) {
        if (states.value[card] is GmailAttachmentState.Review) {
            mutable.update { it + (card to GmailAttachmentState.Closed) }
        }
    }

    fun approve(card: GmailAttachmentRequest) {
        val reviewed = states.value[card] as? GmailAttachmentState.Review ?: return
        run(card, GmailAttachmentState.Working) {
            var access = service.check(card)
            checkOwner()
            if (access != reviewed.access) return@run review(access)
            if (access == GmailAccess.Ready) {
                access = submit(card) ?: return@run GmailAttachmentState.Unconfirmed
                checkOwner()
            }
            if (access is GmailAccess.Connect) {
                val confirmed = authorize(access) ?: return@run reviewed
                checkOwner()
                if (
                    !isStrictUuid(confirmed) ||
                        (access.reconnectId != null && !confirmed.equals(access.reconnectId, true))
                )
                    return@run GmailAttachmentState.Unavailable
                // The server compares the receipt to the Google subject of the original MCP
                // account.
                access = submit(card, confirmed) ?: return@run GmailAttachmentState.Unconfirmed
                checkOwner()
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
            checkOwner()
            if (error is ApiFailure.Http && error.status in 400..499) throw error
            onSessionFailure(error)
            null
        }

    fun clear() {
        val pending = jobs.values.toList()
        jobs.clear()
        pending.forEach { it.cancel() }
        mutable.value = emptyMap()
    }

    private fun review(access: GmailAccess) =
        if (access == GmailAccess.Submitted) GmailAttachmentState.Submitted
        else GmailAttachmentState.Review(access)

    private suspend fun checkOwner() {
        currentCoroutineContext().ensureActive()
        if (!enabled()) throw CancellationException("Attachment approval is no longer active")
    }

    private fun run(
        card: GmailAttachmentRequest,
        pending: GmailAttachmentState,
        operation: suspend () -> GmailAttachmentState,
    ) {
        if (!enabled() || card in jobs) return
        mutable.update { it + (card to pending) }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    checkOwner()
                    val next =
                        try {
                            operation()
                        } catch (error: ApiFailure) {
                            checkOwner()
                            onSessionFailure(error)
                            GmailAttachmentState.Unavailable
                        }
                    checkOwner()
                    mutable.update { it + (card to next) }
                } finally {
                    jobs.remove(card, currentCoroutineContext()[Job])
                }
            }
        jobs[card] = job
        job.start()
    }
}

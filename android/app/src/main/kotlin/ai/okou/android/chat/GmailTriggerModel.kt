package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1Type
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7Type
import ai.okou.android.auth.FeatureSwitchSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal sealed interface GmailTriggerState {
    data object Checking : GmailTriggerState

    data object Closed : GmailTriggerState

    data class Unavailable(val afterApproval: Boolean) : GmailTriggerState

    data class Review(
        val proposal: GmailTriggerProposal,
        val selected: GmailTriggerMailbox? = proposal.mailboxes.singleOrNull(),
        val busy: Boolean = false,
    ) : GmailTriggerState {
        val canApprove
            get() = !busy && (selected != null || proposal.mailboxes.isEmpty())

        val needsConnection
            get() = proposal.mailboxes.isEmpty() || selected?.needsConnection == true
    }

    data class Created(val proposal: GmailTriggerProposal?, val followup: FollowupState) :
        GmailTriggerState
}

/** Creation and the chat input have separate receipts. Only an explicit tap starts either write. */
internal class GmailTriggerModel(
    private val service: GmailTriggerService,
    composer: ChatComposerService,
    private val history: StateFlow<ConversationUiState>,
    scope: CoroutineScope,
    val switches: StateFlow<FeatureSwitchSnapshot>,
    private val authorize: suspend (String?) -> String?,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
) {
    private val continuation = ChatActionContinuation(composer, history)
    private val entries = MutableStateFlow<Map<GmailTriggerRequest, GmailTriggerState>>(emptyMap())
    private val jobs = ConversationCardTracker<GmailTriggerRequest>(scope)

    init {
        scope.launch {
            switches.collect { if (it[GmailAttachmentSwitch] != true) clear() }
        }
    }

    private fun project(
        card: GmailTriggerRequest,
        state: GmailTriggerState?,
        history: ConversationUiState,
    ): GmailTriggerState {
        val receipt =
            history.recordedInput(card.threadId, card.id)
                ?: return state ?: GmailTriggerState.Checking
        val created = state as? GmailTriggerState.Created
        return GmailTriggerState.Created(
            created?.proposal ?: (state as? GmailTriggerState.Review)?.proposal,
            (created?.followup ?: FollowupState.Idle).reconcile(receipt),
        )
    }

    fun current(card: GmailTriggerRequest) = project(card, entries.value[card], history.value)

    fun observe(card: GmailTriggerRequest): Flow<GmailTriggerState> =
        entries
            .combine(history) { states, transcript ->
                // A same-chat deep link can clear a pending read without unmounting the card.
                val state = project(card, states[card], transcript)
                if (state == GmailTriggerState.Checking && card !in states) check(card)
                state
            }
            .distinctUntilChanged()

    private fun active(card: GmailTriggerRequest): Boolean {
        val state = history.value
        return switches.value[GmailAttachmentSwitch] == true &&
            state.thread?.id.equals(card.threadId, ignoreCase = true) &&
            state.phase != HistoryPhase.Missing &&
            continuation.recorded(card.threadId, card.id) == null
    }

    private fun set(card: GmailTriggerRequest, state: GmailTriggerState) {
        entries.update { it + (card to state) }
    }

    fun check(card: GmailTriggerRequest) {
        val state = current(card)
        if (
            !active(card) ||
                (state != GmailTriggerState.Checking && state !is GmailTriggerState.Unavailable)
        )
            return
        jobs.launchExclusive(card, onStarted = { set(card, GmailTriggerState.Checking) }) {
            try {
                val proposal = service.review(card)
                currentCoroutineContext().ensureActive()
                if (!active(card)) return@launchExclusive
                set(
                    card,
                    if (proposal.created) GmailTriggerState.Created(proposal, FollowupState.Idle)
                    else GmailTriggerState.Review(proposal),
                )
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                onSessionFailure(error)
                set(card, GmailTriggerState.Unavailable(afterApproval = false))
            }
        }
    }

    fun select(card: GmailTriggerRequest, mailbox: GmailTriggerMailbox) {
        val review = current(card) as? GmailTriggerState.Review ?: return
        if (!review.busy && mailbox in review.proposal.mailboxes)
            set(card, review.copy(selected = mailbox))
    }

    fun cancel(card: GmailTriggerRequest) {
        val review = current(card) as? GmailTriggerState.Review ?: return
        if (!review.busy) set(card, GmailTriggerState.Closed)
    }

    fun approve(card: GmailTriggerRequest, review: GmailTriggerState.Review, prompt: String) {
        if (!active(card) || current(card) !== review || !review.canApprove) return
        jobs.launchExclusive(card, onStarted = { set(card, review.copy(busy = true)) }) {
            val source = review.selected
            val connectionId =
                if (review.needsConnection) {
                    // Release the shared sign-in slot if another device finishes this request.
                    val receipt = launch {
                        val settled = history.first {
                            it.recordedInput(card.threadId, card.id) != null
                        }
                        set(card, project(card, review, settled))
                        jobs.cancel(card)
                    }
                    try {
                        authorize(source?.reconnectId)
                    } finally {
                        receipt.cancel()
                    }
                } else source?.id
            currentCoroutineContext().ensureActive()
            if (!active(card)) return@launchExclusive
            if (connectionId == null) {
                set(card, review)
                return@launchExclusive
            }
            try {
                service.confirm(card, source, connectionId)
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                onSessionFailure(error)
                // A lost response may mean there is already a watch. Re-read before any retry.
                set(card, GmailTriggerState.Unavailable(afterApproval = true))
                return@launchExclusive
            }
            currentCoroutineContext().ensureActive()
            if (active(card)) send(card, review.proposal, prompt)
        }
    }

    fun continueChat(card: GmailTriggerRequest, prompt: String) {
        val created = current(card) as? GmailTriggerState.Created ?: return
        if (!active(card) || !created.followup.canSend) return
        jobs.launchExclusive(card) { send(card, created.proposal, prompt) }
    }

    private suspend fun send(
        card: GmailTriggerRequest,
        proposal: GmailTriggerProposal?,
        prompt: String,
    ) {
        set(card, GmailTriggerState.Created(proposal, FollowupState.Sending))
        val followup =
            try {
                continuation
                    .sendDocument(card.threadId, card.id, prompt, card.followupDocument(prompt))
                    .toFollowupState()
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                onSessionFailure(error)
                FollowupState.Failed
            }
        currentCoroutineContext().ensureActive()
        set(card, GmailTriggerState.Created(proposal, followup))
        if (followup == FollowupState.Sent) onAccepted(card.threadId)
    }

    fun clear() {
        jobs.clear()
        entries.value = emptyMap()
    }
}

private fun GmailTriggerRequest.followupDocument(prompt: String) =
    SendRequestVariant1UserMessage(
        CanonicalInteger1,
        listOf(
            SendRequestVariant1UserMessagePartsItemVariant1(
                SendRequestVariant1UserMessagePartsItemVariant1Type.TEXT,
                prompt,
            ),
            SendRequestVariant1UserMessagePartsItemVariant7(
                SendRequestVariant1UserMessagePartsItemVariant7Type.ADDITIONAL_INFO,
                "Gmail trigger $id was created for assistant message $eventId. " +
                    "Verify with okou workflow automation show $id. Do not create another trigger.",
            ),
        ),
    )

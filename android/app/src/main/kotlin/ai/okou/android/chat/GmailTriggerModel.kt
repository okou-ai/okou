package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1Type
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7Type
import ai.okou.android.api.writeDidNotExecute
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.chat.GmailTriggerState.Created
import ai.okou.android.chat.GmailTriggerState.Review
import ai.okou.android.chat.GmailTriggerState.Unavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal sealed interface GmailTriggerState {
    data object Checking : GmailTriggerState

    data object Closed : GmailTriggerState

    enum class Unavailable : GmailTriggerState {
        CheckFailed,
        WrongMailbox,
        MissingLabel,
        ReviewRequired,
        Unconfirmed,
    }

    data class Review(
        val proposal: GmailTriggerProposal,
        val selected: GmailTriggerMailbox? = proposal.mailboxes.singleOrNull(),
        val phase: Phase = Phase.Ready,
    ) : GmailTriggerState {
        enum class Phase {
            Ready,
            Submitting,
            SignInFailed,
        }

        val busy
            get() = phase == Phase.Submitting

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
    private val authorize: suspend (String?) -> GmailSignIn,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
) {
    private val continuation = ChatActionContinuation(composer, history)
    private val entries = MutableStateFlow<Map<GmailTriggerRequest, GmailTriggerState>>(emptyMap())
    private val jobs = ConversationCardTracker<GmailTriggerRequest>(scope)

    init {
        scope.launch {
            switches.collect { if (it[GmailReviewSwitch] != true) clear() else loadVisible() }
        }
        scope.launch {
            history.collect {
                for (card in entries.value.keys) {
                    if (!inConversation(card)) {
                        jobs.cancel(card)
                        entries.update { it - card }
                    } else reconcileReceipt(card)
                }
                loadVisible()
            }
        }
    }

    fun current(card: GmailTriggerRequest) = entries.value[card] ?: GmailTriggerState.Checking

    fun observe(card: GmailTriggerRequest): Flow<GmailTriggerState> =
        entries.observeEntry(card, GmailTriggerState.Checking)

    fun activate(card: GmailTriggerRequest) {
        if (jobs.activate(card) && card !in entries.value) check(card)
    }

    fun deactivate(card: GmailTriggerRequest) {
        // Going to Google can pause the chat. The workspace still owns the approval.
        jobs.deactivate(card)
    }

    private fun loadVisible() {
        for (card in jobs.visibleKeys) if (card !in entries.value) check(card)
    }

    fun onNavigation() {
        clear()
        // A notification can reopen the current chat without remounting its cards.
        loadVisible()
    }

    private fun inConversation(card: GmailTriggerRequest): Boolean {
        val state = history.value
        return switches.value[GmailReviewSwitch] == true &&
            state.thread?.id.equals(card.threadId, ignoreCase = true) &&
            state.phase != HistoryPhase.Missing
    }

    private fun reconcileReceipt(card: GmailTriggerRequest): Boolean {
        val receipt = continuation.recorded(card.threadId, card.id) ?: return false
        jobs.cancel(card)
        val state = entries.value[card]
        val created = state as? Created
        val followup = (created?.followup ?: FollowupState.Idle).reconcile(receipt)
        if (created?.followup != followup)
            set(card, Created(created?.proposal ?: (state as? Review)?.proposal, followup))
        return true
    }

    private fun set(card: GmailTriggerRequest, state: GmailTriggerState) {
        entries.update { it + (card to state) }
    }

    private fun run(
        card: GmailTriggerRequest,
        pending: GmailTriggerState,
        operation: suspend () -> GmailTriggerState,
    ) {
        if (!inConversation(card) || reconcileReceipt(card)) return
        jobs.launchExclusive(card, onStarted = { set(card, pending) }) {
            ensureCurrent(card)
            val next = operation()
            ensureCurrent(card)
            set(card, next)
            if (next is Created && next.followup == FollowupState.Sent) onAccepted(card.threadId)
        }
    }

    // A callback can beat the history collector. Recheck ownership at each write boundary.
    private suspend fun ensureCurrent(card: GmailTriggerRequest) {
        currentCoroutineContext().ensureActive()
        if (!inConversation(card) || reconcileReceipt(card))
            throw CancellationException("Gmail trigger approval is no longer active")
    }

    fun check(card: GmailTriggerRequest) {
        val state = entries.value[card]
        if (state != null && state !is Unavailable) return
        run(card, GmailTriggerState.Checking) {
            try {
                val proposal = service.review(card)
                if (proposal.created) Created(proposal, FollowupState.Idle) else Review(proposal)
            } catch (error: ApiFailure) {
                ensureCurrent(card)
                onSessionFailure(error)
                Unavailable.CheckFailed
            }
        }
    }

    fun select(card: GmailTriggerRequest, mailbox: GmailTriggerMailbox) {
        val review = current(card) as? Review ?: return
        if (!review.busy && mailbox in review.proposal.mailboxes)
            set(card, Review(review.proposal, mailbox))
    }

    fun cancel(card: GmailTriggerRequest) {
        val review = current(card) as? Review ?: return
        if (!review.busy) set(card, GmailTriggerState.Closed)
    }

    fun approve(card: GmailTriggerRequest, review: Review, prompt: String) {
        if (current(card) != review || !review.canApprove) return
        run(card, review.copy(phase = Review.Phase.Submitting)) {
            val source = review.selected
            val connectionId =
                if (source == null || source.needsConnection) {
                    when (val result = authorize(source?.reconnectId)) {
                        GmailSignIn.Cancelled -> return@run review.copy(phase = Review.Phase.Ready)
                        GmailSignIn.Failed ->
                            return@run review.copy(phase = Review.Phase.SignInFailed)
                        is GmailSignIn.Connected -> result.connectionId
                    }
                } else source.id
            ensureCurrent(card)
            if (
                !isStrictUuid(connectionId) ||
                    (source?.reconnectId != null && !connectionId.equals(source.reconnectId, true))
            )
                return@run Unavailable.WrongMailbox

            try {
                service.confirm(card, source, connectionId)
            } catch (error: ApiFailure) {
                ensureCurrent(card)
                onSessionFailure(error)
                return@run error.confirmationFailure()
            }
            ensureCurrent(card)
            set(card, Created(review.proposal, FollowupState.Sending))
            send(card, review.proposal, prompt)
        }
    }

    fun continueChat(card: GmailTriggerRequest, prompt: String) {
        val created = current(card) as? Created ?: return
        if (!created.followup.canSend) return
        run(card, created.copy(followup = FollowupState.Sending)) {
            send(card, created.proposal, prompt)
        }
    }

    private suspend fun send(
        card: GmailTriggerRequest,
        proposal: GmailTriggerProposal?,
        prompt: String,
    ): Created {
        val followup =
            try {
                continuation
                    .sendDocument(card.threadId, card.id, prompt, card.followupDocument(prompt))
                    .toFollowupState()
            } catch (error: ApiFailure) {
                ensureCurrent(card)
                onSessionFailure(error)
                FollowupState.Failed
            }
        return Created(proposal, followup)
    }

    fun clear() {
        jobs.clear()
        entries.value = emptyMap()
    }
}

private fun ApiFailure.confirmationFailure(): Unavailable =
    when {
        this is ApiFailure.Http && status == 400 && code == "GMAIL_MAILBOX_REQUIRED" ->
            Unavailable.WrongMailbox
        this is ApiFailure.Http && status == 400 && code == "GMAIL_LABEL_NOT_FOUND" ->
            Unavailable.MissingLabel
        // A conflict can mean either stale choices or an approval already submitted elsewhere.
        (this is ApiFailure.Http && status == 409) || writeDidNotExecute() ->
            Unavailable.ReviewRequired
        else -> Unavailable.Unconfirmed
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

package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.writeDidNotExecute
import ai.okou.android.chat.GmailTriggerState.Unavailable

sealed interface GmailTriggerState {
    data object Checking : GmailTriggerState

    data object Closed : GmailTriggerState

    enum class Unavailable : GmailTriggerState {
        CheckFailed,
        WrongMailbox,
        MissingLabel,
        ReviewRequired,
        Unconfirmed,
    }

    @ConsistentCopyVisibility
    data class Review
    internal constructor(
        val proposal: GmailTriggerProposal,
        val selected: GmailTriggerMailbox? = proposal.mailboxes.singleOrNull(),
        val phase: Phase = Phase.Ready,
        val rechecking: Boolean = false,
    ) : GmailTriggerState {
        enum class Phase {
            Ready,
            Submitting,
            SignInFailed,
        }

        val busy
            get() = phase == Phase.Submitting

        val canApprove
            get() = !busy && !rechecking && (selected != null || proposal.mailboxes.isEmpty())

        val needsConnection
            get() = proposal.mailboxes.isEmpty() || selected?.needsConnection == true

        fun select(mailbox: GmailTriggerMailbox): Review =
            if (!busy && mailbox in proposal.mailboxes)
                copy(selected = mailbox, phase = Phase.Ready)
            else this

        fun signInCancelled() = copy(phase = Phase.Ready)

        fun signInFailed() = copy(phase = Phase.SignInFailed)
    }

    // Retain the choice for the next successful read without allowing a stale approval.
    data class RefreshFailed(val previous: Review, val retrying: Boolean = false) :
        GmailTriggerState

    data class Created(val proposal: GmailTriggerProposal?, val followup: FollowupState) :
        GmailTriggerState

    fun beginApproval(displayed: Review): Review? =
        if (this == displayed && displayed.canApprove)
            displayed.copy(phase = Review.Phase.Submitting)
        else null

    fun checking(): GmailTriggerState =
        when (this) {
            is Review -> copy(rechecking = true)
            is RefreshFailed -> copy(retrying = true)
            else -> Checking
        }

    fun checkFailed(error: ApiFailure): GmailTriggerState {
        val previous = previousReview()
        return if (previous != null && error.isTransientApiFailure()) RefreshFailed(previous)
        else Unavailable.CheckFailed
    }

    private fun previousReview(): Review? =
        when (this) {
            is Review -> this
            is RefreshFailed -> previous
            else -> null
        }

    fun reviewed(proposal: GmailTriggerProposal, pending: Boolean): GmailTriggerState {
        // Creation is final. Otherwise only the latest check may replace the visible choices.
        if (proposal.created) return Created(proposal, FollowupState.Idle)
        if (pending) return this
        val previous = previousReview() ?: return Review(proposal)
        val selected = previous.selected
        // A status read can finish just after Google sign-in timed out in the background.
        if (selected == null) {
            return if (proposal.mailboxes.isEmpty()) Review(proposal, phase = previous.phase)
            else Review(proposal)
        }
        val mailbox =
            proposal.mailboxes.firstOrNull {
                it.id == selected.id && it.email.equals(selected.email, ignoreCase = true)
            } ?: return Review(proposal)
        return if (mailbox.needsConnection) Review(proposal, mailbox, previous.phase)
        else Review(proposal, mailbox)
    }
}

fun ApiFailure.gmailTriggerConfirmationFailure(): Unavailable =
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

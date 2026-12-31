package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.workflows.GmailTriggerConfirmation
import ai.okou.android.api.generated.workflows.GmailTriggerReview
import ai.okou.android.api.generated.workflows.GmailTriggerReviewMailboxesItemAction as Action
import ai.okou.android.api.generated.workflows.WorkflowsApi
import ai.okou.android.chat.GmailTriggerState.Created
import ai.okou.android.chat.GmailTriggerState.Review
import ai.okou.android.chat.GmailTriggerState.Unavailable

class GmailTriggerProposal internal constructor(internal val review: GmailTriggerReview) {
    val created
        get() = review.created

    val workflowName
        get() = review.workflowName

    val mailbox
        get() = review.mailbox

    val mailboxes =
        review.mailboxes.map { item ->
            GmailTriggerMailbox(
                item.id,
                item.email,
                item.action != Action.USE,
                if (item.action == Action.RECONNECT) item.id else null,
            )
        }
}

class GmailTriggerMailbox
internal constructor(
    val id: String,
    val email: String,
    val needsConnection: Boolean,
    val reconnectId: String?,
)

class GmailTriggerService(private val transport: ApiTransport) {
    private val api = transport.createService<WorkflowsApi>()

    suspend fun review(card: GmailTriggerRequest): GmailTriggerProposal {
        val review = transport.read(api) { reviewGmailTrigger(it, card.threadId, card.eventId) }
        val requiredMailbox = if (review.created) null else review.mailbox
        if (
            review.sourceUrl != card.sourceUrl ||
                review.mailbox?.isBlank() == true ||
                review.mailboxes.any {
                    !isStrictUuid(it.id) ||
                        it.email.isBlank() ||
                        (requiredMailbox != null &&
                            !it.email.equals(requiredMailbox, ignoreCase = true))
                }
        )
            throw ApiFailure.IncompatibleResponse()
        return GmailTriggerProposal(review)
    }

    suspend fun confirm(
        card: GmailTriggerRequest,
        review: Review,
        authorizedConnectionId: String?,
    ): GmailTriggerState {
        val source = review.selected
        val connectionId = if (review.needsConnection) authorizedConnectionId else source?.id
        if (
            connectionId == null ||
                !isStrictUuid(connectionId) ||
                (source?.reconnectId != null && !connectionId.equals(source.reconnectId, true))
        )
            return Unavailable.WrongMailbox

        val receipt =
            transport.write(api, success = 201) {
                confirmGmailTrigger(
                    it,
                    card.threadId,
                    card.eventId,
                    GmailTriggerConfirmation(card.sourceUrl, connectionId, source?.id),
                )
            }
        if (receipt.id != card.id) throw ApiFailure.IncompatibleResponse()
        return Created(review.proposal, FollowupState.Idle)
    }
}

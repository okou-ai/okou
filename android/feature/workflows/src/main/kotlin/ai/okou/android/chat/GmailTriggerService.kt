package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.workflows.GmailTriggerConfirmation
import ai.okou.android.api.generated.workflows.GmailTriggerReview
import ai.okou.android.api.generated.workflows.GmailTriggerReviewMailboxesItemAction as Action
import ai.okou.android.api.generated.workflows.WorkflowsApi

class GmailTriggerProposal internal constructor(internal val review: GmailTriggerReview) {
    val created
        get() = review.created

    val workflowName
        get() = review.workflowName

    val requiredEmail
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
        if (
            review.sourceUrl != card.sourceUrl ||
                review.mailboxes.any {
                    !isStrictUuid(it.id) ||
                        it.email.isBlank() ||
                        (review.mailbox != null &&
                            !it.email.equals(review.mailbox, ignoreCase = true))
                }
        )
            throw ApiFailure.IncompatibleResponse()
        return GmailTriggerProposal(review)
    }

    suspend fun confirm(
        card: GmailTriggerRequest,
        source: GmailTriggerMailbox?,
        connectionId: String,
    ) {
        if (
            !isStrictUuid(connectionId) ||
                (source?.reconnectId != null &&
                    !connectionId.equals(source.reconnectId, ignoreCase = true))
        )
            throw ApiFailure.IncompatibleResponse()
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
    }
}

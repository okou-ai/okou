package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.mail.GmailAttachmentAccessVariant1 as Ready
import ai.okou.android.api.generated.mail.GmailAttachmentAccessVariant2 as Submitted
import ai.okou.android.api.generated.mail.GmailAttachmentApproval
import ai.okou.android.api.generated.mail.GmailAttachmentApprovalDecision
import ai.okou.android.api.generated.mail.MailApi

sealed interface GmailAccess {
    data object Ready : GmailAccess

    data object Submitted : GmailAccess
}

class GmailAttachmentService(private val transport: ApiTransport) {
    private val api = transport.createService<MailApi>()

    suspend fun check(card: GmailAttachmentRequest): GmailAccess =
        when (transport.read(api) { gmailAttachmentAccess(it, card.threadId, card.eventId) }) {
            is Ready -> GmailAccess.Ready
            is Submitted -> GmailAccess.Submitted
        }

    suspend fun approve(card: GmailAttachmentRequest): GmailAccess {
        val receipt =
            transport.write(api, success = 201) {
                continueWithGmailAttachments(
                    it,
                    card.threadId,
                    card.eventId,
                    GmailAttachmentApproval(
                        GmailAttachmentApprovalDecision.ALLOW_ONCE,
                        card.sourceUrl,
                    ),
                )
            }
        if (!receipt.threadId.equals(card.threadId, ignoreCase = true))
            throw ApiFailure.IncompatibleResponse()
        return GmailAccess.Submitted
    }
}

package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.OkouJson
import ai.okou.android.api.generated.mail.GmailAttachmentAccessVariant1 as Ready
import ai.okou.android.api.generated.mail.GmailAttachmentAccessVariant2 as Submitted
import ai.okou.android.api.generated.mail.GmailAttachmentAccessVariant3 as Connect
import ai.okou.android.api.generated.mail.GmailAttachmentAccessVariant3AccountVariant1 as Add
import ai.okou.android.api.generated.mail.GmailAttachmentAccessVariant3AccountVariant2 as Reconnect
import ai.okou.android.api.generated.mail.GmailAttachmentApproval
import ai.okou.android.api.generated.mail.GmailAttachmentApprovalDecision
import ai.okou.android.api.generated.mail.GmailAttachmentConnect
import ai.okou.android.api.generated.mail.GmailAttachmentConnectAccountVariant1 as AddAfterRead
import ai.okou.android.api.generated.mail.GmailAttachmentConnectAccountVariant2 as ReconnectAfterRead
import ai.okou.android.api.generated.mail.GmailAttachmentReceipt
import ai.okou.android.api.generated.mail.MailApi
import retrofit2.Response

sealed interface GmailAccess {
    data object Ready : GmailAccess

    data object Submitted : GmailAccess

    data class Connect(val email: String, val reconnectId: String?) : GmailAccess
}

class GmailAttachmentService(private val transport: ApiTransport) {
    private val api = transport.createService<MailApi>()

    suspend fun check(card: GmailAttachmentRequest): GmailAccess =
        when (
            val result =
                transport.read(api) { gmailAttachmentAccess(it, card.threadId, card.eventId) }
        ) {
            is Ready -> GmailAccess.Ready
            is Submitted -> GmailAccess.Submitted
            is Connect ->
                connect(
                    result.email,
                    when (val account = result.account) {
                        is Add -> null
                        is Reconnect -> account.connectionId
                    },
                )
        }

    suspend fun approve(
        card: GmailAttachmentRequest,
        authorizedConnectionId: String? = null,
    ): GmailAccess =
        transport.write(api) { token ->
            val approval =
                GmailAttachmentApproval(
                    GmailAttachmentApprovalDecision.ALLOW_ONCE,
                    card.sourceUrl,
                    authorizedConnectionId,
                )
            val response =
                continueWithGmailAttachments(token, card.threadId, card.eventId, approval)
            val body = response.body() ?: throw ApiFailure.IncompatibleResponse()
            // A stale grant can surface on the first read. A second 200 must never start a loop.
            val result =
                when (response.code()) {
                    201 -> {
                        val receipt =
                            OkouJson.decodeFromJsonElement(
                                GmailAttachmentReceipt.serializer(),
                                body,
                            )
                        if (!receipt.threadId.equals(card.threadId, ignoreCase = true))
                            throw ApiFailure.IncompatibleResponse()
                        GmailAccess.Submitted
                    }
                    200 -> {
                        if (authorizedConnectionId != null) throw ApiFailure.IncompatibleResponse()
                        val next =
                            OkouJson.decodeFromJsonElement(
                                GmailAttachmentConnect.serializer(),
                                body,
                            )
                        connect(
                            next.email,
                            when (val account = next.account) {
                                is AddAfterRead -> null
                                is ReconnectAfterRead -> account.connectionId
                            },
                        )
                    }
                    else -> throw ApiFailure.IncompatibleResponse()
                }
            Response.success(result)
        }

    private fun connect(email: String, id: String?): GmailAccess.Connect {
        if (email.isBlank() || (id != null && !isStrictUuid(id)))
            throw ApiFailure.IncompatibleResponse()
        return GmailAccess.Connect(email, id)
    }
}

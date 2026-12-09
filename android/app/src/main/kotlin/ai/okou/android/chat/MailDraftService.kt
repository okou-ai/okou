package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.MailDraftResponse
import ai.okou.android.api.generated.MailDraftResponseMailDraft
import ai.okou.android.api.generated.MailDraftResponseMailDraftAccessStatus
import ai.okou.android.api.generated.MailDraftResponseMailDraftAttachmentsItem
import ai.okou.android.api.generated.MailDraftResponseMailDraftInlineImagesItem
import ai.okou.android.api.generated.MailDraftResponseMailDraftProvider
import ai.okou.android.api.generated.MailDraftResponseMailDraftStatus
import java.io.File

internal typealias MailDraft = MailDraftResponseMailDraft

internal typealias MailDraftStatus = MailDraftResponseMailDraftStatus

internal typealias MailDraftProvider = MailDraftResponseMailDraftProvider

internal typealias MailDraftAttachment = MailDraftResponseMailDraftAttachmentsItem

internal typealias MailDraftImage = MailDraftResponseMailDraftInlineImagesItem

internal val MailDraft.needsReconnect: Boolean
    get() = accessStatus == MailDraftResponseMailDraftAccessStatus.RECONNECT

internal val MailDraftProvider.connectorSlug: String
    get() =
        when (this) {
            MailDraftProvider.GMAIL -> "gmail"
            MailDraftProvider.OUTLOOK -> "outlook-mail"
        }

interface MailDraftService {
    suspend fun get(id: String): MailDraft

    suspend fun send(id: String): MailDraft

    suspend fun delete(id: String)

    suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray

    suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long)
}

internal class CanonicalMailDraftService(private val api: ApiClient) : MailDraftService {
    override suspend fun get(id: String) = api.getMailDraft(id).draftFor(id)

    override suspend fun send(id: String) = api.submitMailDraft(id).draftFor(id)

    override suspend fun delete(id: String) = api.discardMailDraft(id)

    override suspend fun part(id: String, partId: String, maxBytes: Long) =
        api.getMailDraftPart(id, partId, maxBytes)

    override suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long) =
        api.copyMailDraftPart(id, partId, file, maxBytes)

    private fun MailDraftResponse.draftFor(id: String): MailDraft {
        if (!mailDraftId.equals(id, ignoreCase = true)) throw ApiFailure.IncompatibleResponse()
        return mailDraft
    }
}

package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.MailDraftBatchDraftsItem
import ai.okou.android.api.generated.MailDraftBatchDraftsItemStatus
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

internal val MailDraftBatchDraftsItem.draftProvider: MailDraftProvider?
    get() = provider?.let { MailDraftProvider.valueOf(it.name) }

internal val MailDraftBatchDraftsItem.draftStatus: MailDraftStatus?
    get() = status?.let { MailDraftStatus.valueOf(it.name) }

internal val MailDraftBatch.commonProvider: MailDraftProvider?
    get() = drafts.map { it.draftProvider }.distinct().singleOrNull()

internal val MailDraftStatus.isTerminal: Boolean
    get() = this == MailDraftStatus.SENT || this == MailDraftStatus.DELETED

internal val MailDraftStatus.isInFlight: Boolean
    get() = this == MailDraftStatus.SENDING || this == MailDraftStatus.QUEUED

internal val MailDraftBatchDraftsItemStatus.isTerminal: Boolean
    get() =
        this == MailDraftBatchDraftsItemStatus.SENT ||
            this == MailDraftBatchDraftsItemStatus.DELETED

internal fun MailDraftBatchDraftsItem?.effectiveStatus(draft: MailDraft?): MailDraftStatus? {
    val stored = this?.draftStatus
    val detail = draft?.status
    return when {
        stored?.isTerminal == true -> stored
        // The batch can learn about a send while the previous editable details are still visible.
        stored?.isInFlight == true && detail == MailDraftStatus.DRAFT -> stored
        else -> detail ?: stored
    }
}

internal fun MailDraftBatchDraftsItem?.needsReconnect(draft: MailDraft?): Boolean {
    val status = effectiveStatus(draft)
    return status != null &&
        status != MailDraftStatus.DELETED &&
        draft?.status == status &&
        draft.needsReconnect
}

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

    suspend fun getBatch(id: String): MailDraftBatch

    suspend fun send(id: String): MailDraft

    suspend fun delete(id: String)

    suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray

    suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long)
}

internal class CanonicalMailDraftService(private val api: ApiClient) : MailDraftService {
    override suspend fun get(id: String) = api.getMailDraft(id).draftFor(id)

    override suspend fun getBatch(id: String) = api.getMailDraftBatch(id)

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

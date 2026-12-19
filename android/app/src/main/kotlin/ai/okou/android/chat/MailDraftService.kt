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
import ai.okou.android.api.generated.MailReviewDraft
import ai.okou.android.api.generated.MailReviewDraftAccessStatus
import ai.okou.android.api.generated.MailReviewDraftBouncesItem
import ai.okou.android.api.generated.MailReviewDraftBouncesItemReason
import ai.okou.android.api.generated.MailReviewDraftProvider
import ai.okou.android.api.generated.MailReviewDraftStatus
import ai.okou.android.api.generated.MailReviewItem
import ai.okou.android.api.generated.SendMailDraftsResponse
import ai.okou.android.api.generated.SendMailDraftsResponseResultsItem
import ai.okou.android.api.generated.SendMailDraftsResponseResultsItemOutcome
import android.net.Uri
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal typealias MailDraft = MailDraftResponseMailDraft

internal typealias MailDraftStatus = MailDraftResponseMailDraftStatus

internal typealias MailDraftProvider = MailDraftResponseMailDraftProvider

internal typealias MailDraftAttachment = MailDraftResponseMailDraftAttachmentsItem

internal typealias MailDraftImage = MailDraftResponseMailDraftInlineImagesItem

internal typealias MailDraftBatchSendResult = SendMailDraftsResponseResultsItem

internal typealias MailDraftBatchSendOutcome = SendMailDraftsResponseResultsItemOutcome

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

private fun resolveEffectiveStatus(
    stored: MailDraftStatus?,
    detail: MailDraftStatus?,
): MailDraftStatus? =
    when {
        stored?.isTerminal == true -> stored
        // The batch can learn about a send while the previous editable details are still visible.
        stored?.isInFlight == true && detail == MailDraftStatus.DRAFT -> stored
        else -> detail ?: stored
    }

internal fun MailDraftBatchDraftsItem?.effectiveStatus(draft: MailDraft?): MailDraftStatus? =
    resolveEffectiveStatus(this?.draftStatus, draft?.status)

internal fun MailDraftBatchDraftsItem?.effectiveReviewStatus(
    summary: MailReviewDraft?,
): MailDraftStatus? = resolveEffectiveStatus(this?.draftStatus, summary?.draftStatus)

internal fun MailDraftBatchDraftsItem?.needsReconnect(draft: MailDraft?): Boolean {
    val status = effectiveStatus(draft)
    return status != null &&
        status != MailDraftStatus.DELETED &&
        draft?.status == status &&
        draft.needsReconnect
}

internal fun MailDraftBatchDraftsItem?.reviewNeedsReconnect(summary: MailReviewDraft?): Boolean {
    val status = effectiveReviewStatus(summary)
    return status != null &&
        status != MailDraftStatus.DELETED &&
        summary?.draftStatus == status &&
        summary.needsReconnect
}

internal val MailDraft.needsReconnect: Boolean
    get() = accessStatus == MailDraftResponseMailDraftAccessStatus.RECONNECT

internal val MailReviewDraft.draftProvider: MailDraftProvider
    get() = MailDraftProvider.valueOf(provider.name)

internal val MailReviewDraft.draftStatus: MailDraftStatus
    get() = MailDraftStatus.valueOf(status.name)

internal val MailReviewDraft.needsReconnect: Boolean
    get() = accessStatus == MailReviewDraftAccessStatus.RECONNECT

internal fun MailReviewDraft.hasRecipients(): Boolean =
    to.isNotEmpty() || cc.isNotEmpty() || bcc.isNotEmpty()

internal fun MailReviewDraft.withStatus(
    status: MailDraftStatus,
    detailAvailable: Boolean = this.detailAvailable,
): MailReviewDraft =
    copy(status = MailReviewDraftStatus.valueOf(status.name), detailAvailable = detailAvailable)

internal fun MailDraft.toReviewDraft(): MailReviewDraft =
    MailReviewDraft(
        provider = MailReviewDraftProvider.valueOf(provider.name),
        to = to,
        cc = cc,
        bcc = bcc,
        subject = subject,
        accessStatus = accessStatus?.let { MailReviewDraftAccessStatus.valueOf(it.name) },
        status = MailReviewDraftStatus.valueOf(status.name),
        detailAvailable = detailAvailable,
        bounces =
            bounces
                ?.takeIf { it.isNotEmpty() }
                ?.map {
                    MailReviewDraftBouncesItem(
                        recipient = it.recipient,
                        reason = MailReviewDraftBouncesItemReason.valueOf(it.reason.name),
                        bouncedAt = it.bouncedAt,
                    )
                },
    )

internal val MailDraftProvider.connectorSlug: String
    get() =
        when (this) {
            MailDraftProvider.GMAIL -> "gmail"
            MailDraftProvider.OUTLOOK -> "outlook-mail"
        }

internal fun MailDraft.providerReviewUrl(status: MailDraftStatus): HttpUrl? {
    if (status == MailDraftStatus.DELETED) return null
    return when (provider) {
        MailDraftProvider.OUTLOOK ->
            outlookWebLink?.toHttpUrlOrNull()?.takeIf {
                it.isHttps && it.encodedUsername.isEmpty() && it.encodedPassword.isEmpty()
            }
        MailDraftProvider.GMAIL -> {
            val fragment =
                if (status == MailDraftStatus.DRAFT || status == MailDraftStatus.QUEUED) {
                    val messageId = gmailMessageId?.takeIf { it.isNotBlank() } ?: return null
                    "drafts?compose=${Uri.encode(messageId)}"
                } else "all/${Uri.encode(gmailThreadId?.takeIf { it.isNotBlank() } ?: return null)}"
            HttpUrl.Builder()
                .scheme("https")
                .host("mail.google.com")
                .addPathSegment("mail")
                .addPathSegment("")
                .addQueryParameter("authuser", from)
                .encodedFragment(fragment)
                .build()
        }
    }
}

interface MailDraftService {
    suspend fun get(id: String): MailDraft

    suspend fun getBatch(id: String): MailDraftBatch

    fun reviewBatch(id: String): Flow<MailReviewItem>

    suspend fun send(id: String): MailDraft

    suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse

    suspend fun delete(id: String)

    suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray

    suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long)
}

internal class CanonicalMailDraftService(private val api: ApiClient) : MailDraftService {
    override suspend fun get(id: String) = api.getMailDraft(id).draftFor(id)

    override suspend fun getBatch(id: String) = api.getMailDraftBatch(id)

    override fun reviewBatch(id: String): Flow<MailReviewItem> = flow {
        api.reviewMailDraftBatch(id) { emit(it) }
    }

    override suspend fun send(id: String) = api.submitMailDraft(id).draftFor(id)

    override suspend fun sendBatch(ids: List<String>) = api.submitMailDrafts(ids)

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

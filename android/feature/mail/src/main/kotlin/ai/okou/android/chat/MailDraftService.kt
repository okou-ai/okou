package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.OkouJson
import ai.okou.android.api.ResponseLimitExceeded
import ai.okou.android.api.bounded
import ai.okou.android.api.generated.mail.GmailApproval as WireGmailApproval
import ai.okou.android.api.generated.mail.MailApi
import ai.okou.android.api.generated.mail.MailDraftBatch as WireMailDraftBatch
import ai.okou.android.api.generated.mail.MailDraftBatchDraftsItem as WireMailDraftBatchItem
import ai.okou.android.api.generated.mail.MailDraftBatchDraftsItemProvider as WireBatchProvider
import ai.okou.android.api.generated.mail.MailDraftBatchDraftsItemStatus as WireBatchStatus
import ai.okou.android.api.generated.mail.MailDraftResponse as WireMailDraftResponse
import ai.okou.android.api.generated.mail.MailDraftResponseMailDraft as WireMailDraft
import ai.okou.android.api.generated.mail.MailDraftResponseMailDraftAccessStatus as WireDraftAccessStatus
import ai.okou.android.api.generated.mail.MailDraftResponseMailDraftAttachmentsItem as WireMailAttachment
import ai.okou.android.api.generated.mail.MailDraftResponseMailDraftBouncesItem as WireDraftBounce
import ai.okou.android.api.generated.mail.MailDraftResponseMailDraftBouncesItemReason as WireDraftBounceReason
import ai.okou.android.api.generated.mail.MailDraftResponseMailDraftInlineImagesItem as WireMailImage
import ai.okou.android.api.generated.mail.MailDraftResponseMailDraftProvider as WireDraftProvider
import ai.okou.android.api.generated.mail.MailDraftResponseMailDraftStatus as WireDraftStatus
import ai.okou.android.api.generated.mail.MailReviewDraft as WireMailReviewDraft
import ai.okou.android.api.generated.mail.MailReviewDraftAccessStatus as WireReviewAccessStatus
import ai.okou.android.api.generated.mail.MailReviewDraftBouncesItem as WireReviewBounce
import ai.okou.android.api.generated.mail.MailReviewDraftBouncesItemReason as WireReviewBounceReason
import ai.okou.android.api.generated.mail.MailReviewDraftProvider as WireReviewProvider
import ai.okou.android.api.generated.mail.MailReviewDraftStatus as WireReviewStatus
import ai.okou.android.api.generated.mail.MailReviewItem as WireMailReviewItem
import ai.okou.android.api.generated.mail.ReviewedSendRequest
import ai.okou.android.api.generated.mail.ReviewedSendRequestAnswer
import ai.okou.android.api.generated.mail.SendMailDraftsRequest as WireSendMailDraftsRequest
import ai.okou.android.api.generated.mail.SendMailDraftsResponse as WireSendMailDraftsResponse
import ai.okou.android.api.generated.mail.SendMailDraftsResponseResultsItem as WireBatchSendResult
import ai.okou.android.api.generated.mail.SendMailDraftsResponseResultsItemOutcome as WireBatchSendOutcome
import ai.okou.android.api.parseHttpsUrl
import android.net.Uri
import java.io.File
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.ResponseBody
import okio.Buffer
import retrofit2.Response

enum class MailDraftProvider {
    GMAIL,
    OUTLOOK,
}

enum class MailDraftStatus {
    DRAFT,
    QUEUED,
    SENDING,
    SENT,
    DELETED,
}

enum class GmailReviewState {
    READY,
    APPROVAL,
    TRASHING,
    TRASHED,
}

enum class MailDraftAccessStatus {
    READY,
    RECONNECT,
}

enum class MailDraftBounceReason {
    ADDRESS_NOT_FOUND,
    DOMAIN_NOT_FOUND,
    MAILBOX_FULL,
    REJECTED,
    SENDING_LIMIT,
    UNDELIVERABLE,
}

data class MailDraftBounce(
    val recipient: String,
    val reason: MailDraftBounceReason,
    val bouncedAt: String,
)

data class MailDraftAttachment(
    val filename: String,
    val contentType: String,
    val size: Long,
    val partId: String? = null,
)

data class MailDraftImage(
    val contentId: String,
    val partId: String,
    val alt: String,
)

data class MailDraft(
    val from: String,
    val fromName: String? = null,
    val to: List<String>,
    val cc: List<String>,
    val bcc: List<String>,
    val subject: String,
    val body: String,
    val bodyHtml: String? = null,
    val inlineImages: List<MailDraftImage>? = null,
    val accessStatus: MailDraftAccessStatus? = null,
    val reconnectConnectionId: String? = null,
    val status: MailDraftStatus,
    val detailAvailable: Boolean,
    val bounces: List<MailDraftBounce>? = null,
    val attachments: List<MailDraftAttachment>,
    val gmailDraftId: String? = null,
    val gmailThreadId: String? = null,
    val gmailMessageId: String? = null,
    val provider: MailDraftProvider,
    val outlookWebLink: String? = null,
    val gmailReview: GmailReviewState? = null,
    val gmailAttachmentNames: List<String> = emptyList(),
)

data class MailDraftBatchMember(
    val mailDraftId: String,
    val provider: MailDraftProvider?,
    val status: MailDraftStatus?,
    val bounced: Boolean? = null,
)

data class MailDraftBatch(
    val title: String,
    val drafts: List<MailDraftBatchMember>,
)

data class MailReviewDraft(
    val provider: MailDraftProvider,
    val to: List<String>,
    val cc: List<String>,
    val bcc: List<String>,
    val subject: String,
    val accessStatus: MailDraftAccessStatus? = null,
    val status: MailDraftStatus,
    val detailAvailable: Boolean,
    val bounces: List<MailDraftBounce>? = null,
    val gmailReview: GmailReviewState? = null,
    val gmailMessageId: String? = null,
)

data class MailReviewItem(
    val mailDraftId: String,
    val draft: MailReviewDraft?,
    val failed: Boolean = false,
)

enum class MailDraftBatchSendOutcome {
    SENT,
    QUEUED,
    SENDING,
    DELETED,
    FAILED,
    RATE_LIMITED,
    NOT_STARTED,
    SKIPPED,
}

data class MailDraftBatchSendResult(
    val mailDraftId: String,
    val outcome: MailDraftBatchSendOutcome,
    val mailDraft: MailDraft? = null,
)

data class MailDraftBatchSendResponse(
    val results: List<MailDraftBatchSendResult>,
)

val MailDraftBatchMember.isAvailable: Boolean
    get() = provider != null && status != null

/** The provider every email that can still be read shares; a deleted email has none. */
val MailDraftBatch.commonProvider: MailDraftProvider?
    get() = drafts.mapNotNull { it.provider }.distinct().singleOrNull()

val MailDraftStatus.isTerminal: Boolean
    get() = this == MailDraftStatus.SENT || this == MailDraftStatus.DELETED

val MailDraftStatus.isInFlight: Boolean
    get() = this == MailDraftStatus.SENDING || this == MailDraftStatus.QUEUED

private fun resolveEffectiveStatus(
    member: MailDraftBatchMember?,
    detail: MailDraftStatus?,
): MailDraftStatus? {
    if (member != null && !member.isAvailable) return null
    val stored = member?.status
    return when {
        stored?.isTerminal == true -> stored
        // The batch can learn about a send while the previous editable details are still visible.
        stored?.isInFlight == true && detail == MailDraftStatus.DRAFT -> stored
        else -> detail ?: stored
    }
}

internal fun MailDraftBatchMember?.effectiveStatus(draft: MailDraft?): MailDraftStatus? =
    resolveEffectiveStatus(this, draft?.status)

internal fun MailDraftBatchMember?.effectiveReviewStatus(
    summary: MailReviewDraft?,
): MailDraftStatus? = resolveEffectiveStatus(this, summary?.status)

internal fun MailDraftBatchMember?.needsReconnect(draft: MailDraft?): Boolean {
    val status = effectiveStatus(draft)
    return status != null &&
        status != MailDraftStatus.DELETED &&
        draft?.status == status &&
        draft.needsReconnect
}

internal fun MailDraftBatchMember?.reviewNeedsReconnect(summary: MailReviewDraft?): Boolean {
    val status = effectiveReviewStatus(summary)
    return status != null &&
        status != MailDraftStatus.DELETED &&
        summary?.status == status &&
        summary.needsReconnect
}

val MailDraft.needsReconnect: Boolean
    get() = accessStatus == MailDraftAccessStatus.RECONNECT

val MailReviewDraft.needsReconnect: Boolean
    get() = accessStatus == MailDraftAccessStatus.RECONNECT

fun MailDraft.hasRecipients(): Boolean = to.isNotEmpty() || cc.isNotEmpty() || bcc.isNotEmpty()

fun MailReviewDraft.hasRecipients(): Boolean =
    to.isNotEmpty() || cc.isNotEmpty() || bcc.isNotEmpty()

private fun GmailReviewState?.forReconciledStatus(
    previous: MailDraftStatus,
    next: MailDraftStatus,
    knownReview: GmailReviewState? = null,
): GmailReviewState? =
    when {
        next == MailDraftStatus.DELETED ->
            (knownReview ?: this).takeIf { it == GmailReviewState.TRASHED }
        next == previous -> this
        else -> takeIf { it == GmailReviewState.READY }
    }

internal fun MailReviewDraft.withStatus(
    status: MailDraftStatus,
    detailAvailable: Boolean =
        if (status == MailDraftStatus.DELETED) false else this.detailAvailable,
    knownReview: GmailReviewState? = null,
): MailReviewDraft =
    copy(
        status = status,
        detailAvailable = detailAvailable,
        gmailReview = gmailReview.forReconciledStatus(this.status, status, knownReview),
    )

internal fun MailDraft.withStatus(
    status: MailDraftStatus,
    detailAvailable: Boolean =
        if (status == MailDraftStatus.DELETED) false else this.detailAvailable,
    knownReview: GmailReviewState? = null,
): MailDraft =
    copy(
        status = status,
        detailAvailable = detailAvailable,
        gmailReview = gmailReview.forReconciledStatus(this.status, status, knownReview),
    )

fun MailDraft.toReviewDraft(): MailReviewDraft =
    MailReviewDraft(
        provider = provider,
        to = to,
        cc = cc,
        bcc = bcc,
        subject = subject,
        accessStatus = accessStatus,
        status = status,
        detailAvailable = detailAvailable,
        bounces = bounces?.takeIf { it.isNotEmpty() },
        gmailReview = gmailReview,
        gmailMessageId = gmailMessageId.takeIf { gmailReview != null },
    )

val MailDraftProvider.connectorSlug: String
    get() =
        when (this) {
            MailDraftProvider.GMAIL -> "gmail"
            MailDraftProvider.OUTLOOK -> "outlook-mail"
        }

internal fun MailDraft.providerReviewUrl(status: MailDraftStatus): HttpUrl? {
    if (status == MailDraftStatus.DELETED) return null
    return when (provider) {
        MailDraftProvider.OUTLOOK -> outlookWebLink?.let(::parseHttpsUrl)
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

    suspend fun reviewGmail(
        id: String,
        messageId: String,
        answer: GmailAnswer?,
        action: GmailAction,
    ): GmailSendResult

    suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse

    suspend fun delete(id: String)

    /** Returns a complete inline part in a fresh buffer owned by the caller. */
    suspend fun part(id: String, partId: String, maxBytes: Long): Buffer

    /**
     * Returns the SHA-256 of the downloaded bytes. The part route does not pin a message revision.
     */
    suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long): String
}

/**
 * Canonical mail service backed by the session's shared [ApiTransport] so generated mail wire DTOs
 * stay private to `:feature:mail`.
 */
class CanonicalMailDraftService(private val transport: ApiTransport) : MailDraftService {
    private val service = transport.createService<MailApi>()

    override suspend fun get(id: String): MailDraft =
        transport.read(service) { mailDraft(it, id) }.draftFor(id)

    override suspend fun getBatch(id: String): MailDraftBatch =
        transport.read(service) { mailDraftBatch(it, id) }.toDomain()

    override fun reviewBatch(id: String): Flow<MailReviewItem> = flow {
        reviewMailDraftBatch(id) { emit(it) }
    }

    override suspend fun send(id: String): MailDraft =
        transport.write(service) { sendMailDraft(it, id) }.draftFor(id)

    override suspend fun reviewGmail(
        id: String,
        messageId: String,
        answer: GmailAnswer?,
        action: GmailAction,
    ): GmailSendResult =
        transport.write(service) { token ->
            val request =
                ReviewedSendRequest(
                    messageId,
                    answer?.let { ReviewedSendRequestAnswer(it.requestId, it.choice) },
                )
            // Decode inside the non-retrying write boundary so malformed responses remain
            // uncertain.
            val response =
                when (action) {
                    GmailAction.Send -> sendReviewedDraft(token, id, request)
                    GmailAction.Read -> readReviewedDraft(token, id, request)
                    GmailAction.Trash -> trashReviewedDraft(token, id, request)
                }
            val result =
                when (response.code()) {
                    200 -> {
                        val body = response.body() ?: throw ApiFailure.IncompatibleResponse()
                        val draft =
                            OkouJson.decodeFromJsonElement(WireMailDraftResponse.serializer(), body)
                                .draftFor(id)
                        if (
                            draft.provider != MailDraftProvider.GMAIL ||
                                action == GmailAction.Trash &&
                                    (draft.status != MailDraftStatus.DELETED ||
                                        draft.gmailReview != GmailReviewState.TRASHED) ||
                                action == GmailAction.Read &&
                                    (!draft.detailAvailable ||
                                        draft.gmailMessageId.isNullOrBlank() ||
                                        draft.gmailReview != GmailReviewState.READY)
                        )
                            throw ApiFailure.IncompatibleResponse()
                        GmailSendResult.Updated(draft)
                    }
                    202 -> {
                        val body = response.body() ?: throw ApiFailure.IncompatibleResponse()
                        OkouJson.decodeFromJsonElement(WireGmailApproval.serializer(), body)
                            .approval()
                    }
                    204 -> GmailSendResult.Declined
                    else -> throw ApiFailure.IncompatibleResponse()
                }
            Response.success(result)
        }

    override suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse =
        transport.write(service) { sendMailDrafts(it, WireSendMailDraftsRequest(ids)) }.toDomain()

    override suspend fun delete(id: String) {
        transport.writeNoContent(service) { deleteMailDraft(it, id) }
    }

    override suspend fun part(id: String, partId: String, maxBytes: Long): Buffer =
        readPart(id, partId, maxBytes) { body ->
            val buffer = Buffer()
            val expected = body.contentLength()
            val read = body.source().readAll(buffer)
            if (expected != -1L && read != expected) {
                throw IOException("Expected $expected bytes for mail part but received $read")
            }
            buffer
        }

    override suspend fun downloadPart(
        id: String,
        partId: String,
        file: File,
        maxBytes: Long,
    ): String =
        withContext(transport.dispatcher) {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(file.outputStream(), digest).use { output ->
                readPart(id, partId, maxBytes) { body -> body.byteStream().copyTo(output) }
            }
            digest.digest().toHexString()
        }

    private suspend fun reviewMailDraftBatch(id: String, onItem: suspend (MailReviewItem) -> Unit) {
        coroutineScope {
            val items = Channel<MailReviewItem>(Channel.BUFFERED)
            val producer = launch {
                var failure: Throwable? = null
                try {
                    transport.read(service) { token ->
                        val request = reviewMailDraftBatch(token, id).request()
                        transport.executeRead(request) { response ->
                            if (response.code != 200) throw ApiFailure.IncompatibleResponse()
                            val source = checkNotNull(response.body).source()
                            while (true) {
                                val line = source.readUtf8Line() ?: break
                                if (line.isBlank()) continue
                                val item =
                                    OkouJson.decodeFromString(WireMailReviewItem.serializer(), line)
                                        .toDomain()
                                if (items.trySendBlocking(item).isClosed) break
                            }
                            Response.success(Unit)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiFailure) {
                    failure = error
                } finally {
                    items.close(failure)
                }
            }
            try {
                for (item in items) {
                    onItem(item)
                }
            } finally {
                items.cancel()
                producer.cancel()
            }
        }
    }

    private suspend fun <T> readPart(
        id: String,
        partId: String,
        limit: Long,
        consume: (ResponseBody) -> T,
    ): T =
        transport.read(service) { token ->
            val request = mailDraftPart(token, id, partId).request()
            // Keep cancellation active while the binary body is being consumed.
            transport.executeRead(request) { response ->
                if (response.code != 200) throw ApiFailure.IncompatibleResponse()
                val body = checkNotNull(response.body)
                val result =
                    try {
                        body.bounded(limit).use(consume)
                    } catch (_: ResponseLimitExceeded) {
                        throw ApiFailure.IncompatibleResponse()
                    }
                Response.success(result)
            }
        }

    private fun WireMailDraftResponse.draftFor(id: String): MailDraft {
        if (!mailDraftId.equals(id, ignoreCase = true)) throw ApiFailure.IncompatibleResponse()
        return mailDraft.toDomain()
    }
}

private fun WireGmailApproval.approval(): GmailSendResult.Approval {
    val schema = payload.requestedSchema
    val field = schema.properties["approval_choice"]
    if (
        !runCatching { UUID.fromString(requestId).toString().equals(requestId, ignoreCase = true) }
            .getOrDefault(false) ||
            payload.source != "gmail" ||
            payload.message.isBlank() ||
            schema.type != "object" ||
            schema.properties.size != 1 ||
            field?.type != "string"
    )
        throw ApiFailure.IncompatibleResponse()

    val names = field.enumNames
    val values = field.enum
    val titled = field.oneOf
    val options =
        when {
            titled != null && values == null && names == null ->
                titled.map { GmailChoice(it.const, it.title) }
            values != null && titled == null && (names == null || names.size == values.size) ->
                values.mapIndexed { index, value -> GmailChoice(value, names?.get(index) ?: value) }
            else -> throw ApiFailure.IncompatibleResponse()
        }
    val allow =
        options.singleOrNull { it.value == "ALLOW_ONCE" } ?: throw ApiFailure.IncompatibleResponse()
    val deny =
        options.singleOrNull { it.value == "DENY_ONCE" } ?: throw ApiFailure.IncompatibleResponse()
    val persistent = options.filter { it.value in persistentGmailChoices }
    if (
        persistent.size + 2 != options.size ||
            options.distinctBy { it.value }.size != options.size ||
            options.any { it.label.isBlank() }
    )
        throw ApiFailure.IncompatibleResponse()
    return GmailSendResult.Approval(
        requestId,
        payload.message,
        field.title,
        field.description,
        allow,
        deny,
        persistent,
    )
}

private val persistentGmailChoices =
    setOf(
        "ALLOW_RESOURCE_ALWAYS",
        "ALLOW_TOOL_ALWAYS",
        "ALLOW_AUDIENCE_ALWAYS",
        "ALLOW_OWNER_ALWAYS",
    )

private fun WireMailDraftBatch.toDomain() =
    MailDraftBatch(title = title, drafts = drafts.map(WireMailDraftBatchItem::toDomain))

private fun WireMailDraftBatchItem.toDomain() =
    MailDraftBatchMember(
        mailDraftId = mailDraftId,
        provider = provider?.toDomain(),
        status = status?.toDomain(),
        bounced = bounced,
    )

private fun WireBatchProvider.toDomain() =
    when (this) {
        WireBatchProvider.GMAIL -> MailDraftProvider.GMAIL
        WireBatchProvider.OUTLOOK -> MailDraftProvider.OUTLOOK
    }

private fun WireBatchStatus.toDomain() =
    when (this) {
        WireBatchStatus.DRAFT -> MailDraftStatus.DRAFT
        WireBatchStatus.QUEUED -> MailDraftStatus.QUEUED
        WireBatchStatus.SENDING -> MailDraftStatus.SENDING
        WireBatchStatus.SENT -> MailDraftStatus.SENT
        WireBatchStatus.DELETED -> MailDraftStatus.DELETED
    }

private fun WireMailReviewItem.toDomain() =
    MailReviewItem(
        mailDraftId = mailDraftId,
        draft = draft?.toDomain(),
        failed = failed != null,
    )

private fun WireMailReviewDraft.toDomain() =
    MailReviewDraft(
        provider = provider.toDomain(),
        to = to,
        cc = cc,
        bcc = bcc,
        subject = subject,
        accessStatus = accessStatus?.toDomain(),
        status = status.toDomain(),
        detailAvailable = detailAvailable,
        bounces = bounces?.map(WireReviewBounce::toDomain),
        gmailReview = gmailReview?.let { GmailReviewState.valueOf(it.name) },
        gmailMessageId = gmailMessageId,
    )

private fun WireReviewProvider.toDomain() =
    when (this) {
        WireReviewProvider.GMAIL -> MailDraftProvider.GMAIL
        WireReviewProvider.OUTLOOK -> MailDraftProvider.OUTLOOK
    }

private fun WireReviewAccessStatus.toDomain() =
    when (this) {
        WireReviewAccessStatus.READY -> MailDraftAccessStatus.READY
        WireReviewAccessStatus.RECONNECT -> MailDraftAccessStatus.RECONNECT
    }

private fun WireReviewStatus.toDomain() =
    when (this) {
        WireReviewStatus.DRAFT -> MailDraftStatus.DRAFT
        WireReviewStatus.QUEUED -> MailDraftStatus.QUEUED
        WireReviewStatus.SENDING -> MailDraftStatus.SENDING
        WireReviewStatus.SENT -> MailDraftStatus.SENT
        WireReviewStatus.DELETED -> MailDraftStatus.DELETED
    }

private fun WireReviewBounce.toDomain() =
    MailDraftBounce(
        recipient = recipient,
        reason = reason.toDomain(),
        bouncedAt = bouncedAt,
    )

private fun WireReviewBounceReason.toDomain() =
    when (this) {
        WireReviewBounceReason.ADDRESS_NOT_FOUND -> MailDraftBounceReason.ADDRESS_NOT_FOUND
        WireReviewBounceReason.DOMAIN_NOT_FOUND -> MailDraftBounceReason.DOMAIN_NOT_FOUND
        WireReviewBounceReason.MAILBOX_FULL -> MailDraftBounceReason.MAILBOX_FULL
        WireReviewBounceReason.REJECTED -> MailDraftBounceReason.REJECTED
        WireReviewBounceReason.SENDING_LIMIT -> MailDraftBounceReason.SENDING_LIMIT
        WireReviewBounceReason.UNDELIVERABLE -> MailDraftBounceReason.UNDELIVERABLE
    }

private fun WireMailDraft.toDomain() =
    MailDraft(
        from = from,
        fromName = fromName,
        to = to,
        cc = cc,
        bcc = bcc,
        subject = subject,
        body = body,
        bodyHtml = bodyHtml,
        inlineImages = inlineImages?.takeIf { gmailReview == null }?.map(WireMailImage::toDomain),
        accessStatus = accessStatus?.toDomain(),
        reconnectConnectionId = reconnectConnectionId,
        status = status.toDomain(),
        detailAvailable = detailAvailable,
        bounces = bounces?.map(WireDraftBounce::toDomain),
        attachments =
            if (gmailReview == null) attachments.map(WireMailAttachment::toDomain) else emptyList(),
        gmailReview = gmailReview?.let { GmailReviewState.valueOf(it.name) },
        gmailAttachmentNames =
            gmailAttachmentMetadata.orEmpty().mapNotNull { it.filename ?: it.mimeType },
        gmailDraftId = gmailDraftId,
        gmailThreadId = gmailThreadId,
        gmailMessageId = gmailMessageId,
        provider = provider.toDomain(),
        outlookWebLink = outlookWebLink,
    )

private fun WireMailImage.toDomain() =
    MailDraftImage(contentId = contentId, partId = partId, alt = alt)

private fun WireMailAttachment.toDomain() =
    MailDraftAttachment(
        filename = filename,
        contentType = contentType,
        size = size,
        partId = partId,
    )

private fun WireDraftAccessStatus.toDomain() =
    when (this) {
        WireDraftAccessStatus.READY -> MailDraftAccessStatus.READY
        WireDraftAccessStatus.RECONNECT -> MailDraftAccessStatus.RECONNECT
    }

private fun WireDraftStatus.toDomain() =
    when (this) {
        WireDraftStatus.DRAFT -> MailDraftStatus.DRAFT
        WireDraftStatus.QUEUED -> MailDraftStatus.QUEUED
        WireDraftStatus.SENDING -> MailDraftStatus.SENDING
        WireDraftStatus.SENT -> MailDraftStatus.SENT
        WireDraftStatus.DELETED -> MailDraftStatus.DELETED
    }

private fun WireDraftBounce.toDomain() =
    MailDraftBounce(
        recipient = recipient,
        reason = reason.toDomain(),
        bouncedAt = bouncedAt,
    )

private fun WireDraftBounceReason.toDomain() =
    when (this) {
        WireDraftBounceReason.ADDRESS_NOT_FOUND -> MailDraftBounceReason.ADDRESS_NOT_FOUND
        WireDraftBounceReason.DOMAIN_NOT_FOUND -> MailDraftBounceReason.DOMAIN_NOT_FOUND
        WireDraftBounceReason.MAILBOX_FULL -> MailDraftBounceReason.MAILBOX_FULL
        WireDraftBounceReason.REJECTED -> MailDraftBounceReason.REJECTED
        WireDraftBounceReason.SENDING_LIMIT -> MailDraftBounceReason.SENDING_LIMIT
        WireDraftBounceReason.UNDELIVERABLE -> MailDraftBounceReason.UNDELIVERABLE
    }

private fun WireDraftProvider.toDomain() =
    when (this) {
        WireDraftProvider.GMAIL -> MailDraftProvider.GMAIL
        WireDraftProvider.OUTLOOK -> MailDraftProvider.OUTLOOK
    }

private fun WireSendMailDraftsResponse.toDomain() =
    MailDraftBatchSendResponse(results = results.map(WireBatchSendResult::toDomain))

private fun WireBatchSendResult.toDomain() =
    MailDraftBatchSendResult(
        mailDraftId = mailDraftId,
        outcome = outcome.toDomain(),
        mailDraft = mailDraft?.toDomain(),
    )

private fun WireBatchSendOutcome.toDomain() =
    when (this) {
        WireBatchSendOutcome.SENT -> MailDraftBatchSendOutcome.SENT
        WireBatchSendOutcome.QUEUED -> MailDraftBatchSendOutcome.QUEUED
        WireBatchSendOutcome.SENDING -> MailDraftBatchSendOutcome.SENDING
        WireBatchSendOutcome.DELETED -> MailDraftBatchSendOutcome.DELETED
        WireBatchSendOutcome.FAILED -> MailDraftBatchSendOutcome.FAILED
        WireBatchSendOutcome.RATE_LIMITED -> MailDraftBatchSendOutcome.RATE_LIMITED
        WireBatchSendOutcome.NOT_STARTED -> MailDraftBatchSendOutcome.NOT_STARTED
        WireBatchSendOutcome.SKIPPED -> MailDraftBatchSendOutcome.SKIPPED
    }

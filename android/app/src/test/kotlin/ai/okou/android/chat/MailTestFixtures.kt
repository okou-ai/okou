package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.connectors.ConnectorModel
import java.io.File
import java.util.Base64
import kotlinx.coroutines.flow.Flow
import okio.Buffer
import okio.ByteString.Companion.toByteString

internal fun File.testMailPartDigest() = readBytes().toByteString().sha256().hex()

internal const val firstMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
internal const val secondMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23112"
internal const val mailBatchId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23113"
internal const val unavailableMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23114"

internal fun mailBatch(drafts: Map<String, MailDraft?>) =
    MailDraftBatch(
        "Release campaign",
        drafts.map { (id, draft) ->
            MailDraftBatchMember(
                mailDraftId = id,
                provider = draft?.provider,
                status = draft?.status,
                bounced = true.takeIf { !draft?.bounces.isNullOrEmpty() },
            )
        },
    )

internal fun mailDraft(
    subject: String = "Release review",
    provider: MailDraftProvider = MailDraftProvider.GMAIL,
) =
    MailDraft(
        from = "sender@example.com",
        to = listOf("recipient@example.com"),
        cc = emptyList(),
        bcc = emptyList(),
        subject = subject,
        body = "Review this email before sending.",
        status = MailDraftStatus.DRAFT,
        detailAvailable = true,
        attachments = emptyList(),
        provider = provider,
    )

internal fun reconnectDraft(
    status: MailDraftStatus = MailDraftStatus.DRAFT,
    detail: Boolean = true,
) =
    mailDraft()
        .copy(
            status = status,
            accessStatus = MailDraftAccessStatus.RECONNECT,
            reconnectConnectionId = CONNECTOR_GMAIL_ACCOUNT,
            detailAvailable = detail,
        )

internal fun withConnectorAuthorization(
    setup: (ConnectorApiFixture) -> Unit = {},
    block: (ConnectorApiFixture, ConnectorModel) -> Unit,
) =
    ConnectorApiFixture().use { connectors ->
        setup(connectors)
        val connectorModel =
            ConnectorModel(connectors.service, { true }, sessionFailure = { throw it })
        block(connectors, connectorModel)
    }

internal fun mailDiagramPng(): ByteArray =
    Base64.getDecoder()
        .decode(
            "iVBORw0KGgoAAAANSUhEUgAAAIAAAABACAAAAAD3vSCjAAAAOUlEQVR4nO3OIQEAAAACIP972hkWWEB6FgEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAYF3YIvEYQCZrA6yAAAAAElFTkSuQmCC",
        )

internal fun testMailDraftService(
    get: suspend (String) -> MailDraft = { error("Unexpected get") },
    getBatch: suspend (String) -> MailDraftBatch = { error("Unexpected batch") },
    reviewBatch: (String) -> Flow<MailReviewItem> = { error("Unexpected batch review") },
    delete: suspend (String) -> Unit = { error("Unexpected delete") },
    part: suspend (String, String, Long) -> ByteArray = { _, _, _ -> error("Unexpected part") },
    downloadPart: suspend (String, String, File, Long) -> Unit = { _, _, _, _ ->
        error("Unexpected download")
    },
): MailDraftService =
    object : MailDraftService {
        override suspend fun get(id: String) = get(id)

        override suspend fun getBatch(id: String) = getBatch(id)

        override fun reviewBatch(id: String) = reviewBatch(id)

        override suspend fun reviewGmail(
            id: String,
            messageId: String,
            answer: GmailAnswer?,
            action: GmailAction,
        ): Nothing = error("Unexpected Gmail review")

        override suspend fun send(id: String): Nothing = error("Unexpected send")

        override suspend fun sendBatch(ids: List<String>): Nothing = error("Unexpected sendBatch")

        override suspend fun delete(id: String) = delete(id)

        override suspend fun part(id: String, partId: String, maxBytes: Long) =
            Buffer().write(part(id, partId, maxBytes))

        override suspend fun downloadPart(
            id: String,
            partId: String,
            file: File,
            maxBytes: Long,
        ): String {
            downloadPart(id, partId, file, maxBytes)
            return file.testMailPartDigest()
        }
    }

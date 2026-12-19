package ai.okou.android.chat

import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.connectors.ConnectorModel
import java.util.Base64

internal const val firstMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
internal const val secondMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23112"
internal const val mailBatchId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23113"
internal const val unavailableMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23114"

internal val mailBounce =
    MailDraftBounce(
        recipient = "recipient@example.com",
        reason = MailDraftBounceReason.MAILBOX_FULL,
        bouncedAt = "2026-12-10T12:00:00.000Z",
    )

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
        block(
            connectors,
            ConnectorModel(connectors.service, { true }, sessionFailure = { throw it }),
        )
    }

internal fun mailDiagramPng(): ByteArray =
    Base64.getDecoder()
        .decode(
            "iVBORw0KGgoAAAANSUhEUgAAAIAAAABACAAAAAD3vSCjAAAAOUlEQVR4nO3OIQEAAAACIP972hkWWEB6FgEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAYF3YIvEYQCZrA6yAAAAAElFTkSuQmCC",
        )

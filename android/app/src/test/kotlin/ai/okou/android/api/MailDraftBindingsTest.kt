package ai.okou.android.api

import ai.okou.android.api.generated.MailDraftResponseMailDraftBouncesItem
import ai.okou.android.api.generated.MailDraftResponseMailDraftBouncesItemReason
import ai.okou.android.chat.CanonicalMailDraftService
import ai.okou.android.chat.MailDraftProvider
import ai.okou.android.chat.MailDraftStatus
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MailDraftBindingsTest {
    @Test
    fun sentGmailAndOutlookDraftsReadOptionalDeliveryBounces() = runTest {
        val id = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
        val timestamp = "2026-12-10T12:00:00.000Z"
        val recipient = "recipient@example.com"
        val bounce =
            MailDraftResponseMailDraftBouncesItem(
                bouncedAt = timestamp,
                reason = MailDraftResponseMailDraftBouncesItemReason.MAILBOX_FULL,
                recipient = recipient,
            )
        val providerFields =
            mapOf(
                MailDraftProvider.GMAIL to
                    """"provider":"gmail","gmailDraftId":"draft","gmailMessageId":"message","gmailThreadId":"thread"""",
                MailDraftProvider.OUTLOOK to
                    """"provider":"outlook","outlookMessageId":"message","outlookConversationId":"conversation"""",
            )
        MockWebServer().use { server ->
            ApiClient(server.url("/"), WorkspaceTokenProvider { "test-token" }, version = "0.1.0")
                .use { api ->
                    val service = CanonicalMailDraftService(api)
                    for ((provider, providerJson) in providerFields) {
                        val sentJson =
                            """
                            {"mailDraftId":"$id","mailDraftUrl":"https://app.okou.ai/mail/drafts/$id",
                             "mailDraft":{"from":"sender@example.com","to":["$recipient"],"cc":[],"bcc":[],
                             "subject":"Delivery confirmation","body":"Hello","references":[],
                             "status":"sent","detailAvailable":true,"attachments":[],
                             "createdAt":"$timestamp","updatedAt":"$timestamp","version":3,$providerJson
                            """
                                .trimIndent()
                        server.enqueue(MockResponse().setBody("$sentJson}}"))
                        val sent = service.get(id)
                        assertEquals(provider, sent.provider)
                        assertEquals(MailDraftStatus.SENT, sent.status)
                        assertNull(sent.bounces)

                        val bounces =
                            """"bounces":[{"recipient":"$recipient","reason":"mailbox_full","bouncedAt":"$timestamp"}]"""
                        server.enqueue(MockResponse().setBody("$sentJson,$bounces}}"))
                        val bounced = service.get(id)
                        assertEquals(provider, bounced.provider)
                        assertEquals(MailDraftStatus.SENT, bounced.status)
                        assertEquals(listOf(bounce), bounced.bounces)
                    }
                }
        }
    }
}

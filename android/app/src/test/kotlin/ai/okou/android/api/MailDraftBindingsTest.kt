package ai.okou.android.api

import ai.okou.android.api.generated.CanonicalTrue
import ai.okou.android.api.generated.MailDraftResponseMailDraftBouncesItem
import ai.okou.android.api.generated.MailDraftResponseMailDraftBouncesItemReason
import ai.okou.android.api.generated.MailReviewDraft
import ai.okou.android.api.generated.MailReviewDraftAccessStatus
import ai.okou.android.api.generated.MailReviewDraftBouncesItem
import ai.okou.android.api.generated.MailReviewDraftBouncesItemReason
import ai.okou.android.api.generated.MailReviewDraftProvider
import ai.okou.android.api.generated.MailReviewDraftStatus
import ai.okou.android.api.generated.MailReviewItem
import ai.okou.android.chat.CanonicalMailDraftService
import ai.okou.android.chat.MailDraftBatchSendOutcome
import ai.okou.android.chat.MailDraftProvider
import ai.okou.android.chat.MailDraftStatus
import ai.okou.android.requireRequest
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
            ApiClient(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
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

    @Test
    fun batchSendSerializesMailDraftIdsAndDecodesAllOutcomes() = runTest {
        val ids =
            listOf(
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23101",
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23102",
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23103",
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23104",
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23105",
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23106",
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23107",
                "aa9b63e4-1b2c-41c3-8b45-3fc523c23108",
            )
        val timestamp = "2026-12-10T12:00:00.000Z"
        val gmailSent =
            """{"from":"sender@example.com","to":["a@example.com"],"cc":[],"bcc":[],
                "subject":"Gmail sent","body":"Hello","references":[],
                "status":"sent","detailAvailable":true,"attachments":[],
                "createdAt":"$timestamp","updatedAt":"$timestamp","version":2,
                "provider":"gmail","gmailDraftId":"d1","gmailMessageId":"m1","gmailThreadId":"t1"}"""
                .trimIndent()
        val outlookSending =
            """{"from":"sender@example.com","to":["b@example.com"],"cc":[],"bcc":[],
                "subject":"Outlook sending","body":"Hi","references":[],
                "status":"sending","detailAvailable":true,"attachments":[],
                "createdAt":"$timestamp","updatedAt":"$timestamp","version":2,
                "provider":"outlook","outlookMessageId":"om1","outlookConversationId":"oc1"}"""
                .trimIndent()
        val deletedDraft =
            """{"from":"sender@example.com","to":["c@example.com"],"cc":[],"bcc":[],
                "subject":"Already deleted","body":"","references":[],
                "status":"deleted","detailAvailable":false,"attachments":[],
                "createdAt":"$timestamp","updatedAt":"$timestamp","version":2,
                "provider":"gmail","gmailDraftId":"d4","gmailMessageId":"m4","gmailThreadId":"t4"}"""
                .trimIndent()
        val body =
            """
            {"results":[
              {"mailDraftId":"${ids[0]}","outcome":"sent","mailDraft":$gmailSent},
              {"mailDraftId":"${ids[1]}","outcome":"queued"},
              {"mailDraftId":"${ids[2]}","outcome":"sending","mailDraft":$outlookSending},
              {"mailDraftId":"${ids[3]}","outcome":"deleted","mailDraft":$deletedDraft},
              {"mailDraftId":"${ids[4]}","outcome":"failed","message":"Provider error"},
              {"mailDraftId":"${ids[5]}","outcome":"rate_limited","message":"Too many requests"},
              {"mailDraftId":"${ids[6]}","outcome":"not_started"},
              {"mailDraftId":"${ids[7]}","outcome":"skipped","message":"Already sent"}
            ]}
            """
                .trimIndent()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(body))
            ApiClient(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    val response = CanonicalMailDraftService(api).sendBatch(ids)
                    val request = server.requireRequest()
                    assertEquals("POST", request.method)
                    assertEquals("/api/mail/drafts/send", request.path)
                    val sentIds =
                        Json.parseToJsonElement(request.body.readUtf8())
                            .jsonObject
                            .getValue("mailDraftIds")
                            .jsonArray
                            .map { it.jsonPrimitive.content }
                    assertEquals(ids, sentIds)

                    assertEquals(
                        listOf(
                            MailDraftBatchSendOutcome.SENT,
                            MailDraftBatchSendOutcome.QUEUED,
                            MailDraftBatchSendOutcome.SENDING,
                            MailDraftBatchSendOutcome.DELETED,
                            MailDraftBatchSendOutcome.FAILED,
                            MailDraftBatchSendOutcome.RATE_LIMITED,
                            MailDraftBatchSendOutcome.NOT_STARTED,
                            MailDraftBatchSendOutcome.SKIPPED,
                        ),
                        response.results.map { it.outcome },
                    )
                    assertEquals(MailDraftProvider.GMAIL, response.results[0].mailDraft?.provider)
                    assertEquals(MailDraftStatus.SENT, response.results[0].mailDraft?.status)
                    assertNull(response.results[1].mailDraft)
                    assertEquals(MailDraftProvider.OUTLOOK, response.results[2].mailDraft?.provider)
                    assertEquals(MailDraftStatus.SENDING, response.results[2].mailDraft?.status)
                    assertEquals(MailDraftStatus.DELETED, response.results[3].mailDraft?.status)
                    assertNull(response.results[4].mailDraft)
                }
        }
    }

    @Test
    fun batchReviewStreamsNdjsonWithCustomAcceptHeaderAndDrainsValidLinesBeforeError() = runTest {
        val batchId = "bb9b63e4-1b2c-41c3-8b45-3fc523c23110"
        val firstId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23101"
        val secondId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23102"
        val thirdId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23103"
        val timestamp = "2026-12-10T12:00:00.000Z"
        val validLines =
            listOf(
                """{"mailDraftId":"$firstId","draft":{"provider":"gmail","to":["a@example.com"],"cc":["c@example.com"],"bcc":[],"subject":"Launch note","accessStatus":"ready","status":"sent","detailAvailable":true,"bounces":[{"recipient":"a@example.com","reason":"address_not_found","bouncedAt":"$timestamp"}]}}""",
                "",
                """{"mailDraftId":"$secondId","draft":null}""",
                """{"mailDraftId":"$thirdId","draft":null,"failed":true}""",
            )
        val validBody = validLines.joinToString("\n") + "\n"
        val partialMalformedLines =
            listOf(
                """{"mailDraftId":"$firstId","draft":{"provider":"outlook","to":["b@example.com"],"cc":[],"bcc":[],"subject":"First ok","status":"draft","detailAvailable":true}}""",
                """{"not-valid-review-item":true}""",
            )
        val partialMalformedBody = partialMalformedLines.joinToString("\n") + "\n"

        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setHeader("Content-Type", "application/x-ndjson").setBody(validBody),
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/x-ndjson")
                    .setBody(partialMalformedBody),
            )
            ApiClient(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    val service = CanonicalMailDraftService(api)
                    val items = service.reviewBatch(batchId).toList()
                    val request = server.requireRequest()
                    assertEquals("GET", request.method)
                    assertEquals("/api/mail/batches/$batchId/review", request.path)
                    assertEquals("application/x-ndjson", request.getHeader("Accept"))
                    assertEquals(
                        listOf(
                            MailReviewItem(
                                mailDraftId = firstId,
                                draft =
                                    MailReviewDraft(
                                        provider = MailReviewDraftProvider.GMAIL,
                                        to = listOf("a@example.com"),
                                        cc = listOf("c@example.com"),
                                        bcc = emptyList(),
                                        subject = "Launch note",
                                        accessStatus = MailReviewDraftAccessStatus.READY,
                                        status = MailReviewDraftStatus.SENT,
                                        detailAvailable = true,
                                        bounces =
                                            listOf(
                                                MailReviewDraftBouncesItem(
                                                    recipient = "a@example.com",
                                                    reason =
                                                        MailReviewDraftBouncesItemReason
                                                            .ADDRESS_NOT_FOUND,
                                                    bouncedAt = timestamp,
                                                ),
                                            ),
                                    ),
                            ),
                            MailReviewItem(mailDraftId = secondId, draft = null),
                            MailReviewItem(
                                mailDraftId = thirdId,
                                draft = null,
                                failed = CanonicalTrue,
                            ),
                        ),
                        items,
                    )

                    val drained = mutableListOf<MailReviewItem>()
                    var failure: ApiFailure? = null
                    try {
                        service.reviewBatch(batchId).collect { drained += it }
                    } catch (error: ApiFailure) {
                        failure = error
                    }
                    assertEquals(1, drained.size)
                    assertEquals(firstId, drained.single().mailDraftId)
                    assertEquals("First ok", drained.single().draft?.subject)
                    assertTrue(failure is ApiFailure.IncompatibleResponse)
                }
        }
    }

    @Test
    fun singleDraftReadDecodesGmailDraftReadTimeout409AndKeepsJsonAcceptDefault() = runTest {
        val id = "aa9b63e4-1b2c-41c3-8b45-3fc523c23199"
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(409)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"error":{"code":"GMAIL_DRAFT_READ_TIMEOUT","message":"Gmail took too long to respond."}}""",
                    ),
            )
            ApiClient(
                    server.url("/"),
                    WorkspaceTokenProvider { "test-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    var failure: ApiFailure? = null
                    try {
                        CanonicalMailDraftService(api).get(id)
                    } catch (error: ApiFailure) {
                        failure = error
                    }
                    val request = server.requireRequest()
                    assertEquals("GET", request.method)
                    assertEquals("/api/mail/drafts/$id", request.path)
                    assertEquals("application/json", request.getHeader("Accept"))
                    val http = failure as? ApiFailure.Http
                    assertEquals(409, http?.status)
                    assertEquals("GMAIL_DRAFT_READ_TIMEOUT", http?.code)
                }
        }
    }
}

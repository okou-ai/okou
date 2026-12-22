package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.requireRequest
import ai.okou.android.withMockApiTransport
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MailDraftBindingsTest {
    @Test
    fun gmailPreviewAndTrashUseSeparateReviewedActionsForTheSameRevision() =
        withMailService { server, service ->
            val id = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
            val identity = """"provider":"gmail","gmailMessageId":"revision""""
            val ready =
                mailDraftJson(
                    "a@example.com",
                    "Subject",
                    "Body",
                    status = "draft",
                    extra =
                        """$identity,"gmailReview":"ready","gmailAttachmentMetadata":[{"filename":"spec.pdf"}]""",
                )
            server.enqueue(MockResponse().setBody("""{"mailDraftId":"$id","mailDraft":$ready}"""))
            val preview =
                (service.reviewGmail(id, "revision", null, GmailAction.Read)
                        as GmailSendResult.Updated)
                    .draft
            assertEquals("/api/mail/drafts/$id/read-reviewed", server.requireRequest().path)
            assertEquals(listOf("spec.pdf"), preview.gmailAttachmentNames)
            assertTrue(preview.attachments.isEmpty())
            assertEquals("revision", preview.toReviewDraft().gmailMessageId)
            val trashed =
                mailDraftJson(
                    "a@example.com",
                    "Subject",
                    "",
                    status = "deleted",
                    extra = """$identity,"gmailReview":"trashed"""",
                )
            server.enqueue(MockResponse().setBody("""{"mailDraftId":"$id","mailDraft":$trashed}"""))
            val result =
                service.reviewGmail(id, "revision", null, GmailAction.Trash)
                    as GmailSendResult.Updated
            assertEquals(GmailReviewState.TRASHED, result.draft.gmailReview)
            val trash = server.requireRequest()
            assertEquals("POST", trash.method)
            assertEquals("/api/mail/drafts/$id/trash-reviewed", trash.path)
            assertEquals("""{"messageId":"revision"}""", trash.body.readUtf8())
        }

    @Test
    fun reviewedWriteDecodesEachStatusAndUsesOnlyOfferedGoogleChoices() =
        withMailService { server, service ->
            val id = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
            val requestId = "f5077096-5310-4647-825f-92a13d318c73"
            val prompt =
                """{"requestId":"$requestId","payload":{"v":1,"source":"gmail","message":"Send?","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","enum":["ALLOW_ONCE","DENY_ONCE","ALLOW_OWNER_ALWAYS"],"enumNames":["Once","Deny","Always for owner"]}}}}}"""
            server.enqueue(MockResponse().setResponseCode(202).setBody(prompt))
            val approval =
                service.reviewGmail(id, "revision", null, GmailAction.Send)
                    as GmailSendResult.Approval
            assertEquals("Always for owner", approval.persistent.single().label)
            val request = server.requireRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/mail/drafts/$id/send-reviewed", request.path)
            assertEquals("""{"messageId":"revision"}""", request.body.readUtf8())
            server.enqueue(MockResponse().setResponseCode(204))
            assertEquals(
                GmailSendResult.Declined,
                service.reviewGmail(
                    id,
                    "revision",
                    GmailAnswer(approval.requestId, approval.deny.value),
                    GmailAction.Send,
                ),
            )
            assertEquals(
                Json.parseToJsonElement(
                    """{"messageId":"revision","answer":{"requestId":"$requestId","choice":"DENY_ONCE"}}""",
                ),
                Json.parseToJsonElement(server.requireRequest().body.readUtf8()),
            )
            val draft =
                mailDraftJson(
                    "a@example.com",
                    "Subject",
                    "Body",
                    status = "sent",
                    extra = """"provider":"gmail","gmailMessageId":"revision"""",
                )
            server.enqueue(MockResponse().setBody("""{"mailDraftId":"$id","mailDraft":$draft}"""))
            assertEquals(
                MailDraftStatus.SENT,
                (service.reviewGmail(id, "revision", null, GmailAction.Send)
                        as GmailSendResult.Updated)
                    .draft
                    .status,
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(202)
                    .setBody(prompt.replace("ALLOW_OWNER_ALWAYS", "ALLOW_ALL")),
            )
            expectFailure<ApiFailure.IncompatibleResponse> {
                service.reviewGmail(id, "revision", null, GmailAction.Send)
            }
        }

    @Test
    fun sentGmailAndOutlookDraftsReadOptionalDeliveryBounces() =
        withMailService { server, service ->
            val id = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
            val timestamp = "2026-12-10T12:00:00.000Z"
            val recipient = "recipient@example.com"
            val bounce =
                MailDraftBounce(
                    bouncedAt = timestamp,
                    reason = MailDraftBounceReason.MAILBOX_FULL,
                    recipient = recipient,
                )
            val providerFields =
                mapOf(
                    MailDraftProvider.GMAIL to
                        """"provider":"gmail","gmailDraftId":"draft","gmailMessageId":"message","gmailThreadId":"thread"""",
                    MailDraftProvider.OUTLOOK to
                        """"provider":"outlook","outlookMessageId":"message","outlookConversationId":"conversation"""",
                )
            val bouncesJson =
                """"bounces":[{"recipient":"$recipient","reason":"mailbox_full","bouncedAt":"$timestamp"}]"""
            for ((provider, providerJson) in providerFields) {
                val baseDraft =
                    mailDraftJson(
                        to = recipient,
                        subject = "Delivery confirmation",
                        body = "Hello",
                        status = "sent",
                        extra =
                            """"references":[],"createdAt":"$timestamp","updatedAt":"$timestamp","version":3,$providerJson""",
                    )
                server.enqueue(
                    MockResponse()
                        .setBody(
                            """{"mailDraftId":"$id","mailDraftUrl":"https://app.okou.ai/mail/drafts/$id","mailDraft":$baseDraft}""",
                        ),
                )
                val sent = service.get(id)
                assertEquals(provider, sent.provider)
                assertEquals(MailDraftStatus.SENT, sent.status)
                assertNull(sent.bounces)

                val bouncedDraft = baseDraft.dropLast(1) + ",$bouncesJson}"
                server.enqueue(
                    MockResponse()
                        .setBody(
                            """{"mailDraftId":"$id","mailDraftUrl":"https://app.okou.ai/mail/drafts/$id","mailDraft":$bouncedDraft}""",
                        ),
                )
                val bounced = service.get(id)
                assertEquals(provider, bounced.provider)
                assertEquals(MailDraftStatus.SENT, bounced.status)
                assertEquals(listOf(bounce), bounced.bounces)
            }
        }

    @Test
    fun batchSendSerializesMailDraftIdsAndDecodesAllOutcomes() =
        withMailService { server, service ->
            val ids = (1..8).map { "aa9b63e4-1b2c-41c3-8b45-3fc523c2310$it" }
            val timestamp = "2026-12-10T12:00:00.000Z"
            val meta =
                """"references":[],"createdAt":"$timestamp","updatedAt":"$timestamp","version":2"""
            val gmailSent =
                mailDraftJson(
                    to = "a@example.com",
                    subject = "Gmail sent",
                    body = "Hello",
                    status = "sent",
                    extra =
                        """$meta,"provider":"gmail","gmailDraftId":"d1","gmailMessageId":"m1","gmailThreadId":"t1"""",
                )
            val outlookSending =
                mailDraftJson(
                    to = "b@example.com",
                    subject = "Outlook sending",
                    body = "Hi",
                    status = "sending",
                    extra =
                        """$meta,"provider":"outlook","outlookMessageId":"om1","outlookConversationId":"oc1"""",
                )
            val deletedDraft =
                mailDraftJson(
                    to = "c@example.com",
                    subject = "Already deleted",
                    body = "",
                    status = "deleted",
                    detailAvailable = false,
                    extra =
                        """$meta,"provider":"gmail","gmailDraftId":"d4","gmailMessageId":"m4","gmailThreadId":"t4"""",
                )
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
            server.enqueue(MockResponse().setBody(body))
            val response = service.sendBatch(ids)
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

    @Test
    fun batchReviewStreamsNdjsonWithCustomAcceptHeaderAndDrainsValidLinesBeforeError() =
        withMailService { server, service ->
            val batchId = "bb9b63e4-1b2c-41c3-8b45-3fc523c23110"
            val firstId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23101"
            val secondId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23102"
            val thirdId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23103"
            val timestamp = "2026-12-10T12:00:00.000Z"
            val validBody =
                listOf(
                        """{"mailDraftId":"$firstId","draft":{"provider":"gmail","to":["a@example.com"],"cc":["c@example.com"],"bcc":[],"subject":"Launch note","accessStatus":"ready","status":"sent","detailAvailable":true,"bounces":[{"recipient":"a@example.com","reason":"address_not_found","bouncedAt":"$timestamp"}]}}""",
                        "",
                        """{"mailDraftId":"$secondId","draft":null}""",
                        """{"mailDraftId":"$thirdId","draft":null,"failed":true}""",
                    )
                    .joinToString("\n") + "\n"
            val partialMalformedBody =
                listOf(
                        """{"mailDraftId":"$firstId","draft":{"provider":"outlook","to":["b@example.com"],"cc":[],"bcc":[],"subject":"First ok","status":"draft","detailAvailable":true}}""",
                        """{"not-valid-review-item":true}""",
                    )
                    .joinToString("\n") + "\n"

            server.enqueue(
                MockResponse().setHeader("Content-Type", "application/x-ndjson").setBody(validBody),
            )
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "application/x-ndjson")
                    .setBody(partialMalformedBody),
            )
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
                                provider = MailDraftProvider.GMAIL,
                                to = listOf("a@example.com"),
                                cc = listOf("c@example.com"),
                                bcc = emptyList(),
                                subject = "Launch note",
                                accessStatus = MailDraftAccessStatus.READY,
                                status = MailDraftStatus.SENT,
                                detailAvailable = true,
                                bounces =
                                    listOf(
                                        MailDraftBounce(
                                            recipient = "a@example.com",
                                            reason = MailDraftBounceReason.ADDRESS_NOT_FOUND,
                                            bouncedAt = timestamp,
                                        ),
                                    ),
                            ),
                    ),
                    MailReviewItem(mailDraftId = secondId, draft = null),
                    MailReviewItem(mailDraftId = thirdId, draft = null, failed = true),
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

    @Test
    fun mailBindingsUseAuthenticatedPathsAndBoundChunkedPartResponses() {
        val tokens =
            object : WorkspaceTokenProvider {
                var renewals = 0

                override suspend fun token() = "workspace-token"

                override suspend fun renew(rejectedToken: String): String {
                    renewals++
                    return "replacement"
                }
            }
        withMailService(tokens) { server, service ->
            val id = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
            val part = "message/part 1"
            val route = "/api/mail/drafts/$id"
            val gmailDraft =
                """{"mailDraftId":"$id","mailDraft":${
                    mailDraftJson(
                        to = "rec@example.com",
                        subject = "Preview",
                        body = "Contents",
                        attachments = """[{"filename":"notes.txt","contentType":"text/plain","size":12,"partId":"1"}]""",
                        extra = """"provider":"gmail","gmailMessageId":"original-message"""",
                    )
                }}"""
            val outlookDraft =
                """{"mailDraftId":"$id","mailDraft":${
                    mailDraftJson(
                        to = "rec@example.com",
                        subject = "Preview",
                        body = "Contents",
                        extra = """"provider":"outlook"""",
                    )
                }}"""
            server.enqueue(MockResponse().setBody(outlookDraft))
            server.enqueue(MockResponse().setBody(gmailDraft))
            server.enqueue(
                MockResponse().setBody(gmailDraft.replace("original-message", "replaced-message")),
            )
            server.enqueue(MockResponse().setChunkedBody("part", 2))
            server.enqueue(MockResponse().setChunkedBody("over limit", 2))
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setChunkedBody("download", 2))

            assertEquals(MailDraftProvider.OUTLOOK, service.get(id).provider)
            val original = service.get(id)
            val replacement = service.get(id)
            assertEquals(original.attachments, replacement.attachments)
            assertNotEquals(original, replacement)
            assertArrayEquals("part".encodeToByteArray(), service.part(id, part, 4))
            expectFailure<ApiFailure.IncompatibleResponse> { service.part(id, part, 4) }
            assertEquals(401, expectFailure<ApiFailure.Http> { service.send(id) }.status)
            assertEquals(0, tokens.renewals)
            service.delete(id)
            val file = File.createTempFile("okou-mail-test", ".part")
            try {
                service.downloadPart(id, part, file, 8)
                assertEquals("download", file.readText())
            } finally {
                file.delete()
            }
            assertEquals(1, tokens.renewals)
            val requests = List(9) { server.requireRequest() }
            assertEquals(
                listOf("GET", "GET", "GET", "GET", "GET", "POST", "DELETE", "GET", "GET"),
                requests.map { it.method },
            )
            assertEquals(List(3) { route }, requests.take(3).map { it.path })
            assertEquals(
                listOf("api", "mail", "drafts", id, "attachments", part),
                requests[3].requestUrl?.pathSegments,
            )
            assertEquals("$route/send", requests[5].path)
            assertEquals(route, requests[6].path)
            assertEquals(requests[3].path, requests.last().path)
            assertTrue(
                requests.dropLast(1).all {
                    it.getHeader("Authorization") == "Bearer workspace-token"
                },
            )
            assertEquals("Bearer replacement", requests.last().getHeader("Authorization"))
        }
    }

    @Test
    fun mailBatchReadsOrderedStatusesFromTheCanonicalRoute() = withMailService { server, service ->
        val batchId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23113"
        val first = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
        val second = "aa9b63e4-1b2c-41c3-8b45-3fc523c23112"
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"title":"Launch","drafts":[{"mailDraftId":"$second","provider":"gmail","status":"sent"},{"mailDraftId":"$first","provider":null,"status":null}]}""",
                ),
        )
        val batch = service.getBatch(batchId)
        assertEquals("Launch", batch.title)
        assertEquals(listOf(second, first), batch.drafts.map { it.mailDraftId })
        assertEquals(listOf(MailDraftStatus.SENT, null), batch.drafts.map { it.status })
        val request = server.requireRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/mail/batches/$batchId", request.path)
    }

    @Test
    fun closingAMailPartReadWhileItsBodyIsIncompleteReleasesTheDownload() =
        withMailService { server, service ->
            val directory = Files.createTempDirectory("okou-mail-preview")
            val target = Files.createFile(directory.resolve("draft.part"))
            try {
                server.enqueue(
                    MockResponse().setBody("partial").setHeader("Content-Length", "1024"),
                )
                target.fileSystem.newWatchService().use { writes ->
                    directory.register(writes, ENTRY_MODIFY)
                    val download = async {
                        service.downloadPart(
                            "aa9b63e4-1b2c-41c3-8b45-3fc523c23111",
                            "part",
                            target.toFile(),
                            1_024,
                        )
                    }
                    withContext(Dispatchers.IO) {
                        withTimeout(5.seconds) {
                            while (Files.size(target) == 0L) {
                                check(runInterruptible { writes.take() }.reset())
                            }
                        }
                        withTimeout(4.seconds) { download.cancelAndJoin() }
                    }
                    assertTrue(download.isCancelled)
                }
            } finally {
                Files.deleteIfExists(target)
                Files.deleteIfExists(directory)
            }
        }

    private fun withMailService(
        tokens: WorkspaceTokenProvider = WorkspaceTokenProvider { "test-token" },
        block: suspend TestScope.(MockWebServer, CanonicalMailDraftService) -> Unit,
    ) = runTest {
        withMockApiTransport(tokens = tokens) { server, api ->
            block(server, CanonicalMailDraftService(api))
        }
    }

    private fun mailDraftJson(
        to: String,
        subject: String,
        body: String,
        status: String = "draft",
        detailAvailable: Boolean = true,
        attachments: String = "[]",
        extra: String,
    ): String =
        """{"from":"sender@example.com","to":["$to"],"cc":[],"bcc":[],"subject":"$subject","body":"$body","status":"$status","detailAvailable":$detailAvailable,"attachments":$attachments,$extra}"""

    private suspend inline fun <reified T : Throwable> expectFailure(
        block: suspend () -> Unit,
    ): T {
        try {
            block()
        } catch (error: Throwable) {
            if (error is T) return error else throw error
        }
        throw AssertionError("Expected ${T::class.simpleName}")
    }
}

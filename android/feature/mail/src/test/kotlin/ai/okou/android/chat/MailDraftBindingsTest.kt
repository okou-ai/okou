package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test

class MailDraftBindingsTest {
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
            server.enqueueBody(outlookDraft)
            server.enqueueBody(gmailDraft)
            server.enqueueBody(gmailDraft.replace("original-message", "replaced-message"))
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
            assertEquals("part", service.part(id, part, 4).readUtf8())
            expectFailure<ApiFailure.IncompatibleResponse> { service.part(id, part, 4) }
            assertEquals(401, expectFailure<ApiFailure.Http> { service.send(id) }.status)
            assertEquals(0, tokens.renewals)
            service.delete(id)
            val file = File.createTempFile("okou-mail-test", ".part")
            try {
                val digest = service.downloadPart(id, part, file, 8)
                assertEquals("download".encodeUtf8().sha256().hex(), digest)
                assertEquals("download", file.readText())
            } finally {
                file.delete()
            }
            assertEquals(1, tokens.renewals)
            val requests = List(9) { server.requireRequest() }
            val expected = listOf("GET", "GET", "GET", "GET", "GET", "POST", "DELETE", "GET", "GET")
            assertEquals(expected, requests.map { it.method })
            assertEquals(List(3) { route }, requests.take(3).map { it.path })
            val expectedList = listOf("api", "mail", "drafts", id, "attachments", part)
            assertEquals(expectedList, requests[3].requestUrl?.pathSegments)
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
    fun inlinePartsPreserveBinaryDataAndRejectOversizedOrTruncatedBodies() =
        withMailService { server, service ->
            val id = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
            val bytes = ByteArray(16_385) { it.toByte() }
            val limit = bytes.size.toLong()
            server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
            server.enqueue(
                MockResponse()
                    .setBody(Buffer().write(bytes))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )

            assertArrayEquals(bytes, service.part(id, "image", limit).readByteArray())
            expectFailure<ApiFailure.IncompatibleResponse> { service.part(id, "image", limit - 1) }
            expectFailure<ApiFailure.Network> { service.part(id, "image", limit) }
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
}

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class CanonicalConversationServiceTest {
    private fun conversationTest(
        block: suspend MockWebServer.(CanonicalConversationService) -> Unit,
    ) = runTest {
        withMockApiTransport { server, transport ->
            val api = ApiClient(transport)
            val reads =
                object : ChatReadWriter {
                    override suspend fun markRead(threadId: String, throughEventId: String?) =
                        api.markRead(threadId, throughEventId)
                }
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                server.block(CanonicalConversationService(api, transfers, reads, null))
            }
        }
    }

    @Test
    fun messageSearchRejectsOtherThreadsAndKeepsValidUtf16RangesOnLiteralUserText() =
        conversationTest { service ->
            val message =
                """{"chatThreadId":"$CHAT_PERSONAL","role":"user","content":"📣 **发布**","createdAt":"1970-01-01T00:00:00.123Z","seqId":23,"runId":null}"""
            enqueueJson(
                """
                {"results":[
                  {"chatThreadId":"$CHAT_IN_PROJECT","matchedMessage":$message,"matchedRanges":[{"start":5,"end":7}]},
                  {"chatThreadId":"$CHAT_PERSONAL","matchedMessage":$message,"matchedRanges":[
                    {"start":-1,"end":2},{"start":3,"end":3},{"start":5,"end":7},
                    {"start":8,"end":7},{"start":8,"end":10},{"start":4294967301,"end":4294967303}
                  ]}
                ]}
                """
                    .trimIndent(),
            )

            val hits = service.searchMessages("发布")

            assertEquals(
                listOf(
                    SearchMessageHit(CHAT_PERSONAL, 23, "📣 **发布**", listOf(5..6), sentAt = 123L),
                ),
                hits,
            )
        }

    @Test
    fun missingFollowupsAreLocalButAuthenticationFailurePropagates() = conversationTest { service ->
        enqueueJson(
            """{"userEventId":"$CHAT_EVENT","followup":{"prompt":"Send it","kind":"email"},"status":"available"}""",
        )
        for (status in listOf(403, 404, 401)) enqueue(MockResponse().setResponseCode(status))
        suspend fun suggestion() = service.suggestFollowup(CHAT_PERSONAL, CHAT_EVENT)
        assertEquals(ConversationFollowup("Send it", ConversationFollowupKind.Email), suggestion())
        assertNull(suggestion())
        assertNull(suggestion())
        assertEquals(401, expectFailure<ApiFailure.Http> { suggestion() }.status)
    }

    @Test
    fun partialUsageIsKeyedByTheReturnedRun() = conversationTest { service ->
        enqueueJson(
            """{"runs":[{"runId":"$HISTORY_RUN","usage":{"version":1,"totalCredits":17,"settledAt":"$CHAT_DATE","breakdown":[]}}]}""",
        )
        val result = service.read(CHAT_PERSONAL, listOf(CHAT_EVENT, HISTORY_RUN))
        assertEquals(mapOf(HISTORY_RUN to 17L), result.mapValues { it.value.totalCredits })
    }
}

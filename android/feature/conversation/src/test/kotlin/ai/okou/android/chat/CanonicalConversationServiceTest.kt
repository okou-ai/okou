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
    fun catchUpAndForegroundKeepTheSameOrderedTailAndRecoveryPartition() =
        conversationTest { service ->
            val cursor = HistoryCursor(CHAT_EVENT, 35)
            val rows = "[${historyEventWire(id = HISTORY_RUN, seq = 36)},${historyEventWire()}]"
            enqueueJson(
                """{"events":{"$CHAT_PERSONAL":$rows},"notFoundThreads":["$CHAT_IN_PROJECT"]}""",
                """{"rows":$rows,"cursor":{"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37},"hasMore":true}""",
            )
            val batch =
                service.historyCatchUp(
                    mapOf(CHAT_PERSONAL to cursor, CHAT_IN_PROJECT to HistoryCursor()),
                )
            val page = service.historyRows(CHAT_PERSONAL, cursor)

            assertEquals(listOf(CHAT_IN_PROJECT), batch.notFoundThreads)
            assertEquals(listOf(HISTORY_RUN, HISTORY_LAST_EVENT), page.rows.map { it.id })
            assertEquals(page.rows, batch.events.getValue(CHAT_PERSONAL))
            assertEquals(HistoryCursor(HISTORY_LAST_EVENT, 37), page.cursor)
            assertTrue(page.hasMore)
        }

    @Test
    fun activityUsesTheFirstNonblankMessageOnlyForTheRequestedAvailableRun() =
        conversationTest { service ->
            fun summary(id: String, status: String) =
                """{"runId":"$id","status":"$status","messages":[{"id":"1","text":" "},{"id":"2","text":"First"},{"id":"3","text":"Next"}]}"""
            enqueueJson(
                summary(HISTORY_RUN, "available"),
                summary(HISTORY_RUN, "unavailable"),
                summary(CHAT_EVENT, "available"),
            )

            assertEquals("First", service.summarizeRunActivity(CHAT_PERSONAL, HISTORY_RUN))
            assertNull(service.summarizeRunActivity(CHAT_PERSONAL, HISTORY_RUN))
            expectFailure<ApiFailure.IncompatibleResponse> {
                service.summarizeRunActivity(CHAT_PERSONAL, HISTORY_RUN)
            }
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

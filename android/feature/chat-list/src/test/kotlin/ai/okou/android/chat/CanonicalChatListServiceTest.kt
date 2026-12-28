package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class CanonicalChatListServiceTest {
    private fun listTest(block: suspend MockWebServer.(ChatListService) -> Unit) = runTest {
        withMockApiTransport { server, transport ->
            SignedTransferClient(allowLoopbackCleartext = true).use { transfers ->
                server.block(CanonicalChatListService(ApiClient(transport), transfers))
            }
        }
    }

    @Test
    fun expiredChatCursorReplacesCachedRowsAndResumesAtTheNewSnapshot() = listTest { list ->
        val cached = ChatReplayFixture.snapshot(listOf(testConfirmedChat()), seq = 17)
        enqueue(MockResponse().setResponseCode(410))
        enqueueJson(
            """{"url":"${url("/archive")}","expiresInSeconds":60,"latestEventId":"$CHAT_EVENT","latestSeqId":23}""",
            """{"chatThreads":[]}""",
            ChatReplayFixture.eventsJson(),
        )

        val result = ChatListSync(list).synchronize(cached)
        assertTrue(result.replacedSnapshot)
        assertTrue(replayChats(result.checkpoint).isEmpty())
        assertEquals(ChatCursor(CHAT_EVENT, 23), result.checkpoint.cursor)
        requireRequest("GET", "/api/chat-threads/events?sinceSeqId=17")
        requireRequest("GET", "/api/chat-threads/snapshot")
        assertNull(requireRequest("GET", "/archive").getHeader("Authorization"))
        requireRequest("GET", "/api/chat-threads/events?sinceSeqId=23")
    }

    @Test
    fun projectArchiveDistinguishesMalformedDataFromStorageThrottling() = listTest { list ->
        val signed = url("/project-archive").toString()
        enqueueJson("""{"projects":false}""")
        enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "7"))

        expectFailure<ApiFailure.IncompatibleResponse> { list.projectArchive(signed) }
        val failure = expectFailure<SignedTransferHttpException> { list.projectArchive(signed) }
        assertEquals(429, failure.status)
        assertEquals(7_000L, failure.boundedTransportRetryDelayMillis(0))
    }

    @Test
    fun archivingKeepsTheOperationIdAndRejectsAnotherProjectsReceipt() = listTest { list ->
        val eventId = "0196ec2e-55b0-7000-8000-000000000002"
        enqueueJson(
            """{"id":"$CHAT_PERSONAL","name":"Elsewhere","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","archived":true}""",
        )
        expectFailure<ApiFailure.IncompatibleResponse> {
            list.setProjectArchived(CHAT_PROJECT, archived = true, eventId = eventId)
        }
        val request = requireRequest("PATCH", "/api/projects/$CHAT_PROJECT")
        assertEquals(
            Json.parseToJsonElement("""{"eventId":"$eventId","archived":true}"""),
            Json.parseToJsonElement(request.body.readUtf8()),
        )
    }

    @Test
    fun unmuteSendsTheOriginalEventWithTheThread() = listTest { list ->
        enqueue(MockResponse().setResponseCode(204))
        list.setMuted(CHAT_PERSONAL, muted = false, eventId = CHAT_EVENT)
        requireRequest("POST", "/api/chat-threads/$CHAT_PERSONAL/unmute?eventId=$CHAT_EVENT")
    }
}

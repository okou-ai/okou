package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

class ChatSyncTransportIntegrationTest {
    private fun eventId(seq: Int) = "${seq.toString().padStart(8, '0')}-0000-4000-8000-000000000000"

    private fun eventsResponse(vararg events: String, hasMore: Boolean = false) =
        """{"events":[${events.joinToString(",")}],"hasMore":$hasMore}""".toJsonResponse()

    private fun archiveResponse(archive: ChatArchive) =
        Json.encodeToString(archive).toJsonResponse()

    private fun ChatListApiFixture.snapshotResponse(
        eventId: String?,
        seqId: Long,
        path: String = "/archive",
    ): MockResponse {
        val latestEventId = eventId?.let { "\"$it\"" } ?: "null"
        return """{"url":"${server.url(path)}","expiresInSeconds":60,"latestEventId":$latestEventId,"latestSeqId":$seqId}"""
            .toJsonResponse()
    }

    private fun emptyCheckpoint(cursor: ChatCursor = ChatCursor()) =
        ChatCheckpoint(ChatArchive(emptyList()), cursor, emptyList(), cursor)

    private fun ChatListApiFixture.assertRequestPaths(vararg paths: String) {
        for (path in paths) assertEquals(path, server.requireRequest().path)
    }

    @Test
    fun signedArchive401DoesNotInvalidateTheWorkspace() = runChatApiTest { fixture ->
        fixture.archive = { MockResponse().setResponseCode(401) }
        val rejected =
            expectFailure<SignedTransferHttpException> {
                fixture.service.chatList.chatArchive(fixture.server.url("/archive").toString())
            }
        assertEquals(401, rejected.status)
        assertFalse(rejected.isWorkspaceSessionFailure())
        assertNull(rejected.boundedTransportRetryDelayMillis(0))
    }

    @Test
    fun signedSnapshotAndGapTolerantTailUseRealCanonicalReadersWithoutCredentialsOnStorage() =
        runChatApiTest { fixture ->
            fixture.snapshot = {
                fixture.snapshotResponse(CHAT_EVENT, 17, "/archive?signature=private")
            }
            fixture.archive = {
                """{"chatThreads":[{"id":"$CHAT_PERSONAL","title":"Saved chat","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"serviceTier":"ultrafast"}]}"""
                    .toJsonResponse()
            }
            fixture.events = {
                val event =
                    renamedChatWire("77777777-7777-4777-8777-777777777777", 23, "Renamed chat")
                eventsResponse(event)
            }
            val confirmed = ChatListSync(fixture.service.chatList).synchronize(null).checkpoint
            assertEquals(23L, confirmed.cursor.seqId)
            val row = replayChats(confirmed).single()
            assertEquals("Renamed chat", row.title)
            assertEquals(ChatArchiveChatThreadsItemServiceTier.ULTRAFAST, row.serviceTier)
            val snapshot = fixture.server.requireRequest()
            val archive = fixture.server.requireRequest()
            val tail = fixture.server.requireRequest()
            assertEquals("Bearer fixture-token", snapshot.getHeader("Authorization"))
            assertEquals("/archive?signature=private", archive.path)
            assertNull(archive.getHeader("Authorization"))
            assertNull(archive.getHeader("X-Client-Type"))
            assertEquals("/api/chat-threads/events?sinceSeqId=17", tail.path)
            assertFalse(Json.encodeToString(confirmed).contains("signature"))
        }

    @Test
    fun explicitEmptyScopeOmitsTheZeroCursor() = runChatApiTest { fixture ->
        fixture.events = { eventsResponse() }
        val confirmed = ChatListSync(fixture.service.chatList).synchronize(null).checkpoint
        assertTrue(replayChats(confirmed).isEmpty())
        assertEquals(ChatCursor(), confirmed.cursor)
        fixture.assertRequestPaths("/api/chat-threads/snapshot", "/api/chat-threads/events")
    }

    @Test
    fun emptyCachedCursorReloadsCompactedSnapshotBeyondFormerSizeAndRowCutoffs() =
        runChatApiTest { fixture ->
            val jsonText =
                """{"chatThreads":[{"id":"$CHAT_PERSONAL","title":"Saved","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}"""
            val row = Json.decodeFromString<ChatArchive>(jsonText).chatThreads.single()
            val rows =
                (1..10_001).map {
                    row.copy(id = eventId(it), title = "Title $it " + "x".repeat(900))
                }
            fixture.snapshot = { fixture.snapshotResponse(CHAT_EVENT, 17) }
            fixture.archive = { archiveResponse(ChatArchive(rows)) }
            fixture.events = { eventsResponse() }
            val confirmed =
                ChatListSync(fixture.service.chatList).synchronize(emptyCheckpoint()).checkpoint
            assertEquals(10_001, replayChats(confirmed).size)
            assertEquals(rows.last().title, confirmed.archive.chatThreads.last().title)
            assertEquals(17L, confirmed.cursor.seqId)
        }

    @Test
    fun signedProjectSnapshotAndZeroCursorUseRealCanonicalReadersWithoutCredentialsOnStorage() =
        runChatApiTest { fixture ->
            fixture.projects = {
                """{"url":"${fixture.server.url("/archive?signature=private")}","latestEventId":"$CHAT_EVENT","latestSeqId":17}"""
                    .toJsonResponse()
            }
            fixture.archive = {
                """{"projects":[{"id":"$CHAT_PROJECT","name":"Before","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":"$CHAT_EVENT","latestSeqId":17}"""
                    .toJsonResponse()
            }
            fixture.projectEvents = {
                """{"events":[{"id":"77777777-7777-4777-8777-777777777777","seqId":23,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"After","createdAt":"2026-11-14T00:00:00Z"}],"hasMore":false}"""
                    .toJsonResponse()
            }
            val sync = ProjectSync(fixture.service.chatList)
            val confirmed = sync.synchronize(null).checkpoint
            assertEquals(23L, confirmed.cursor.seqId)
            val project = replayProjects(confirmed).single()
            assertEquals("After", project.name)
            assertEquals(CHAT_DATE, project.createdAt)
            assertEquals("2026-11-14T00:00:00Z", project.updatedAt)
            val snapshot = fixture.server.requireRequest()
            val archive = fixture.server.requireRequest()
            val tail = fixture.server.requireRequest()
            assertEquals("/api/projects/snapshot", snapshot.path)
            assertEquals("Bearer fixture-token", snapshot.getHeader("Authorization"))
            assertEquals("/archive?signature=private", archive.path)
            assertNull(archive.getHeader("Authorization"))
            assertNull(archive.getHeader("X-Client-Type"))
            assertEquals("/api/projects/events?sinceSeqId=17", tail.path)

            fixture.projects = { MockResponse().setResponseCode(503) }
            fixture.projectEvents = {
                """{"events":[{"id":"$CHAT_EVENT","seqId":17,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"ZeroCursorAfter","createdAt":"$CHAT_DATE"}],"hasMore":false}"""
                    .toJsonResponse()
            }
            val zeroCursor =
                ProjectCheckpoint(ProjectArchive(listOf(confirmedProject("Before")), null, 0))
            val caughtUp = sync.synchronize(zeroCursor).checkpoint
            assertEquals("ZeroCursorAfter", replayProjects(caughtUp).single().name)
            assertEquals("/api/projects/events?sinceSeqId=0", fixture.server.requireRequest().path)
        }
}

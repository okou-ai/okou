package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.boundedTransportRetryDelayMillis
import ai.okou.android.api.failure
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.chatEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

class ChatListSyncTest {
    private fun eventId(seq: Int) = "${seq.toString().padStart(8, '0')}-0000-4000-8000-000000000000"

    private fun longTail(lastSeqId: Int = 101): ChatCheckpoint {
        val events =
            (1..lastSeqId).joinToString(",") {
                chatEventWire(
                    id = eventId(it),
                    seq = it.toLong(),
                    kind = if (it == 1) "created" else "renamed",
                    title = "Title $it",
                )
            }
        val page = Json.decodeFromString<ChatEvents>("""{"events":[$events],"hasMore":false}""")
        return ChatCheckpoint(
            ChatArchive(emptyList()),
            ChatCursor(),
            page.events,
            page.events.last().cursor(),
        )
    }

    @Test
    fun signedArchive401DoesNotInvalidateTheWorkspace() = runTest {
        ChatListApiFixture().use { fixture ->
            fixture.archive = { MockResponse().setResponseCode(401) }
            val rejected =
                failure<SignedTransferHttpException> {
                    fixture.service.chatArchive(fixture.server.url("/archive").toString())
                }
            assertEquals(401, rejected.status)
            assertFalse(rejected.isWorkspaceSessionFailure())
            assertNull(rejected.boundedTransportRetryDelayMillis(0))
        }
    }

    @Test
    fun signedSnapshotAndGapTolerantTailUseRealCanonicalReadersWithoutCredentialsOnStorage() =
        runTest {
            ChatListApiFixture().use { fixture ->
                fixture.snapshot = {
                    jsonResponse(
                        """{"url":"${fixture.server.url("/archive?signature=private").toString()}","expiresInSeconds":60,"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                    )
                }
                fixture.archive = {
                    jsonResponse(
                        """{"chatThreads":[{"id":"$CHAT_PERSONAL","title":"Saved chat","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"serviceTier":"ultrafast"}]}""",
                    )
                }
                fixture.events = {
                    jsonResponse(
                        """{"events":[${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, kind = "renamed", title = "Renamed chat")}],"hasMore":false}""",
                    )
                }
                val confirmed = ChatListSync(fixture.service).synchronize(null).checkpoint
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
                assertFalse(
                    kotlinx.serialization.json.Json.encodeToString(confirmed).contains("signature"),
                )
            }
        }

    @Test
    fun explicitEmptyScopeOmitsTheZeroCursor() = runTest {
        ChatListApiFixture().use { fixture ->
            fixture.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
            val confirmed = ChatListSync(fixture.service).synchronize(null).checkpoint
            assertTrue(replayChats(confirmed).isEmpty())
            assertEquals(ChatCursor(), confirmed.cursor)
            assertEquals("/api/chat-threads/snapshot", fixture.server.requireRequest().path)
            assertEquals("/api/chat-threads/events", fixture.server.requireRequest().path)
        }
    }

    @Test
    fun expiredCursorRebuildsOnceAndASecondExpirationEscapes() = runTest {
        ChatListApiFixture().use { fixture ->
            val cursor = ChatCursor(CHAT_EVENT, 17)
            val previous = ChatCheckpoint(ChatArchive(emptyList()), cursor, emptyList(), cursor)
            fixture.events = { MockResponse().setResponseCode(410) }
            val error = runCatching {
                ChatListSync(fixture.service).synchronize(previous)
            }
                .exceptionOrNull()
            assertTrue(error is ApiFailure.Http && error.status == 410)
            assertEquals(
                "/api/chat-threads/events?sinceSeqId=17",
                fixture.server.requireRequest().path,
            )
            assertEquals("/api/chat-threads/snapshot", fixture.server.requireRequest().path)
            assertEquals("/api/chat-threads/events", fixture.server.requireRequest().path)
            fixture.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
            val unchanged = ChatListSync(fixture.service).synchronize(previous)
            assertFalse(unchanged.changed)
            assertSame(previous, unchanged.checkpoint)
        }
    }

    @Test
    fun emptyMorePageRepeatedIdentityAndBackwardsSequenceDoNotBecomeConfirmedData() = runTest {
        for (invalid in listOf("empty-more", "identity", "sequence")) {
            ChatListApiFixture().use { fixture ->
                fixture.events = { request ->
                    when {
                        invalid == "empty-more" -> jsonResponse("""{"events":[],"hasMore":true}""")
                        request.requestUrl?.queryParameter("sinceSeqId") == null ->
                            jsonResponse("""{"events":[${chatEventWire()}],"hasMore":true}""")
                        invalid == "identity" ->
                            jsonResponse(
                                """{"events":[${chatEventWire(seq = 23)}],"hasMore":false}""",
                            )
                        else ->
                            jsonResponse(
                                """{"events":[${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 16)}],"hasMore":true}""",
                            )
                    }
                }
                assertTrue(
                    runCatching { ChatListSync(fixture.service).synchronize(null) }
                        .exceptionOrNull() is ApiFailure.IncompatibleResponse,
                )
            }
        }
    }

    @Test
    fun overlapIsIgnoredButTheNewTailStillAdvances() = runTest {
        ChatListApiFixture().use { fixture ->
            val cursor = ChatCursor(CHAT_EVENT, 17)
            val previous = ChatCheckpoint(ChatArchive(emptyList()), cursor, emptyList(), cursor)
            fixture.events = {
                jsonResponse(
                    """{"events":[${chatEventWire()},${chatEventWire(id = eventId(23), seq = 23, kind = "renamed")}],"hasMore":false}""",
                )
            }
            val confirmed = ChatListSync(fixture.service).synchronize(previous).checkpoint
            assertEquals(listOf(23L), confirmed.events.map { it.cursor().seqId })
            assertEquals(23L, confirmed.cursor.seqId)
        }
    }

    @Test
    fun largeTailCatchesUpBeforeRebasingAndIncludesEventsAfterTheNewSnapshot() = runTest {
        ChatListApiFixture().use { fixture ->
            val previous = longTail()
            val compactedRename =
                chatEventWire(id = eventId(102), seq = 102, kind = "renamed", title = "First title")
            val laterRename =
                chatEventWire(
                    id = eventId(103),
                    seq = 103,
                    kind = "renamed",
                    title = "Newest title",
                )
            fixture.events = {
                jsonResponse("""{"events":[$compactedRename,$laterRename],"hasMore":false}""")
            }
            fixture.snapshot = {
                jsonResponse(
                    """{"url":"${fixture.server.url("/archive")}","expiresInSeconds":60,"latestEventId":"${eventId(102)}","latestSeqId":102}""",
                )
            }
            fixture.archive = {
                jsonResponse(
                    Json.encodeToString(
                        ChatArchive(replayChats(previous).map { it.copy(title = "First title") }),
                    ),
                )
            }
            val sync = ChatListSync(fixture.service)
            val caughtUp = sync.synchronize(previous)
            assertTrue(caughtUp.shouldRebase)
            assertEquals(
                listOf(102L, 103L),
                caughtUp.checkpoint.events.takeLast(2).map { it.cursor().seqId },
            )
            val result = checkNotNull(sync.rebase(caughtUp.checkpoint))
            val confirmed = result.checkpoint
            assertEquals(102L, confirmed.snapshotCursor.seqId)
            assertEquals(listOf(103L), confirmed.events.map { it.cursor().seqId })
            assertTrue(eventId(102) in result.eventIdsBeforeRebase)
            assertEquals("Newest title", replayChats(confirmed).single().title)
            assertEquals(
                "/api/chat-threads/events?sinceSeqId=101",
                fixture.server.requireRequest().path,
            )
            assertEquals("/api/chat-threads/snapshot", fixture.server.requireRequest().path)
            assertEquals("/archive", fixture.server.requireRequest().path)
            assertEquals(
                "/api/chat-threads/events?sinceSeqId=102",
                fixture.server.requireRequest().path,
            )
        }
    }

    @Test
    fun rebaseReportsOnlyDeletionsBeyondThePublishedCursor() = runTest {
        ChatListApiFixture().use { fixture ->
            val earlier = chatEventWire(id = eventId(103), seq = 103, kind = "deleted")
            val later =
                chatEventWire(
                    id = eventId(104),
                    seq = 104,
                    thread = CHAT_IN_PROJECT,
                    kind = "deleted",
                )
            fixture.events = { request ->
                val events =
                    if (request.requestUrl?.queryParameter("sinceSeqId") == "101") earlier
                    else "$earlier,$later"
                jsonResponse("""{"events":[$events],"hasMore":false}""")
            }
            fixture.snapshot = {
                jsonResponse(
                    """{"url":"${fixture.server.url("/archive")}","expiresInSeconds":60,"latestEventId":"${eventId(102)}","latestSeqId":102}""",
                )
            }
            fixture.archive = { jsonResponse(Json.encodeToString(ChatArchive(emptyList()))) }
            val sync = ChatListSync(fixture.service)
            val original = sync.synchronize(longTail())
            assertEquals(setOf(CHAT_PERSONAL), original.deletedThreadIds)
            val rebased = checkNotNull(sync.rebase(original.checkpoint))
            assertEquals(setOf(CHAT_IN_PROJECT), rebased.deletedThreadIds)
        }
    }

    @Test
    fun optionalRebaseSkipsDownloadingTheCurrentSnapshot() = runTest {
        ChatListApiFixture().use { fixture ->
            val full = longTail(lastSeqId = 102)
            val creation = full.events.first()
            val cursor = creation.cursor()
            val archive =
                ChatArchive(replayChats(full.copy(events = listOf(creation), cursor = cursor)))
            fixture.snapshot = {
                jsonResponse(
                    """{"url":"${fixture.server.url("/archive")}","expiresInSeconds":60,"latestEventId":"${cursor.eventId}","latestSeqId":${cursor.seqId}}""",
                )
            }
            fixture.archive = { jsonResponse(Json.encodeToString(archive)) }
            fixture.events = { request ->
                val since = checkNotNull(request.requestUrl?.queryParameter("sinceSeqId")).toLong()
                val events = full.events.filter { it.cursor().seqId > since }
                jsonResponse(Json.encodeToString(ChatEvents(events, hasMore = false)))
            }
            val sync = ChatListSync(fixture.service)
            val previous = sync.synchronize(null).checkpoint
            val unchanged = sync.synchronize(previous)
            assertSame(previous, unchanged.checkpoint)
            assertTrue(unchanged.shouldRebase)
            val requestsBeforeRebase = fixture.server.requestCount

            val rebased = sync.rebase(unchanged.checkpoint)

            assertEquals(requestsBeforeRebase + 1, fixture.server.requestCount)
            assertNull(rebased)
        }
    }

    @Test
    fun optionalRebaseServerFailureKeepsTheAlreadySynchronizedTail() = runTest {
        for (failure in listOf("descriptor", "archive")) {
            ChatListApiFixture().use { fixture ->
                val previous = longTail()
                fixture.events = {
                    jsonResponse(
                        """{"events":[${chatEventWire(id = eventId(102), seq = 102, kind = "renamed", title = "Newest title")}],"hasMore":false}""",
                    )
                }
                fixture.snapshot = {
                    if (failure == "descriptor") MockResponse().setResponseCode(503)
                    else
                        jsonResponse(
                            """{"url":"${fixture.server.url("/archive")}","expiresInSeconds":60,"latestEventId":"${eventId(101)}","latestSeqId":101}""",
                        )
                }
                fixture.archive = { MockResponse().setResponseCode(503) }
                val sync = ChatListSync(fixture.service)
                val caughtUp = sync.synchronize(previous)
                assertTrue(caughtUp.shouldRebase)
                val confirmed = caughtUp.checkpoint
                assertNull(sync.rebase(confirmed))
                assertEquals(102L, confirmed.cursor.seqId)
                assertEquals("Newest title", replayChats(confirmed).single().title)
                assertEquals(
                    "/api/chat-threads/events?sinceSeqId=101",
                    fixture.server.requireRequest().path,
                )
            }
        }
    }

    @Test
    fun rebaseAuthorizationFailureIsNotHiddenByTheConfirmedTail() = runTest {
        ChatListApiFixture().use { fixture ->
            fixture.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
            fixture.snapshot = { MockResponse().setResponseCode(401) }
            val sync = ChatListSync(fixture.service)
            val caughtUp = sync.synchronize(longTail())
            assertTrue(caughtUp.shouldRebase)
            val error = runCatching { sync.rebase(caughtUp.checkpoint) }.exceptionOrNull()
            assertTrue(error is ApiFailure.Http && error.status == 401)
        }
    }

    @Test
    fun emptyCachedCursorReloadsCompactedSnapshotBeyondFormerSizeAndRowCutoffs() = runTest {
        ChatListApiFixture().use { fixture ->
            val row =
                Json.decodeFromString<ChatArchive>(
                        """{"chatThreads":[{"id":"$CHAT_PERSONAL","title":"Saved","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
                    )
                    .chatThreads
                    .single()
            val rows =
                (1..10_001).map {
                    row.copy(id = eventId(it), title = "Title $it " + "x".repeat(900))
                }
            fixture.snapshot = {
                jsonResponse(
                    """{"url":"${fixture.server.url("/archive")}","expiresInSeconds":60,"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                )
            }
            fixture.archive = { jsonResponse(Json.encodeToString(ChatArchive(rows))) }
            fixture.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
            val empty =
                ChatCheckpoint(ChatArchive(emptyList()), ChatCursor(), emptyList(), ChatCursor())
            val confirmed = ChatListSync(fixture.service).synchronize(empty).checkpoint
            assertEquals(10_001, replayChats(confirmed).size)
            assertEquals(rows.last().title, confirmed.archive.chatThreads.last().title)
            assertEquals(17L, confirmed.cursor.seqId)
        }
    }

    @Test
    fun catchesUpMoreThanOneHundredPagesWhenEveryPageAdvances() = runTest {
        ChatListApiFixture().use { fixture ->
            fixture.events = { request ->
                val seq = (request.requestUrl?.queryParameter("sinceSeqId")?.toInt() ?: 0) + 1
                jsonResponse(
                    """{"events":[${chatEventWire(id = eventId(seq), seq = seq.toLong(), kind = if (seq == 1) "created" else "renamed", title = "Title $seq")}],"hasMore":${seq < 101}}""",
                )
            }
            val confirmed = ChatListSync(fixture.service).synchronize(null).checkpoint
            assertEquals(101L, confirmed.cursor.seqId)
            assertEquals("Title 101", replayChats(confirmed).single().title)
        }
    }

    @Test
    fun cursorCanRebuildAgainAfterRealProgressLikeWeb() = runTest {
        ChatListApiFixture().use { fixture ->
            var snapshotSeq = 20
            fixture.snapshot = {
                jsonResponse(
                    """{"url":"${fixture.server.url("/archive")}","expiresInSeconds":60,"latestEventId":"${eventId(snapshotSeq)}","latestSeqId":$snapshotSeq}""",
                )
            }
            val original = longTail().archive.copy(chatThreads = replayChats(longTail()))
            fixture.archive = { jsonResponse(Json.encodeToString(original)) }
            fixture.events = { request ->
                when (val seq = request.requestUrl?.queryParameter("sinceSeqId")?.toInt()) {
                    17 -> MockResponse().setResponseCode(410)
                    20 -> {
                        val deleted =
                            chatEventWire(
                                id = eventId(21),
                                seq = 21,
                                thread = CHAT_IN_PROJECT,
                                kind = "deleted",
                            )
                        jsonResponse("""{"events":[$deleted],"hasMore":true}""")
                    }
                    21 -> {
                        snapshotSeq = 40
                        MockResponse().setResponseCode(410)
                    }
                    else -> {
                        val next = checkNotNull(seq) + 1
                        jsonResponse(
                            """{"events":[${chatEventWire(id = eventId(next), seq = next.toLong(), kind = "renamed", title = "Title $next")}],"hasMore":false}""",
                        )
                    }
                }
            }
            val cursor = ChatCursor(CHAT_EVENT, 17)
            val previous = ChatCheckpoint(original, cursor, emptyList(), cursor)
            val result = ChatListSync(fixture.service).synchronize(previous)
            assertEquals(setOf(CHAT_IN_PROJECT), result.deletedThreadIds)
            val confirmed = result.checkpoint
            assertEquals(41L, confirmed.cursor.seqId)
            assertEquals("Title 41", replayChats(confirmed).single().title)
        }
    }
}

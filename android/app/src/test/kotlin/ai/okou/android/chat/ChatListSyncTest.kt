package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.advanceAndRun
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.boundedTransportRetryDelayMillis
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.httpError
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.chatEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import ai.okou.android.runChatApiTest
import ai.okou.android.runStep
import ai.okou.android.testConfirmedChat
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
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

    private fun eventsResponse(vararg events: String, hasMore: Boolean = false) =
        jsonResponse("""{"events":[${events.joinToString(",")}],"hasMore":$hasMore}""")

    private fun archiveResponse(archive: ChatArchive) = jsonResponse(Json.encodeToString(archive))

    private fun ChatListApiFixture.snapshotResponse(
        eventId: String?,
        seqId: Long,
        path: String = "/archive",
    ): MockResponse {
        val latestEventId = eventId?.let { "\"$it\"" } ?: "null"
        return jsonResponse(
            """{"url":"${server.url(path)}","expiresInSeconds":60,"latestEventId":$latestEventId,"latestSeqId":$seqId}""",
        )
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
                fixture.service.chatArchive(fixture.server.url("/archive").toString())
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
                jsonResponse(
                    """{"chatThreads":[{"id":"$CHAT_PERSONAL","title":"Saved chat","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"serviceTier":"ultrafast"}]}""",
                )
            }
            fixture.events = {
                eventsResponse(
                    chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 23,
                        kind = "renamed",
                        title = "Renamed chat",
                    ),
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
            assertFalse(Json.encodeToString(confirmed).contains("signature"))
        }

    @Test
    fun explicitEmptyScopeOmitsTheZeroCursor() = runChatApiTest { fixture ->
        fixture.events = { eventsResponse() }
        val confirmed = ChatListSync(fixture.service).synchronize(null).checkpoint
        assertTrue(replayChats(confirmed).isEmpty())
        assertEquals(ChatCursor(), confirmed.cursor)
        fixture.assertRequestPaths("/api/chat-threads/snapshot", "/api/chat-threads/events")
    }

    @Test
    fun expiredCursorRebuildsOnceAndASecondExpirationEscapes() = runChatApiTest { fixture ->
        val previous = emptyCheckpoint(ChatCursor(CHAT_EVENT, 17))
        fixture.events = { MockResponse().setResponseCode(410) }
        assertEquals(
            410,
            expectFailure<ApiFailure.Http> { ChatListSync(fixture.service).synchronize(previous) }
                .status,
        )
        fixture.assertRequestPaths(
            "/api/chat-threads/events?sinceSeqId=17",
            "/api/chat-threads/snapshot",
            "/api/chat-threads/events",
        )
        fixture.events = { eventsResponse() }
        val unchanged = ChatListSync(fixture.service).synchronize(previous)
        assertFalse(unchanged.changed)
        assertSame(previous, unchanged.checkpoint)
    }

    @Test
    fun emptyMorePageRepeatedIdentityAndBackwardsSequenceDoNotBecomeConfirmedData() = runTest {
        for (invalid in listOf("empty-more", "identity", "sequence")) {
            ChatListApiFixture().use { fixture ->
                fixture.events = { request ->
                    when {
                        invalid == "empty-more" -> eventsResponse(hasMore = true)
                        request.requestUrl?.queryParameter("sinceSeqId") == null ->
                            eventsResponse(chatEventWire(), hasMore = true)
                        invalid == "identity" -> eventsResponse(chatEventWire(seq = 23))
                        else ->
                            eventsResponse(
                                chatEventWire(
                                    id = "77777777-7777-4777-8777-777777777777",
                                    seq = 16,
                                ),
                                hasMore = true,
                            )
                    }
                }
                expectFailure<ApiFailure.IncompatibleResponse> {
                    ChatListSync(fixture.service).synchronize(null)
                }
            }
        }
    }

    @Test
    fun overlapIsIgnoredButTheNewTailStillAdvances() = runChatApiTest { fixture ->
        val previous = emptyCheckpoint(ChatCursor(CHAT_EVENT, 17))
        fixture.events = {
            eventsResponse(
                chatEventWire(),
                chatEventWire(id = eventId(23), seq = 23, kind = "renamed"),
            )
        }
        val confirmed = ChatListSync(fixture.service).synchronize(previous).checkpoint
        assertEquals(listOf(23L), confirmed.events.map { it.cursor().seqId })
        assertEquals(23L, confirmed.cursor.seqId)
    }

    @Test
    fun largeTailCatchesUpBeforeRebasingAndIncludesEventsAfterTheNewSnapshot() =
        runChatApiTest { fixture ->
            val previous = longTail()
            fixture.events = {
                eventsResponse(
                    chatEventWire(
                        id = eventId(102),
                        seq = 102,
                        kind = "renamed",
                        title = "First title",
                    ),
                    chatEventWire(
                        id = eventId(103),
                        seq = 103,
                        kind = "renamed",
                        title = "Newest title",
                    ),
                )
            }
            fixture.snapshot = { fixture.snapshotResponse(eventId(102), 102) }
            fixture.archive = {
                archiveResponse(
                    ChatArchive(replayChats(previous).map { it.copy(title = "First title") }),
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
            fixture.assertRequestPaths(
                "/api/chat-threads/events?sinceSeqId=101",
                "/api/chat-threads/snapshot",
                "/archive",
                "/api/chat-threads/events?sinceSeqId=102",
            )
        }

    @Test
    fun rebaseReportsOnlyDeletionsBeyondThePublishedCursor() = runChatApiTest { fixture ->
        val earlier = chatEventWire(id = eventId(103), seq = 103, kind = "deleted")
        val later =
            chatEventWire(id = eventId(104), seq = 104, thread = CHAT_IN_PROJECT, kind = "deleted")
        fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") == "101") eventsResponse(earlier)
            else eventsResponse(earlier, later)
        }
        fixture.snapshot = { fixture.snapshotResponse(eventId(102), 102) }
        fixture.archive = { archiveResponse(ChatArchive(emptyList())) }
        val sync = ChatListSync(fixture.service)
        val original = sync.synchronize(longTail())
        assertEquals(setOf(CHAT_PERSONAL), original.deletedThreadIds)
        assertEquals(
            setOf(CHAT_IN_PROJECT),
            checkNotNull(sync.rebase(original.checkpoint)).deletedThreadIds,
        )
    }

    @Test
    fun optionalRebaseSkipsDownloadingTheCurrentSnapshot() = runChatApiTest { fixture ->
        val full = longTail(lastSeqId = 102)
        val creation = full.events.first()
        val cursor = creation.cursor()
        val archive =
            ChatArchive(replayChats(full.copy(events = listOf(creation), cursor = cursor)))
        fixture.snapshot = { fixture.snapshotResponse(cursor.eventId, cursor.seqId) }
        fixture.archive = { archiveResponse(archive) }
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

    @Test
    fun optionalRebaseServerFailureKeepsTheAlreadySynchronizedTail() = runTest {
        for (failure in listOf("descriptor", "archive")) {
            ChatListApiFixture().use { fixture ->
                val previous = longTail()
                fixture.events = {
                    eventsResponse(
                        chatEventWire(
                            id = eventId(102),
                            seq = 102,
                            kind = "renamed",
                            title = "Newest title",
                        ),
                    )
                }
                fixture.snapshot = {
                    if (failure == "descriptor") MockResponse().setResponseCode(503)
                    else fixture.snapshotResponse(eventId(101), 101)
                }
                fixture.archive = { MockResponse().setResponseCode(503) }
                val sync = ChatListSync(fixture.service)
                val caughtUp = sync.synchronize(previous)
                assertTrue(caughtUp.shouldRebase)
                val confirmed = caughtUp.checkpoint
                assertNull(sync.rebase(confirmed))
                assertEquals(102L, confirmed.cursor.seqId)
                assertEquals("Newest title", replayChats(confirmed).single().title)
                fixture.assertRequestPaths("/api/chat-threads/events?sinceSeqId=101")
            }
        }
    }

    @Test
    fun rebaseAuthorizationFailureIsNotHiddenByTheConfirmedTail() = runChatApiTest { fixture ->
        fixture.events = { eventsResponse() }
        fixture.snapshot = { MockResponse().setResponseCode(401) }
        val sync = ChatListSync(fixture.service)
        val caughtUp = sync.synchronize(longTail())
        assertTrue(caughtUp.shouldRebase)
        assertEquals(
            401,
            expectFailure<ApiFailure.Http> { sync.rebase(caughtUp.checkpoint) }.status,
        )
    }

    @Test
    fun emptyCachedCursorReloadsCompactedSnapshotBeyondFormerSizeAndRowCutoffs() =
        runChatApiTest { fixture ->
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
            fixture.snapshot = { fixture.snapshotResponse(CHAT_EVENT, 17) }
            fixture.archive = { archiveResponse(ChatArchive(rows)) }
            fixture.events = { eventsResponse() }
            val confirmed = ChatListSync(fixture.service).synchronize(emptyCheckpoint()).checkpoint
            assertEquals(10_001, replayChats(confirmed).size)
            assertEquals(rows.last().title, confirmed.archive.chatThreads.last().title)
            assertEquals(17L, confirmed.cursor.seqId)
        }

    @Test
    fun catchesUpMoreThanOneHundredPagesWhenEveryPageAdvances() = runChatApiTest { fixture ->
        fixture.events = { request ->
            val seq = (request.requestUrl?.queryParameter("sinceSeqId")?.toInt() ?: 0) + 1
            eventsResponse(
                chatEventWire(
                    id = eventId(seq),
                    seq = seq.toLong(),
                    kind = if (seq == 1) "created" else "renamed",
                    title = "Title $seq",
                ),
                hasMore = seq < 101,
            )
        }
        val confirmed = ChatListSync(fixture.service).synchronize(null).checkpoint
        assertEquals(101L, confirmed.cursor.seqId)
        assertEquals("Title 101", replayChats(confirmed).single().title)
    }

    @Test
    fun cursorCanRebuildAgainAfterRealProgressLikeWeb() = runChatApiTest { fixture ->
        var snapshotSeq = 20
        fixture.snapshot = { fixture.snapshotResponse(eventId(snapshotSeq), snapshotSeq.toLong()) }
        val original = longTail().archive.copy(chatThreads = replayChats(longTail()))
        fixture.archive = { archiveResponse(original) }
        fixture.events = { request ->
            when (val seq = request.requestUrl?.queryParameter("sinceSeqId")?.toInt()) {
                17 -> MockResponse().setResponseCode(410)
                20 ->
                    eventsResponse(
                        chatEventWire(
                            id = eventId(21),
                            seq = 21,
                            thread = CHAT_IN_PROJECT,
                            kind = "deleted",
                        ),
                        hasMore = true,
                    )
                21 -> {
                    snapshotSeq = 40
                    MockResponse().setResponseCode(410)
                }
                else -> {
                    val next = checkNotNull(seq) + 1
                    eventsResponse(
                        chatEventWire(
                            id = eventId(next),
                            seq = next.toLong(),
                            kind = "renamed",
                            title = "Title $next",
                        ),
                    )
                }
            }
        }
        val cursor = ChatCursor(CHAT_EVENT, 17)
        val result =
            ChatListSync(fixture.service)
                .synchronize(ChatCheckpoint(original, cursor, emptyList(), cursor))
        assertEquals(setOf(CHAT_IN_PROJECT), result.deletedThreadIds)
        val confirmed = result.checkpoint
        assertEquals(41L, confirmed.cursor.seqId)
        assertEquals("Title 41", replayChats(confirmed).single().title)
    }

    private fun tooMany(retryAfter: Long? = null) = httpError(429, retryAfter = retryAfter)

    private fun offline() = ApiFailure.Network(ConnectException("Offline"))

    @Test
    fun retryUnexecutedWriteHonorsRetryAfterAndStopsOnAmbiguousOrRetiredScope() = runTest {
        val times = mutableListOf<Long>()
        val started = testScheduler.currentTime
        val succeeded = retryUnexecutedWrite { retrying ->
            times += testScheduler.currentTime - started
            when (times.size) {
                1 -> {
                    assertFalse(retrying)
                    throw tooMany(2L)
                }
                2 -> {
                    assertTrue(retrying)
                    throw offline()
                }
                else -> {
                    assertTrue(retrying)
                    "ok"
                }
            }
        }
        assertEquals("ok", succeeded)
        assertEquals(listOf(0L, 2_000L, 5_000L), times)

        suspend fun assertNoRetry(error: Throwable, check: (Throwable?) -> Boolean) {
            var attempts = 0
            val err = runCatching {
                retryUnexecutedWrite {
                    attempts++
                    throw error
                }
            }
                .exceptionOrNull()
            assertTrue(check(err))
            assertEquals(1, attempts)
        }
        assertNoRetry(ApiFailure.Network(SocketTimeoutException("Response lost"))) {
            it is ApiFailure.Network
        }
        assertNoRetry(httpError(500, retryAfter = 1L)) { it is ApiFailure.Http }

        val active = MutableStateFlow(true)
        var scopeAttempts = 0
        val startedAt = testScheduler.currentTime
        val deferred = async {
            runCatching {
                retryUnexecutedWrite(
                    canWrite = { active.value },
                    awaitRetired = { active.first { !it } },
                ) {
                    scopeAttempts++
                    throw tooMany(40L)
                }
            }
        }
        runCurrent()
        assertEquals(1, scopeAttempts)
        runStep { active.value = false }
        assertEquals(0L, testScheduler.currentTime - startedAt)
        assertTrue(deferred.await().exceptionOrNull() is CancellationException)
        advanceAndRun(40_000)
        assertEquals(1, scopeAttempts)
    }

    @Test
    fun chatWriteRetriesSharesTwoRetryBudgetAcrossMultiStepWrites() = runTest {
        val retries = ChatWriteRetries()
        val first = mutableListOf<Long>()
        val started = testScheduler.currentTime
        retries.run {
            first += testScheduler.currentTime - started
            if (first.size == 1) throw tooMany(1L)
        }
        assertEquals(listOf(0L, 1_000L), first)

        val second = mutableListOf<Long>()
        val failed = runCatching {
            retries.run {
                second += testScheduler.currentTime - started
                if (second.size == 1) throw tooMany() else throw offline()
            }
        }
        assertTrue(failed.exceptionOrNull() is ApiFailure.Network)
        assertEquals(listOf(1_000L, 4_000L), second)
    }

    @Test
    fun localEditsAndClearsOverrideTheConfirmedListWhileSavedCopiesFollowIt() {
        val drafts =
            mapOf(
                "thread:$CHAT_PERSONAL" to EditableComposerDraft("Cached draft"),
                "thread:$CHAT_IN_PROJECT" to EditableComposerDraft("\u00a0", dirty = true),
                "thread:edited" to EditableComposerDraft("New edits", dirty = true),
                "new:" to EditableComposerDraft("New chat draft", dirty = true),
            )
        val flags = threadDraftFlags(drafts)
        val threads =
            listOf(
                testConfirmedChat(id = CHAT_PERSONAL).copy(hasDraft = false),
                testConfirmedChat(id = CHAT_IN_PROJECT).copy(hasDraft = true),
                testConfirmedChat(id = "remote-draft").copy(hasDraft = true),
            )
        assertEquals(
            setOf("remote-draft", "edited"),
            draftThreadIdsFromFlags(threads.confirmedDraftIds(), flags),
        )
        assertEquals(setOf("edited"), draftThreadIdsFromFlags(emptySet(), flags))
    }
}

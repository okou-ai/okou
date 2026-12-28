package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.CanonicalEmptyArray
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatSnapshotVariant1
import ai.okou.android.api.generated.ChatSnapshotVariant2
import ai.okou.android.api.httpError
import ai.okou.android.chatEventWire
import ai.okou.android.renamedChatWire
import ai.okou.android.testConfirmedChat
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.*
import org.junit.Test

internal class ChatListSyncTest {
    private val archiveUrl = "https://storage.test/archive"

    private fun eventId(seq: Int) = "${seq.toString().padStart(8, '0')}-0000-4000-8000-000000000000"

    private fun eventsPage(vararg events: String, hasMore: Boolean = false): ChatEvents =
        Json.decodeFromString("""{"events":[${events.joinToString(",")}],"hasMore":$hasMore}""")

    private fun longTail(lastSeqId: Int = 101): ChatCheckpoint {
        val wires =
            (1..lastSeqId).map {
                chatEventWire(
                    id = eventId(it),
                    seq = it.toLong(),
                    kind = if (it == 1) "created" else "renamed",
                    title = "Title $it",
                )
            }
        val page = eventsPage(*wires.toTypedArray())
        return ChatCheckpoint(
            ChatArchive(emptyList()),
            ChatCursor(),
            page.events,
            page.events.last().cursor(),
        )
    }

    private fun snapshotDescriptor(
        eventId: String?,
        seqId: Long,
        url: String = archiveUrl,
    ): ChatSnapshot = ChatSnapshotVariant1(url, 60, eventId, seqId)

    private fun emptyCheckpoint(cursor: ChatCursor = ChatCursor()) =
        ChatCheckpoint(ChatArchive(emptyList()), cursor, emptyList(), cursor)

    private fun TestScope.sync(reader: Reader) =
        ChatListSync(reader, StandardTestDispatcher(testScheduler))

    @Test
    fun signedSnapshotAndGapTolerantTailAdvanceCursorAndReplayUpdates() = runTest {
        val signedUrl = "$archiveUrl?signature=private"
        val reader =
            Reader(
                snapshot = { snapshotDescriptor(CHAT_EVENT, 17, signedUrl) },
                archive = {
                    ChatArchive(
                        listOf(
                            testConfirmedChat(
                                title = "Saved chat",
                                serviceTier = ChatArchiveChatThreadsItemServiceTier.ULTRAFAST,
                            ),
                        ),
                    )
                },
                events = {
                    eventsPage(
                        renamedChatWire(
                            "77777777-7777-4777-8777-777777777777",
                            23,
                            "Renamed chat",
                        ),
                    )
                },
            )
        val confirmed = sync(reader).synchronize(null).checkpoint
        assertEquals(23L, confirmed.cursor.seqId)
        val row = replayChats(confirmed).single()
        assertEquals("Renamed chat", row.title)
        assertEquals(ChatArchiveChatThreadsItemServiceTier.ULTRAFAST, row.serviceTier)
        assertEquals(listOf("snapshot", "archive:$signedUrl", "events:17"), reader.calls)
        assertFalse(Json.encodeToString(confirmed).contains("signature"))
    }

    @Test
    fun explicitEmptyScopeRequestsEventsWithoutCursor() = runTest {
        val reader = Reader()
        val confirmed = sync(reader).synchronize(null).checkpoint
        assertTrue(replayChats(confirmed).isEmpty())
        assertEquals(ChatCursor(), confirmed.cursor)
        assertEquals(listOf("snapshot", "events:none"), reader.calls)
    }

    @Test
    fun emptyCachedCursorReloadsCompactedSnapshot() = runTest {
        val saved = testConfirmedChat(title = "Saved")
        val reader =
            Reader(
                snapshot = { snapshotDescriptor(CHAT_EVENT, 17) },
                archive = { ChatArchive(listOf(saved)) },
            )
        val confirmed = sync(reader).synchronize(emptyCheckpoint()).checkpoint
        assertEquals(17L, confirmed.cursor.seqId)
        assertEquals("Saved", replayChats(confirmed).single().title)
        assertEquals(listOf("snapshot", "archive:$archiveUrl", "events:17"), reader.calls)
    }

    @Test
    fun expiredCursorRebuildsOnceAndASecondExpirationEscapes() = runTest {
        val previous = emptyCheckpoint(ChatCursor(CHAT_EVENT, 17))
        val reader = Reader(events = { throw httpError(410) })
        val actual = expectFailure<ApiFailure.Http> { sync(reader).synchronize(previous) }.status
        assertEquals(410, actual)
        assertEquals(listOf("events:17", "snapshot", "events:none"), reader.calls)

        reader.events = { eventsPage() }
        val unchanged = sync(reader).synchronize(previous)
        assertFalse(unchanged.changed)
        assertSame(previous, unchanged.checkpoint)
    }

    @Test
    fun emptyMorePageRepeatedIdentityAndBackwardsSequenceDoNotBecomeConfirmedData() = runTest {
        for (invalid in listOf("empty-more", "identity", "sequence")) {
            val reader =
                Reader(
                    events = { since ->
                        when {
                            invalid == "empty-more" -> eventsPage(hasMore = true)
                            since == null -> eventsPage(chatEventWire(), hasMore = true)
                            invalid == "identity" -> eventsPage(chatEventWire(seq = 23))
                            else ->
                                eventsPage(
                                    chatEventWire(
                                        "77777777-7777-4777-8777-777777777777",
                                        seq = 16,
                                    ),
                                    hasMore = true,
                                )
                        }
                    },
                )
            expectFailure<ApiFailure.IncompatibleResponse> { sync(reader).synchronize(null) }
        }
    }

    @Test
    fun overlapIsIgnoredButTheNewTailStillAdvances() = runTest {
        val previous = emptyCheckpoint(ChatCursor(CHAT_EVENT, 17))
        val reader =
            Reader(
                events = {
                    eventsPage(
                        chatEventWire(),
                        chatEventWire(id = eventId(23), seq = 23, kind = "renamed"),
                    )
                },
            )
        val confirmed = sync(reader).synchronize(previous).checkpoint
        assertEquals(listOf(23L), confirmed.events.map { it.cursor().seqId })
        assertEquals(23L, confirmed.cursor.seqId)
    }

    @Test
    fun largeTailCatchesUpBeforeRebasingAndIncludesEventsAfterTheNewSnapshot() = runTest {
        val previous = longTail()
        val reader =
            Reader(
                snapshot = { snapshotDescriptor(eventId(102), 102) },
                archive = {
                    ChatArchive(replayChats(previous).map { it.copy(title = "First title") })
                },
                events = {
                    eventsPage(
                        renamedChatWire(eventId(102), 102, "First title"),
                        renamedChatWire(eventId(103), 103, "Newest title"),
                    )
                },
            )
        val listSync = sync(reader)
        val caughtUp = listSync.synchronize(previous)
        assertTrue(caughtUp.shouldRebase)
        val expected = listOf(102L, 103L)
        assertEquals(expected, caughtUp.checkpoint.events.takeLast(2).map { it.cursor().seqId })

        val result = checkNotNull(listSync.rebase(caughtUp.checkpoint))
        val confirmed = result.checkpoint
        assertEquals(102L, confirmed.snapshotCursor.seqId)
        assertEquals(listOf(103L), confirmed.events.map { it.cursor().seqId })
        assertTrue(eventId(102) in result.eventIdsBeforeRebase)
        assertEquals("Newest title", replayChats(confirmed).single().title)
        assertEquals(
            listOf("events:101", "snapshot", "archive:$archiveUrl", "events:102"),
            reader.calls,
        )
    }

    @Test
    fun rebaseReportsOnlyDeletionsBeyondThePublishedCursor() = runTest {
        val earlier = chatEventWire(id = eventId(103), seq = 103, kind = "deleted")
        val later =
            chatEventWire(id = eventId(104), seq = 104, thread = CHAT_IN_PROJECT, kind = "deleted")
        val reader =
            Reader(
                snapshot = { snapshotDescriptor(eventId(102), 102) },
                archive = { ChatArchive(emptyList()) },
                events = { since ->
                    if (since == 101L) eventsPage(earlier) else eventsPage(earlier, later)
                },
            )
        val listSync = sync(reader)
        val original = listSync.synchronize(longTail())
        assertEquals(setOf(CHAT_PERSONAL), original.deletedThreadIds)
        val expectedSet = setOf(CHAT_IN_PROJECT)
        val rebased = checkNotNull(listSync.rebase(original.checkpoint))
        assertEquals(expectedSet, rebased.deletedThreadIds)
    }

    @Test
    fun optionalRebaseSkipsDownloadingTheCurrentSnapshot() = runTest {
        val full = longTail(lastSeqId = 102)
        val creation = full.events.first()
        val cursor = creation.cursor()
        val archive =
            ChatArchive(replayChats(full.copy(events = listOf(creation), cursor = cursor)))
        val reader =
            Reader(
                snapshot = { snapshotDescriptor(cursor.eventId, cursor.seqId) },
                archive = { archive },
                events = { since ->
                    val threshold = checkNotNull(since)
                    val remaining = full.events.filter { it.cursor().seqId > threshold }
                    ChatEvents(remaining, hasMore = false)
                },
            )
        val listSync = sync(reader)
        val previous = listSync.synchronize(null).checkpoint
        val unchanged = listSync.synchronize(previous)
        assertSame(previous, unchanged.checkpoint)
        assertTrue(unchanged.shouldRebase)
        val callsBeforeRebase = reader.calls.size

        val rebased = listSync.rebase(unchanged.checkpoint)

        assertNull(rebased)
        assertEquals(listOf("snapshot"), reader.calls.drop(callsBeforeRebase))
    }

    @Test
    fun optionalRebaseServerFailureKeepsTheAlreadySynchronizedTail() = runTest {
        for (failure in listOf("descriptor", "archive")) {
            val previous = longTail()
            val reader =
                Reader(
                    snapshot = {
                        if (failure == "descriptor") throw httpError(503)
                        else snapshotDescriptor(eventId(101), 101)
                    },
                    archive = { throw SignedTransferHttpException(503, null) },
                    events = { eventsPage(renamedChatWire(eventId(102), 102, "Newest title")) },
                )
            val listSync = sync(reader)
            val caughtUp = listSync.synchronize(previous)
            assertTrue(caughtUp.shouldRebase)
            val confirmed = caughtUp.checkpoint
            assertNull(listSync.rebase(confirmed))
            assertEquals(102L, confirmed.cursor.seqId)
            assertEquals("Newest title", replayChats(confirmed).single().title)
            assertEquals("events:101", reader.calls.first())
        }
    }

    @Test
    fun rebaseAuthorizationFailureIsNotHiddenByTheConfirmedTail() = runTest {
        val descriptorReader = Reader(snapshot = { throw httpError(401) })
        val descriptorSync = sync(descriptorReader)
        val caughtUp = descriptorSync.synchronize(longTail())
        assertTrue(caughtUp.shouldRebase)
        val httpStatus =
            expectFailure<ApiFailure.Http> { descriptorSync.rebase(caughtUp.checkpoint) }.status
        assertEquals(401, httpStatus)

        val archiveReader =
            Reader(
                snapshot = { snapshotDescriptor(eventId(101), 101) },
                archive = { throw SignedTransferHttpException(401, null) },
            )
        val archiveSync = sync(archiveReader)
        val transferError =
            expectFailure<SignedTransferHttpException> { archiveSync.rebase(caughtUp.checkpoint) }
        assertEquals(401, transferError.status)
    }

    @Test
    fun catchesUpMoreThanOneHundredPagesWhenEveryPageAdvances() = runTest {
        val reader =
            Reader(
                events = { since ->
                    val seq = (since?.toInt() ?: 0) + 1
                    val event =
                        chatEventWire(
                            id = eventId(seq),
                            seq = seq.toLong(),
                            kind = if (seq == 1) "created" else "renamed",
                            title = "Title $seq",
                        )
                    eventsPage(event, hasMore = seq < 101)
                },
            )
        val confirmed = sync(reader).synchronize(null).checkpoint
        assertEquals(101L, confirmed.cursor.seqId)
        assertEquals("Title 101", replayChats(confirmed).single().title)
    }

    @Test
    fun cursorCanRebuildAgainAfterRealProgressLikeWeb() = runTest {
        var snapshotSeq = 20
        val original = longTail().archive.copy(chatThreads = replayChats(longTail()))
        val reader =
            Reader(
                snapshot = { snapshotDescriptor(eventId(snapshotSeq), snapshotSeq.toLong()) },
                archive = { original },
                events = { since ->
                    when (val seq = since?.toInt()) {
                        17 -> throw httpError(410)
                        20 ->
                            eventsPage(
                                chatEventWire(eventId(21), 21, CHAT_IN_PROJECT, kind = "deleted"),
                                hasMore = true,
                            )
                        21 -> {
                            snapshotSeq = 40
                            throw httpError(410)
                        }
                        else -> {
                            val next = checkNotNull(seq) + 1
                            eventsPage(renamedChatWire(eventId(next), next.toLong(), "Title $next"))
                        }
                    }
                },
            )
        val cursor = ChatCursor(CHAT_EVENT, 17)
        val result = sync(reader).synchronize(ChatCheckpoint(original, cursor, emptyList(), cursor))
        assertEquals(setOf(CHAT_IN_PROJECT), result.deletedThreadIds)
        val confirmed = result.checkpoint
        assertEquals(41L, confirmed.cursor.seqId)
        assertEquals("Title 41", replayChats(confirmed).single().title)
    }

    private class Reader(
        var snapshot: suspend () -> ChatSnapshot = {
            ChatSnapshotVariant2(CanonicalEmptyArray, JsonNull, JsonNull)
        },
        var archive: suspend (String) -> ChatArchive = { ChatArchive(emptyList()) },
        var events: suspend (Long?) -> ChatEvents = { ChatEvents(emptyList(), hasMore = false) },
    ) : ChatMetadataReader {
        val calls = mutableListOf<String>()

        override suspend fun chatSnapshot(): ChatSnapshot {
            calls += "snapshot"
            return snapshot()
        }

        override suspend fun chatArchive(url: String): ChatArchive {
            calls += "archive:$url"
            return archive(url)
        }

        override suspend fun chatEvents(since: Long?): ChatEvents {
            calls += "events:${since ?: "none"}"
            return events(since)
        }
    }
}

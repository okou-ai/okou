package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.CanonicalEmptyArray
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ChatSnapshot
import ai.okou.android.api.generated.ChatSnapshotVariant1
import ai.okou.android.api.generated.ChatSnapshotVariant2
import ai.okou.android.api.httpError
import ai.okou.android.chatEventWire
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

    private fun TestScope.sync(reader: Reader) =
        ChatListSync(reader, StandardTestDispatcher(testScheduler))

    @Test
    fun explicitEmptyScopeRequestsEventsWithoutCursor() = runTest {
        val reader = Reader()
        val confirmed = sync(reader).synchronize(null).checkpoint
        assertTrue(replayChats(confirmed).isEmpty())
        assertEquals(ChatCursor(), confirmed.cursor)
        assertEquals(listOf("snapshot", "events:none"), reader.calls)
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

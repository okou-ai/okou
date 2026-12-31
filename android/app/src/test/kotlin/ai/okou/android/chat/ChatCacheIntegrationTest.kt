package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.chatRow
import ai.okou.android.ChatReplayFixture.decodeEvents
import ai.okou.android.ChatReplayFixture.deferredProjectTail
import ai.okou.android.ChatReplayFixture.event
import ai.okou.android.ChatReplayFixture.eventsJson
import ai.okou.android.ChatReplayFixture.time
import ai.okou.android.ChatReplayFixture.uuid
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.auth.prepareStartupChatList
import ai.okou.android.auth.workspaceStorageKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ChatCacheIntegrationTest : ChatCacheStoreFixture() {
    @Test
    fun restoringACacheSnapshotRestoresOnlyItsOwnUnfinishedRemovals() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val position = ConversationAnchor("old", 15f)
        suspend fun ChatCacheStore.Lease.interruptRemoval(id: String) {
            // Fail the position rewrite, leaving a durable removal marker.
            val staging = root.resolve("reading-${identity.workspaceStorageKey()}.json.new")
            assertTrue(staging.mkdir())
            deleteHistory(id)
            assertTrue(staging.delete())
        }
        store.withLease {
            it.saveReadingAnchor(CHAT_PERSONAL, position)
            it.saveReadingAnchor(CHAT_IN_PROJECT, position)
            it.interruptRemoval(CHAT_PERSONAL)
            assertNull(it.loadReadingAnchor(CHAT_PERSONAL))
            assertEquals(position, it.loadReadingAnchor(CHAT_IN_PROJECT))
        }
        val snapshot = ChatCacheSnapshot(root, store)
        store.withLease {
            it.deleteHistory(CHAT_PERSONAL)
            it.interruptRemoval(CHAT_IN_PROJECT)
            assertNull(it.loadReadingAnchor(CHAT_IN_PROJECT))
        }
        snapshot.restore()
        store.withLease {
            assertNull(it.loadReadingAnchor(CHAT_PERSONAL))
            assertEquals(position, it.loadReadingAnchor(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun startupPreparesTheReopenedCheckpointAndReplaysItsTail() = runTest {
        val rows =
            listOf(900, 10, 450, 2, 700, 33).mapIndexed { index, id ->
                chatRow(uuid(id), "ScopeA $index")
            }
        val tail = decodeEvents(renamedChatWire(uuid(901), 18, "Renamed", rows.first().id))
        val checkpoint =
            ChatCheckpoint(
                ChatArchive(rows),
                ChatCursor(CHAT_EVENT, 17),
                tail,
                tail.last().cursor(),
            )
        val root = temporary.newFolder()
        testChatCacheStore(root).useCache { store ->
            store.withLease { assertTrue(it.save(checkpoint, 1234)) }
        }
        val reopened = cache(root)
        reopened.withLease { lease ->
            val restored = checkNotNull(lease.load())
            val prepared =
                checkNotNull(prepareStartupChatList(reopened, identity, Dispatchers.Default))
            assertEquals(identity, prepared.identity)
            assertEquals(restored, prepared.saved)
            assertEquals(replayChatList(checkpoint), prepared.rows)
        }
    }

    @Test
    fun syncAppliesDeferredProjectMembershipAfterReopeningTheTail() = runTest {
        val root = temporary.newFolder()
        testChatCacheStore(root).useCache { store ->
            store.withLease { assertTrue(it.save(deferredProjectTail(), 1234)) }
        }
        testChatCacheStore(root).useCache { store ->
            store.withLease(identity.copy(sessionId = "renewed-session")) { lease ->
                val saved = checkNotNull(lease.load())
                ChatListApiFixture().use { fixture ->
                    val currentHost =
                        event(
                            24,
                            "computer_use_host_updated",
                            extra = ""","cloudBrowserEnabled":true""",
                            at = time(3),
                        )
                    fixture.events = {
                        eventsJson(event(23, "created"), currentHost).toJsonResponse()
                    }
                    val confirmed =
                        ChatListSync(fixture.service.chatList)
                            .synchronize(saved.checkpoint)
                            .checkpoint
                    val row = replayChats(confirmed).single()
                    assertEquals(CHAT_PERSONAL, row.id)
                    assertEquals(CHAT_PROJECT, row.projectId)
                    assertEquals(time(1), row.updatedAt)
                    assertEquals(ChatCursor(uuid(24), 24), confirmed.cursor)
                    lease.save(confirmed, 2345)
                }
            }
        }
        cache(root).withLease {
            val restored = checkNotNull(it.load()).checkpoint
            assertEquals(ChatCursor(uuid(24), 24), restored.cursor)
            assertEquals(time(1), replayChats(restored).single().updatedAt)
        }
    }
}

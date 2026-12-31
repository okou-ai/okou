package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.scopeHash
import ai.okou.android.auth.workspaceStorageKey
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

internal class HistoryReadingPositionTest : ChatStorageFixture() {
    @Test
    fun readingPositionsEvictLeastRecentlyUsedThreadsAndPruneOnlyLegacyFiles() = runTest {
        val key = identity.workspaceStorageKey()
        val file = root.resolve("reading-$key.json")
        val anchor = ConversationAnchor(HISTORY_LAST_EVENT, -27f)
        val initial = (1..200).associate { "thread-$it" to anchor }
        file.writeText(Json.encodeToString(initial))
        val legacy = root.resolve("${scopeHash(listOf(key, CHAT_PERSONAL))}-reading.json")
        legacy.writeText(Json.encodeToString(anchor))
        val unrelated = root.resolve("another-reading.json").apply { writeText("keep") }
        testChatCacheStore(root).useCache { store ->
            store.withLease { lease ->
                assertEquals(anchor, lease.loadReadingAnchor("thread-1"))
                lease.saveReadingAnchor(CHAT_PERSONAL, anchor)
            }
            store.removeLegacyReadingAnchors()
        }
        assertFalse(legacy.exists())
        assertTrue(unrelated.exists())
        val actual = Json.decodeFromString<Map<String, ConversationAnchor>>(file.readText()).size
        assertEquals(200, actual)
        withCache { current ->
            assertEquals(anchor, current.loadReadingAnchor("thread-1"))
            assertNull(current.loadReadingAnchor("thread-2"))
            assertEquals(anchor, current.loadReadingAnchor(CHAT_PERSONAL))
            current.deleteHistory(CHAT_PERSONAL)
        }
        withCache { reopened ->
            assertNull(reopened.loadReadingAnchor(CHAT_PERSONAL))
            assertEquals(anchor, reopened.loadReadingAnchor("thread-1"))
        }
    }

    @Test
    fun corruptReadingPositionsCanBeReplacedAndReopened() = runTest {
        root.resolve("reading-${identity.workspaceStorageKey()}.json").writeText("{")
        val anchor = ConversationAnchor(HISTORY_LAST_EVENT, -27f)
        withCache { lease ->
            assertNull(lease.loadReadingAnchor(CHAT_PERSONAL))
            assertTrue(lease.saveReadingAnchor(CHAT_PERSONAL, anchor))
        }
        withCache { assertEquals(anchor, it.loadReadingAnchor(CHAT_PERSONAL)) }
    }

    @Test
    fun aFailedPositionRewriteCannotRestoreADeletedChatsPositionAfterReopening() = runTest {
        val pos = ConversationAnchor("old", 15f)
        val staging = root.resolve("reading-${identity.workspaceStorageKey()}.json.new")
        withCache { lease ->
            lease.saveHistory(testHistoryCheckpoint(), 1234)
            lease.saveReadingAnchor(CHAT_PERSONAL, pos)
            lease.saveReadingAnchor(CHAT_IN_PROJECT, pos)
            assertTrue(staging.mkdir())
            lease.deleteHistory(CHAT_PERSONAL)
        }
        assertTrue(staging.delete())

        withCache { next ->
            assertNull(next.loadReadingAnchor(CHAT_PERSONAL))
            assertEquals(pos, next.loadReadingAnchor(CHAT_IN_PROJECT))
            next.saveHistory(testHistoryCheckpoint(), 2345)
        }
        withCache { restored ->
            assertNull(restored.loadReadingAnchor(CHAT_PERSONAL))
            assertEquals(pos, restored.loadReadingAnchor(CHAT_IN_PROJECT))
            assertEquals(testHistoryCheckpoint(), restored.loadHistory(CHAT_PERSONAL)?.checkpoint)
        }
    }
}

@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.chatRow
import ai.okou.android.ChatReplayFixture.uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerMentionResourceTest {
    private fun <T> TestScope.whileCollecting(
        events: MutableList<T>,
        source: () -> Flow<T>,
        check: () -> Unit,
    ) {
        val job =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                source().collect { events += it }
            }
        try {
            check()
        } finally {
            job.cancel()
        }
    }

    @Test
    fun largeFixtureAvoidsFullProjectionOnOpenEmissionSelectionAndRevocation() = runTest {
        class CountingList<T>(private val delegate: List<T>) : AbstractList<T>() {
            var reads = 0
                private set

            override val size: Int
                get() = delegate.size

            override fun get(index: Int): T {
                reads++
                return delegate[index]
            }
        }

        val rows = (1..18_000).map { i -> chatRow(uuid(i), "Thread $i", CHAT_DATE) }
        val initialRows = CountingList(rows)
        val listState = MutableStateFlow(ChatListUiState(confirmedThreads = initialRows))
        val directory = listState.composerMentionDirectory()

        assertEquals(0, listState.subscriptionCount.value)
        val observation = directory.observe()
        val initialCandidates = ComposerMentionSource(observation.initial.local).candidates("")
        assertEquals((1..6).map { "Thread $it" }, initialCandidates.map { it.target.title })
        assertEquals(6, initialRows.reads)

        val observed = mutableListOf<ComposerMentionCatalog>()
        whileCollecting(observed, { observation.updates }) {
            // Unchanged StateFlow emission reuses the initial read with zero extra row reads.
            assertTrue(observed.isEmpty())
            assertEquals(6, initialRows.reads)

            // Selecting Thread 1 validates against current state without walking unchanged rows.
            val firstTarget = ComposerMentionTarget.Chat(uuid(1), "Thread 1")
            assertTrue(directory.containsChat(firstTarget))
            assertEquals(7, initialRows.reads)

            // Replacing inputs to hide Thread 1 revokes selection and updates top candidates.
            val revokedRows =
                CountingList(
                    rows.toMutableList().apply { this[0] = this[0].copy(hidden = true) },
                )
            listState.value = listState.value.withUpdates(confirmedThreads = revokedRows)
            assertEquals(1, observed.size)
            val message =
                "Expected index-0 diff without scanning 18,000 rows, got ${revokedRows.reads}"
            assertTrue(message, revokedRows.reads <= 4)
            assertFalse(directory.containsChat(firstTarget))
            val readsAfterRevocationCheck = revokedRows.reads
            val updatedCandidates = ComposerMentionSource(observed.last().local).candidates("")
            assertEquals((2..7).map { "Thread $it" }, updatedCandidates.map { it.target.title })
            assertEquals(7, revokedRows.reads - readsAfterRevocationCheck)
            val readsBeforeValidSelection = revokedRows.reads
            assertTrue(directory.containsChat(ComposerMentionTarget.Chat(uuid(2), "Thread 2")))
            assertEquals(2, revokedRows.reads - readsBeforeValidSelection)
        }
        assertEquals(0, listState.subscriptionCount.value)
    }

    @Test
    fun successiveQueriesKeepOriginalTitlesAndUseOnlyTheCurrentDirectory() = runTest {
        val rows =
            listOf(
                chatRow(uuid(1), "İSTANBUL"),
                chatRow(uuid(2), "Visit Istanbul"),
                chatRow(uuid(3), "Istanbul").copy(hidden = true),
                chatRow(uuid(4), ""),
                chatRow("invalid", "Istanbul"),
                chatRow(uuid(5), "Istanbul"),
            )
        val state = MutableStateFlow(ChatListUiState(confirmedThreads = rows))
        val observation = state.composerMentionDirectory().observe()
        val source = ComposerMentionSource(observation.initial.local)
        val expected = listOf("Istanbul", "Visit Istanbul")
        assertEquals(expected, source.candidates("IST").map { it.target.title })
        assertTrue(source.candidates("istanbulx").isEmpty())
        val shorter = source.candidates("i")
        assertEquals(listOf("İSTANBUL") + expected, shorter.map { it.target.title })
        assertNull(shorter.first().match)
        assertEquals(1..1, shorter.last().match)

        state.value =
            ChatListUiState(confirmedThreads = listOf(rows.last().copy(title = "Oslo"), rows[1]))
        val refreshed = ComposerMentionSource(observation.updates.first().local)
        assertEquals(listOf("Visit Istanbul"), refreshed.candidates("ist").map { it.target.title })
        assertEquals("Oslo", refreshed.candidates("os").single().target.title)
    }

    @Test
    fun workspaceMentionInvalidationsOnlyForwardDeviceAndResyncSignals() = runTest {
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
        val received = mutableListOf<Unit>()
        whileCollecting(received, { changes.composerDeviceInvalidations() }) {
            changes.tryEmit(ChatChanges(billing = true, runModels = true))
            changes.tryEmit(ChatChanges(artifactThreads = setOf(CHAT_IN_PROJECT)))
            assertTrue(received.isEmpty())
            changes.tryEmit(ChatChanges(remoteDevices = true))
            assertEquals(1, received.size)
            changes.tryEmit(ChatChanges(resync = true))
            assertEquals(2, received.size)
        }
    }
}

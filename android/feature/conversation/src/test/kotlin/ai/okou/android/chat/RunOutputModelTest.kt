package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.HistoryExecution as Execution
import ai.okou.android.chat.HistoryTranscript as Transcript
import ai.okou.android.chat.RunOutputSignal as Signal
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RunOutputModelTest {
    private val eventId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"

    private fun delta(index: Long, text: String = "piece", id: String = eventId) =
        Signal.Delta(
            SessionOutputDelta(
                CHAT_PERSONAL,
                HISTORY_RUN,
                id,
                if (id == eventId) "message" else id,
                "2026-11-16T00:00:00Z",
                index,
                text,
            ),
        )

    private class Owner {
        var current =
            ConversationUiState(
                thread =
                    Json.decodeFromString<ChatArchive>(
                            """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"2026-11-16T00:00:00Z","createdAt":"2026-11-16T00:00:00Z","updatedAt":"2026-11-16T00:00:00Z","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
                        )
                        .chatThreads
                        .single(),
                transcript = Transcript(emptyList(), Execution.Running, 0, HISTORY_RUN),
                source = ChatListSource.Network,
            )
        var authorized = true
        var reads = 0
        val clock = TestScope()
        val model = RunOutputModel(clock, { current }, { authorized }, { reads++ })

        init {
            model.visible(true)
        }

        val target
            get() = checkNotNull(model.target.value)

        /** One chunk and the flush that shows it. */
        fun receive(target: RunOutputTarget, signal: Signal) {
            model.receive(target, signal)
            clock.advanceUntilIdle()
        }

        fun persisted(vararg events: HistoryEvent) {
            current = current.copy(transcript = projectEvents(events.toList()))
            model.reconcile()
        }
    }

    @Test
    fun targetVisibilityAuthThreadAndTerminalFencesRejectLateCallbacks() {
        val owner = Owner()
        val old = owner.target
        owner.receive(old, delta(0, "prefix"))
        owner.model.visible(false)
        owner.model.visible(true)
        assertNotEquals(old, owner.target)
        owner.receive(old, delta(1, "old visit"))
        owner.authorized = false
        owner.receive(owner.target, delta(1, "retired auth"))
        owner.authorized = true
        owner.receive(owner.target, Signal.Delta(delta(1).value.copy(threadId = "other")))
        assertEquals("prefix", owner.model.state.value.messages.single().blocks.single().text)
        val terminal = testHistoryEvent("terminal", 1, type = "run.completed", payload = "null")
        owner.persisted(terminal)
        assertNull(owner.model.target.value)
        owner.receive(old, delta(1, "terminal late"))
        assertTrue(owner.model.state.value.messages.isEmpty())
        owner.current = owner.current.copy(generation = 1)
        owner.model.reconcile()
        assertTrue(owner.model.state.value.messages.isEmpty())
    }

    @Test
    fun eventIdIdentifiesBlocksLikeWebAndAllBlocksSurviveUntilPersistenceOrRevocation() {
        val owner = Owner()
        owner.receive(owner.target, delta(0, "first"))
        val changedIdentity = delta(1).value.copy(runEventId = "different")
        owner.receive(owner.target, Signal.Delta(changedIdentity.copy(delta = " next")))
        assertEquals("first next", owner.model.state.value.messages.single().blocks.single().text)
        owner.receive(owner.target, Signal.Delta(delta(0).value.copy(eventId = "other-event")))
        assertEquals(2, owner.model.state.value.messages.size)
        repeat(40) { owner.receive(owner.target, delta(0, "next", "id-$it")) }
        assertEquals(42, owner.model.state.value.messages.size)
        assertEquals(RunOutputPhase.Live, owner.model.state.value.phase)
        val revoked =
            testHistoryEvent(
                "revocation",
                1,
                type = "control.revoke",
                revoke = eventId,
                payload = "null",
            )
        owner.persisted(revoked)
        assertFalse(owner.model.state.value.messages.any { it.id == eventId })
    }
}

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.HistoryExecution as Execution
import ai.okou.android.chat.HistoryTranscript as Transcript
import ai.okou.android.chat.RunOutputSignal as Signal
import ai.okou.android.designsystem.foundations.OkouMotion
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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
    fun contiguousChunksDuplicateAndPersistedPrecedenceUseOneStableMessage() {
        val owner = Owner()
        val target = owner.target
        owner.receive(target, delta(0, "Hello "))
        owner.receive(target, delta(0, "duplicate"))
        owner.receive(target, delta(1, "world"))
        assertEquals("Hello world", owner.model.state.value.messages.single().blocks.single().text)
        // Rendering chooses persistence even before the projection's reconcile callback runs.
        val row = testHistoryEvent(eventId, 1, payload = """{"content":"Saved answer"}""")
        val transcript = projectEvents(row)
        val actual =
            transcript
                .withOutput(owner.model.state.value, CHAT_PERSONAL)
                .single()
                .blocks
                .single()
                .text
        assertEquals("Saved answer", actual)
        owner.current = owner.current.copy(transcript = transcript)
        owner.model.reconcile()
        assertTrue(owner.model.state.value.messages.isEmpty())
        owner.receive(target, delta(2, "late"))
        assertTrue(owner.model.state.value.messages.isEmpty())
    }

    @Test
    fun chunksThatArriveTogetherAreShownTogetherAtMostEveryFlush() {
        val owner = Owner()
        val shown = { owner.model.state.value.messages.map { it.blocks.single().text } }
        val flush = OkouMotion.streamFlushMillis.toLong()
        owner.model.receive(owner.target, delta(0, "a"))
        for (index in 1L..9L) {
            owner.clock.advanceTimeBy(flush / 10)
            owner.model.receive(owner.target, delta(index, "a"))
            assertEquals(emptyList<String>(), shown())
        }
        owner.clock.advanceTimeBy(flush / 10)
        owner.clock.runCurrent()
        assertEquals(listOf("a".repeat(10)), shown())
        // The next chunk opens a new window; closing the owner drops what it still holds.
        owner.model.receive(owner.target, delta(10, "b"))
        assertEquals(listOf("a".repeat(10)), shown())
        owner.model.close()
        owner.clock.advanceUntilIdle()
        assertEquals(emptyList<String>(), shown())
    }

    @Test
    fun arrivalOrderAndTransportRecoveryMatchWebWithoutFreezingTheBlock() {
        val owner = Owner()
        owner.receive(owner.target, delta(2, "no prefix"))
        assertTrue(owner.model.state.value.messages.isEmpty())
        owner.receive(owner.target, delta(0, "A"))
        owner.receive(owner.target, delta(2, "C"))
        owner.receive(owner.target, delta(1, "B"))
        owner.model.transport(RealtimePhase.Unavailable)
        assertEquals(RunOutputPhase.CatchingUp, owner.model.state.value.phase)
        assertTrue(owner.reads > 0)
        owner.model.transport(RealtimePhase.Connected)
        owner.receive(owner.target, delta(3, "D"))
        assertEquals("ACBD", owner.model.state.value.messages.single().blocks.single().text)
        assertEquals(RunOutputPhase.Live, owner.model.state.value.phase)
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
    fun signalsBeforeReconcileFollowTheLatestHistoryAndPreserveStopOrder() {
        val owner = Owner()
        val target = owner.target
        val first = testHistoryEvent("saved", 1)
        owner.current = owner.current.copy(transcript = projectEvents(first))
        owner.model.receive(target, delta(0, "prefix"))
        owner.model.reconcile()

        val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val next = testHistoryEvent("next", 2, run = nextRun)
        owner.current = owner.current.copy(transcript = projectEvents(first, next))
        owner.model.receive(target, delta(1, " late"))
        owner.model.receive(target, Signal.Discontinuity)
        assertEquals(0, owner.reads)
        owner.model.reconcile()

        assertEquals(nextRun, owner.target.runId)
        val output = owner.model.state.value
        assertEquals("prefix", output.messages.single().blocks.single().text)
        assertEquals(listOf(HISTORY_RUN, nextRun), owner.current.controlRunIds(output))
        owner.model.close()
    }

    @Test
    fun cachedRunAcceptsLongUnicodeOutputWhileQueuedInputHasNoRunToSubscribe() {
        val owner = Owner()
        owner.current = owner.current.copy(source = ChatListSource.Cache)
        owner.model.reconcile()
        assertEquals(HISTORY_RUN, owner.target.runId)
        val text = "含中文 🐈".repeat(50_000)
        owner.receive(owner.target, delta(0, text))
        owner.receive(owner.target, delta(1, " complete"))
        val expected = text + " complete"
        assertEquals(expected, owner.model.state.value.messages.single().blocks.single().text)
        val queued = Owner()
        queued.current =
            queued.current.copy(transcript = Transcript(emptyList(), Execution.Queued, 0))
        queued.model.reconcile()
        assertNull(queued.model.target.value)
        queued.model.close()
        owner.model.close()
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

    @Test
    fun outputStaysWithItsRunBeforeLaterInputsAndPersistenceSettlesOnlyTheMatchingBlock() {
        val owner = Owner()
        owner.receive(owner.target, delta(0, "first"))
        val first = HistoryMessage("input", HISTORY_RUN, HistoryRole.User, emptyList())
        val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val next = HistoryMessage("next", nextRun, HistoryRole.User, emptyList())
        val queued = HistoryMessage("queued", null, HistoryRole.User, emptyList())
        val transcript = Transcript(listOf(first, next, queued), Execution.Running, 0, nextRun)
        assertEquals(
            listOf("input", eventId, "next", "queued"),
            transcript.withOutput(owner.model.state.value, CHAT_PERSONAL).map { it.id },
        )
        owner.receive(owner.target, delta(0, "new message", "next-event"))
        owner.current =
            owner.current.copy(
                transcript = owner.current.transcript!!.copy(persistedIds = setOf(eventId)),
            )
        owner.model.reconcile()
        assertEquals("new message", owner.model.state.value.messages.single().blocks.single().text)
    }

    @Test
    fun replacingTheVisibleThreadRetainsItsOutputAndOldRunTargetsStayRetired() {
        val owner = Owner()
        val firstState = owner.current
        val old = owner.target
        owner.receive(old, delta(0, "retained"))
        owner.current =
            owner.current.copy(
                thread = firstState.thread!!.copy(id = CHAT_IN_PROJECT),
                generation = 1,
            )
        owner.model.reconcile()
        assertTrue(owner.model.state.value.messages.isEmpty())
        owner.receive(old, delta(1, "late"))
        owner.current = firstState.copy(generation = 2)
        owner.model.reconcile()
        assertNotEquals(old, owner.target)
        owner.receive(owner.target, delta(1, " after return"))
        val actual = owner.model.state.value.messages.single().blocks.single().text
        assertEquals("retained after return", actual)
        val otherRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val previous = owner.target
        owner.current =
            owner.current.copy(
                transcript =
                    owner.current.transcript!!.copy(
                        activeRunId = otherRun,
                        liveRunIds = listOf(HISTORY_RUN, otherRun),
                    ),
            )
        owner.model.reconcile()
        owner.current =
            owner.current.copy(
                transcript =
                    owner.current.transcript!!.copy(
                        activeRunId = HISTORY_RUN,
                        liveRunIds = listOf(HISTORY_RUN),
                    ),
            )
        owner.model.reconcile()
        assertNotEquals(previous, owner.target)
        owner.receive(previous, delta(2, "obsolete run visit"))
        val expected = "retained after return"
        assertEquals(expected, owner.model.state.value.messages.single().blocks.single().text)
        owner.model.close()
        assertTrue(owner.model.state.value.messages.isEmpty())
    }

    @Test
    fun retainedOutputParticipatesInRunDemandUntilTheCanonicalTerminalArrives() {
        val owner = Owner()
        owner.receive(owner.target, delta(0, "prefix"))
        owner.current =
            owner.current.copy(
                transcript = Transcript(emptyList(), Execution.Idle, 0),
                source = ChatListSource.Cache,
            )
        owner.model.reconcile()
        assertEquals(HISTORY_RUN, owner.target.runId)
        assertEquals(listOf(HISTORY_RUN), owner.current.controlRunIds(owner.model.state.value))
        owner.receive(owner.target, delta(1, " continuation"))
        val actual = owner.model.state.value.messages.single().blocks.single().text
        assertEquals("prefix continuation", actual)
        owner.persisted(testHistoryEvent("terminal", 1, type = "run.completed", payload = "null"))
        assertNull(owner.model.target.value)
        assertTrue(owner.current.controlRunIds(owner.model.state.value).isEmpty())
        assertTrue(owner.model.state.value.messages.isEmpty())
    }

    @Test
    fun fastAndSlowCadenceReplaysKeepEarlierSnapshotsImmutableIncludingLongUnicode() {
        fun replay(chunks: Int, spacingMillis: Long, piece: String): List<RunOutputState> {
            val owner = Owner()
            val target = owner.target
            val snapshots = mutableListOf<RunOutputState>()
            val dispatcher = UnconfinedTestDispatcher(owner.clock.testScheduler)
            val collector =
                owner.clock.backgroundScope.launch(dispatcher) {
                    owner.model.state.collect { state ->
                        if (state.messages.isNotEmpty()) snapshots.add(state)
                    }
                }
            for (index in 0 until chunks) {
                owner.model.receive(target, delta(index.toLong(), piece))
                if (index + 1 < chunks) {
                    owner.clock.advanceTimeBy(spacingMillis)
                    owner.clock.runCurrent()
                }
            }
            owner.clock.advanceUntilIdle()
            owner.model.close()
            collector.cancel()
            return snapshots
        }

        val ascii = "0123456789abcdefghijklmn"
        val fastSnapshots = replay(chunks = 60, spacingMillis = 50L, piece = ascii)
        assertEquals(20, fastSnapshots.size)
        fastSnapshots.forEachIndexed { index, snapshot ->
            assertEquals(
                ascii.repeat((index + 1) * 3),
                snapshot.messages.single().blocks.single().text,
            )
        }

        val slowSnapshots = replay(chunks = 20, spacingMillis = 150L, piece = ascii)
        assertEquals(20, slowSnapshots.size)
        slowSnapshots.forEachIndexed { index, snapshot ->
            assertEquals(ascii.repeat(index + 1), snapshot.messages.single().blocks.single().text)
        }

        val unicode = "含中文 🐈".repeat(10)
        val unicodeSnapshots = replay(chunks = 120, spacingMillis = 50L, piece = unicode)
        assertEquals(40, unicodeSnapshots.size)
        unicodeSnapshots.forEachIndexed { index, snapshot ->
            assertEquals(
                unicode.repeat((index + 1) * 3),
                snapshot.messages.single().blocks.single().text,
            )
        }
    }

    @Test
    fun unchangedBlocksReuseSnapshotsAcrossMultiBlockFlushesEmptyDeltasAndReconcile() {
        val owner = Owner()
        val target = owner.target
        owner.receive(target, delta(0, "First block"))
        val firstPublished = owner.model.state.value.messages.single()

        owner.model.receive(target, delta(0, "Second ", "second-event"))
        owner.model.receive(target, delta(1, "block", "second-event"))
        owner.clock.advanceUntilIdle()

        val multiBlockMessages = owner.model.state.value.messages
        assertEquals(listOf(eventId, "second-event"), multiBlockMessages.map { it.id })
        assertSame(firstPublished, multiBlockMessages[0])
        assertEquals("Second block", multiBlockMessages[1].blocks.single().text)
        val secondPublished = multiBlockMessages[1]

        // Reconciling a persisted sibling emits a new state while reusing surviving snapshots.
        owner.receive(target, delta(0, "Third block", "third-event"))
        assertEquals(3, owner.model.state.value.messages.size)
        val settledThird = owner.current.transcript!!.copy(persistedIds = setOf("third-event"))
        owner.current = owner.current.copy(transcript = settledThird)
        owner.model.reconcile()
        val afterReconcile = owner.model.state.value.messages
        assertEquals(listOf(eventId, "second-event"), afterReconcile.map { it.id })
        assertSame(firstPublished, afterReconcile[0])
        assertSame(secondPublished, afterReconcile[1])

        // An empty delta keeps its cached snapshot when a sibling update emits a new state.
        owner.model.receive(target, delta(2, "", "second-event"))
        owner.model.receive(target, delta(1, " updated"))
        owner.clock.advanceUntilIdle()
        val afterUpdate = owner.model.state.value.messages
        assertEquals("First block updated", afterUpdate[0].blocks.single().text)
        assertEquals("First block", firstPublished.blocks.single().text)
        assertSame(secondPublished, afterUpdate[1])

        owner.model.close()
        assertTrue(owner.model.state.value.messages.isEmpty())
        assertEquals("First block", firstPublished.blocks.single().text)
        assertEquals("First block updated", afterUpdate[0].blocks.single().text)
        assertEquals("Second block", secondPublished.blocks.single().text)
    }
}

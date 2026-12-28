package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import ai.okou.android.chat.ConversationEntrance as Entrance
import ai.okou.android.chat.RealtimePhase as Phase
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChatUpdatesModelTest {
    @Test
    fun disconnectRecoveryAndRetryInvalidateWithoutOwningTheCanonicalReads() = runTest {
        val external = TestRealtimeService()
        var reads = 0
        val owner = ChatUpdatesModel(external, backgroundScope, { true }, { throw it }) { reads++ }
        runStep { owner.foreground(true) }
        val initial = reads
        repeat(100) { external.invalidate() }
        external.snapshot.value = external.snapshot.value.copy(phase = Phase.Unavailable)
        expectCurrent { assertEquals(Phase.Unavailable, owner.phase.value) }
        assertTrue(reads > initial)
        val disconnected = reads
        external.snapshot.value =
            external.snapshot.value.copy(
                phase = Phase.Connected,
                revision = external.snapshot.value.revision + 1,
                changes = ChatChanges(resync = true),
            )
        expectCurrent { assertEquals(Phase.Connected, owner.phase.value) }
        assertEquals(disconnected + 1, reads)
        assertEquals(1, external.opened.get())
        runStep { owner.close() }
        assertEquals(external.opened.get(), external.closed.get())
    }

    @Test
    fun restartWaitsForOwnedCleanupAndRejectsOldCallbacksAndRetiredAuthorization() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        val observers = mutableListOf<suspend (RealtimeSnapshot) -> Unit>()
        var active = true
        var reads = 0
        val service =
            object : RealtimeService {
                override suspend fun observeRealtime(
                    target: StateFlow<RunOutputTarget?>,
                    output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
                    observe: suspend (RealtimeSnapshot) -> Unit,
                ): Nothing {
                    observers += observe
                    try {
                        awaitCancellation()
                    } finally {
                        if (observers.size == 1) withContext(NonCancellable) { cleanup.await() }
                    }
                }
            }
        val owner = ChatUpdatesModel(service, backgroundScope, { active }, { throw it }) { reads++ }
        runStep { owner.foreground(true) }
        owner.foreground(false)
        owner.foreground(true)
        runStep { owner.foreground(true) }
        val old = observers.single()
        old(RealtimeSnapshot(Phase.Unavailable, 99, IOException("late")))
        assertEquals(Phase.Connecting, owner.phase.value)
        runStep { cleanup.complete(Unit) }
        assertEquals(2, observers.size)
        val reconnected = RealtimeSnapshot(Phase.Connected, 1, changes = ChatChanges(list = true))
        val afterRestart = reads
        old(reconnected)
        runStep { observers.last()(reconnected) }
        assertEquals(afterRestart + 1, reads)
        assertEquals(Phase.Connected, owner.phase.value)
        val before = reads
        active = false
        observers.last()(RealtimeSnapshot(Phase.Unavailable, 2, ApiFailure.Unauthenticated()))
        expectCurrent { assertEquals(before, reads) }
        owner.close()
        assertEquals(Phase.Stopped, owner.phase.value)
    }

    @Test
    fun tokenFailureDoesNotPreventCanonicalForegroundReadAndKeepsAuthFailureOwned() = runTest {
        val errors = mutableListOf<Exception>()
        var reads = 0
        val owner =
            ChatUpdatesModel(
                object : RealtimeService {
                    override suspend fun observeRealtime(
                        target: StateFlow<RunOutputTarget?>,
                        output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
                        observe: suspend (RealtimeSnapshot) -> Unit,
                    ): Nothing = throw ApiFailure.Unauthenticated()
                },
                backgroundScope,
                { true },
                errors::add,
            ) {
                reads++
            }
        runStep { owner.foreground(true) }
        assertEquals(1, reads)
        assertEquals(Phase.Unavailable, owner.phase.value)
        assertTrue(errors.single() is ApiFailure.Unauthenticated)
        owner.close()
    }

    @Test
    fun endedTemporaryObservationReopensAfterBackoffAndStopsWithItsWorkspace() = runTest {
        val nextFailure = CompletableDeferred<Unit>()
        val errors = mutableListOf<Exception>()
        var opened = 0
        var closed = 0
        var reads = 0
        val service =
            object : RealtimeService {
                override suspend fun observeRealtime(
                    target: StateFlow<RunOutputTarget?>,
                    output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
                    observe: suspend (RealtimeSnapshot) -> Unit,
                ): Nothing {
                    try {
                        opened++
                        if (opened == 1) throw ApiFailure.Http(503, null, null, 5)
                        observe(
                            RealtimeSnapshot(Phase.Connected, changes = ChatChanges(resync = true)),
                        )
                        nextFailure.await()
                        throw ApiFailure.Network(IOException("connection ended"))
                    } finally {
                        closed++
                    }
                }
            }
        val owner =
            ChatUpdatesModel(
                service,
                backgroundScope,
                { true },
                errors::add,
                clock = testScheduler.timeSource,
            ) {
                reads++
            }
        runStep { owner.foreground(true) }
        assertEquals(1, closed)
        assertEquals(Phase.Unavailable, owner.phase.value)
        expectAfter(4_999) { assertEachCount(1, opened, reads) }
        expectAfter(1) { assertEachCount(2, opened, reads) }
        assertEquals(Phase.Connected, owner.phase.value)

        runStep { nextFailure.complete(Unit) }
        assertEquals(2, errors.size)
        owner.foreground(false)
        expectAfter(48_000) { assertEachCount(2, opened, closed) }
        assertEquals(Phase.Stopped, owner.phase.value)
        owner.close()
    }

    private class FailingRealtime(
        private val scope: TestScope,
        private val retryAfter: Long? = 9,
        private val cleanup: suspend () -> Unit = {},
    ) : RealtimeService {
        val starts = mutableListOf<Long>()
        val resyncs = mutableListOf<Long>()
        val failures = mutableListOf<Exception>()
        val owner =
            ChatUpdatesModel(
                this,
                scope.backgroundScope,
                { true },
                failures::add,
                clock = scope.testScheduler.timeSource,
            ) {
                if (it.resync) resyncs += scope.testScheduler.currentTime
            }

        override suspend fun observeRealtime(
            target: StateFlow<RunOutputTarget?>,
            output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
            observe: suspend (RealtimeSnapshot) -> Unit,
        ): Nothing {
            starts += scope.testScheduler.currentTime
            try {
                throw httpError(503, retryAfter = retryAfter)
            } finally {
                cleanup()
            }
        }
    }

    @Test
    fun briefBackgroundResyncsImmediatelyAndKeepsTheForegroundRetrySchedule() = runTest {
        val continuous = FailingRealtime(this)
        val resumed = FailingRealtime(this)
        runStep {
            continuous.owner.foreground(true)
            resumed.owner.foreground(true)
        }
        advanceAndRun(1_000)
        runStep { resumed.owner.foreground(false) }
        advanceAndRun(1_000)
        runStep { resumed.owner.foreground(true) }
        assertEquals(listOf(0L, 2_000L), resumed.resyncs)
        advanceAndRun(16_000)
        assertEquals(listOf(0L, 9_000L, 18_000L), continuous.starts)
        assertEquals(continuous.starts, resumed.starts)
        continuous.owner.close()
        resumed.owner.close()
    }

    @Test
    fun returningDuringCleanupKeepsTheDeadlineButDoesNotPublishTheOldFailure() = runTest {
        val cleanup = CompletableDeferred<Unit>()
        val realtime = FailingRealtime(this) { withContext(NonCancellable) { cleanup.await() } }
        runStep { realtime.owner.foreground(true) }
        realtime.owner.foreground(false)
        runStep { realtime.owner.foreground(true) }
        runStep { cleanup.complete(Unit) }
        expectAfter(8_999) { assertEquals(listOf(0L), realtime.starts) }
        assertEquals(Phase.Connecting, realtime.owner.phase.value)
        assertTrue(realtime.failures.isEmpty())
        expectAfter(1) { assertEquals(listOf(0L, 9_000L), realtime.starts) }
        realtime.owner.close()
    }

    @Test
    fun expiredServerDelayOnlyReopensWhenTheWorkspaceReturns() = runTest {
        val realtime = FailingRealtime(this)
        runStep { realtime.owner.foreground(true) }
        advanceAndRun(1_000)
        runStep { realtime.owner.foreground(false) }
        expectAfter(10_000) { assertEquals(listOf(0L), realtime.starts) }
        runStep { realtime.owner.foreground(true) }
        assertEquals(listOf(0L, 11_000L), realtime.resyncs)
        expectAfter(9_000) { assertEquals(listOf(0L, 11_000L, 20_000L), realtime.starts) }
        realtime.owner.close()
    }

    @Test
    fun retiringAWaitingWorkspaceLeavesItsReplacementFreeToSubscribe() = runTest {
        val previous = FailingRealtime(this)
        runStep { previous.owner.foreground(true) }
        advanceAndRun(1_000)
        previous.owner.close()
        val replacement = FailingRealtime(this)
        runStep { replacement.owner.foreground(true) }
        advanceAndRun(9_000)
        assertEquals(listOf(0L), previous.starts)
        assertEquals(listOf(1_000L, 10_000L), replacement.starts)
        replacement.owner.close()
    }

    @Test
    fun foregroundReturnResetsOrdinaryBackoffWithoutAServerDelay() = runTest {
        val realtime = FailingRealtime(this, retryAfter = null)
        runStep { realtime.owner.foreground(true) }
        advanceAndRun(7_000)
        runStep { realtime.owner.foreground(false) }
        advanceAndRun(1_000)
        runStep { realtime.owner.foreground(true) }
        expectAfter(3_000) {
            assertEquals(listOf(0L, 3_000L, 6_000L, 8_000L, 11_000L), realtime.starts)
        }
        realtime.owner.close()
    }

    @Test
    fun liveSequenceBoundaryKeepsHistoricalRowsDirect() {
        val previous = motionFrame()
        val older = motionReply("older", sequence = 2)
        val newest = motionReply("newest", sequence = 3)
        val read = motionFrame(listOf(newest, older), liveAfter = 2)

        assertNull(read.copy(liveHistoryAfter = null).arrivalsAfter(previous, emptySet()))
        val arrivals = checkNotNull(read.arrivalsAfter(previous, emptySet()))
        assertEquals(setOf(newest.key), arrivals.rows.keys)
        assertEquals(Entrance.Row, arrivals.rows[newest.key]?.entrance)
    }

    @Test
    fun firstReplyKeepsTheActivityHeaderAndTheNextStepFadesOnlyItsBody() {
        val activity = ConversationActivityRow(0, showHeader = true, runId = "run")
        val first = motionReply("first", sequence = 1)
        val working = motionFrame(listOf(activity))
        val replying = motionFrame(listOf(activity.copy(showHeader = false), first), liveAfter = 0)
        assertEquals(
            Entrance.ReplyBelowHeader,
            replying.arrivalsAfter(working, emptySet())?.rows?.get(first.key)?.entrance,
        )

        val second =
            conversationTurns(
                    listOf(first.message, motionReply("second", sequence = 2).message),
                    emptySet(),
                )
                .messages
                .single()
        val next = motionFrame(listOf(activity.copy(showHeader = false), second), liveAfter = 1)
        val arrival = checkNotNull(next.arrivalsAfter(replying, emptySet()))
        assertEquals(first.key, second.key)
        assertEquals(Entrance.LatestBody, arrival.rows[first.key]?.entrance)
        assertFalse(arrival.movesRows)
    }

    @Test
    fun onlyTheFirstStreamingChunkEntersEvenIfReconciliationRendersInTwoFrames() {
        val presented = PresentedConversation()
        val first = motionReply("stream", streaming = true)
        val starts =
            motionFrame(
                listOf(first),
                output = RunOutputState(CHAT_PERSONAL, listOf(first.message), RunOutputPhase.Live),
            )
        presented.record(motionFrame())
        assertEquals(Entrance.Row, presented.arrivals(starts)?.rows?.get(first.key)?.entrance)
        presented.record(starts)

        val longer = ConversationMessage(first.message.copy(blocks = textBlocks("More content")))
        val growing =
            starts.copy(
                timeline = listOf(longer),
                output = starts.output.copy(messages = listOf(longer.message)),
            )
        assertNull(presented.arrivals(growing))
        presented.record(growing)

        presented.record(motionFrame())
        val confirmed = ConversationMessage(first.message.copy(streaming = false, sourceSeqId = 2))
        assertNull(presented.arrivals(motionFrame(listOf(confirmed), liveAfter = 1)))
    }

    @Test
    fun acceptingAnOptimisticSendKeepsItsDisplayedEntranceIdentity() {
        val presented = PresentedConversation()
        presented.record(motionFrame())
        val input = HistoryMessage("preview", "run", HistoryRole.User, textBlocks("Hello"))
        val preview =
            ConversationMessage(
                listOf(input),
                preview = ConversationLocalMessage(input.id, "Hello"),
            )
        val sent = motionFrame(listOf(preview), preview = input.id)
        assertEquals(Entrance.Row, presented.arrivals(sent)?.rows?.get(preview.key)?.entrance)
        presented.record(sent)
        presented.record(motionFrame())

        val acceptedMessage = input.copy(id = "accepted", sourceSeqId = 2, inputOriginId = input.id)
        val accepted = ConversationMessage(acceptedMessage)
        assertEquals(preview.key, accepted.key)
        assertNull(presented.arrivals(motionFrame(listOf(accepted), liveAfter = 1)))
    }

    @Test
    fun completionAnimatesOnItsOwnArrival() {
        val reply = motionReply("reply", sequence = 1)
        val first = motionFrame(listOf(reply))
        val completion =
            ConversationCompletion(reply.key, 123, followupKey = "input", terminalSequence = 2)
        val completed = motionFrame(listOf(completion, reply), liveAfter = 1)
        val finish = checkNotNull(completed.arrivalsAfter(first, emptySet()))
        assertEquals(setOf(completion.key), finish.rows.keys)
        assertNull(completed.arrivalsAfter(completed, emptySet()))
    }

    private fun motionFrame(
        rows: List<ConversationTimelineRow> = emptyList(),
        liveAfter: Long? = null,
        output: RunOutputState = RunOutputState(),
        preview: String? = null,
    ): ConversationMotionFrame {
        val confirmed =
            rows
                .filterIsInstance<ConversationMessage>()
                .map { it.message }
                .filter { it.sourceSeqId != null }
        val persistedIds = confirmed.mapTo(hashSetOf()) { it.id }
        val historyTranscript =
            HistoryTranscript(confirmed, HistoryExecution.Idle, 0, persistedIds = persistedIds)
        return ConversationMotionFrame(rows, historyTranscript, liveAfter, output, preview)
    }

    private fun motionReply(id: String, sequence: Long? = null, streaming: Boolean = false) =
        ConversationMessage(
            HistoryMessage(
                id,
                "run",
                HistoryRole.Assistant,
                textBlocks(id),
                sourceSeqId = sequence,
                streaming = streaming,
            ),
        )
}

package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.TestRealtimeService
import ai.okou.android.api.ApiFailure
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChatUpdatesModelTest {
    @Test
    fun disconnectRecoveryAndRetryInvalidateWithoutOwningTheCanonicalReads() = runTest {
        val external = TestRealtimeService()
        var reads = 0
        val owner = ChatUpdatesModel(external, backgroundScope, { true }, { throw it }) { reads++ }
        owner.foreground(true)
        runCurrent()
        val initial = reads
        repeat(100) { external.invalidate() }
        external.snapshot.value = external.snapshot.value.copy(phase = RealtimePhase.Unavailable)
        runCurrent()
        assertEquals(RealtimePhase.Unavailable, owner.phase.value)
        assertTrue(reads > initial)
        val disconnected = reads
        external.snapshot.value =
            external.snapshot.value.copy(
                phase = RealtimePhase.Connected,
                revision = external.snapshot.value.revision + 1,
                changes = ChatChanges(resync = true),
            )
        runCurrent()
        assertEquals(RealtimePhase.Connected, owner.phase.value)
        assertEquals(disconnected + 1, reads)
        assertEquals(1, external.opened.get())
        owner.close()
        runCurrent()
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
        owner.foreground(true)
        runCurrent()
        owner.foreground(false)
        owner.foreground(true)
        owner.foreground(true)
        runCurrent()
        assertEquals(1, observers.size)
        val old = observers.single()
        old(RealtimeSnapshot(RealtimePhase.Unavailable, 99, IOException("late")))
        assertEquals(RealtimePhase.Connecting, owner.phase.value)
        cleanup.complete(Unit)
        runCurrent()
        assertEquals(2, observers.size)
        val reconnected =
            RealtimeSnapshot(RealtimePhase.Connected, 1, changes = ChatChanges(list = true))
        val afterRestart = reads
        old(reconnected)
        observers.last()(reconnected)
        runCurrent()
        assertEquals(afterRestart + 1, reads)
        assertEquals(RealtimePhase.Connected, owner.phase.value)
        val before = reads
        active = false
        observers.last()(
            RealtimeSnapshot(RealtimePhase.Unavailable, 2, ApiFailure.Unauthenticated()),
        )
        runCurrent()
        assertEquals(before, reads)
        owner.close()
        assertEquals(RealtimePhase.Stopped, owner.phase.value)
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
        owner.foreground(true)
        runCurrent()
        assertEquals(1, reads)
        assertEquals(RealtimePhase.Unavailable, owner.phase.value)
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
                            RealtimeSnapshot(
                                RealtimePhase.Connected,
                                changes = ChatChanges(resync = true),
                            ),
                        )
                        nextFailure.await()
                        throw ApiFailure.Network(IOException("connection ended"))
                    } finally {
                        closed++
                    }
                }
            }
        val owner = ChatUpdatesModel(service, backgroundScope, { true }, errors::add) { reads++ }
        owner.foreground(true)
        runCurrent()
        assertEquals(1, closed)
        assertEquals(RealtimePhase.Unavailable, owner.phase.value)
        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(1, opened)
        assertEquals(1, reads)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, opened)
        assertEquals(2, reads)
        assertEquals(RealtimePhase.Connected, owner.phase.value)

        nextFailure.complete(Unit)
        runCurrent()
        assertEquals(2, errors.size)
        owner.foreground(false)
        advanceTimeBy(48_000)
        runCurrent()
        assertEquals(2, opened)
        assertEquals(2, closed)
        assertEquals(RealtimePhase.Stopped, owner.phase.value)
        owner.close()
    }

    @Test
    fun onlyCanonicalChatTopicsInvalidateConfirmedReads() {
        assertEquals(ChatChanges(list = true), chatChanges("threadListChanged"))
        assertEquals(ChatChanges(indicators = true), chatChanges("chatIndicatorsChanged"))
        assertEquals(ChatChanges(readCursor = true), chatChanges("chatThreadReadCursorUpdated"))
        val thread = "11111111-1111-4111-8111-111111111111"
        assertEquals(
            ChatChanges(messageThreads = setOf(thread)),
            chatChanges("chatThreadMessageCreated:$thread"),
        )
        assertEquals(
            ChatChanges(detailThreads = setOf(thread)),
            chatChanges("chatThreadDetailChanged:$thread"),
        )
        assertNull(chatChanges("chatThreadMessageCreated:not-a-thread"))
        assertNull(chatChanges("connector:changed"))
        assertNull(chatChanges(null))
    }

    @Test
    fun refreshesOneVisibleRunAndCancelsItsRequestOnReplacement() {
        val requests = mutableListOf<Pair<String, String>>()
        val firstRunRefresh = CompletableDeferred<String>()
        var firstRunCancelled = false
        readSessionTest(
            onSummarizeRunActivity = { threadId, runId ->
                requests += threadId to runId
                if (runId == "run-a" && requests.size == 2) {
                    try {
                        firstRunRefresh.await()
                    } finally {
                        firstRunCancelled = true
                    }
                } else {
                    "Activity from $runId"
                }
            },
        ) { visit ->
            visit.showRunActivity("run-a")
            runCurrent()
            assertEquals(RunActivityText("run-a", "Activity from run-a"), visit.activityText.value)
            visit.showRunActivity("run-a")
            advanceTimeBy(14_999)
            assertEquals(listOf(CHAT_PERSONAL to "run-a"), requests)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, requests.size)

            visit.showRunActivity("run-b")
            runCurrent()
            assertTrue(firstRunCancelled)
            firstRunRefresh.complete("Old run")
            assertEquals(RunActivityText("run-b", "Activity from run-b"), visit.activityText.value)

            visit.showRunActivity(null)
            advanceTimeBy(30_000)
            assertNull(visit.activityText.value)
            assertEquals(listOf("run-a", "run-a", "run-b"), requests.map { it.second })
        }
    }

    @Test
    fun requestsTheFollowupOnceForEachNewCompletedInputKey() {
        val requests = mutableListOf<String>()
        val firstKey = CompletableDeferred<ConversationFollowup?>()
        readSessionTest(
            onSuggestFollowup = { _, userEventId ->
                requests += userEventId
                if (userEventId == "input-a") firstKey.await()
                else ConversationFollowup("Next after $userEventId", ConversationFollowupKind.Talk)
            },
        ) { visit ->
            visit.showFollowup("input-a")
            runCurrent()
            visit.showFollowup("input-b")
            runCurrent()
            firstKey.complete(ConversationFollowup("Older key", ConversationFollowupKind.Talk))
            runCurrent()
            val current =
                ConversationFollowupResult(
                    "input-b",
                    ConversationFollowup("Next after input-b", ConversationFollowupKind.Talk),
                )
            assertEquals(current, visit.followup.value)

            // A new message clears the key without discarding the resolved suggestion.
            visit.showFollowup(null)
            visit.showFollowup("input-b")
            runCurrent()
            assertEquals(current, visit.followup.value)
            assertEquals(listOf("input-a", "input-b"), requests)
        }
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
        assertEquals(ConversationEntrance.Row, arrivals.rows[newest.key]?.entrance)
    }

    @Test
    fun firstReplyKeepsTheActivityHeaderAndTheNextStepFadesOnlyItsBody() {
        val activity =
            ConversationActivityRow(0, showHeader = true, runId = "run", modelNotice = null)
        val first = motionReply("first", sequence = 1)
        val working = motionFrame(listOf(activity))
        val replying = motionFrame(listOf(activity.copy(showHeader = false), first), liveAfter = 0)
        assertEquals(
            ConversationEntrance.ReplyBelowHeader,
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
        assertEquals(ConversationEntrance.LatestBody, arrival.rows[first.key]?.entrance)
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
        assertEquals(
            ConversationEntrance.Row,
            presented.arrivals(starts)?.rows?.get(first.key)?.entrance,
        )
        presented.record(starts)

        val longer = ConversationMessage(first.message.copy(blocks = motionText("More content")))
        val growing =
            starts.copy(
                timeline = listOf(longer),
                output = starts.output.copy(messages = listOf(longer.message)),
            )
        assertNull(presented.arrivals(growing))
        presented.record(growing)

        val noStream = motionFrame()
        presented.record(noStream)
        val confirmed = ConversationMessage(first.message.copy(streaming = false, sourceSeqId = 2))
        assertNull(presented.arrivals(motionFrame(listOf(confirmed), liveAfter = 1)))
    }

    @Test
    fun acceptingAnOptimisticSendKeepsItsDisplayedEntranceIdentity() {
        val presented = PresentedConversation()
        presented.record(motionFrame())
        val input = HistoryMessage("preview", "run", HistoryRole.User, motionText("Hello"))
        val preview =
            ConversationMessage(
                listOf(input),
                preview = ComposerMessagePreview(input.id, CHAT_PERSONAL, "Hello"),
            )
        val sent = motionFrame(listOf(preview), preview = input.id)
        assertEquals(
            ConversationEntrance.Row,
            presented.arrivals(sent)?.rows?.get(preview.key)?.entrance,
        )
        presented.record(sent)
        presented.record(motionFrame())

        val accepted =
            ConversationMessage(
                input.copy(id = "accepted", sourceSeqId = 2, inputOriginId = input.id),
            )
        assertEquals(preview.key, accepted.key)
        assertNull(presented.arrivals(motionFrame(listOf(accepted), liveAfter = 1)))
    }

    @Test
    fun completionAndLateFollowupAnimateOnTheirOwnArrivals() {
        val reply = motionReply("reply", sequence = 1)
        val first = motionFrame(listOf(reply))
        val completion =
            ConversationCompletion(reply.key, 123, followupKey = "input", terminalSequence = 2)
        val completed =
            motionFrame(listOf(completion, reply), liveAfter = 1).copy(followupKey = "input")
        val finish = checkNotNull(completed.arrivalsAfter(first, emptySet()))
        assertEquals(setOf(completion.key), finish.rows.keys)
        assertNull(finish.followupKey)

        val offered = completed.copy(hasFollowup = true)
        assertEquals("input", offered.arrivalsAfter(completed, emptySet())?.followupKey)
        assertNull(offered.arrivalsAfter(offered, emptySet()))
        assertNull(offered.arrivalsAfter(first, emptySet())?.followupKey)
    }

    private fun readSessionTest(
        onSummarizeRunActivity: suspend (String, String) -> String = { _, _ ->
            error("Unexpected activity summary")
        },
        onSuggestFollowup: suspend (String, String) -> ConversationFollowup? = { _, _ ->
            error("Unexpected followup")
        },
        block: suspend TestScope.(ConversationReadSession) -> Unit,
    ) = runTest {
        val service =
            object : ConversationHistoryService {
                override suspend fun historySnapshot(threadId: String) = error("Unexpected read")

                override suspend fun historyArchive(url: String) = error("Unexpected read")

                override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                    error("Unexpected read")

                override suspend fun threadDetail(threadId: String) = error("Unexpected read")

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    error("Unexpected write")

                override suspend fun summarizeRunActivity(threadId: String, runId: String) =
                    onSummarizeRunActivity(threadId, runId)

                override suspend fun suggestFollowup(threadId: String, userEventId: String) =
                    onSuggestFollowup(threadId, userEventId)
            }
        val visit =
            ConversationReadSession(
                CHAT_PERSONAL,
                service,
                backgroundScope,
                { true },
                { null },
                { throw it },
                {},
                { null },
                markRead = { id, _ ->
                    service.markRead(id)
                    true
                },
            )
        try {
            block(visit)
        } finally {
            visit.close()
        }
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
        return ConversationMotionFrame(
            rows,
            HistoryTranscript(
                confirmed,
                HistoryExecution.Idle,
                0,
                persistedIds = confirmed.mapTo(hashSetOf()) { it.id },
            ),
            liveAfter,
            output,
            preview,
            followupKey = null,
            hasFollowup = false,
        )
    }

    private fun motionReply(id: String, sequence: Long? = null, streaming: Boolean = false) =
        ConversationMessage(
            HistoryMessage(
                id,
                "run",
                HistoryRole.Assistant,
                motionText(id),
                sourceSeqId = sequence,
                streaming = streaming,
            ),
        )

    private fun motionText(content: String) = listOf(HistoryBlock(HistoryBlockKind.Text, content))
}

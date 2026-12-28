@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SendRequestVariant2
import ai.okou.android.api.generated.SendRequestVariant3
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.RunControlPhase as Phase
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

private const val SecondRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
private const val Automation = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
private const val Manual = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"

private fun input(
    id: String,
    seq: Long,
    run: String? = HISTORY_RUN,
    type: String = "input.prompt",
    revoke: String? = null,
) =
    testHistoryEvent(
        id,
        seq,
        run = run,
        type = type,
        revoke = revoke,
        payload = promptPartsPayload("""{"type":"text","text":"Keep all input"}"""),
    )

private val active = input(CHAT_EVENT, 1)
private val twoRuns = listOf(active, input(HISTORY_LAST_EVENT, 2, SecondRun))
private val runWithQueue = listOf(active, input(Automation, 2, null, "input.automation"))

private class ControlService(
    var rows: List<HistoryEvent>,
    val history: TestHistoryService = TestHistoryService(),
) : RunControlService, ConversationHistoryService by history {
    val sent = mutableListOf<SendRequest>()
    var beforeSend: suspend () -> Unit = {}
    var failRows = false

    init {
        history.rowsRead = { id, cursor ->
            if (failRows) throw httpError(503)
            val tail = rows.filter { it.threadId == id && it.seqId > cursor.seqId }
            if (tail.isEmpty()) emptyHistoryPage(cursor) else historyPage(*tail.toTypedArray())
        }
    }

    override suspend fun sendControl(request: SendRequest): AcceptedInput {
        sent += request
        beforeSend()
        return AcceptedInput(CHAT_PERSONAL)
    }

    // Capture only this request's reply. Concurrent timeline and peer reads remain live.
    suspend fun withHeldRead(fail: Boolean = false, block: suspend (SuspendGate) -> Unit) {
        val gate = SuspendGate()
        val read = history.rowsRead
        history.rowsRead = { id, cursor ->
            history.rowsRead = read
            val page = read(id, cursor)
            gate.hold()
            if (fail) throw httpError(503)
            page
        }
        completeOnExit(gate.release) { block(gate) }
    }
}

private class Window(
    val service: ControlService,
    val registry: RunControlOwners,
    val cache: ConversationHistoryCache,
    val history: ConversationHistoryModel,
    val controls: RunControlsModel,
    val store: ViewModelStore,
) {
    val state
        get() = controls.uiState.value

    val sent
        get() = service.sent
}

private suspend fun TestScope.withWindow(
    service: ControlService,
    registry: RunControlOwners,
    cache: ConversationHistoryCache,
    block: suspend TestScope.(Window) -> Unit,
) {
    withHistoryModel(service, cache) { history ->
        val store = ViewModelStore()
        val controls =
            RunControlsModel(
                service,
                registry,
                WorkspaceIdentity("https://api.example", "user", "session", "workspace"),
                history,
                { true },
                { throw AssertionError(it) },
                StandardTestDispatcher(testScheduler),
            )
        store.put("controls", controls)
        val job = controls.viewModelScope.coroutineContext.job
        try {
            history.openReady()
            runCurrent()
            assertEquals(ChatReadPhase.Ready, history.state.detailPhase)
            block(Window(service, registry, cache, history, controls, store))
        } finally {
            store.clear()
            job.join()
        }
    }
}

private suspend fun TestScope.withPeer(window: Window, block: suspend TestScope.(Window) -> Unit) =
    withWindow(window.service, window.registry, window.cache, block)

private suspend fun TestScope.withControls(
    initial: List<HistoryEvent> = listOf(active),
    block: suspend TestScope.(Window) -> Unit,
) =
    withTestMain(StandardTestDispatcher(testScheduler)) {
        withWindow(ControlService(initial), RunControlOwners(), FakeConversationHistoryCache()) {
            window ->
            window.controls.showActionFeedbackFor(CHAT_PERSONAL)
            block(window)
        }
    }

private fun controlsTest(
    initial: List<HistoryEvent> = listOf(active),
    block: suspend TestScope.(Window) -> Unit,
) = runTest { withControls(initial, block) }

private fun RunControlsModel.stopRuns(vararg runs: String = arrayOf(HISTORY_RUN)) =
    stop(CHAT_PERSONAL, runs.toList())

private fun TestScope.refreshHistory(history: ConversationHistoryModel) {
    val before = checkNotNull(history.state.confirmation).revision
    runStep { history.invalidate(CHAT_PERSONAL) }
    assertEquals(HistoryPhase.Ready, history.state.phase)
    assertTrue(checkNotNull(history.state.confirmation).revision > before)
}

private suspend fun Window.acceptStop(): RunControlIntent {
    val revision = checkNotNull(history.state.confirmation).revision
    controls.stopRuns()
    val stop =
        controls.uiState
            .first { it.phases.values.singleOrNull() == Phase.Accepted }
            .pending
            .single()
    history.uiState.first { (it.confirmation?.revision ?: 0) > revision }
    return stop
}

private suspend fun Window.retryableStop(): RunControlIntent {
    val stop = acceptStop()
    val revision = checkNotNull(history.state.confirmation).revision
    controls.check(CHAT_PERSONAL)
    val failed = controls.uiState.first { it.phases[stop.id] == Phase.Retryable }
    assertTrue(controls.consumeActionFailure(failed.actionFailures.single()))
    history.uiState.first { (it.confirmation?.revision ?: 0) > revision }
    return stop
}

private suspend fun Window.acceptSkip(): RunControlIntent {
    val revision = checkNotNull(history.state.confirmation).revision
    controls.skip(CHAT_PERSONAL, Automation)
    val skip =
        controls.uiState
            .first { state ->
                state.pending.any {
                    it.targetId == Automation && state.phases[it.id] == Phase.Accepted
                }
            }
            .pending
            .single { it.targetId == Automation }
    history.uiState.first { (it.confirmation?.revision ?: 0) > revision }
    return skip
}

private fun revoke(skip: RunControlIntent) =
    testHistoryEvent(
        skip.id,
        3,
        type = "control.revoke",
        payload = "null",
        run = null,
        revoke = Automation,
    )

private val completion = testHistoryEvent("end", 3, type = "run.completed", payload = "null")

internal class RunControlStateTest {
    @Test
    fun anotherActorsInterruptSettlesTheTargetWithoutReplayingOurUnknownRequest() =
        controlsTest { f ->
            val stop = f.acceptStop()
            assertEquals(listOf(stop), f.state.pending)
            assertEquals(Phase.Accepted, f.state.phases[stop.id])
            assertEquals(HistoryExecution.Running, f.history.state.transcript?.execution)
            f.service.rows +=
                testHistoryEvent("other-actor", 2, type = "control.interrupt", payload = "null")
            runStep { f.controls.check(CHAT_PERSONAL) }
            assertTrue(f.state.pending.isEmpty())
            assertTrue(f.state.actionFailures.isEmpty())
            assertEquals(listOf(SendRequestVariant3(CHAT_PERSONAL, HISTORY_RUN, stop.id)), f.sent)
        }

    @Test
    fun supersedingRunCannotInheritAFreshOrRetriedOldStop() = runTest {
        val replacement =
            listOf(
                active,
                testHistoryEvent("end", 2, type = "run.completed", payload = "null"),
                input("next", 3, SecondRun),
            )
        withControls { f ->
            f.service.rows = replacement
            refreshHistory(f.history)
            assertEquals(SecondRun, f.history.state.transcript?.activeRunId)
            runStep { f.controls.stopRuns() }
            assertTrue(f.sent.isEmpty())
            f.history.open(testConfirmedChat(CHAT_IN_PROJECT))
            runStep { f.controls.stopRuns(SecondRun) }
            assertTrue(f.sent.isEmpty())
        }
        withControls { f ->
            val stop = f.retryableStop()
            f.service.rows = replacement
            runStep { f.controls.retry(stop.id) }
            assertTrue(f.state.pending.isEmpty())
            assertEquals(listOf(SendRequestVariant3(CHAT_PERSONAL, HISTORY_RUN, stop.id)), f.sent)
        }
    }

    @Test
    fun queueVisibilitySurvivesDetailRefreshWithoutRescanningMessages() {
        val projected =
            projectEvents(
                active,
                input(Manual, 2, null),
                input(Automation, 3, null, "input.automation"),
            )
        var reads = 0
        val messages =
            object : AbstractList<HistoryMessage>() {
                override val size = projected.messages.size

                override fun get(index: Int): HistoryMessage {
                    reads++
                    return projected.messages[index]
                }
            }
        val history = ConversationUiState(testConfirmedChat(), projected.copy(messages = messages))
        val controls = RunControlsState()
        assertEquals(setOf(Automation), controls.visibleQueueIds(history, CHAT_PERSONAL))
        reads = 0
        val refreshing = history.copy(detailPhase = ChatReadPhase.Loading)
        assertEquals(setOf(Automation), controls.visibleQueueIds(refreshing, CHAT_PERSONAL))
        assertTrue(controls.visibleQueueIds(refreshing, CHAT_IN_PROJECT).isEmpty())
        assertEquals(0, reads)
    }

    @Test
    fun skipTargetsOnlyUnassignedAutomationAndSettlesWhenItIsClaimed() {
        val queued =
            testHistoryEvent(Automation, 3, type = "input.automation", payload = "null", run = null)
        controlsTest(listOf(active, input(Manual, 2, null), queued)) { f ->
            assertEquals(setOf(Manual, Automation), f.history.state.transcript?.pendingInputIds)
            f.controls.skip(CHAT_PERSONAL, active.id)
            runStep { f.controls.skip(CHAT_PERSONAL, Manual) }
            assertTrue(f.state.pending.isEmpty())
            assertTrue(f.sent.isEmpty())

            val skip = f.acceptSkip()
            assertEquals(listOf(skip), f.state.pending)
            assertEquals(SendRequestVariant2(CHAT_PERSONAL, Automation, skip.id), f.sent.single())
            f.service.rows +=
                testHistoryEvent(
                    "consumed",
                    4,
                    type = "input.automation",
                    run = SecondRun,
                    revoke = Automation,
                    payload = "null",
                )
            runStep { f.controls.check(CHAT_PERSONAL) }
            assertTrue(f.state.pending.isEmpty())
            assertEquals(1, f.sent.size)
        }
    }

    @Test
    fun recoveredHistoryCanVerifyBothUncertainSkipsWithoutResending() {
        val earlier = HISTORY_LAST_EVENT
        controlsTest(
            listOf(
                input(earlier, 1, null, "input.automation"),
                input(Automation, 2, null, "input.automation"),
            ),
        ) { f ->
            f.controls.skip(CHAT_PERSONAL, earlier)
            runStep { f.controls.skip(CHAT_PERSONAL, Automation) }
            val submitted = f.state
            assertEquals(HistoryPhase.Ready, f.history.state.phase)
            assertEquals(listOf(earlier, Automation), submitted.pending.map { it.targetId })
            assertEquals(submitted.pending.associate { it.id to Phase.Accepted }, submitted.phases)
            assertTrue(submitted.visibleQueueIds(f.history.state, CHAT_PERSONAL).isEmpty())
            f.service.failRows = true
            f.history.invalidate(CHAT_PERSONAL)
            f.history.awaitPhase(HistoryPhase.Failed)
            runStep { f.controls.check(CHAT_PERSONAL) }
            assertEquals(submitted.pending.associate { it.id to Phase.Unknown }, f.state.phases)

            f.service.failRows = false
            f.history.beginCurrentVisit()
            f.history.uiState.first { it.phase == HistoryPhase.Ready && it.confirmation != null }
            runStep { f.controls.checkUnknown(CHAT_PERSONAL) }
            assertEquals(submitted.pending.associate { it.id to Phase.Retryable }, f.state.phases)
            assertEquals(submitted.pending, f.state.actionFailures.map { it.value })
            assertEquals(
                setOf(earlier, Automation),
                f.state.visibleQueueIds(f.history.state, CHAT_PERSONAL),
            )
            assertEquals(2, f.sent.size)
        }
    }

    @Test
    fun aStopSettledByReadbackCannotBeSubmittedAgainAgainstHeldHistory() = controlsTest { f ->
        val stop = f.acceptStop()
        f.service.withHeldRead { gate ->
            f.history.refresh()
            gate.started.await()
            f.service.rows +=
                testHistoryEvent(stop.id, 2, type = "control.interrupt", payload = "null")
            runStep { f.controls.check(CHAT_PERSONAL) }
            assertTrue(f.state.pending.isEmpty())
            assertEquals(setOf(HISTORY_RUN), f.state.settledRuns[CHAT_PERSONAL])
            assertEquals(HISTORY_RUN, f.history.state.transcript?.activeRunId)
            runStep { f.controls.stopRuns() }
            assertEquals(1, f.sent.size)
        }
        runCurrent()
        assertTrue(HISTORY_RUN in f.history.state.transcript?.terminatedRunIds.orEmpty())
        assertTrue(f.state.settledRuns[CHAT_PERSONAL].isNullOrEmpty())
    }

    @Test
    fun aQueuedReplacementRemainsPendingWithoutSubmittingARevoke() {
        val original = HISTORY_LAST_EVENT
        controlsTest(
            listOf(
                active,
                testHistoryEvent("end", 2, type = "run.completed", payload = "null"),
                input(original, 3, null, "input.automation"),
                input(Automation, 4, null, "input.automation", revoke = original),
            ),
        ) { f ->
            assertEquals(setOf(Automation), f.history.state.transcript?.pendingInputIds)
            assertEquals(setOf(Automation), f.state.visibleQueueIds(f.history.state, CHAT_PERSONAL))
            runStep { f.controls.skip(CHAT_PERSONAL, Automation) }
            assertTrue(f.state.pending.isEmpty())
            assertTrue(f.sent.isEmpty())
        }
    }
}

internal class RunControlReadbackTest {
    @Test
    fun stopStatusAndRecoveredSkipShareOneReadInEitherOrder() = runTest {
        for (stopFirst in listOf(true, false)) withControls(runWithQueue) { f ->
            val stop = f.retryableStop()
            val skip = f.acceptSkip()
            f.service.failRows = true
            runStep { f.controls.check(CHAT_PERSONAL) }
            assertEquals(Phase.Unknown, f.state.phases[skip.id])
            f.service.failRows = false
            val reads = f.service.history.requested.size
            f.service.withHeldRead { gate ->
                fun checkStop() = f.controls.checkStop(stop.id)
                fun checkSkip() = f.controls.checkUnknown(CHAT_PERSONAL)
                if (stopFirst) checkStop() else checkSkip()
                gate.started.await()
                if (stopFirst) checkSkip() else checkStop()
                assertEquals(Phase.RecheckingStop, f.state.phases[stop.id])
                assertEquals(Phase.Checking, f.state.phases[skip.id])
            }
            runCurrent()
            assertEquals(
                mapOf(stop.id to Phase.Retryable, skip.id to Phase.Retryable),
                f.state.phases,
            )
            assertEquals(setOf(Automation), f.state.visibleQueueIds(f.history.state, CHAT_PERSONAL))
            assertEquals(skip, f.state.actionFailures.single().value)
            assertEquals(reads + 1, f.service.history.requested.size)
            assertEquals(2, f.sent.size)
        }
    }

    @Test
    fun aSkipSubmittedDuringAStopCheckNeedsEvidenceAfterItsOwnWrite() = runTest {
        for (readFails in listOf(false, true)) withControls(runWithQueue) { f ->
            val stop = f.retryableStop()
            f.service.withHeldRead(fail = readFails) { old ->
                f.controls.checkStop(stop.id)
                old.started.await()
                val skip = f.acceptSkip()
                f.controls.check(CHAT_PERSONAL)
                assertEquals(Phase.Checking, f.state.phases[skip.id])
                f.service.rows += revoke(skip)
                f.service.withHeldRead { next ->
                    old.release.complete(Unit)
                    next.started.await()
                    assertEquals(Phase.Retryable, f.state.phases[stop.id])
                    assertEquals(Phase.Checking, f.state.phases[skip.id])
                    assertTrue(f.state.actionFailures.isEmpty())
                }
            }
            runCurrent()
            assertEquals(listOf(stop), f.state.pending)
            assertTrue(f.state.actionFailures.isEmpty())
            assertEquals(2, f.sent.size)
        }
    }

    @Test
    fun resumeRefreshesTheOriginalWindowWhenAPeerConfirmsTheQueuedSkip() = runTest {
        for (readFails in listOf(false, true)) withControls(runWithQueue) { f ->
            val stop = f.retryableStop()
            f.service.withHeldRead(fail = readFails) { old ->
                f.controls.checkStop(stop.id)
                old.started.await()
                val skip = f.acceptSkip()
                f.controls.check(CHAT_PERSONAL)
                assertEquals(Phase.Checking, f.state.phases[skip.id])
                f.service.rows += revoke(skip)
                withPeer(f) { peer ->
                    assertEquals(listOf(stop), peer.state.pending)
                    assertEquals(setOf(Automation), f.history.state.transcript?.pendingInputIds)
                    runStep { old.release.complete(Unit) }
                    assertEquals(emptySet<String>(), f.history.state.transcript?.pendingInputIds)
                    assertEquals(Phase.Retryable, f.state.phases[stop.id])
                    assertTrue(f.state.actionFailures.isEmpty())
                    assertEquals(2, f.sent.size)
                }
            }
        }
    }

    @Test
    fun retriedStopGetsAFreshStatusReadAfterAnOlderSkipCheckFails() =
        controlsTest(runWithQueue) { f ->
            val stop = f.retryableStop()
            val skip = f.acceptSkip()
            // Keep the retry's timeline refresh from revealing the terminal event.
            f.service.withHeldRead { timeline ->
                f.history.invalidate(CHAT_PERSONAL)
                timeline.started.await()
                f.service.withHeldRead(fail = true) { skipRead ->
                    f.controls.check(CHAT_PERSONAL)
                    skipRead.started.await()
                    f.service.beforeSend = { throw httpError(409) }
                    runStep { f.controls.retry(stop.id) }
                    assertEquals(Phase.Retryable, f.state.phases[stop.id])
                    assertEquals(
                        SendRequestVariant3(CHAT_PERSONAL, HISTORY_RUN, stop.id),
                        f.sent.last(),
                    )
                    assertTrue(f.controls.consumeActionFailure(f.state.actionFailures.single()))

                    val reads = f.service.history.requested.size
                    f.service.rows += completion
                    f.controls.checkStop(stop.id)
                    assertEquals(Phase.RecheckingStop, f.state.phases[stop.id])
                    runStep { skipRead.release.complete(Unit) }
                    assertEquals(listOf(skip), f.state.pending)
                    assertEquals(Phase.Unknown, f.state.phases[skip.id])
                    assertTrue(f.state.actionFailures.isEmpty())
                    assertEquals(reads + 1, f.service.history.requested.size)
                    assertEquals(3, f.sent.size)
                }
            }
        }

    @Test
    fun olderOutcomeReadCannotReplaceANewerCommandsSendingState() = runTest {
        for (readFails in listOf(false, true)) withControls(twoRuns) { f ->
            val original = f.acceptStop()
            f.service.withHeldRead(fail = readFails) { read ->
                f.controls.check(CHAT_PERSONAL)
                read.started.await()
                val write = SuspendGate()
                completeOnExit(write.release) {
                    f.service.beforeSend = { write.hold() }
                    f.controls.stopRuns(SecondRun)
                    write.started.await()
                    val newer = f.state.pending.single { it.targetId == SecondRun }
                    assertEquals(Phase.Sending, f.state.phases[newer.id])
                    runStep { read.release.complete(Unit) }
                    assertEquals(
                        if (readFails) Phase.Unknown else Phase.Retryable,
                        f.state.phases[original.id],
                    )
                    assertEquals(Phase.Sending, f.state.phases[newer.id])
                    assertEquals(2, f.sent.size)
                    runStep { write.release.complete(Unit) }
                    assertEquals(Phase.Accepted, f.state.phases[newer.id])
                }
            }
        }
    }
}

private suspend fun TestScope.refreshDetail(
    history: ConversationHistoryModel,
    phase: ChatReadPhase = ChatReadPhase.Ready,
): ConversationUiState {
    runStep { history.invalidateDetail(CHAT_PERSONAL) }
    return history.uiState.first { it.detailPhase == phase }
}

internal class RunControlHistoryTest {
    @Test
    fun controlReadFailureIsIndependentOfOrdinaryHistoryAndDoesNotPermitRetry() =
        controlsTest { f ->
            val stop = f.acceptStop()
            f.service.failRows = true
            f.controls.check(CHAT_PERSONAL)
            assertEquals(Phase.Checking, f.state.phases[stop.id])
            runCurrent()
            assertEquals(Phase.Unknown, f.state.phases[stop.id])
            f.service.failRows = false
            runStep { f.controls.retry(stop.id) }
            refreshHistory(f.history)
            assertEquals(1, f.sent.size)
        }

    @Test
    fun outcomeReadFailureDoesNotCancelAnIndependentPendingMetadataQuery() = runTest {
        for (retry in listOf(false, true)) withControls { f ->
            val stop =
                if (retry) {
                    f.service.history.onThreadDetail = { ThreadDetail(CHAT_DATE) }
                    val retryable = f.retryableStop()
                    assertEquals(CHAT_DATE, refreshDetail(f.history).detail?.lastReadAt)
                    retryable
                } else f.acceptStop()
            val detail = SuspendGate()
            val originalReply = CompletableDeferred<Unit>()
            completeOnExit(detail.release) {
                f.service.history.onThreadDetail = {
                    f.service.history.onThreadDetail = { ThreadDetail(CHAT_DATE) }
                    detail.hold()
                    originalReply.complete(Unit)
                    ThreadDetail(CHAT_DATE)
                }
                f.history.invalidateDetail(CHAT_PERSONAL)
                detail.started.await()
                f.service.failRows = true
                if (retry) f.controls.retry(stop.id) else f.controls.check(CHAT_PERSONAL)
                f.controls.uiState.first { it.phases[stop.id] == Phase.Unknown }
                assertEquals(ChatReadPhase.Loading, f.history.state.detailPhase)
                detail.release.complete(Unit)
                val recovered = f.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
                assertTrue(originalReply.isCompleted)
                assertEquals(CHAT_DATE, recovered.detail?.lastReadAt)
                assertEquals(Phase.Unknown, f.state.phases[stop.id])
                assertEquals(listOf(stop), f.state.pending)
                assertEquals(1, f.sent.size)
            }
        }
    }

    @Test
    fun heldControlReadDoesNotBlockHistoryOrMetadataRecovery() = controlsTest { f ->
        val stop = f.acceptStop()
        f.service.withHeldRead { gate ->
            f.controls.check(CHAT_PERSONAL)
            gate.started.await()
            refreshHistory(f.history)
            assertEquals(Phase.Checking, f.state.phases[stop.id])
            val actual = f.history.state.transcript!!.messages.single().blocks.single().text
            assertEquals("Keep all input", actual)
            f.service.history.onThreadDetail = { throw httpError(503) }
            refreshDetail(f.history, ChatReadPhase.Failed)
            assertEquals(Phase.Checking, f.state.phases[stop.id])
            assertEquals(listOf(stop), f.state.pending)
            f.service.history.onThreadDetail = { ThreadDetail(null) }
        }
        runCurrent()
        assertEquals(Phase.Retryable, f.state.phases[stop.id])
        refreshDetail(f.history)
        assertEquals(1, f.sent.size)
    }

    @Test
    fun newerRecoveryReadSurvivesAnOlderOutcomeReadFailure() = controlsTest { f ->
        f.service.history.onThreadDetail = { ThreadDetail(CHAT_DATE) }
        val stop = f.acceptStop()
        f.history.uiState.first {
            it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt == CHAT_DATE
        }
        f.service.history.onThreadDetail = { ThreadDetail(null) }
        f.service.withHeldRead(fail = true) { gate ->
            f.controls.check(CHAT_PERSONAL)
            gate.started.await()
            assertNull(refreshDetail(f.history).detail?.lastReadAt)
        }
        runCurrent()
        assertEquals(ChatReadPhase.Ready, f.history.state.detailPhase)
        assertNull(f.history.state.detail?.lastReadAt)
        assertEquals(Phase.Unknown, f.state.phases[stop.id])
        assertEquals(listOf(stop), f.state.pending)
        assertEquals(1, f.sent.size)
    }
}

internal class RunControlPeerTest {
    @Test
    fun onlyTheSelectedStopIsRecheckedAndRemainsRetryableWhenItsReaderLeaves() =
        controlsTest(twoRuns) { f ->
            runStep { f.controls.stopRuns(HISTORY_RUN, SecondRun) }
            val (first, second) = f.state.pending
            assertEquals(
                mapOf(first.id to Phase.Accepted, second.id to Phase.Accepted),
                f.state.phases,
            )
            runStep { f.controls.check(CHAT_PERSONAL) }
            assertEquals(Phase.Retryable, f.state.phases[first.id])
            f.state.actionFailures.forEach { f.controls.consumeActionFailure(it) }
            val ready = f.state
            withPeer(f) { peer ->
                peer.controls.check(CHAT_PERSONAL)
                peer.controls.checkUnknown(CHAT_PERSONAL)
                assertEquals(ready, peer.state)
                peer.controls.checkStop(second.id)
                assertEquals(Phase.Retryable, peer.state.phases[first.id])
                assertEquals(Phase.RecheckingStop, peer.state.phases[second.id])
            }
            assertEquals(ready, f.state)
            runStep { f.controls.checkStop(second.id) }
            assertEquals(ready, f.state)
            assertEquals(2, f.sent.size)
        }

    @Test
    fun peerDeduplicatesHeldTargetAndCanRetryItsOriginalCommandAfterInitiatorRetires() =
        controlsTest(twoRuns) { f ->
            withPeer(f) { peer ->
                val write = SuspendGate()
                val retried = SuspendGate()
                completeOnExit(write.release, retried.release) {
                    f.service.beforeSend = {
                        f.service.beforeSend = {}
                        withContext(NonCancellable) { write.hold() }
                    }
                    f.controls.stopRuns()
                    write.started.await()
                    val original = f.state.pending.single()
                    runStep { peer.controls.stopRuns(HISTORY_RUN, SecondRun) }
                    assertEquals(2, peer.state.pending.size)
                    val newer = peer.state.pending.single { it.targetId == SecondRun }
                    assertEquals(Phase.Accepted, peer.state.phases[newer.id])
                    val firstRequest = SendRequestVariant3(CHAT_PERSONAL, HISTORY_RUN, original.id)
                    assertEquals(
                        listOf(
                            firstRequest,
                            SendRequestVariant3(CHAT_PERSONAL, SecondRun, newer.id),
                        ),
                        f.sent,
                    )
                    f.store.clear()
                    assertEquals(Phase.Unknown, peer.state.phases[original.id])
                    runStep { peer.controls.check(CHAT_PERSONAL) }
                    assertEquals(Phase.Retryable, peer.state.phases[original.id])
                    f.service.beforeSend = { retried.hold() }
                    peer.controls.retry(original.id)
                    peer.controls.retry(original.id)
                    retried.started.await()
                    assertEquals(3, f.sent.size)
                    assertEquals(firstRequest, f.sent.last())
                    // The old reply cannot accept the peer's retry of the same command ID.
                    runStep { write.release.complete(Unit) }
                    assertEquals(Phase.Sending, peer.state.phases[original.id])
                    runStep { retried.release.complete(Unit) }
                    assertEquals(Phase.Accepted, peer.state.phases[original.id])
                    assertEquals(3, f.sent.size)
                }
            }
        }

    @Test
    fun oneControllersCanonicalSettlementPreservesThePeersUnresolvedIntent() =
        controlsTest(twoRuns) { f ->
            withPeer(f) { peer ->
                val first = f.acceptStop()
                runStep { peer.controls.stopRuns(SecondRun) }
                val second = peer.state.pending.single { it.targetId == SecondRun }
                assertEquals(
                    mapOf(first.id to Phase.Accepted, second.id to Phase.Accepted),
                    f.state.phases,
                )
                f.service.rows += completion
                runStep { peer.controls.check(CHAT_PERSONAL) }
                assertEquals(listOf(second), peer.state.pending)
                assertFalse(first.id in peer.state.phases)
                assertEquals(listOf(second), f.state.pending)
                assertEquals(2, f.sent.size)
            }
        }

    @Test
    fun retiringAnOutcomeReaderReleasesThePeerWithoutLosingEitherCommand() =
        controlsTest(twoRuns) { f ->
            val original = f.acceptStop()
            withPeer(f) { peer ->
                val read = SuspendGate()
                completeOnExit(read.release) {
                    val rows = f.service.history.rowsRead
                    f.service.history.rowsRead = { _, _ ->
                        f.service.history.rowsRead = rows
                        withContext(NonCancellable) { read.hold() }
                        throw httpError(503)
                    }
                    f.controls.check(CHAT_PERSONAL)
                    read.started.await()
                    runStep { peer.controls.stopRuns(SecondRun) }
                    val newer = peer.state.pending.single { it.targetId == SecondRun }
                    assertEquals(Phase.Accepted, peer.state.phases[newer.id])
                    f.store.clear()
                    assertEquals(Phase.Unknown, peer.state.phases[original.id])
                    assertEquals(Phase.Accepted, peer.state.phases[newer.id])
                    runStep { peer.controls.check(CHAT_PERSONAL) }
                    assertEquals(Phase.Retryable, peer.state.phases[original.id])
                    runStep { read.release.complete(Unit) }
                    assertEquals(Phase.Retryable, peer.state.phases[original.id])
                    assertEquals(setOf(original, newer), peer.state.pending.toSet())
                    assertEquals(2, f.sent.size)
                    runStep { peer.controls.retry(original.id) }
                    assertEquals(Phase.Accepted, peer.state.phases[original.id])
                    assertEquals(3, f.sent.size)
                    assertEquals(
                        SendRequestVariant3(CHAT_PERSONAL, HISTORY_RUN, original.id),
                        f.sent.last(),
                    )
                }
            }
        }

    @Test
    fun sharedCommandsKeepEachControllersSelectedThreadMetadataIndependent() = controlsTest { f ->
        withPeer(f) { peer ->
            f.service.history.onThreadDetail = { throw httpError(503) }
            refreshDetail(f.history, ChatReadPhase.Failed)
            f.service.history.onThreadDetail = { ThreadDetail(CHAT_DATE) }
            peer.history.openReady(CHAT_IN_PROJECT)
            val metadata = peer.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
            assertEquals(CHAT_DATE, metadata.detail?.lastReadAt)
            val requested = CompletableDeferred<Unit>()
            f.service.history.onThreadDetail = {
                requested.complete(Unit)
                ThreadDetail(CHAT_DATE)
            }
            runStep { peer.controls.check(CHAT_IN_PROJECT) }
            assertEquals(ChatReadPhase.Ready, peer.history.state.detailPhase)
            assertFalse(requested.isCompleted)
            runStep { peer.history.invalidateDetail(CHAT_IN_PROJECT) }
            assertTrue(requested.isCompleted)
            assertEquals(ChatReadPhase.Ready, peer.history.state.detailPhase)
            runStep { f.history.invalidateDetail(CHAT_IN_PROJECT) }
            assertEquals(CHAT_PERSONAL, f.history.state.thread?.id)
            assertEquals(ChatReadPhase.Failed, f.history.state.detailPhase)
            assertEquals(CHAT_IN_PROJECT, peer.history.state.thread?.id)
            assertTrue(f.sent.isEmpty())
            f.service.history.onThreadDetail = { ThreadDetail(null) }
            assertNull(refreshDetail(f.history).detail?.lastReadAt)
            assertEquals(CHAT_DATE, peer.history.state.detail?.lastReadAt)
        }
    }

    @Test
    fun completedScopeCancellationBeforeOnClearedLeavesPeerCommandsRecoverable() = runTest {
        for (checking in listOf(false, true)) withControls(twoRuns) { f ->
            if (checking) f.acceptStop()
            withPeer(f) { peer ->
                val gate = SuspendGate()
                completeOnExit(gate.release) {
                    if (checking) {
                        val rows = f.service.history.rowsRead
                        f.service.history.rowsRead = { id, cursor ->
                            f.service.history.rowsRead = rows
                            gate.hold()
                            rows(id, cursor)
                        }
                        f.controls.check(CHAT_PERSONAL)
                    } else {
                        f.service.beforeSend = { gate.hold() }
                        f.controls.stopRuns()
                    }
                    gate.started.await()
                    val intent = peer.state.pending.single()
                    f.controls.viewModelScope.coroutineContext.job.cancelAndJoin()
                    assertEquals(Phase.Unknown, peer.state.phases[intent.id])
                    runStep { f.controls.stopRuns(SecondRun) }
                    assertEquals(listOf(intent), peer.state.pending)
                    f.store.clear()
                    gate.release.complete(Unit)
                    runStep { peer.controls.check(CHAT_PERSONAL) }
                    assertEquals(Phase.Retryable, peer.state.phases[intent.id])
                    runStep { peer.controls.retry(intent.id) }
                    assertEquals(Phase.Accepted, peer.state.phases[intent.id])
                    assertEquals(
                        SendRequestVariant3(CHAT_PERSONAL, HISTORY_RUN, intent.id),
                        f.sent.last(),
                    )
                    assertEquals(2, f.sent.size)
                }
            }
        }
    }
}

@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequest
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
}

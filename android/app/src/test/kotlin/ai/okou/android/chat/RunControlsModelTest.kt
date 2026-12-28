@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.chat.RunControlPhase as Phase
import ai.okou.android.errorResponse
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

internal abstract class RunControlsModelTestFixture : AppFilesFixture() {
    protected val secondRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    protected val automation = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    protected val twoRuns by lazy { listOf(input("first", 1), input("second", 2, secondRun)) }

    protected fun eventId(label: String) = UUID.nameUUIDFromBytes(label.toByteArray()).toString()

    protected fun acceptedResponse() = """{"threadId":"$CHAT_PERSONAL"}""".toJsonResponse(201)

    protected fun detailResponse(lastReadAt: String?) =
        """{"lastReadAt":${lastReadAt?.let { "\"$it\"" } ?: "null"}}""".toJsonResponse()

    protected fun thread(id: String = CHAT_PERSONAL) =
        Json.decodeFromString<ChatArchive>(
                """{"chatThreads":[{"id":"$id","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
            )
            .chatThreads
            .single()

    protected fun input(
        id: String,
        seq: Long,
        run: String? = HISTORY_RUN,
        type: String = "input.prompt",
        text: String = "Keep all input",
        revoke: String? = null,
    ) =
        historyEventWire(
            if (id.length == 36) id else eventId(id),
            seq,
            type = type,
            payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
            run = run,
            revoke = revoke,
        )

    protected fun controlEvent(
        id: String,
        seq: Long,
        type: String,
        run: String? = HISTORY_RUN,
        revoke: String? = null,
    ) =
        historyEventWire(
            if (id.length == 36) id else eventId(id),
            seq,
            type = type,
            payload = "null",
            run = run,
            revoke = revoke,
        )

    protected inner class Remote(api: ChatListApiFixture) {
        val rows = AtomicReference<List<HistoryEvent>>(emptyList())
        val posts = ConcurrentLinkedQueue<JsonObject>()
        val requests = ConcurrentLinkedQueue<RecordedRequest>()
        val failRows = AtomicBoolean()
        @Volatile var write: (JsonObject) -> MockResponse = { acceptedResponse() }

        fun set(vararg values: String) = rows.set(values.map(HistoryEvent::decode))

        init {
            api.historyRows = { request ->
                if (failRows.get()) errorResponse("READ_FAILED", "Read unavailable", 503)
                else {
                    val id = checkNotNull(request.requestUrl).pathSegments[2]
                    val selected = rows.get().filter { it.threadId == id }
                    val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0
                    val tail =
                        selected.filter { it.seqId > since }.joinToString(",") { it.archiveJson() }
                    val last = selected.lastOrNull()
                    """{"rows":[$tail],"cursor":{"lastEventId":${last?.let { "\"${it.id}\"" } ?: "null"},"lastSeqId":${last?.seqId ?: 0}},"hasMore":false}"""
                        .toJsonResponse()
                }
            }
            api.commandResponse = { request ->
                if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events"
                ) {
                    val body = parseJsonObject(request.body.clone().readUtf8())
                    posts += body
                    requests += request
                    write(body)
                } else null
            }
        }
    }

    protected class Fixture(
        val api: ChatListApiFixture,
        val remote: Remote,
        val history: ConversationHistoryModel,
        val controls: RunControlsModel,
        val registry: RunControlOwners,
        val owners: ViewModelStore,
        val authorized: AtomicBoolean,
        val retired: CompletableDeferred<Unit>,
        val dispatcher: CoroutineDispatcher,
        val cache: ChatCacheStore,
        val lease: ChatCacheStore.Lease,
        val scopeJobs: MutableList<Job>,
    )

    protected class Peer(
        val controls: RunControlsModel,
        val history: ConversationHistoryModel,
        val owners: ViewModelStore,
    )

    private suspend fun TestScope.withOwnerSession(
        api: ChatListApiFixture,
        lease: ChatCacheStore.Lease,
        registry: RunControlOwners,
        dispatcher: CoroutineDispatcher,
        authorized: () -> Boolean,
        onAuthFailure: (ViewModelStore, Exception) -> Unit,
        scopeJobs: MutableList<Job>,
        beforeWait: (RunControlsModel) -> Unit = {},
        block:
            suspend TestScope.(ConversationHistoryModel, RunControlsModel, ViewModelStore) -> Unit,
    ) {
        val owners = ViewModelStore()
        try {
            val activeHistory = owners.testModel {
                ConversationHistoryModel(
                    service = api.service.conversation,
                    cache = lease,
                    authorized = authorized,
                    onFailure = { throw it },
                    onRead = {},
                    dispatcher = dispatcher,
                )
            }
            activeHistory.viewModelScope.coroutineContext[Job]?.let(scopeJobs::add)
            val controls =
                RunControlsModel(
                        api.service.conversation,
                        registry,
                        api.identity,
                        activeHistory,
                        authorized,
                        { onAuthFailure(owners, it) },
                        dispatcher,
                    )
                    .also {
                        owners.put("controls", it)
                        it.viewModelScope.coroutineContext[Job]?.let(scopeJobs::add)
                    }
            activeHistory.open(thread())
            beforeWait(controls)
            activeHistory.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
            }
            runCurrent()
            block(activeHistory, controls, owners)
        } finally {
            owners.clear()
        }
    }

    protected fun controlsTest(
        initial: List<String> = listOf(input("input", 1)),
        block: suspend TestScope.(Fixture) -> Unit,
    ) = runTest { withControls(initial, block = block) }

    protected suspend fun TestScope.withControls(
        initial: List<String> = listOf(input("input", 1)),
        retireOnFailure: Boolean = false,
        block: suspend TestScope.(Fixture) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scopeJobs = mutableListOf<Job>()
        withTestMain(dispatcher) {
            val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
            ChatCacheStore(context, temporary.newFolder(), dispatcher).useCache { cache ->
                try {
                    val registry = RunControlOwners()
                    val auth = AtomicBoolean(true)
                    val retired = CompletableDeferred<Unit>()
                    ChatListApiFixture().use { api ->
                        val remote = Remote(api).apply { set(*initial.toTypedArray()) }
                        // Opening another lease would retire the first controller's cache.
                        cache.open(api.identity, auth::get).use { lease ->
                            withOwnerSession(
                                api,
                                lease,
                                registry,
                                dispatcher,
                                auth::get,
                                { owners, e ->
                                    if (!retireOnFailure) throw e
                                    auth.set(false)
                                    owners.clear()
                                    retired.complete(Unit)
                                },
                                scopeJobs,
                                beforeWait = { it.showActionFeedbackFor(CHAT_PERSONAL) },
                            ) { history, controls, owners ->
                                block(
                                    Fixture(
                                        api,
                                        remote,
                                        history,
                                        controls,
                                        registry,
                                        owners,
                                        auth,
                                        retired,
                                        dispatcher,
                                        cache,
                                        lease,
                                        scopeJobs,
                                    ),
                                )
                            }
                        }
                    }
                } finally {
                    drainScopeJobs(scopeJobs)
                }
            }
        }
    }

    protected suspend fun TestScope.withPeer(
        fixture: Fixture,
        block: suspend TestScope.(Peer) -> Unit,
    ) =
        withOwnerSession(
            fixture.api,
            fixture.lease,
            fixture.registry,
            fixture.dispatcher,
            fixture.authorized::get,
            { _, e -> throw e },
            fixture.scopeJobs,
        ) { history, controls, owners ->
            block(Peer(controls, history, owners))
        }

    protected fun Fixture.setWithTwoRuns(extra: String) = remote.set(*twoRuns.toTypedArray(), extra)

    protected fun Fixture.setTerminalReplacement() =
        remote.set(
            input("input", 1),
            controlEvent("terminal", 2, "run.completed"),
            input("replacement", 3, secondRun),
        )

    protected fun Fixture.assertPosts(count: Int, label: String = "") =
        assertEquals(label, count, remote.posts.size)

    protected val Fixture.lastPostEventId
        get() = remote.posts.last().str("clientEventId")

    protected suspend fun Fixture.refresh() {
        val old = history.state.confirmation?.revision ?: 0
        history.invalidate(CHAT_PERSONAL)
        history.uiState.first {
            it.phase == HistoryPhase.Ready && (it.confirmation?.revision ?: 0) > old
        }
    }

    protected suspend fun RunControlsModel.awaitPhase(id: String, phase: Phase) = uiState.first {
        it.phases[id] == phase
    }

    protected suspend fun RunControlsModel.awaitAllPhase(phase: Phase) = uiState.first {
        it.phases.values.all { p -> p == phase }
    }

    protected suspend fun RunControlsModel.awaitSingleAccepted(): RunControlIntent =
        uiState.first { it.phases.values.singleOrNull() == Phase.Accepted }.pending.single()

    protected suspend fun RunControlsModel.awaitTargetAccepted(targetId: String): RunControlIntent =
        uiState
            .first { s ->
                s.pending.any { it.targetId == targetId && s.phases[it.id] == Phase.Accepted }
            }
            .pending
            .single { it.targetId == targetId }

    protected suspend fun Fixture.accept(
        count: Int = 1,
        submit: RunControlsModel.() -> Unit,
    ): RunControlsState {
        val revision = checkNotNull(history.state.confirmation).revision
        controls.submit()
        val accepted = controls.awaitAllAccepted(count)
        history.uiState.first { (it.confirmation?.revision ?: 0) > revision }
        return accepted
    }

    protected suspend fun Fixture.acceptStop(): RunControlIntent = accept {
        stopRuns()
    }
        .pending
        .single()

    protected suspend fun Fixture.withHeldEventRows(
        onHold: (RecordedRequest) -> Unit = {},
        onFinally: () -> Unit = {},
        block: suspend (TestGate) -> Unit,
    ) {
        val first = AtomicBoolean(true)
        withGate(onFinally = onFinally) { gate ->
            api.beforeHistoryResponse = { request ->
                if (
                    request.requestUrl?.pathSegments?.last() == "event-rows" &&
                        first.getAndSet(false)
                ) {
                    onHold(request)
                    gate.hold()
                }
            }
            block(gate)
        }
    }

    protected suspend fun Fixture.withHeldWrite(
        predicate: (JsonObject) -> Boolean = { true },
        block: suspend (TestGate) -> Unit,
    ) {
        val first = AtomicBoolean(true)
        withGate { gate ->
            remote.write = { body ->
                if (predicate(body) && first.getAndSet(false)) gate.hold()
                acceptedResponse()
            }
            block(gate)
        }
    }
}

internal class RunControlsModelTest : RunControlsModelTestFixture() {
    private val runWithQueue by lazy {
        listOf(input("input", 1), input(automation, 2, run = null, type = "input.automation"))
    }

    private suspend fun Fixture.retryableStop(): RunControlIntent {
        val stop = acceptStop()
        val before = checkNotNull(history.state.confirmation).revision
        val checked = controls.checkAndAwait(stop.id, Phase.Retryable)
        controls.consumeActionFailure(checked.actionFailures.single())
        history.uiState.first { (it.confirmation?.revision ?: 0) > before }
        return stop
    }

    private suspend fun Fixture.acceptSkip(): RunControlIntent {
        val before = checkNotNull(history.state.confirmation).revision
        controls.skip(CHAT_PERSONAL, automation)
        val skip = controls.awaitTargetAccepted(automation)
        history.uiState.first { (it.confirmation?.revision ?: 0) > before }
        return skip
    }

    private suspend fun Fixture.withHeldCheck(
        start: RunControlsModel.() -> Unit,
        fail: Boolean = false,
        block: suspend (TestGate) -> Unit,
    ) = withGate { gate ->
        val rows = api.historyRows
        api.historyRows = { request ->
            // Freeze the reply before any later write can change the remote history.
            val reply =
                if (fail) errorResponse("UNAVAILABLE", "Old read failed", 503) else rows(request)
            gate.hold { reply }
        }
        controls.start()
        gate.awaitEntered()
        api.historyRows = rows
        block(gate)
    }

    @Test
    fun stopStatusAndRecoveredSkipShareOneReadInEitherOrder() = runTest {
        for (stopFirst in listOf(true, false)) withControls(initial = runWithQueue) { f ->
            val stop = f.retryableStop()
            val skip = f.acceptSkip()
            f.remote.failRows.set(true)
            f.controls.checkAndAwait(skip.id, Phase.Unknown)
            f.remote.failRows.set(false)
            val reads = AtomicInteger()
            val rows = f.api.historyRows
            f.api.historyRows = { request ->
                reads.incrementAndGet()
                rows(request)
            }
            f.withHeldEventRows { gate ->
                fun checkStop() = f.controls.checkStop(stop.id)
                fun checkSkip() = f.controls.checkUnknown(CHAT_PERSONAL)
                if (stopFirst) checkStop() else checkSkip()
                gate.awaitEntered()
                if (stopFirst) checkSkip() else checkStop()
                assertEquals(Phase.RecheckingStop, f.controls.state.phases[stop.id])
                assertEquals(Phase.Checking, f.controls.state.phases[skip.id])
            }
            val checked = f.controls.awaitAllPhase(Phase.Retryable)
            assertEquals(setOf(automation), checked.visibleQueueIds(f.history.state, CHAT_PERSONAL))
            assertEquals(skip, checked.actionFailures.single().value)
            assertEquals(1, reads.get())
            f.assertPosts(2)
        }
    }

    @Test
    fun aSkipSubmittedDuringAStopCheckNeedsEvidenceAfterItsOwnWrite() = runTest {
        for (readFails in listOf(false, true)) withControls(initial = runWithQueue) { f ->
            val stop = f.retryableStop()
            f.withHeldCheck(start = { checkStop(stop.id) }, fail = readFails) { gate ->
                val skip = f.acceptSkip()
                f.controls.check(CHAT_PERSONAL)
                assertEquals(Phase.Checking, f.controls.state.phases[skip.id])
                f.withHeldEventRows { next ->
                    gate.open()
                    next.awaitEntered()
                    assertEquals(Phase.Retryable, f.controls.state.phases[stop.id])
                    assertEquals(Phase.Checking, f.controls.state.phases[skip.id])
                    assertTrue(f.controls.state.actionFailures.isEmpty())
                    f.remote.set(
                        *runWithQueue.toTypedArray(),
                        controlEvent(skip.id, 3, "control.revoke", run = null, revoke = automation),
                    )
                }
            }
            val checked = f.controls.uiState.first { it.pending == listOf(stop) }
            assertTrue(checked.actionFailures.isEmpty())
            f.assertPosts(2)
        }
    }

    @Test
    fun resumeRefreshesTheOriginalWindowWhenAPeerConfirmsTheQueuedSkip() = runTest {
        for (readFails in listOf(false, true)) withControls(initial = runWithQueue) { f ->
            val stop = f.retryableStop()
            f.withHeldCheck(start = { checkStop(stop.id) }, fail = readFails) { gate ->
                val skip = f.acceptSkip()
                f.controls.check(CHAT_PERSONAL)
                assertEquals(Phase.Checking, f.controls.state.phases[skip.id])
                f.remote.set(
                    *runWithQueue.toTypedArray(),
                    controlEvent(skip.id, 3, "control.revoke", run = null, revoke = automation),
                )
                withPeer(f) { peer ->
                    peer.controls.uiState.first { it.pending == listOf(stop) }
                    assertEquals(setOf(automation), f.history.state.transcript?.pendingInputIds)
                    gate.open()
                    f.history.uiState.first { it.transcript?.pendingInputIds?.isEmpty() == true }
                    assertEquals(Phase.Retryable, f.controls.state.phases[stop.id])
                    assertTrue(f.controls.state.actionFailures.isEmpty())
                    f.assertPosts(2)
                }
            }
        }
    }

    @Test
    fun retriedStopGetsAFreshStatusReadAfterAnOlderSkipCheckFails() =
        controlsTest(initial = runWithQueue) { f ->
            val stop = f.retryableStop()
            val skip = f.acceptSkip()
            // Keep the retry's timeline refresh from revealing the terminal event.
            f.withHeldEventRows { timeline ->
                f.history.invalidate(CHAT_PERSONAL)
                timeline.awaitEntered()
                f.withHeldCheck(start = { check(CHAT_PERSONAL) }, fail = true) { skipRead ->
                    f.remote.write = { errorResponse("CONFLICT", "Stop not confirmed", 409) }
                    val failed = f.controls.retryAndAwait(stop.id, Phase.Retryable)
                    assertEquals(stop.id, f.lastPostEventId)
                    f.controls.consumeActionFailure(failed.actionFailures.single())

                    val reads = AtomicInteger()
                    val rows = f.api.historyRows
                    f.api.historyRows = { request ->
                        reads.incrementAndGet()
                        rows(request)
                    }
                    f.remote.set(
                        *runWithQueue.toTypedArray(),
                        controlEvent("end", 3, "run.completed"),
                    )
                    f.controls.checkStop(stop.id)
                    assertEquals(Phase.RecheckingStop, f.controls.state.phases[stop.id])
                    skipRead.open()
                    val checked =
                        f.controls.uiState.first {
                            it.phases[stop.id] != Phase.RecheckingStop
                        }
                    assertEquals(listOf(skip), checked.pending)
                    assertEquals(Phase.Unknown, checked.phases[skip.id])
                    assertTrue(checked.actionFailures.isEmpty())
                    assertEquals(1, reads.get())
                    f.assertPosts(3)
                }
            }
        }

    @Test
    fun stopSnapshotsAllDisplayedRunsAnd201DoesNotConfirmCompletion() =
        controlsTest(initial = twoRuns) { f ->
            val runs = f.history.state.controlRunIds(f.history.output.state.value)
            f.controls.stop(CHAT_PERSONAL, runs)
            f.controls.stop(CHAT_PERSONAL, runs)
            f.controls.awaitAllAccepted(2)
            val expected = setOf(HISTORY_RUN, secondRun)
            assertEquals(expected, f.remote.posts.map { it.str("interruptsRunId") }.toSet())
            f.assertPosts(2)
            assertEquals(2, f.remote.posts.map { it.str("clientEventId") }.distinct().size)
            assertTrue(
                f.remote.requests.all { it.getHeader("Authorization") == "Bearer fixture-token" },
            )
            assertTrue(f.remote.posts.none { "prompt" in it || "revokesEventId" in it })
            assertEquals(HistoryExecution.Running, f.history.state.transcript?.execution)
        }

    @Test
    fun transientStopFailureRetriesTwiceWithTheSameRequestAndOffersOneFailureNotice() =
        controlsTest { f ->
            f.remote.write = { errorResponse("UNAVAILABLE", "Unknown after write", 503) }
            f.controls.stopRuns()
            val failed = f.controls.uiState.first { it.actionFailures.isNotEmpty() }
            val receipt = failed.actionFailures.single()
            val intent = receipt.value
            assertEquals(Phase.Retryable, failed.phases[intent.id])
            f.assertPosts(3)
            assertEquals(1, f.remote.posts.distinct().size)
            assertTrue(f.controls.consumeActionFailure(receipt))
            assertFalse(f.controls.consumeActionFailure(receipt))
            f.remote.write = { acceptedResponse() }
            f.controls.retry(intent.id)
            f.controls.retryAndAwait(intent.id, Phase.Accepted)
            f.assertPosts(4)
            assertEquals(f.remote.posts.first(), f.remote.posts.last())
        }

    @Test
    fun anotherActorsInterruptSettlesTheTargetWithoutReplayingOurUnknownRequest() =
        controlsTest { f ->
            f.controls.stopRuns()
            f.controls.awaitSingleAccepted()
            f.remote.set(input("input", 1), controlEvent("other-actor", 2, "control.interrupt"))
            f.controls.check(CHAT_PERSONAL)
            assertTrue(f.controls.awaitSettled().actionFailures.isEmpty())
            f.assertPosts(1)
        }

    @Test
    fun supersedingRunCannotInheritAFreshOrRetriedOldStop() = runTest {
        withControls { f ->
            f.setTerminalReplacement()
            f.refresh()
            f.controls.stopRuns()
            f.assertPosts(0)
            f.history.open(thread(CHAT_IN_PROJECT))
            f.controls.stopRuns(secondRun)
            f.assertPosts(0)
        }
        withControls { f ->
            f.controls.stopRuns()
            val intent = f.controls.awaitSingleAccepted()
            f.refresh()
            f.controls.checkAndAwait(intent.id, Phase.Retryable)
            f.setTerminalReplacement()
            f.controls.retry(intent.id)
            f.controls.awaitSettled()
            f.assertPosts(1)
        }
    }

    @Test
    fun queueVisibilitySurvivesDetailRefreshWithoutRescanningMessages() {
        val rows =
            listOf(
                    input("active", 1),
                    input("manual", 2, run = null),
                    input(automation, 3, run = null, type = "input.automation"),
                )
                .map(HistoryEvent::decode)
        val projected = projectEvents(rows)
        var reads = 0
        val messages =
            object : AbstractList<HistoryMessage>() {
                override val size = projected.messages.size

                override fun get(index: Int): HistoryMessage {
                    reads++
                    return projected.messages[index]
                }
            }
        val history = ConversationUiState(thread(), projected.copy(messages = messages))
        val controls = RunControlsState()
        assertEquals(setOf(automation), controls.visibleQueueIds(history, CHAT_PERSONAL))
        reads = 0
        val refreshing = history.copy(detailPhase = ChatReadPhase.Loading)
        assertEquals(setOf(automation), controls.visibleQueueIds(refreshing, CHAT_PERSONAL))
        assertTrue(controls.visibleQueueIds(refreshing, CHAT_IN_PROJECT).isEmpty())
        assertEquals(0, reads)
    }

    @Test
    fun skipTargetsOnlyUnassignedAutomationAndSettlesWhenItIsClaimed() {
        val manual = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val active = eventId("input")
        val queuedAuto = controlEvent(automation, 3, "input.automation", run = null)
        controlsTest(initial = listOf(input("input", 1), input(manual, 2, null), queuedAuto)) { f ->
            assertEquals(setOf(manual, automation), f.history.state.transcript?.pendingInputIds)
            f.controls.skip(CHAT_PERSONAL, active)
            f.controls.skip(CHAT_PERSONAL, manual)
            assertTrue(f.controls.state.pending.isEmpty())
            f.assertPosts(0)
            f.controls.skip(CHAT_PERSONAL, automation)
            f.controls.awaitSingleAccepted()
            assertEquals(automation, f.remote.posts.single().str("revokesEventId"))
            assertTrue(f.remote.posts.none { "interruptsRunId" in it })
            f.remote.set(
                input("input", 1),
                input(manual, 2, null),
                queuedAuto,
                controlEvent("consumed", 4, "input.automation", secondRun, automation),
            )
            f.controls.check(CHAT_PERSONAL)
            f.controls.awaitSettled()
            f.assertPosts(1)
        }
    }

    @Test
    fun recoveredHistoryCanVerifyBothUncertainSkipsWithoutResending() {
        val earlier = eventId("earlier-automation")
        controlsTest(
            initial =
                listOf(
                    input(earlier, 1, run = null, type = "input.automation"),
                    input(automation, 2, run = null, type = "input.automation"),
                ),
        ) { f ->
            val submitted =
                f.accept(count = 2) {
                    skip(CHAT_PERSONAL, earlier)
                    skip(CHAT_PERSONAL, automation)
                }
            assertTrue(submitted.visibleQueueIds(f.history.state, CHAT_PERSONAL).isEmpty())
            f.remote.failRows.set(true)
            // Either skip can queue a timeline read. Fail it before recovering on the next visit.
            f.history.invalidate(CHAT_PERSONAL)
            f.history.uiState.first { it.phase == HistoryPhase.Failed }
            f.controls.check(CHAT_PERSONAL)
            f.controls.awaitAllPhase(Phase.Unknown)
            f.remote.failRows.set(false)
            assertNotNull(f.history.beginVisit(CHAT_PERSONAL, f.history.state.generation))
            f.history.uiState.first { it.phase == HistoryPhase.Ready && it.confirmation != null }
            f.controls.checkUnknown(CHAT_PERSONAL)
            val checked = f.controls.awaitAllPhase(Phase.Retryable)
            assertEquals(submitted.pending, checked.actionFailures.map { it.value })
            val expectedSet = setOf(earlier, automation)
            assertEquals(expectedSet, checked.visibleQueueIds(f.history.state, CHAT_PERSONAL))
            f.assertPosts(2)
        }
    }

    @Test
    fun aStopSettledByReadbackCannotBeSubmittedAgainAgainstHeldHistory() = controlsTest { f ->
        val intent = f.acceptStop()
        f.withHeldEventRows { gate ->
            f.history.refresh()
            gate.awaitEntered()
            f.remote.set(input("input", 1), controlEvent(intent.id, 2, "control.interrupt"))
            f.controls.check(CHAT_PERSONAL)
            val settled = f.controls.awaitSettled()
            assertEquals(setOf(HISTORY_RUN), settled.settledRuns[CHAT_PERSONAL])
            assertEquals(HISTORY_RUN, f.history.state.transcript?.activeRunId)
            runStep { f.controls.stopRuns() }
            f.assertPosts(1)
            gate.open()
        }
        f.history.uiState.first { HISTORY_RUN in it.transcript?.terminatedRunIds.orEmpty() }
        f.controls.uiState.first { it.settledRuns[CHAT_PERSONAL].isNullOrEmpty() }
    }

    @Test
    fun aQueuedReplacementRemainsPendingWithoutSubmittingARevoke() {
        val original = eventId("queued-original")
        val queued = eventId("queued-replacement")
        controlsTest(
            initial =
                listOf(
                    input("input", 1),
                    controlEvent("completed", 2, "run.completed"),
                    input(original, 3, null, "input.automation"),
                    input(queued, 4, null, "input.automation", "Check the checklist", original),
                ),
        ) { f ->
            assertEquals(setOf(queued), f.history.state.transcript?.pendingInputIds)
            assertEquals(
                setOf(queued),
                f.controls.state.visibleQueueIds(f.history.state, CHAT_PERSONAL),
            )
            f.controls.skip(CHAT_PERSONAL, queued)
            assertTrue(f.controls.state.pending.isEmpty())
            f.assertPosts(0)
        }
    }

    @Test
    fun stopCheckDenialsClearMissingHistoryUnlessSupersededByReconfirmation() = runTest {
        val anchor = ConversationAnchor(eventId("input"), 18f)
        withControls { f ->
            val intent = f.acceptStop()
            runStep { f.history.rememberReadingAnchor(CHAT_PERSONAL, anchor) }
            f.api.historyRows = { errorResponse("NOT_FOUND", "Chat missing", 404) }
            runStep { f.controls.checkAndAwait(intent.id, Phase.Unknown) }
            assertEquals(HistoryPhase.Missing, f.history.state.phase)
            assertNull(f.history.state.transcript)
            assertNull(f.history.restoreReadingAnchor(CHAT_PERSONAL))
            f.assertPosts(1)
            f.cache.open(f.api.identity, f.authorized::get).use { reopened ->
                assertNull(reopened.loadHistory(CHAT_PERSONAL))
                assertNull(reopened.loadReadingAnchor(CHAT_PERSONAL))
            }
        }
        withControls { f ->
            val intent = f.acceptStop()
            f.history.rememberReadingAnchor(CHAT_PERSONAL, anchor)
            val rows = f.api.historyRows
            val first = AtomicBoolean(true)
            withGate { gate ->
                f.api.historyRows = { request ->
                    if (first.getAndSet(false)) {
                        gate.hold { errorResponse("FORBIDDEN", "Access denied", 403) }
                    } else rows(request)
                }
                f.controls.check(CHAT_PERSONAL)
                gate.awaitEntered()
                f.refresh()
            }
            f.controls.awaitPhase(intent.id, Phase.Unknown)
            assertEquals(HistoryPhase.Ready, f.history.state.phase)
            assertEquals(anchor, f.history.restoreReadingAnchor(CHAT_PERSONAL))
            f.assertPosts(1)
        }
    }

    @Test
    fun controlReadFailureIsIndependentOfOrdinaryHistoryAndDoesNotPermitRetry() =
        controlsTest { f ->
            f.controls.stopRuns()
            val intent = f.controls.awaitSingleAccepted()
            f.refresh()
            f.remote.failRows.set(true)
            f.controls.check(CHAT_PERSONAL)
            assertEquals(Phase.Checking, f.controls.state.phases[intent.id])
            f.controls.awaitPhase(intent.id, Phase.Unknown)
            f.remote.failRows.set(false)
            f.controls.retry(intent.id)
            f.refresh()
            assertEquals(HistoryPhase.Ready, f.history.state.phase)
            f.assertPosts(1)
        }

    @Test
    fun outcomeReadFailureDoesNotCancelAnIndependentPendingMetadataQuery() = runTest {
        for (retry in listOf(false, true)) withControls { f ->
            val label = "retry=$retry"
            val intent = f.acceptStop()
            f.api.historyDetail = { detailResponse(CHAT_DATE) }
            if (retry) {
                val before = f.history.state.confirmation!!.revision
                f.controls.checkAndAwait(intent.id, Phase.Retryable)
                f.history.uiState.first {
                    it.phase == HistoryPhase.Ready && it.confirmation!!.revision > before
                }
                runCurrent()
                f.history.refreshDetail {
                    it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt == CHAT_DATE
                }
            }
            val first = AtomicBoolean(true)
            withGate(onFinally = { f.remote.failRows.set(false) }) { gate ->
                f.api.historyDetail = {
                    if (first.getAndSet(false)) gate.hold()
                    detailResponse(CHAT_DATE)
                }
                f.history.invalidateDetail(CHAT_PERSONAL)
                gate.awaitEntered()
                f.remote.failRows.set(true)
                val failed =
                    if (retry) f.controls.retryAndAwait(intent.id, Phase.Unknown)
                    else f.controls.checkAndAwait(intent.id, Phase.Unknown)
                assertEquals(label, ChatReadPhase.Loading, f.history.state.detailPhase)
                assertEquals(label, Phase.Unknown, failed.phases[intent.id])
                gate.open()
                val recovered = f.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
                assertEquals(label, CHAT_DATE, recovered.detail?.lastReadAt)
                assertEquals(label, Phase.Unknown, f.controls.state.phases[intent.id])
                assertEquals(label, listOf(intent), f.controls.state.pending)
                f.assertPosts(1, label)
            }
        }
    }

    @Test
    fun heldControlReadDoesNotBlockHistoryOrMetadataRecovery() = controlsTest { f ->
        val intent = f.acceptStop()
        f.withHeldEventRows { gate ->
            f.controls.check(CHAT_PERSONAL)
            gate.awaitEntered()
            f.refresh()
            assertEquals(HistoryPhase.Ready, f.history.state.phase)
            assertEquals(Phase.Checking, f.controls.state.phases[intent.id])
            val actual = f.history.state.transcript!!.messages.single().blocks.single().text
            assertEquals("Keep all input", actual)
            f.api.historyDetail = { errorResponse("UNAVAILABLE", "Metadata unavailable", 503) }
            f.history.refreshDetail { it.detailPhase == ChatReadPhase.Failed }
            val failed = f.controls.state
            assertEquals(Phase.Checking, failed.phases[intent.id])
            assertEquals(listOf(intent), failed.pending)
            f.api.historyDetail = { detailResponse(null) }
            gate.open()
            f.controls.awaitPhase(intent.id, Phase.Retryable)
            f.history.refreshDetail()
            f.assertPosts(1)
        }
    }

    @Test
    fun newerRecoveryReadSurvivesAnOlderOutcomeReadFailure() = controlsTest { f ->
        f.api.historyDetail = { detailResponse(CHAT_DATE) }
        val intent = f.acceptStop()
        // The stop also refreshes detail. Finish that read before starting the overlap.
        f.history.uiState.first {
            it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt == CHAT_DATE
        }
        f.api.historyDetail = { detailResponse(null) }
        f.withHeldEventRows { gate ->
            f.controls.check(CHAT_PERSONAL)
            gate.awaitEntered()
            f.history.refreshDetail {
                it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt == null
            }
            f.remote.failRows.set(true)
            gate.open()
            val failed = f.controls.awaitPhase(intent.id, Phase.Unknown)
            assertEquals(ChatReadPhase.Ready, f.history.state.detailPhase)
            assertNull(f.history.state.detail?.lastReadAt)
            assertEquals(Phase.Unknown, failed.phases[intent.id])
            assertEquals(listOf(intent), failed.pending)
            f.assertPosts(1)
        }
    }

    @Test
    fun olderOutcomeReadCannotReplaceANewerCommandsSendingState() = runTest {
        for (readFails in listOf(false, true)) {
            val label = "readFails=$readFails"
            withControls(initial = twoRuns) { f ->
                val original = f.acceptStop()
                f.withHeldEventRows(onFinally = { f.remote.failRows.set(false) }) { readGate ->
                    f.withHeldWrite { postGate ->
                        f.controls.check(CHAT_PERSONAL)
                        readGate.awaitEntered()
                        f.controls.stopRuns(secondRun)
                        postGate.awaitEntered()
                        val newer = f.controls.state.pending.single { it.targetId == secondRun }
                        assertEquals(label, Phase.Sending, f.controls.state.phases[newer.id])
                        f.remote.failRows.set(readFails)
                        readGate.open()
                        val checked =
                            f.controls.awaitPhase(
                                original.id,
                                if (readFails) Phase.Unknown else Phase.Retryable,
                            )
                        assertEquals(label, Phase.Sending, checked.phases[newer.id])
                        f.assertPosts(2, label)
                        f.remote.failRows.set(false)
                        postGate.open()
                        f.controls.awaitPhase(newer.id, Phase.Accepted)
                    }
                }
            }
        }
    }

    @Test
    fun retiredAuthorizationPreventsPublishingLateReadOrAcceptanceState() = runTest {
        withControls(retireOnFailure = true) { f ->
            f.acceptStop()
            f.api.historyRows = { errorResponse("UNAUTHENTICATED", "Session expired", 401) }
            f.controls.check(CHAT_PERSONAL)
            val before = f.controls.state
            runStep { f.retired.await() }
            assertEquals(before.withAllUnknown(), f.controls.state)
            f.assertPosts(1)
        }
        withControls { f ->
            f.withHeldWrite { gate ->
                f.controls.stopRuns()
                gate.awaitEntered()
                val before = f.controls.state
                f.authorized.set(false)
                f.owners.clear()
                runStep { gate.open() }
                assertNull(f.history.state.thread)
                f.controls.stopRuns()
                assertEquals(before.withAllUnknown(), f.controls.state)
                f.assertPosts(1)
            }
        }
    }
}

internal class RunControlsPeerModelTest : RunControlsModelTestFixture() {
    @Test
    fun onlyTheSelectedStopIsRecheckedAndRemainsRetryableWhenItsReaderLeaves() =
        controlsTest(initial = twoRuns) { f ->
            val accepted = f.accept(count = 2) { stopRuns(HISTORY_RUN, secondRun) }
            val (first, second) = accepted.pending
            val failed = f.controls.checkAndAwait(first.id, Phase.Retryable)
            failed.actionFailures.forEach { f.controls.consumeActionFailure(it) }
            val ready = f.controls.state
            withPeer(f) { peer ->
                peer.controls.check(CHAT_PERSONAL)
                peer.controls.checkUnknown(CHAT_PERSONAL)
                assertEquals(ready, peer.controls.state)
                peer.controls.checkStop(second.id)
                assertEquals(Phase.Retryable, peer.controls.state.phases[first.id])
                assertEquals(Phase.RecheckingStop, peer.controls.state.phases[second.id])
            }
            assertEquals(ready, f.controls.state)
            f.controls.checkStop(second.id)
            assertEquals(ready, f.controls.awaitPhase(second.id, Phase.Retryable))
            f.assertPosts(2)
        }

    @Test
    fun pendingControlsAreSharedUntilTheWorkspaceOwnerEnds() =
        controlsTest(initial = twoRuns) { f ->
            val first = f.acceptStop()
            withPeer(f) { peer ->
                assertEquals(listOf(first), peer.controls.state.pending)
                peer.controls.stopRuns(secondRun)
                val both = peer.controls.awaitAllAccepted(2)
                assertEquals(both.pending, f.controls.state.pending)
                f.owners.clear()
                assertEquals(both.pending, peer.controls.state.pending)
            }
            f.setWithTwoRuns(controlEvent(first.id, 3, "control.interrupt"))
            withPeer(f) { fresh ->
                assertTrue(fresh.controls.state.pending.isEmpty())
                assertEquals(listOf(secondRun), fresh.history.state.transcript?.liveRunIds)
                f.assertPosts(2)
            }
        }

    @Test
    fun peerDeduplicatesHeldTargetAndCanRetryItsOriginalCommandAfterInitiatorRetires() =
        controlsTest(initial = twoRuns) { f ->
            withPeer(f) { peer ->
                f.withHeldWrite(predicate = { it.interruptsRun() == HISTORY_RUN }) { gate ->
                    f.controls.stopRuns()
                    gate.awaitEntered()
                    val a = f.controls.state.pending.single()
                    peer.controls.stopRuns(HISTORY_RUN, secondRun)
                    peer.controls.awaitTargetAccepted(secondRun)
                    assertEquals(2, peer.controls.state.pending.size)
                    f.assertPosts(2)
                    assertEquals(1, f.remote.posts.count { it.interruptsRun() == HISTORY_RUN })
                    f.owners.clear()
                    peer.controls.awaitPhase(a.id, Phase.Unknown)
                    peer.controls.checkAndAwait(a.id, Phase.Retryable)
                    peer.controls.retry(a.id)
                    peer.controls.retryAndAwait(a.id, Phase.Accepted)
                    f.assertPosts(3)
                    val repeated = f.remote.posts.filter { it.interruptsRun() == HISTORY_RUN }
                    assertEquals(2, repeated.size)
                    assertEquals(repeated.first(), repeated.last())
                    assertEquals(a.id, repeated.last().str("clientEventId"))
                    runStep { gate.open() }
                    assertEquals(Phase.Accepted, peer.controls.state.phases[a.id])
                }
            }
        }

    @Test
    fun oneControllersCanonicalSettlementPreservesThePeersUnresolvedIntent() =
        controlsTest(initial = twoRuns) { f ->
            withPeer(f) { peer ->
                f.controls.stopRuns()
                val a = f.controls.awaitSingleAccepted()
                peer.controls.stopRuns(secondRun)
                val b =
                    peer.controls.awaitAllAccepted(2).pending.single { it.targetId == secondRun }
                f.setWithTwoRuns(controlEvent("first-settled", 3, "run.completed"))
                peer.controls.check(CHAT_PERSONAL)
                val settled = peer.controls.uiState.first { it.pending == listOf(b) }
                assertFalse(a.id in settled.phases)
                f.controls.uiState.first { it.pending == listOf(b) }
                f.assertPosts(2)
            }
        }

    @Test
    fun retiringAnOutcomeReaderReleasesThePeerWithoutLosingEitherCommand() =
        controlsTest(initial = twoRuns) { f ->
            val original = f.acceptStop()
            withPeer(f) { peer ->
                val held = AtomicReference<RecordedRequest>()
                val rows = f.api.historyRows
                f.api.historyRows = { request ->
                    if (request === held.get()) errorResponse("UNAVAILABLE", "Old read failed", 503)
                    else rows(request)
                }
                f.withHeldEventRows(onHold = held::set) { gate ->
                    f.controls.check(CHAT_PERSONAL)
                    gate.awaitEntered()
                    peer.controls.stopRuns(secondRun)
                    val newer = peer.controls.awaitTargetAccepted(secondRun)
                    f.owners.clear()
                    assertEquals(Phase.Unknown, peer.controls.state.phases[original.id])
                    assertEquals(Phase.Accepted, peer.controls.state.phases[newer.id])
                    peer.controls.checkAndAwait(original.id, Phase.Retryable)
                    runStep { gate.open() }
                    assertEquals(Phase.Retryable, peer.controls.state.phases[original.id])
                    assertEquals(setOf(original, newer), peer.controls.state.pending.toSet())
                    f.assertPosts(2)
                    peer.controls.retryAndAwait(original.id, Phase.Accepted)
                    f.assertPosts(3)
                    assertEquals(original.id, f.lastPostEventId)
                }
            }
        }

    @Test
    fun sharedCommandsKeepEachControllersSelectedThreadMetadataIndependent() = controlsTest { f ->
        withPeer(f) { peer ->
            f.api.historyDetail = { errorResponse("UNAVAILABLE", "Metadata unavailable", 503) }
            f.history.refreshDetail { it.detailPhase == ChatReadPhase.Failed }
            f.api.historyDetail = { detailResponse(CHAT_DATE) }
            peer.history.open(thread(CHAT_IN_PROJECT))
            val metadata =
                peer.history.uiState.first {
                    it.thread?.id == CHAT_IN_PROJECT &&
                        it.phase == HistoryPhase.Ready &&
                        it.detailPhase == ChatReadPhase.Ready
                }
            assertEquals(CHAT_DATE, metadata.detail?.lastReadAt)
            val requested = CompletableDeferred<Unit>()
            f.api.historyDetail = {
                requested.complete(Unit)
                detailResponse(CHAT_DATE)
            }
            runStep { peer.controls.check(CHAT_IN_PROJECT) }
            assertEquals(ChatReadPhase.Ready, peer.history.state.detailPhase)
            assertFalse(requested.isCompleted)
            peer.history.invalidateDetail(CHAT_IN_PROJECT)
            requested.await()
            peer.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
            f.history.invalidateDetail(CHAT_IN_PROJECT)
            assertEquals(CHAT_PERSONAL, f.history.state.thread?.id)
            assertEquals(ChatReadPhase.Failed, f.history.state.detailPhase)
            assertEquals(CHAT_IN_PROJECT, peer.history.state.thread?.id)
            f.assertPosts(0)
            f.api.historyDetail = { detailResponse(null) }
            assertNull(f.history.refreshDetail().detail?.lastReadAt)
            assertEquals(CHAT_DATE, peer.history.state.detail?.lastReadAt)
        }
    }

    @Test
    fun completedScopeCancellationBeforeOnClearedLeavesPeerCommandsRecoverable() = runTest {
        for (checking in listOf(false, true)) {
            val label = "checking=$checking"
            withControls(initial = twoRuns) { f ->
                if (checking) f.acceptStop()
                withPeer(f) { peer ->
                    val runBody: suspend (TestGate) -> Unit = { gate ->
                        if (checking) f.controls.check(CHAT_PERSONAL) else f.controls.stopRuns()
                        gate.awaitEntered()
                        val intent = peer.controls.state.pending.single()
                        checkNotNull(f.controls.viewModelScope.coroutineContext[Job])
                            .cancelAndJoin()
                        assertEquals(label, Phase.Unknown, peer.controls.state.phases[intent.id])
                        runStep { f.controls.stopRuns(secondRun) }
                        assertEquals(label, listOf(intent), peer.controls.state.pending)
                        f.owners.clear()
                        gate.open()
                        peer.controls.checkAndAwait(intent.id, Phase.Retryable)
                        peer.controls.retryAndAwait(intent.id, Phase.Accepted)
                        assertEquals(label, intent.id, f.lastPostEventId)
                        f.assertPosts(2, label)
                    }
                    if (checking) f.withHeldEventRows(block = runBody)
                    else f.withHeldWrite(block = runBody)
                }
            }
        }
    }
}

private val RunControlsModel.state
    get() = uiState.value

private val ConversationHistoryModel.state
    get() = uiState.value

private fun RunControlsModel.stopRuns(vararg runs: String = arrayOf(HISTORY_RUN)) =
    stop(CHAT_PERSONAL, runs.toList())

private suspend fun RunControlsModel.awaitAllAccepted(count: Int) = uiState.first {
    it.pending.size == count && it.phases.values.all { p -> p == Phase.Accepted }
}

private suspend fun RunControlsModel.awaitSettled() = uiState.first { it.pending.isEmpty() }

private suspend fun RunControlsModel.checkAndAwait(id: String, phase: Phase) =
    check(CHAT_PERSONAL).let { uiState.first { it.phases[id] == phase } }

private suspend fun RunControlsModel.retryAndAwait(id: String, phase: Phase) =
    retry(id).let { uiState.first { it.phases[id] == phase } }

private suspend fun ConversationHistoryModel.refreshDetail(
    predicate: (ConversationUiState) -> Boolean = { it.detailPhase == ChatReadPhase.Ready },
) = invalidateDetail(CHAT_PERSONAL).let { uiState.first(predicate) }

private fun RunControlsState.withAllUnknown() = copy(phases = phases.mapValues { Phase.Unknown })

private fun JsonObject.interruptsRun() = this["interruptsRunId"]?.jsonPrimitive?.content
